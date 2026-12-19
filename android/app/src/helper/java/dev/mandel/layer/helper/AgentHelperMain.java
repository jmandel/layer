package dev.mandel.layer.helper;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone uid 2000 (shell) helper launched via:
 *   CLASSPATH=/data/local/tmp/layer-agent-helper.jar app_process /system/bin \
 *     dev.mandel.layer.helper.AgentHelperMain --port 0 --ready-file /data/local/tmp/layer-agent-helper.ready
 *
 * Security invariants:
 *  - Zero external dependencies (pure JDK stdlib; works on Android app_process and JVM tests).
 *  - Reads its 192-bit bearer token strictly from stdin (never from CLI argv / ps).
 *  - Listens strictly on 127.0.0.1:<ephemeral_port>.
 *  - Authenticates every incoming connection with constant-time token comparison before
 *    accepting any command.
 *  - Supports streaming exec, install (cmd package install -S), push, pull, forward, ping, shutdown.
 */
public final class AgentHelperMain {
    public static final int VERSION = 2;
    public static final int MAX_FRAME = 1 << 20; // 1 MiB per frame
    public static final int CHUNK_SIZE = 64 << 10;

    public static final byte FRAME_AUTH = 0x01;
    public static final byte FRAME_REQ_OPEN = 0x10;
    public static final byte FRAME_STDIN = 0x11;
    public static final byte FRAME_STDIN_EOF = 0x12;
    public static final byte FRAME_STDOUT = 0x13;
    public static final byte FRAME_STDERR = 0x14;
    public static final byte FRAME_CLOSE = 0x15;
    public static final byte FRAME_CANCEL = 0x16;

    private final byte[] tokenBytes;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final boolean exitOnShutdown;

    public AgentHelperMain(int requestedPort, String token, boolean exitOnShutdown) throws IOException {
        if (token == null || token.length() < 32) {
            throw new IllegalArgumentException("token must be at least 32 characters");
        }
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.server = new ServerSocket(requestedPort, 32, InetAddress.getByName("127.0.0.1"));
        this.exitOnShutdown = exitOnShutdown;
    }

    public int getLocalPort() {
        return server.getLocalPort();
    }

    public void serve() {
        while (!closed.get()) {
            try {
                Socket s = server.accept();
                pool.execute(() -> handleClient(s));
            } catch (IOException e) {
                if (closed.get()) break;
                System.err.println("accept failed: " + e);
            }
        }
        pool.shutdownNow();
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            try { server.close(); } catch (IOException ignored) {}
            pool.shutdownNow();
        }
    }

    public static String readAndDeleteTokenFile(File tokenFile) throws IOException {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(tokenFile), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            return line == null ? "" : line.trim();
        } finally {
            // Always unlink immediately after reading so the bearer secret never lingers on disk.
            tokenFile.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        int port = 0;
        String readyFile = null;
        String tokenFile = null;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--ready-file".equals(args[i]) && i + 1 < args.length) {
                readyFile = args[++i];
            } else if ("--token-file".equals(args[i]) && i + 1 < args.length) {
                tokenFile = args[++i];
            }
        }

        // Read 192-bit bearer token from mode-0600 --token-file (immediately unlinked) or stdin (never argv).
        String token;
        if (tokenFile != null && !tokenFile.isEmpty()) {
            token = readAndDeleteTokenFile(new File(tokenFile));
        } else {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line = br.readLine();
                token = line == null ? "" : line.trim();
            }
        }
        if (token.length() < 32) {
            System.err.println("layer-agent-helper: missing or short bearer token");
            System.exit(2);
            return;
        }

        AgentHelperMain helper = new AgentHelperMain(port, token, true);
        int actualPort = helper.getLocalPort();
        String readyLine = "PORT=" + actualPort + " VERSION=" + VERSION + "\n";
        if (readyFile != null && !readyFile.isEmpty()) {
            File target = new File(readyFile);
            File tmp = new File(readyFile + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(readyLine.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                // Fallback direct write if rename across mounts failed
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(readyLine.getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        }
        System.err.println("layer-agent-helper v" + VERSION + " listening on 127.0.0.1:" + actualPort);
        helper.serve();
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(5000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            OutputStream rawOut = s.getOutputStream();
            Object writeLock = new Object();

            Frame auth = readFrame(in);
            if (auth.type != FRAME_AUTH || auth.streamId != 0 || !MessageDigest.isEqual(auth.payload, tokenBytes)) {
                return;
            }
            s.setSoTimeout(0);

            Frame reqFrame = readFrame(in);
            if (reqFrame.type != FRAME_REQ_OPEN) {
                sendClose(rawOut, writeLock, reqFrame.streamId, 1, "expected REQ_OPEN");
                return;
            }
            int streamId = reqFrame.streamId;
            Map<String, Object> req;
            try {
                req = parseJsonObject(new String(reqFrame.payload, StandardCharsets.UTF_8));
            } catch (Exception e) {
                sendClose(rawOut, writeLock, streamId, 1, "bad request json: " + e.getMessage());
                return;
            }
            String op = asString(req.get("op"));
            if (op == null) {
                sendClose(rawOut, writeLock, streamId, 1, "missing op");
                return;
            }

            switch (op) {
                case "ping": {
                    String body = "{\"version\":" + VERSION + ",\"port\":" + getLocalPort() + "}";
                    sendFrame(rawOut, writeLock, FRAME_STDOUT, streamId, body.getBytes(StandardCharsets.UTF_8));
                    sendClose(rawOut, writeLock, streamId, 0, "");
                    break;
                }
                case "shutdown": {
                    sendClose(rawOut, writeLock, streamId, 0, "");
                    close();
                    if (exitOnShutdown) {
                        System.exit(0);
                    }
                    return;
                }
                case "exec":
                    handleExec(req, streamId, in, rawOut, writeLock);
                    break;
                case "install":
                    handleInstall(req, streamId, in, rawOut, writeLock);
                    break;
                case "push":
                    handlePush(req, streamId, in, rawOut, writeLock);
                    break;
                case "pull":
                    handlePull(req, streamId, rawOut, writeLock);
                    break;
                case "forward":
                    handleForward(req, streamId, in, rawOut, writeLock);
                    break;
                default:
                    sendClose(rawOut, writeLock, streamId, 1, "unknown op: " + op);
                    break;
            }
            // Half-close and drain any trailing client bytes (e.g. STDIN_EOF sent
            // concurrently with pull/ping) before closing s, so Linux TCP never emits
            // RST and discards buffered STDOUT/CLOSE frames on the peer.
            try {
                s.shutdownOutput();
                s.setSoTimeout(500);
                byte[] drain = new byte[256];
                while (in.read(drain) >= 0) {
                    // discard until peer closes after reading FRAME_CLOSE
                }
            } catch (IOException ignored) {}
        } catch (IOException ignored) {
            // Connection closed by peer or auth rejected.
        } catch (Exception e) {
            System.err.println("helper client error: " + e);
        }
    }

    private void handleExec(Map<String, Object> req, int streamId, DataInputStream in, OutputStream out, Object writeLock) throws IOException {
        List<String> argv = asStringList(req.get("argv"));
        String command = asString(req.get("command"));
        List<String> cmd;
        if (argv != null && !argv.isEmpty()) {
            cmd = argv;
        } else if (command != null && !command.isEmpty()) {
            String sh = new File("/system/bin/sh").exists() ? "/system/bin/sh" : "/bin/sh";
            cmd = new ArrayList<>();
            cmd.add(sh);
            cmd.add("-c");
            cmd.add(command);
        } else {
            sendClose(out, writeLock, streamId, 1, "exec requires command or argv");
            return;
        }
        runStreamingProcess(cmd, -1L, streamId, in, out, writeLock);
    }

    private void handleInstall(Map<String, Object> req, int streamId, DataInputStream in, OutputStream out, Object writeLock) throws IOException {
        long size = asLong(req.get("size"), -1L);
        if (size <= 0) {
            sendClose(out, writeLock, streamId, 1, "install requires positive size");
            return;
        }
        List<String> args = asStringList(req.get("args"));
        List<String> cmd = new ArrayList<>();
        cmd.add("cmd");
        cmd.add("package");
        cmd.add("install");
        if (args != null) {
            for (String a : args) {
                if (!a.matches("-[a-zA-Z0-9-]+")) {
                    sendClose(out, writeLock, streamId, 1, "invalid install flag: " + a);
                    return;
                }
                cmd.add(a);
            }
        }
        cmd.add("-S");
        cmd.add(Long.toString(size));
        runStreamingProcess(cmd, size, streamId, in, out, writeLock);
    }

    private void runStreamingProcess(List<String> cmd, long maxStdinBytes, int streamId, DataInputStream in, OutputStream out, Object writeLock) throws IOException {
        Process proc;
        try {
            proc = new ProcessBuilder(cmd).start();
        } catch (IOException e) {
            sendClose(out, writeLock, streamId, 127, "spawn failed: " + e.getMessage());
            return;
        }

        Thread stdoutPump = new Thread(() -> pumpStream(proc.getInputStream(), FRAME_STDOUT, streamId, out, writeLock), "helper-out");
        Thread stderrPump = new Thread(() -> pumpStream(proc.getErrorStream(), FRAME_STDERR, streamId, out, writeLock), "helper-err");
        stdoutPump.setDaemon(true);
        stderrPump.setDaemon(true);
        stdoutPump.start();
        stderrPump.start();

        AtomicBoolean procDone = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread stdinPump = new Thread(() -> {
            long written = 0;
            try (OutputStream procIn = proc.getOutputStream()) {
                while (!procDone.get()) {
                    Frame f = readFrame(in);
                    if (f.type == FRAME_STDIN) {
                        if (maxStdinBytes >= 0 && written + f.payload.length > maxStdinBytes) {
                            int allowed = (int) Math.max(0, maxStdinBytes - written);
                            if (allowed > 0) {
                                procIn.write(f.payload, 0, allowed);
                                written += allowed;
                            }
                        } else if (f.payload.length > 0) {
                            procIn.write(f.payload);
                            written += f.payload.length;
                        }
                        procIn.flush();
                        if (maxStdinBytes >= 0 && written >= maxStdinBytes) {
                            break;
                        }
                    } else if (f.type == FRAME_STDIN_EOF) {
                        break;
                    } else if (f.type == FRAME_CANCEL) {
                        if (maxStdinBytes < 0 || written < maxStdinBytes) {
                            cancelled.set(true);
                            proc.destroyForcibly();
                        }
                        break;
                    }
                }
            } catch (IOException e) {
                if (!procDone.get() && (maxStdinBytes < 0 || written < maxStdinBytes)) {
                    cancelled.set(true);
                    proc.destroyForcibly();
                }
            }
        }, "helper-in");
        stdinPump.setDaemon(true);
        stdinPump.start();

        int exitCode;
        try {
            exitCode = proc.waitFor();
        } catch (InterruptedException e) {
            cancelled.set(true);
            proc.destroyForcibly();
            exitCode = 130;
        }
        procDone.set(true);
        if (cancelled.get()) {
            // Descendants (e.g. under dash or mksh) may still hold stdout/stderr FDs open after
            // destroying the shell process; close our pipe ends and bound the join so cancel
            // returns FRAME_CLOSE promptly instead of blocking for 5s+5s.
            try { proc.getInputStream().close(); } catch (IOException ignored) {}
            try { proc.getErrorStream().close(); } catch (IOException ignored) {}
            stdoutPump.interrupt();
            stderrPump.interrupt();
        }
        long joinMs = cancelled.get() ? 200 : 5000;
        try { stdoutPump.join(joinMs); } catch (InterruptedException ignored) {}
        try { stderrPump.join(joinMs); } catch (InterruptedException ignored) {}
        sendClose(out, writeLock, streamId, exitCode, "");
    }

    private void handlePush(Map<String, Object> req, int streamId, DataInputStream in, OutputStream out, Object writeLock) throws IOException {
        String path = asString(req.get("path"));
        if (path == null || path.isEmpty()) {
            sendClose(out, writeLock, streamId, 1, "push requires path");
            return;
        }
        int mode = (int) asLong(req.get("mode"), 0);
        File target = new File(path);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent != null ? parent : new File("."), target.getName() + ".layer-tmp." + Integer.toHexString(new Random().nextInt()));
        boolean ok = false;
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            while (true) {
                Frame f = readFrame(in);
                if (f.type == FRAME_STDIN) {
                    if (f.payload.length > 0) fos.write(f.payload);
                } else if (f.type == FRAME_STDIN_EOF) {
                    ok = true;
                    break;
                } else if (f.type == FRAME_CANCEL) {
                    sendClose(out, writeLock, streamId, 130, "cancelled");
                    return;
                }
            }
            fos.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            sendClose(out, writeLock, streamId, 1, "write failed: " + e.getMessage());
            return;
        }
        if (!ok) {
            tmp.delete();
            sendClose(out, writeLock, streamId, 1, "incomplete upload");
            return;
        }
        if (mode > 0) {
            tmp.setReadable((mode & 0444) != 0, (mode & 0044) == 0);
            tmp.setWritable((mode & 0222) != 0, (mode & 0022) == 0);
            tmp.setExecutable((mode & 0111) != 0, (mode & 0011) == 0);
        }
        if (target.exists() && !target.delete()) {
            // renameTo overwrites on POSIX; ignore delete failure and still try rename.
        }
        if (!tmp.renameTo(target)) {
            // Cross-filesystem fallback copy.
            try (FileInputStream fis = new FileInputStream(tmp); FileOutputStream fos = new FileOutputStream(target)) {
                byte[] buf = new byte[CHUNK_SIZE];
                for (int n; (n = fis.read(buf)) > 0; ) fos.write(buf, 0, n);
            } catch (IOException e) {
                tmp.delete();
                sendClose(out, writeLock, streamId, 1, "move failed: " + e.getMessage());
                return;
            }
            tmp.delete();
        }
        sendClose(out, writeLock, streamId, 0, "");
    }

    private void handlePull(Map<String, Object> req, int streamId, OutputStream out, Object writeLock) throws IOException {
        String path = asString(req.get("path"));
        if (path == null || path.isEmpty()) {
            sendClose(out, writeLock, streamId, 1, "pull requires path");
            return;
        }
        File f = new File(path);
        if (!f.exists() || !f.isFile()) {
            sendClose(out, writeLock, streamId, 1, "file not found: " + path);
            return;
        }
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[CHUNK_SIZE];
            for (int n; (n = fis.read(buf)) > 0; ) {
                byte[] slice = (n == buf.length) ? buf : java.util.Arrays.copyOf(buf, n);
                sendFrame(out, writeLock, FRAME_STDOUT, streamId, slice);
            }
        } catch (IOException e) {
            sendClose(out, writeLock, streamId, 1, "read failed: " + e.getMessage());
            return;
        }
        sendClose(out, writeLock, streamId, 0, "");
    }

    private void handleForward(Map<String, Object> req, int streamId, DataInputStream in, OutputStream out, Object writeLock) throws IOException {
        String target = asString(req.get("target"));
        if (target == null || target.isEmpty()) {
            sendClose(out, writeLock, streamId, 1, "forward requires target");
            return;
        }
        InputStream sockIn;
        OutputStream sockOut;
        Runnable shutdownOut;
        Runnable closeSock;
        if (target.startsWith("tcp:")) {
            String portStr = target.substring(4);
            if (!portStr.matches("[0-9]+")) {
                sendClose(out, writeLock, streamId, 1, "invalid tcp port: " + target);
                return;
            }
            int port;
            try {
                port = Integer.parseInt(portStr);
            } catch (NumberFormatException e) {
                sendClose(out, writeLock, streamId, 1, "invalid tcp port: " + target);
                return;
            }
            if (port < 1 || port > 65535) {
                sendClose(out, writeLock, streamId, 1, "tcp port out of range: " + port);
                return;
            }
            Socket sock = new Socket();
            try {
                sock.connect(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5000);
                sock.setTcpNoDelay(true);
                sockIn = sock.getInputStream();
                sockOut = sock.getOutputStream();
            } catch (IOException e) {
                try { sock.close(); } catch (IOException ignored) {}
                sendClose(out, writeLock, streamId, 1, "connect failed: " + e.getMessage());
                return;
            }
            shutdownOut = () -> { try { sock.shutdownOutput(); } catch (IOException ignored) {} };
            closeSock = () -> { try { sock.close(); } catch (IOException ignored) {} };
        } else if (target.startsWith("localabstract:")) {
            String name = target.substring("localabstract:".length());
            if (name.isEmpty() || name.indexOf('\0') >= 0) {
                sendClose(out, writeLock, streamId, 1, "invalid localabstract name");
                return;
            }
            Object localSock = null;
            java.lang.reflect.Method closeM = null;
            try {
                Class<?> addrCls = Class.forName("android.net.LocalSocketAddress");
                Class<?> nsCls = Class.forName("android.net.LocalSocketAddress$Namespace");
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object abstractNs = Enum.valueOf((Class<Enum>) nsCls, "ABSTRACT");
                Object addr = addrCls.getConstructor(String.class, nsCls).newInstance(name, abstractNs);
                Class<?> sockCls = Class.forName("android.net.LocalSocket");
                localSock = sockCls.getConstructor().newInstance();
                closeM = sockCls.getMethod("close");
                sockCls.getMethod("connect", addrCls).invoke(localSock, addr);
                sockIn = (InputStream) sockCls.getMethod("getInputStream").invoke(localSock);
                sockOut = (OutputStream) sockCls.getMethod("getOutputStream").invoke(localSock);
                if (sockIn == null || sockOut == null) {
                    throw new IOException("LocalSocket unavailable on this runtime");
                }
                java.lang.reflect.Method shutdownM = sockCls.getMethod("shutdownOutput");
                Object sockRef = localSock;
                java.lang.reflect.Method closeRef = closeM;
                shutdownOut = () -> { try { shutdownM.invoke(sockRef); } catch (Exception ignored) {} };
                closeSock = () -> { try { closeRef.invoke(sockRef); } catch (Exception ignored) {} };
            } catch (ClassNotFoundException e) {
                sendClose(out, writeLock, streamId, 1, "localabstract unsupported on this runtime");
                return;
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (localSock != null && closeM != null) {
                    try { closeM.invoke(localSock); } catch (Exception ignored) {}
                }
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                sendClose(out, writeLock, streamId, 1, "localabstract connect failed: " + cause.getMessage());
                return;
            } catch (Exception e) {
                if (localSock != null && closeM != null) {
                    try { closeM.invoke(localSock); } catch (Exception ignored) {}
                }
                sendClose(out, writeLock, streamId, 1, "localabstract connect failed: " + e.getMessage());
                return;
            }
        } else {
            sendClose(out, writeLock, streamId, 1, "unsupported forward target: " + target);
            return;
        }

        // Empty STDOUT frame confirms target connect succeeded before streaming bytes.
        sendFrame(out, writeLock, FRAME_STDOUT, streamId, new byte[0]);

        AtomicBoolean done = new AtomicBoolean(false);
        Thread inPump = new Thread(() -> {
            try {
                while (!done.get()) {
                    Frame f = readFrame(in);
                    if (f.type == FRAME_STDIN) {
                        if (f.payload.length > 0) {
                            sockOut.write(f.payload);
                            sockOut.flush();
                        }
                    } else if (f.type == FRAME_STDIN_EOF) {
                        shutdownOut.run();
                    } else if (f.type == FRAME_CANCEL) {
                        closeSock.run();
                        break;
                    }
                }
            } catch (IOException e) {
                if (!done.get()) {
                    closeSock.run();
                }
            }
        }, "helper-fwd-in");
        inPump.setDaemon(true);
        inPump.start();

        try {
            pumpStream(sockIn, FRAME_STDOUT, streamId, out, writeLock);
        } finally {
            done.set(true);
            closeSock.run();
        }
        sendClose(out, writeLock, streamId, 0, "");
    }

    private static void pumpStream(InputStream in, byte frameType, int streamId, OutputStream out, Object writeLock) {
        byte[] buf = new byte[CHUNK_SIZE];
        boolean sendFailed = false;
        try (InputStream src = in) {
            for (int n; (n = src.read(buf)) > 0; ) {
                if (!sendFailed) {
                    try {
                        byte[] slice = (n == buf.length) ? buf : java.util.Arrays.copyOf(buf, n);
                        sendFrame(out, writeLock, frameType, streamId, slice);
                    } catch (IOException ignored) {
                        sendFailed = true;
                    }
                }
            }
        } catch (IOException ignored) {}
    }

    // ---- Binary framing (matches core/agentdoor/wire.go byte-for-byte) ----

    public static final class Frame {
        public final byte type;
        public final int streamId;
        public final byte[] payload;

        public Frame(byte type, int streamId, byte[] payload) {
            this.type = type;
            this.streamId = streamId;
            this.payload = payload == null ? new byte[0] : payload;
        }
    }

    public static Frame readFrame(DataInputStream in) throws IOException {
        byte type = in.readByte();
        int streamId = in.readInt();
        int len = in.readInt();
        if (len < 0 || len > MAX_FRAME) {
            throw new IOException("invalid frame length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) in.readFully(payload);
        return new Frame(type, streamId, payload);
    }

    public static void writeFrame(OutputStream out, byte type, int streamId, byte[] payload) throws IOException {
        int len = payload == null ? 0 : payload.length;
        if (len > MAX_FRAME) throw new IOException("frame payload exceeds max: " + len);
        byte[] hdr = new byte[9];
        hdr[0] = type;
        hdr[1] = (byte) (streamId >>> 24);
        hdr[2] = (byte) (streamId >>> 16);
        hdr[3] = (byte) (streamId >>> 8);
        hdr[4] = (byte) streamId;
        hdr[5] = (byte) (len >>> 24);
        hdr[6] = (byte) (len >>> 16);
        hdr[7] = (byte) (len >>> 8);
        hdr[8] = (byte) len;
        out.write(hdr);
        if (len > 0) out.write(payload, 0, len);
        out.flush();
    }

    private static void sendFrame(OutputStream out, Object lock, byte type, int streamId, byte[] payload) throws IOException {
        synchronized (lock) {
            writeFrame(out, type, streamId, payload);
        }
    }

    private static void sendClose(OutputStream out, Object lock, int streamId, int exit, String err) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"exit\":").append(exit);
        if (err != null && !err.isEmpty()) {
            sb.append(",\"error\":\"").append(jsonEscape(err)).append('"');
        }
        sb.append('}');
        sendFrame(out, lock, FRAME_CLOSE, streamId, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    // ---- Minimal recursive-descent JSON reader (zero dependencies) ----

    static Map<String, Object> parseJsonObject(String s) {
        JsonParser p = new JsonParser(s);
        Object v = p.parseValue();
        if (!(v instanceof Map)) throw new IllegalArgumentException("expected JSON object");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) v;
        return m;
    }

    private static String asString(Object o) { return o instanceof String ? (String) o : null; }

    private static long asLong(Object o, long def) {
        return o instanceof Number ? ((Number) o).longValue() : def;
    }

    private static List<String> asStringList(Object o) {
        if (!(o instanceof List)) return null;
        List<?> raw = (List<?>) o;
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String)) throw new IllegalArgumentException("array element not string");
            out.add((String) item);
        }
        return out;
    }

    private static final class JsonParser {
        private final String s;
        private int i;

        JsonParser(String s) { this.s = s; }

        Object parseValue() {
            skipWs();
            if (i >= s.length()) throw new IllegalArgumentException("unexpected EOF");
            char c = s.charAt(i);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            throw new IllegalArgumentException("unexpected char '" + c + "' at " + i);
        }

        private Map<String, Object> parseObject() {
            i++; // '{'
            Map<String, Object> m = new HashMap<>();
            skipWs();
            if (peek('}')) { i++; return m; }
            while (true) {
                skipWs();
                String k = parseString();
                skipWs();
                if (!peek(':')) throw new IllegalArgumentException("expected ':' at " + i);
                i++;
                m.put(k, parseValue());
                skipWs();
                if (peek(',')) { i++; continue; }
                if (peek('}')) { i++; return m; }
                throw new IllegalArgumentException("expected ',' or '}' at " + i);
            }
        }

        private List<Object> parseArray() {
            i++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) { i++; return list; }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (peek(',')) { i++; continue; }
                if (peek(']')) { i++; return list; }
                throw new IllegalArgumentException("expected ',' or ']' at " + i);
            }
        }

        private String parseString() {
            if (!peek('"')) throw new IllegalArgumentException("expected '\"' at " + i);
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (i >= s.length()) throw new IllegalArgumentException("unterminated escape");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (i + 4 > s.length()) throw new IllegalArgumentException("bad \\u escape");
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default: throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Number parseNumber() {
            int start = i;
            if (peek('-')) i++;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            boolean frac = false;
            if (peek('.')) { frac = true; i++; while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++; }
            if (peek('e') || peek('E')) {
                frac = true; i++;
                if (peek('+') || peek('-')) i++;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            }
            String num = s.substring(start, i);
            return frac ? Double.parseDouble(num) : Long.parseLong(num);
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, i)) throw new IllegalArgumentException("expected " + lit + " at " + i);
            i += lit.length();
        }

        private boolean peek(char c) { return i < s.length() && s.charAt(i) == c; }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++;
                else break;
            }
        }
    }
}
