package dev.mandel.layer.helm.server;

import android.content.Context;
import android.media.AudioDeviceInfo;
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
    private final java.util.LinkedHashMap<String, String> completedSnapshots = new java.util.LinkedHashMap<String, String>(16, 0.75f, false) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) { return size() > 8; }
    };
    private Session current;

    CallBridge(Context context, Supplier<IHelmListener> listener) {
        this.context = context;
        this.listener = listener;
    }

    private static final class Session {
        final String id;
        String state = "Preparing", detail = "";
        boolean placed, mic;
        volatile boolean ended, finished, listen = true, output = true;
        int rxRate, txRate;
        final Telemetry stats = new Telemetry();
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

    /** Numbers only. Audio threads own the volatile counters. The session monitor guards the rest. */
    private static final class Telemetry {
        int rxActualRate, rxChannels, rxBuffer;
        int txActualRate, txChannels, txRequestedBuffer, txBufferResult, txBuffer, txCapacity;
        int tracks, releasedUnderruns, flushedRingFrames;
        // One 20 ms frame each, written by a single audio thread.
        volatile long rxFrames, rxSamples, rxEvictedBytes, rxDropped, txFrames, txSamples;
        volatile boolean micMute;
        volatile int audioMode = -1;
        volatile String commDevice;

        void record(AudioRecord record) {
            rxActualRate = record.getSampleRate();
            rxChannels = record.getChannelCount();
            rxBuffer = record.getBufferSizeInFrames();
        }

        void track(AudioTrack track, int requested, int result) {
            tracks++;
            txActualRate = track.getSampleRate();
            txChannels = track.getChannelCount();
            txRequestedBuffer = requested;
            txBufferResult = result;
            txBuffer = track.getBufferSizeInFrames();
            txCapacity = track.getBufferCapacityInFrames();
        }

        /** Never call this with the session monitor held: a flush or hangup may be waiting for it. */
        void route(AudioManager manager) {
            try {
                micMute = manager.isMicrophoneMute();
                audioMode = manager.getMode();
                AudioDeviceInfo device = manager.getCommunicationDevice();
                commDevice = device == null ? "none" : deviceType(device.getType());
            } catch (RuntimeException ignored) { /* keep the last known route */ }
        }

        // A product name can identify the owner. The type is enough to diagnose a route.
        private static String deviceType(int type) {
            switch (type) {
                case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "earpiece";
                case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "wired";
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_USB_DEVICE: return "usb";
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "bluetooth-sco";
                case AudioDeviceInfo.TYPE_BLE_HEADSET: return "bluetooth-le";
                default: return "type-" + type;
            }
        }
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

    /** The polled form. Reads the audio route first, without delaying a flush. */
    String state(String id) {
        Session s;
        synchronized (this) { s = matches(id) && current.record != null && !current.ended ? current : null; }
        if (s != null) s.stats.route(context.getSystemService(AudioManager.class));
        return snapshot(id);
    }

    private synchronized String snapshot(String id) {
        if (!matches(id)) {
            String completed = completedSnapshots.get(id);
            if (completed != null) return completed;
        }
        Session s = matches(id) ? current : new Session(id);
        if (s != current) {
            s.state = "Ended";
            s.detail = "Unknown call or server busy";
        }
        Telemetry t = s.stats;
        UplinkRing ring = s.ring;
        int underruns = t.releasedUnderruns;
        long txPlaybackHead = 0L;
        // Closing swaps the track out under this monitor before releasing it.
        AudioTrack track = s.track;
        if (track != null) {
            underruns += track.getUnderrunCount();
            t.txBuffer = track.getBufferSizeInFrames();
            txPlaybackHead = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        }
        try {
            return new JSONObject().put("callId", id).put("state", s.state).put("detail", s.detail)
                    .put("agentOutput", s.output).put("agentListen", s.listen).put("localMic", s.mic)
                    .put("requestedRxRate", s.rxRate).put("rxRate", t.rxActualRate)
                    .put("rxChannelCount", t.rxChannels).put("rxBufferFrames", t.rxBuffer)
                    .put("requestedTxRate", s.txRate).put("txRate", t.txActualRate)
                    .put("txChannelCount", t.txChannels)
                    .put("requestedTxBufferFrames", t.txRequestedBuffer).put("setBufferResult", t.txBufferResult)
                    .put("txBufferFrames", t.txBuffer).put("txBufferCapacityFrames", t.txCapacity)
                    .put("trackInstances", t.tracks).put("trackUnderruns", underruns)
                    .put("rxFrames", t.rxFrames).put("rxSamples", t.rxSamples)
                    .put("rxEvictions", s.rxEvictions)
                    .put("rxEvictedBytes", t.rxEvictedBytes).put("rxDroppedFrames", t.rxDropped)
                    .put("txFrames", t.txFrames).put("txSamples", t.txSamples)
                    .put("txPlaybackHeadFrames", txPlaybackHead)
                    .put("txPushedFrames", ring.pushed)
                    .put("txZeroFrames", ring.zeros).put("txRearms", ring.rearms)
                    .put("txPrebufferFrames", ring.prebuffering).put("txIdleFrames", ring.idle)
                    .put("txUnderruns", ring.underruns).put("txOverflows", ring.overflows)
                    .put("ringOccupancy", ring.size / UplinkRing.FRAME)
                    .put("flushes", s.flushes).put("txEpoch", s.txEpoch).put("flushedRingFrames", t.flushedRingFrames)
                    .put("micMute", t.micMute).put("audioMode", t.audioMode)
                    .put("commDevice", t.commDevice == null ? JSONObject.NULL : t.commDevice).toString();
        } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    ParcelFileDescriptor[] open(String id, String number) {
        Session s = new Session(id);
        ParcelFileDescriptor read = null, write = null;
        synchronized (this) {
            if (id == null || id.isEmpty() || cancelledIds.remove(id) || (current != null && !current.finished)) return null;
            completedSnapshots.remove(id);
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
            if (s.ended) throw new IOException("Call ended");
            openAudio(s, manager, true);
            s.trackLock.lock();
            try {
                boolean needOut;
                synchronized (this) {
                    if (s.ended) throw new IOException("Call ended");
                    needOut = s.output;
                }
                if (needOut) openAudio(s, manager, false);
            } finally {
                s.trackLock.unlock();
            }
            synchronized (this) {
                if (s.ended) throw new IOException("Call ended");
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
            boolean shouldHangup;
            synchronized (this) { shouldHangup = !s.mic; }
            finish(s, shouldHangup, message(e));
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
                // PSTN and voicemail lines routinely ring 25-45s before answering.
                deadline = SystemClock.elapsedRealtime() + 60000;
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

    private void openAudio(Session s, AudioManager manager, boolean capture) throws Exception {
        Exception failure = null;
        for (int rate : RATES) {
            if (s.ended) throw new IOException("Call ended");
            AudioFormat format = new AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(capture ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            try {
                if (capture) {
                    AudioRecord record = (AudioRecord) AudioManager.class
                            .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class)
                            .invoke(manager, format);
                    boolean published = false;
                    try {
                        record.startRecording();
                        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                            throw new IOException("Cannot start downlink");
                        StreamingResampler resampler = new StreamingResampler(rate, 16000);
                        synchronized (this) {
                            if (s.ended) throw new IOException("Call ended");
                            s.rxRate = rate;
                            s.stats.record(record);
                            s.rxResampler = resampler;
                            s.record = record;
                            published = true;
                        }
                    } finally {
                        if (!published) record.release();
                    }
                } else {
                    AudioTrack track = (AudioTrack) AudioManager.class
                            .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class)
                            .invoke(manager, format);
                    boolean published = false;
                    try {
                        int buffer = rate * 80 / 1000;
                        int result = track.setBufferSizeInFrames(buffer);
                        track.play();
                        StreamingResampler resampler = new StreamingResampler(16000, rate);
                        synchronized (this) {
                            if (s.ended) throw new IOException("Call ended");
                            s.stats.track(track, buffer, result);
                            s.txRate = rate;
                            s.txResampler = resampler;
                            s.track = track;
                            published = true;
                        }
                    } finally {
                        if (!published) track.release();
                    }
                }
                return;
            } catch (Exception e) {
                failure = e;
                if (!capture) releaseTrack(s);
                if (s.ended) break;
            }
        }
        throw failure;
    }

    // Wake a blocked AudioTrack.write() outside the bridge monitor before waiting for trackLock.
    private void pauseWriter(Session s) {
        AudioTrack track;
        synchronized (this) {
            s.pausing = true;
            track = s.track;
        }
        if (track != null) try { track.pause(); } catch (RuntimeException ignored) {}
    }

    // Detach s.track under the bridge monitor, then release it outside the monitor so snapshot()
    // never touches a released track and hangup() never blocks on AudioTrack teardown.
    private void releaseTrack(Session s) {
        AudioTrack track;
        synchronized (this) {
            track = s.track;
            s.track = null;
        }
        // A detached track cannot play its fade. Never carry it into a later takeover reversal.
        s.ring.silence();
        if (track != null) {
            int underruns = track.getUnderrunCount();
            synchronized (this) { s.stats.releasedUnderruns += underruns; }
            try { track.pause(); track.flush(); }
            finally { track.release(); }
        }
    }

    String control(String id, boolean output, boolean listen, boolean mic) {
        Session s;
        boolean wasOutput, nextOutput, needTrackOp;
        synchronized (this) {
            if (!matches(id) || current.ended) return snapshot(id);
            s = current;
            s.listen = listen;
            if (!listen && s.discard != null) {
                try {
                    byte[] stale = new byte[4096];
                    while (Os.read(s.discard, stale, 0, stale.length) > 0) { /* drain */ }
                } catch (IOException | ErrnoException ignored) { /* empty or closed */ }
            }
            wasOutput = s.output;
            nextOutput = output && !mic;
            needTrackOp = !(wasOutput == nextOutput && (!nextOutput || s.track != null));
            if (!needTrackOp) {
                s.mic = mic;
                return snapshot(id);
            }
        }
        if (wasOutput && !nextOutput) pauseWriter(s);
        boolean locked = false;
        String failure = null;
        boolean keepPaused = false;
        try {
            locked = s.trackLock.tryLock(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!locked) {
                keepPaused = true;
                failure = "Uplink stalled";
            } else {
                boolean ended;
                boolean hasRecord;
                AudioTrack existingTrack;
                synchronized (this) {
                    ended = s.ended;
                    hasRecord = s.record != null;
                    existingTrack = s.track;
                    if (!ended) {
                        s.mic = mic;
                        s.output = nextOutput;
                    }
                }
                if (!ended) {
                    if (wasOutput && !nextOutput) {
                        clearUplink(s);
                        releaseTrack(s);
                    } else if (nextOutput && existingTrack == null && hasRecord) {
                        drain(s, false);
                        openAudio(s, context.getSystemService(AudioManager.class), false);
                    }
                }
            }
        } catch (Exception e) {
            failure = message(e);
        } finally {
            if (!keepPaused) s.pausing = false;
            if (locked) s.trackLock.unlock();
        }
        if (failure != null) finish(s, !mic, failure);
        return snapshot(id);
    }

    private static void clearUplink(Session s) throws Exception {
        s.flushes++;
        s.stats.flushedRingFrames = s.ring.size / UplinkRing.FRAME;
        drain(s, false);
        s.ring.flush();
        if (s.txResampler != null) s.txResampler.reset();
    }

    String flush(String id, long epoch) {
        Session s;
        boolean micSnapshot;
        synchronized (this) {
            if (!matches(id) || current.ended || epoch <= current.txEpoch) return snapshot(id);
            s = current;
            micSnapshot = s.mic;
        }
        pauseWriter(s);
        boolean locked = false;
        String failure = null;
        boolean keepPaused = false;
        try {
            locked = s.trackLock.tryLock(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!locked) {
                keepPaused = true;
                failure = "Uplink stalled";
            } else {
                AudioTrack track;
                boolean apply;
                synchronized (this) {
                    apply = !s.ended && epoch > s.txEpoch;
                    if (apply) s.txEpoch = epoch;
                    track = apply ? s.track : null;
                    micSnapshot = s.mic;
                }
                if (apply) {
                    clearUplink(s);
                    if (track != null) {
                        track.flush();
                        track.play();
                    }
                }
            }
        } catch (Exception e) {
            failure = message(e);
        } finally {
            if (!keepPaused) s.pausing = false;
            if (locked) s.trackLock.unlock();
        }
        if (failure != null) finish(s, !micSnapshot, failure);
        return snapshot(id);
    }

    private interface Work { void run() throws Exception; }

    private void worker(Session s, String name, Work work) {
        new Thread(() -> {
            try { work.run(); }
            catch (Exception e) {
                boolean shouldHangup;
                synchronized (this) { shouldHangup = !s.mic; }
                finish(s, shouldHangup, message(e));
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
            s.stats.rxFrames++;
            s.stats.rxSamples += n;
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
                        int evicted = Os.read(s.discard, inputBytes, 0, inputBytes.length);
                        if (evicted == 0) {
                            s.stats.rxDropped++;
                            break;
                        }
                        s.rxEvictions++;
                        s.stats.rxEvictedBytes += evicted;
                    } catch (ErrnoException empty) {
                        if (empty.errno != OsConstants.EAGAIN) throw empty;
                        // The arriving frame is abandoned, not evicted from the pipe.
                        s.stats.rxDropped++;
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

    private void inject(Session s) throws Exception {
        short[] frame = new short[320];
        try {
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
                        // Use WRITE_NON_BLOCKING with short 5 ms sleeps so pauseWriter()/hangup()
                        // never stall behind a blocked write, while a 5 s no-progress budget tolerates
                        // transient HAL startup or route-change pauses without hanging up the call.
                        final long STALL_NS = 5_000_000_000L;
                        long lastProgress = System.nanoTime();
                        for (int pos = 0; !s.pausing && !s.ended && pos < samples.length;) {
                            int n = track.write(samples, pos, samples.length - pos, AudioTrack.WRITE_NON_BLOCKING);
                            if (s.pausing || s.ended) break;
                            if (n < 0) throw new IOException("Uplink write: " + n);
                            if (n == 0) {
                                if (System.nanoTime() - lastProgress >= STALL_NS) throw new IOException("Uplink write stalled");
                                Thread.sleep(5);
                                continue;
                            }
                            lastProgress = System.nanoTime();
                            pos += n;
                            s.stats.txSamples += n;
                        }
                        s.stats.txFrames++;
                        continue;
                    }
                } finally { s.trackLock.unlock(); }
                Thread.sleep(20);
            }
        } finally {
            // Guaranteed terminal cleanup if finish()'s bounded tryLock expired while write() was active.
            s.trackLock.lock();
            try {
                if (s.ended) {
                    close(s.tx);
                    releaseTrack(s);
                }
            } catch (RuntimeException ignored) {}
            finally { s.trackLock.unlock(); }
        }
    }

    /** Fixed 20 ms frames. Drop oldest on overflow, count once per lost frame or starvation. */
    static final class UplinkRing {
        static final int FRAME = 320, FADE = 160, CAPACITY_FRAMES = 15, PREBUFFER_FRAMES = 5;
        private final short[] pcm = new short[CAPACITY_FRAMES * FRAME];
        private int head, last, trailingSilence;
        // The state snapshot reads this without trackLock.
        volatile int size;
        private boolean playing, fading;
        volatile long underruns, overflows;
        // Rearms are silent stops that underruns cannot see. Prebuffering has audio queued; idle has none.
        volatile long pushed, zeros, rearms, prebuffering, idle;

        void push(byte[] bytes) {
            int tail = (head + size) % pcm.length;
            boolean silent = true;
            for (int i = 0; i < FRAME; i++) {
                short sample = (short) ((bytes[2*i] & 255) | (bytes[2*i+1] << 8));
                pcm[tail + i] = sample;
                if (sample != 0) silent = false;
            }
            pushed++;
            if (silent) zeros++;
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
            if (!fading && size >= PREBUFFER_FRAMES * FRAME) playing = true;
            if (playing && size > 0) {
                System.arraycopy(pcm, head, frame, 0, FRAME);
                head = (head + FRAME) % pcm.length;
                size -= FRAME;
                last = frame[FRAME - 1];
                if (trailingSilence > 0 && size < trailingSilence) {
                    // One silent frame played and only silence remains. Rearm for speech.
                    size = trailingSilence = 0;
                    playing = false;
                    rearms++;
                }
                return;
            }
            if (playing) underruns++;
            else if (size > 0) prebuffering++;
            else idle++;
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

    String hangup(String id) {
        Session target = null;
        synchronized (this) {
            if (matches(id)) {
                target = current;
            } else if (id != null && !id.isEmpty()) {
                cancelledIds.add(id);
                if (cancelledIds.size() > 32) cancelledIds.remove(cancelledIds.iterator().next());
            }
        }
        if (target != null) finish(target, true, "Hung up");
        return snapshot(id);
    }

    void onHelmDied() {
        Session target;
        boolean shouldHangup;
        synchronized (this) {
            target = current;
            shouldHangup = target != null && !target.mic;
        }
        if (target != null) finish(target, shouldHangup, "Helm disconnected");
    }

    private static void close(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (IOException ignored) {}
    }

    private synchronized void finalizeSession(Session s, String detail) {
        if (s.finished) return;
        if (s.record != null) {
            s.record.release();
            s.record = null;
        }
        update(s, "Ended", detail);
        s.finished = true;
        completedSnapshots.put(s.id, snapshot(s.id));
    }

    private void finish(Session s, boolean hangup, String detail) {
        boolean shouldEndCall;
        synchronized (this) {
            if (s.ended) return;
            s.ended = true;
            shouldEndCall = hangup && s.placed;
        }
        // Terminate cellular call first (before any native AudioTrack pause/release) so a stalled
        // track.pause() can never delay hanging up the cellular call or the finalizer timeout.
        if (shouldEndCall) {
            try {
                Object ended = Class.forName(API).getMethod("endCall", String.class)
                        .invoke(HelmServer.service("telecom", API), SHELL);
                if (Boolean.FALSE.equals(ended)) detail += " (endCall declined)";
            } catch (Exception e) { detail += ": " + message(e); }
        }
        synchronized (this) {
            if (s.discard != null) try { Os.close(s.discard); } catch (ErrnoException ignored) {}
            close(s.rx);
        }
        boolean locked = false;
        try {
            locked = s.trackLock.tryLock(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            close(s.tx);
            if (locked) releaseTrack(s);
        } catch (Exception ignored) {}
        finally { if (locked) s.trackLock.unlock(); }
        if (locked) {
            finalizeSession(s, detail);
        } else {
            // Dedicated finalizer waits for whichever thread holds trackLock to finish native AudioTrack
            // teardown before caching the final snapshot and opening the replacement-call gate.
            final String finalDetail = detail;
            new Thread(() -> {
                s.trackLock.lock();
                try {
                    close(s.tx);
                    releaseTrack(s);
                } catch (RuntimeException ignored) {}
                finally { s.trackLock.unlock(); }
                finalizeSession(s, finalDetail);
            }, "call-finalize").start();
        }
    }
}
