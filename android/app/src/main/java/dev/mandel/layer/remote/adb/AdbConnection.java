package dev.mandel.layer.remote.adb;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLSocket;

/**
 * Minimal pure-Java ADB TLSv1.3 client for bootstrapping the uid 2000 helper:
 *   CNXN -> STLS -> TLSv1.3 -> CNXN -> OPEN("shell:..." or "exec:...") -> WRTE/OKAY/CLSE.
 */
public final class AdbConnection {
    public static final int CNXN = 0x4e584e43, OPEN = 0x4e45504f, OKAY = 0x59414b4f,
        CLSE = 0x45534c43, WRTE = 0x45545257, STLS = 0x534c5453, AUTH = 0x48545541;
    public static final int VERSION = 0x01000001, STLS_VERSION = 0x01000000, MAX_DATA = 1024 * 1024;
    private static final int WRITE_CHUNK = 32 * 1024;

    private AdbConnection() {}

    /** Runs command via adbd's shell service and returns UTF-8 output. */
    public static String shell(AdbKey key, String host, int port, String command) throws Exception {
        byte[] out = runService(key, host, port, "shell:" + command, null);
        return new String(out, StandardCharsets.UTF_8);
    }

    /**
     * Runs command via adbd's 8-bit clean exec service with optional binary stdin.
     * Used to copy layer-agent-helper.jar to /data/local/tmp and pass the 192-bit
     * bearer token over stdin so it never appears in ps argv.
     */
    public static byte[] exec(AdbKey key, String host, int port, String command, byte[] stdin) throws Exception {
        return runService(key, host, port, "exec:" + command, stdin);
    }

    private static byte[] runService(AdbKey key, String host, int port, String service, byte[] stdin) throws Exception {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setSoTimeout(20_000);
            write(raw.getOutputStream(), CNXN, VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.US_ASCII));
            Message m = read(raw.getInputStream());
            if (m.command == AUTH) throw new IOException("Wireless debugging asked for RSA auth instead of TLS");
            if (m.command != STLS) throw new IOException("Expected STLS, got " + name(m.command));
            write(raw.getOutputStream(), STLS, STLS_VERSION, 0, new byte[0]);

            SSLSocket tls = (SSLSocket) key.tls().getSocketFactory().createSocket(raw, host, port, true);
            tls.setUseClientMode(true);
            tls.setEnabledProtocols(new String[] { "TLSv1.3" });
            try { tls.startHandshake(); }
            catch (IOException e) { throw new IOException("Not paired with this phone (TLS refused): " + e.getMessage()); }
            InputStream in = tls.getInputStream();
            OutputStream out = tls.getOutputStream();
            m = read(in);
            if (m.command != CNXN) throw new IOException("Expected CNXN, got " + name(m.command));

            int localId = 1;
            write(out, OPEN, localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            int remoteId = 0;
            int stdinOff = 0;
            boolean sentAllStdin = (stdin == null || stdin.length == 0);
            boolean awaitingOkayForWrite = false;

            while (true) {
                m = read(in);
                if (m.command == OKAY) {
                    remoteId = m.arg0;
                    awaitingOkayForWrite = false;
                    if (!sentAllStdin) {
                        int n = Math.min(WRITE_CHUNK, stdin.length - stdinOff);
                        byte[] chunk = new byte[n];
                        System.arraycopy(stdin, stdinOff, chunk, 0, n);
                        stdinOff += n;
                        if (stdinOff >= stdin.length) sentAllStdin = true;
                        write(out, WRTE, localId, remoteId, chunk);
                        awaitingOkayForWrite = true;
                    }
                } else if (m.command == WRTE) {
                    remoteId = m.arg0;
                    output.write(m.payload, 0, m.payload.length);
                    write(out, OKAY, localId, remoteId, new byte[0]);
                } else if (m.command == CLSE) {
                    if (m.arg0 != 0) write(out, CLSE, localId, m.arg0, new byte[0]);
                    break;
                } else {
                    throw new IOException("Unexpected " + name(m.command));
                }
                if (awaitingOkayForWrite && m.command == WRTE) {
                    // adbd can interleave WRTE before OKAY; keep looping.
                }
            }
            return output.toByteArray();
        }
    }

    public static final class Message {
        public int command, arg0, arg1;
        public byte[] payload;
    }

    public static void write(OutputStream out, int command, int arg0, int arg1, byte[] payload) throws IOException {
        byte[] h = new byte[24];
        int sum = 0;
        for (byte b : payload) sum += b & 0xff;
        Bytes.putIntLE(h, 0, command);
        Bytes.putIntLE(h, 4, arg0);
        Bytes.putIntLE(h, 8, arg1);
        Bytes.putIntLE(h, 12, payload.length);
        Bytes.putIntLE(h, 16, sum);
        Bytes.putIntLE(h, 20, ~command);
        out.write(h);
        if (payload.length > 0) out.write(payload);
        out.flush();
    }

    public static Message read(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(raw);
        byte[] h = new byte[24];
        in.readFully(h);
        Message m = new Message();
        m.command = Bytes.getIntLE(h, 0);
        m.arg0 = Bytes.getIntLE(h, 4);
        m.arg1 = Bytes.getIntLE(h, 8);
        int len = Bytes.getIntLE(h, 12);
        if (Bytes.getIntLE(h, 20) != ~m.command || len < 0 || len > MAX_DATA) {
            throw new IOException("Bad adb message header");
        }
        m.payload = new byte[len];
        in.readFully(m.payload);
        return m;
    }

    static String name(int command) {
        return new String(new byte[] {
            (byte) command, (byte) (command >> 8), (byte) (command >> 16), (byte) (command >> 24)
        }, StandardCharsets.US_ASCII);
    }
}
