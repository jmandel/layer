package dev.mandel.layer.helm.server;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.telecom.TelecomManager;

import dev.mandel.layer.helm.call.DialPolicy;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One PSTN call per server. Never hold the session lock across polling or blocking audio I/O. */
final class CallBridge {
    private static final String SHELL = "com.android.shell";
    private static final String API = "com.android.internal.telecom.ITelecomService";
    private static final int[] RATES = {16000, 8000, 48000};
    private static final Pattern STATE = Pattern.compile(
            "\\bstate=([A-Z_]+)\\b");
    private final Context context;
    private final Supplier<IHelmListener> listener;
    private final LinkedHashSet<String> cancelledIds = new LinkedHashSet<>();
    private Session current;

    CallBridge(Context context, Supplier<IHelmListener> listener) {
        this.context = context;
        this.listener = listener;
    }

    private static final class Session {
        final String id;
        String state = "Preparing", detail = "";
        boolean placed, mic;
        volatile boolean ended, listen = true, output = true;
        int rxRate, txRate;
        AudioRecord record;
        final ReentrantLock trackLock = new ReentrantLock(true);
        volatile AudioTrack track;
        volatile boolean pausing;
        StreamingResampler rxResampler, txResampler;
        final UplinkRing ring = new UplinkRing();
        final byte[] txBytes = new byte[640];
        int used;
        long txEpoch, flushes;
        volatile long rxEvictions;
        ParcelFileDescriptor rx, tx;
        FileDescriptor discard;

        Session(String id) { this.id = id; }
    }

    private boolean matches(String id) {
        return current != null && current.id.equals(id);
    }

    private synchronized void update(Session s, String state, String detail) {
        if (s != current || s.state.equals(state) || s.state.equals("Ended")) return;
        s.state = state;
        s.detail = detail;
        IHelmListener target = listener.get();
        if (target != null) {
            try { target.onCallState(s.id, state, detail); }
            catch (android.os.RemoteException ignored) { /* death recipient handles cleanup */ }
        }
    }

    synchronized String state(String id) {
        Session s = matches(id) ? current : new Session(id);
        if (s != current) {
            s.state = "Ended";
            s.detail = "Unknown call or server busy";
        }
        try {
            return new JSONObject().put("callId", id).put("state", s.state).put("detail", s.detail)
                    .put("rxRate", s.rxRate).put("txRate", s.txRate).put("agentOutput", s.output)
                    .put("agentListen", s.listen).put("localMic", s.mic)
                    .put("txUnderruns", s.ring.underruns).put("txOverflows", s.ring.overflows)
                    .put("rxEvictions", s.rxEvictions).put("flushes", s.flushes).toString();
        } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    ParcelFileDescriptor[] open(String id, String number) {
        Session s = new Session(id);
        ParcelFileDescriptor read = null, write = null;
        synchronized (this) {
            if (id == null || id.isEmpty() || cancelledIds.remove(id) || (current != null && !current.ended)) return null;
            current = s;
        }
        try {
            String destination = DialPolicy.normalize(number);
            AudioManager manager = context.getSystemService(AudioManager.class);
            synchronized (this) {
                if (s.ended || listener.get() == null) throw new IOException("Helm disconnected");
                if (context.getSystemService(TelecomManager.class).isInCall()
                        || manager.getMode() == AudioManager.MODE_IN_CALL) {
                    throw new IOException("Another call is in progress");
                }
                Class.forName(API).getMethod("placeCall", Uri.class, Bundle.class, String.class, String.class)
                        .invoke(HelmServer.service("telecom", API), Uri.fromParts("tel", destination, null),
                                new Bundle(), SHELL, null);
                s.placed = true;
                update(s, "Dialing", "");
            }
            awaitActive(s, manager);
            synchronized (this) {
                if (s.ended) throw new IOException("Call ended");
                openAudio(s, manager, true);
                if (s.output) openAudio(s, manager, false);
                ParcelFileDescriptor[] rx = ParcelFileDescriptor.createPipe();
                read = rx[0];
                s.rx = rx[1];
                // A dup shares O_NONBLOCK with Helm. Reopen for a separate file description
                // so we can evict stale PCM without changing the client's blocking reads.
                s.discard = Os.open("/proc/self/fd/" + read.getFd(),
                        OsConstants.O_RDONLY | OsConstants.O_NONBLOCK, 0);
                ParcelFileDescriptor[] tx = ParcelFileDescriptor.createPipe();
                s.tx = tx[0];
                write = tx[1];
                nonblocking(s.rx);
                nonblocking(s.tx);
                update(s, "Active", "");
                worker(s, "capture", () -> capture(s));
                worker(s, "tx", () -> inject(s));
                worker(s, "state", () -> monitor(s, manager));
                return new ParcelFileDescriptor[]{read, write};
            }
        } catch (Exception e) {
            close(read);
            close(write);
            synchronized (this) { finish(s, !s.mic, message(e)); }
            return null;
        }
    }

    private static String message(Exception e) {
        return (e.getCause() == null ? e : e.getCause()).toString();
    }

    // Only inspect current calls. Telecom also dumps historical states in its event log.
    private static String telecomState() throws IOException {
        Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", "telecom").start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("Historical Calls") || (line.contains("Call TC@") && line.contains("Events"))
                        || line.contains("Event Log") || line.contains("Historical Events")) break;
                Matcher match = STATE.matcher(line);
                if (match.find() && (line.contains("TC@") || line.trim().startsWith("state="))) {
                    return match.group(1);
                }
            }
            return "";
        } finally { process.destroy(); }
    }

    private void awaitActive(Session s, AudioManager manager) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 15000;
        boolean inCall = false;
        while (!s.ended) {
            if (!inCall && manager.getMode() == AudioManager.MODE_IN_CALL) {
                inCall = true;
                deadline = SystemClock.elapsedRealtime() + 15000;
            }
            String state = telecomState();
            if ("DISCONNECTED".equals(state) || "DISCONNECTING".equals(state)) {
                finish(s, false, "Disconnected");
                break;
            }
            if ("RINGING".equals(state) || "ALERTING".equals(state)) update(s, "Ringing", "");
            if (inCall && "ACTIVE".equals(state)) return;
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw new IOException(inCall ? "Timed out waiting for ACTIVE" : "Timed out waiting for call mode");
            }
            Thread.sleep(200);
        }
        throw new IOException("Call ended");
    }

    private void monitor(Session s, AudioManager manager) throws Exception {
        while (!s.ended) {
            Thread.sleep(500);
            if (manager.getMode() != AudioManager.MODE_IN_CALL || "DISCONNECTED".equals(telecomState())) {
                finish(s, false, "Disconnected");
                return;
            }
        }
    }

    private static void openAudio(Session s, AudioManager manager, boolean capture) throws Exception {
        Exception failure = null;
        for (int rate : RATES) {
            AudioFormat format = new AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(capture ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            try {
                if (capture) {
                    s.record = (AudioRecord) AudioManager.class
                            .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class)
                            .invoke(manager, format);
                    s.record.startRecording();
                    if (s.record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                        throw new IOException("Cannot start downlink");
                    s.rxRate = rate;
                    s.rxResampler = new StreamingResampler(rate, 16000);
                } else {
                    AudioTrack track = (AudioTrack) AudioManager.class
                            .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class)
                            .invoke(manager, format);
                    try {
                        track.setBufferSizeInFrames(rate * 80 / 1000);
                        track.play();
                        s.txRate = rate;
                        s.txResampler = new StreamingResampler(16000, rate);
                        s.track = track;
                    } catch (RuntimeException e) {
                        track.release();
                        throw e;
                    }
                }
                return;
            } catch (Exception e) {
                failure = e;
                if (capture && s.record != null) {
                    s.record.release();
                    s.record = null;
                }
                if (!capture) releaseTrack(s);
            }
        }
        throw failure;
    }

    // These callers hold the session monitor. Wake a blocked write before waiting for trackLock.
    private static void pauseWriter(Session s) {
        s.pausing = true;
        AudioTrack track = s.track;
        if (track != null) try { track.pause(); } catch (RuntimeException ignored) {}
    }

    private static void releaseTrack(Session s) {
        AudioTrack track = s.track;
        s.track = null;
        // A detached track cannot play its fade. Never carry it into a later takeover reversal.
        s.ring.silence();
        if (track != null) {
            try { track.pause(); track.flush(); }
            finally { track.release(); }
        }
    }

    synchronized String control(String id, boolean output, boolean listen, boolean mic) {
        if (!matches(id) || current.ended) return state(id);
        Session s = current;
        s.listen = listen;
        if (!listen && s.discard != null) {
            try {
                byte[] stale = new byte[4096];
                while (Os.read(s.discard, stale, 0, stale.length) > 0) { /* drain */ }
            } catch (IOException | ErrnoException ignored) { /* empty or closed */ }
        }
        boolean wasOutput = s.output;
        s.mic = mic;
        boolean nextOutput = output && !mic;
        if (wasOutput == nextOutput && (!nextOutput || s.track != null)) return state(id);
        if (wasOutput && !nextOutput) pauseWriter(s);
        s.trackLock.lock();
        s.output = nextOutput;
        try {
            if (wasOutput && !s.output) {
                clearUplink(s);
                releaseTrack(s);
            } else if (s.output && s.track == null && s.record != null) {
                drain(s, false);
                openAudio(s, context.getSystemService(AudioManager.class), false);
            }
        } catch (Exception e) { finish(s, !mic, message(e)); }
        finally { s.pausing = false; s.trackLock.unlock(); }
        return state(id);
    }

    private static void clearUplink(Session s) throws Exception {
        s.flushes++;
        drain(s, false);
        s.ring.flush();
        if (s.txResampler != null) s.txResampler.reset();
    }

    synchronized String flush(String id, long epoch) {
        if (!matches(id) || current.ended || epoch <= current.txEpoch) return state(id);
        Session s = current;
        s.txEpoch = epoch;
        pauseWriter(s);
        s.trackLock.lock();
        try {
            clearUplink(s);
            if (s.track != null) {
                s.track.flush();
                s.track.play();
            }
        } catch (Exception e) { finish(s, !s.mic, message(e)); }
        finally { s.pausing = false; s.trackLock.unlock(); }
        return state(id);
    }

    private interface Work { void run() throws Exception; }

    private void worker(Session s, String name, Work work) {
        new Thread(() -> {
            try { work.run(); }
            catch (Exception e) {
                synchronized (this) { finish(s, !s.mic, message(e)); }
            }
        }, "call-" + name).start();
    }

    private static void nonblocking(ParcelFileDescriptor fd) throws Exception {
        int flags = Os.fcntlInt(fd.getFileDescriptor(), OsConstants.F_GETFL, 0);
        Os.fcntlInt(fd.getFileDescriptor(), OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
    }

    private static void capture(Session s) throws Exception {
        short[] input = new short[s.rxRate / 50];
        byte[] inputBytes = new byte[640];
        while (!s.ended) {
            int n = s.record.read(input, 0, input.length);
            if (n <= 0) throw new IOException("Downlink read: " + n);
            short[] samples = s.rxResampler.convert(input, n);
            byte[] frame = new byte[samples.length * 2];
            for (int i = 0; i < samples.length; i++) {
                frame[2*i] = (byte) samples[i];
                frame[2*i+1] = (byte) (samples[i] >> 8);
            }
            // Writes below PIPE_BUF are atomic. Evict only as much old audio as needed.
            // Downlink reads also clock Helm's uplink. Preserve cadence without forwarding muted audio.
            while (!s.ended) {
                if (!s.listen) Arrays.fill(frame, (byte) 0);
                try {
                    Os.write(s.rx.getFileDescriptor(), frame, 0, frame.length);
                    break;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN) throw e;
                    try {
                        if (Os.read(s.discard, inputBytes, 0, inputBytes.length) == 0) break;
                        s.rxEvictions++;
                    } catch (ErrnoException empty) {
                        if (empty.errno != OsConstants.EAGAIN) throw empty;
                        break;
                    }
                }
            }
        }
    }

    // Keep partial PCM frames (including split shorts) only within the current epoch.
    private static void drain(Session s, boolean enqueue) throws Exception {
        if (s.tx == null) return;
        byte[] bytes = s.txBytes;
        if (!enqueue) s.used = 0;
        while (!s.ended) {
            int n;
            try {
                n = Os.read(s.tx.getFileDescriptor(), bytes, s.used, bytes.length - s.used);
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EAGAIN) return;
                if (e.errno == OsConstants.EINTR) continue;
                throw e;
            }
            if (n == 0) throw new IOException("Helm closed uplink");
            if (!enqueue) continue;
            s.used += n;
            if (s.used == bytes.length) {
                s.ring.push(bytes);
                s.used = 0;
            }
        }
    }

    private static void inject(Session s) throws Exception {
        short[] frame = new short[320];
        while (!s.ended) {
            // Fair lock gives a waiting flush priority over the next hardware pull.
            s.trackLock.lock();
            try {
                if (s.ended) return;
                AudioTrack track = s.pausing ? null : s.track;
                drain(s, track != null);
                if (track != null) {
                    s.ring.pull(frame);
                    short[] samples = s.txResampler.convert(frame, frame.length);
                    for (int pos = 0; !s.pausing && pos < samples.length;) {
                        int n = track.write(samples, pos, samples.length - pos, AudioTrack.WRITE_BLOCKING);
                        if (s.pausing) break;
                        if (n <= 0) throw new IOException("Uplink write: " + n);
                        pos += n;
                    }
                    continue;
                }
            } finally { s.trackLock.unlock(); }
            Thread.sleep(20);
        }
    }

    /** Fixed 20 ms frames. Drop oldest on overflow, count once per lost frame or starvation. */
    static final class UplinkRing {
        private static final int FRAME = 320, FADE = 160;
        private final short[] pcm = new short[10 * FRAME];
        private int head, size, last, trailingSilence;
        private boolean playing, fading;
        volatile long underruns, overflows;

        void push(byte[] bytes) {
            int tail = (head + size) % pcm.length;
            boolean silent = true;
            for (int i = 0; i < FRAME; i++) {
                short sample = (short) ((bytes[2*i] & 255) | (bytes[2*i+1] << 8));
                pcm[tail + i] = sample;
                if (sample != 0) silent = false;
            }
            if (size == 0 && silent && !playing) return;
            if (size == pcm.length) {
                head = (head + FRAME) % pcm.length;
                overflows++;
            } else size += FRAME;
            trailingSilence = silent ? Math.min(size, trailingSilence + FRAME) : 0;
        }

        void flush() {
            size = trailingSilence = 0;
            playing = false;
            fading = last != 0;
        }

        void pull(short[] frame) {
            if (!fading && size >= 3 * FRAME) playing = true;
            if (playing && size > 0) {
                System.arraycopy(pcm, head, frame, 0, FRAME);
                head = (head + FRAME) % pcm.length;
                size -= FRAME;
                last = frame[FRAME - 1];
                if (trailingSilence > 0 && size < trailingSilence) {
                    // One silent frame played and only silence remains. Rearm for speech.
                    size = trailingSilence = 0;
                    playing = false;
                }
                return;
            }
            if (playing) underruns++;
            Arrays.fill(frame, (short) 0);
            for (int i = 0; i < FADE; i++) frame[i] = (short) (last * (FADE - 1 - i) / FADE);
            silence();
        }

        private void silence() {
            last = 0;
            playing = fading = false;
        }
    }

    /** Causal FIR at the higher rate. All supported ratios are integers. */
    static final class StreamingResampler {
        private static final int TAPS = 33;
        private final int up, down;
        private final double[] kernel = new double[TAPS];
        private final short[] history = new short[TAPS];
        private int cursor, phase;

        StreamingResampler(int from, int to) {
            int rate = Math.max(from, to);
            up = rate / from;
            down = rate / to;
            if (from == to) return;
            // Blackman-windowed sinc, cutoff at 90% of the lower Nyquist frequency.
            double cutoff = 0.45 / Math.max(up, down);
            for (int p = 0; p < up; p++) {
                double gain = 0;
                for (int i = p; i < TAPS; i += up) {
                    double x = Math.PI * (i - TAPS / 2);
                    double a = 2 * Math.PI * i / (TAPS - 1);
                    double window = 0.42 - 0.5 * Math.cos(a) + 0.08 * Math.cos(2 * a);
                    kernel[i] = window * (x == 0 ? 2 * cutoff : Math.sin(2 * cutoff * x) / x);
                    gain += kernel[i];
                }
                for (int i = p; i < TAPS; i += up) kernel[i] /= gain;
            }
        }

        void reset() {
            Arrays.fill(history, (short) 0);
            cursor = phase = 0;
        }

        short[] convert(short[] input, int count) {
            if (up == down) return count == input.length ? input : Arrays.copyOf(input, count);
            short[] out = new short[(count * up + phase) / down];
            int pos = 0;
            for (int i = 0; i < count; i++) {
                cursor = cursor == 0 ? TAPS - 1 : cursor - 1;
                history[cursor] = input[i];
                for (int p = 0; p < up; p++) {
                    if (++phase < down) continue;
                    phase = 0;
                    double value = 0;
                    int j = cursor;
                    for (int k = p; k < TAPS; k += up) {
                        value += kernel[k] * history[j];
                        if (++j == TAPS) j = 0;
                    }
                    out[pos++] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(value)));
                }
            }
            return out;
        }
    }

    synchronized String hangup(String id) {
        if (matches(id)) {
            finish(current, true, "Hung up");
        } else if (id != null && !id.isEmpty()) {
            cancelledIds.add(id);
            if (cancelledIds.size() > 32) cancelledIds.remove(cancelledIds.iterator().next());
        }
        return state(id);
    }

    synchronized void onHelmDied() {
        if (current != null) finish(current, !current.mic, "Helm disconnected");
    }

    private static void close(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (IOException ignored) {}
    }

    private synchronized void finish(Session s, boolean hangup, String detail) {
        if (s.ended) return;
        s.ended = true;
        pauseWriter(s);
        if (hangup && s.placed) {
            try {
                Object ended = Class.forName(API).getMethod("endCall", String.class)
                        .invoke(HelmServer.service("telecom", API), SHELL);
                if (Boolean.FALSE.equals(ended)) detail += " (endCall declined)";
            } catch (Exception e) { detail += ": " + message(e); }
        }
        if (s.discard != null) try { Os.close(s.discard); } catch (ErrnoException ignored) {}
        close(s.rx);
        s.trackLock.lock();
        try {
            close(s.tx);
            releaseTrack(s);
        } catch (RuntimeException ignored) {}
        finally { s.trackLock.unlock(); }
        if (s.record != null) s.record.release();
        update(s, "Ended", detail);
    }
}
