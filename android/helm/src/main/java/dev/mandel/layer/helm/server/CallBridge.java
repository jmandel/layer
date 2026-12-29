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
        volatile AudioTrack track;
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
                    .put("agentListen", s.listen).put("localMic", s.mic).toString();
        } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    ParcelFileDescriptor[] open(String id, String number) {
        Session s = new Session(id);
        ParcelFileDescriptor read = null, write = null;
        synchronized (this) {
            if (id == null || id.isEmpty() || (current != null && !current.ended)) return null;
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
                } else {
                    AudioTrack track = (AudioTrack) AudioManager.class
                            .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class)
                            .invoke(manager, format);
                    try {
                        track.setBufferSizeInFrames(rate * 80 / 1000);
                        track.play();
                        s.txRate = rate;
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

    private static void releaseTrack(Session s) {
        AudioTrack track = s.track;
        s.track = null;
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
        s.mic = mic;
        s.output = output && !mic;
        try {
            if (!s.output) releaseTrack(s);
            else if (s.track == null && s.record != null)
                openAudio(s, context.getSystemService(AudioManager.class), false);
        } catch (Exception e) { finish(s, !mic, message(e)); }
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
            short[] samples = convert(input, n, s.rxRate, 16000);
            byte[] frame = new byte[samples.length * 2];
            for (int i = 0; i < samples.length; i++) {
                frame[2*i] = (byte) samples[i];
                frame[2*i+1] = (byte) (samples[i] >> 8);
            }
            // Writes below PIPE_BUF are atomic. Evict only as much old audio as needed.
            // Downlink reads also clock Helm's uplink. Preserve cadence without forwarding muted audio.
            while (!s.ended) {
                if (!s.listen) java.util.Arrays.fill(frame, (byte) 0);
                try {
                    Os.write(s.rx.getFileDescriptor(), frame, 0, frame.length);
                    break;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN) throw e;
                    try {
                        if (Os.read(s.discard, inputBytes, 0, inputBytes.length) == 0) break;
                    } catch (ErrnoException empty) {
                        if (empty.errno != OsConstants.EAGAIN) throw empty;
                        break;
                    }
                }
            }
        }
    }

    private static void inject(Session s) throws Exception {
        byte[] bytes = new byte[640];
        short[] input = new short[320];
        int used = 0;
        AudioTrack previous = null;
        while (!s.ended) {
            AudioTrack track = s.track;
            if (previous != track) {
                used = 0;
                previous = track;
            }
            int n;
            try {
                n = Os.read(s.tx.getFileDescriptor(), bytes, used, bytes.length - used);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EAGAIN) throw e;
                if (track == null) {
                    Thread.sleep(4);
                    continue;
                }
                // Keep injection active even while the agent is silent.
                java.util.Arrays.fill(bytes, used, bytes.length, (byte) 0);
                n = bytes.length - used;
            }
            if (n == 0) throw new IOException("Helm closed uplink");
            if (track == null || !s.output) { used = 0; continue; }
            used += n;
            int count = used / 2;
            for (int i = 0; i < count; i++)
                input[i] = (short) ((bytes[2*i] & 255) | (bytes[2*i+1] << 8));
            if ((used & 1) != 0) bytes[0] = bytes[used-1];
            used &= 1;
            short[] samples = convert(input, count, 16000, s.txRate);
            int pos = 0;
            while (pos < samples.length && track == s.track) {
                int wrote;
                try {
                    wrote = track.write(samples, pos, samples.length - pos, AudioTrack.WRITE_BLOCKING);
                } catch (IllegalStateException released) {
                    if (track != s.track) break;
                    throw released;
                }
                if (wrote <= 0 && track == s.track) throw new IOException("Uplink write: " + wrote);
                pos += wrote;
            }
        }
    }

    private static short[] convert(short[] input, int count, int from, int to) {
        short[] out = new short[Math.round(count * (float) to / from)];
        for (int i = 0; i < out.length; i++) {
            double x = i * (double) from / to;
            int j = (int) x;
            out[i] = (short) (input[j] + (input[Math.min(j+1, count-1)] - input[j]) * (x-j));
        }
        return out;
    }

    synchronized String hangup(String id) {
        if (matches(id)) finish(current, true, "Hung up");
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
        if (hangup && s.placed) {
            try {
                Object ended = Class.forName(API).getMethod("endCall", String.class)
                        .invoke(HelmServer.service("telecom", API), SHELL);
                if (Boolean.FALSE.equals(ended)) detail += " (endCall declined)";
            } catch (Exception e) { detail += ": " + message(e); }
        }
        if (s.discard != null) try { Os.close(s.discard); } catch (ErrnoException ignored) {}
        close(s.rx);
        close(s.tx);
        try { releaseTrack(s); } catch (RuntimeException ignored) {}
        if (s.record != null) s.record.release();
        update(s, "Ended", detail);
    }
}
