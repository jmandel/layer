package dev.mandel.layer.remote.adb;

import android.net.ssl.SSLSockets;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;

/**
 * Pairs with this phone's Wireless Debugging over TLS 1.3 + SPAKE2 + HKDF + AES-128-GCM.
 */
public final class Pairing {
    private static final int SPAKE2_MSG = 0, PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;

    private Pairing() {}

    /** Returns the device GUID adbd sent back. */
    public static String pair(AdbKey key, String host, int port, String code) throws Exception {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setSoTimeout(10_000);
            SSLSocket tls = (SSLSocket) key.tls().getSocketFactory().createSocket(raw, host, port, true);
            tls.setUseClientMode(true);
            tls.setEnabledProtocols(new String[] { "TLSv1.3" });
            tls.startHandshake();
            byte[] exported = SSLSockets.exportKeyingMaterial(tls, "adb-label\0", null, 64);
            if (exported == null) throw new IOException("TLS did not export key material");
            byte[] password = Bytes.concat(code.trim().getBytes(StandardCharsets.US_ASCII), exported);

            Spake2 spake = new Spake2(true,
                "adb pair client\0".getBytes(StandardCharsets.US_ASCII),
                "adb pair server\0".getBytes(StandardCharsets.US_ASCII),
                password, new SecureRandom());
            DataInputStream in = new DataInputStream(tls.getInputStream());
            OutputStream out = tls.getOutputStream();
            send(out, SPAKE2_MSG, spake.message);
            byte[] theirs = receive(in, SPAKE2_MSG);
            byte[] shared = spake.finish(theirs);
            if (shared == null) throw new IOException("Phone sent an invalid pairing message");
            SecretKeySpec aes = new SecretKeySpec(
                hkdf(shared, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII), 16), "AES");

            byte[] info = new byte[PEER_INFO_SIZE];
            info[0] = 0; // ADB_RSA_PUB_KEY
            byte[] pub = key.adbPublicKey().getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(pub, 0, info, 1, pub.length);
            send(out, PEER_INFO, gcm(Cipher.ENCRYPT_MODE, aes, 0, info));
            byte[] reply;
            try {
                reply = receive(in, PEER_INFO);
            } catch (IOException e) {
                throw new IOException("Wrong pairing code (the phone closed the connection)");
            }
            byte[] theirInfo;
            try { theirInfo = gcm(Cipher.DECRYPT_MODE, aes, 0, reply); }
            catch (Exception e) { throw new IOException("Wrong pairing code"); }
            int end = 1;
            while (end < theirInfo.length && theirInfo[end] != 0) end++;
            return new String(theirInfo, 1, end - 1, StandardCharsets.US_ASCII);
        }
    }

    static void send(OutputStream out, int type, byte[] payload) throws IOException {
        byte[] h = {
            1, (byte) type,
            (byte) (payload.length >>> 24), (byte) (payload.length >>> 16),
            (byte) (payload.length >>> 8), (byte) payload.length
        };
        out.write(h);
        out.write(payload);
        out.flush();
    }

    static byte[] receive(DataInputStream in, int type) throws IOException {
        int version = in.readUnsignedByte(), t = in.readUnsignedByte(), len = in.readInt();
        if (version != 1 || t != type || len <= 0 || len > 2 * PEER_INFO_SIZE) {
            throw new IOException("Unexpected pairing packet (version " + version + ", type " + t + ", " + len + " bytes)");
        }
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    static byte[] gcm(int mode, SecretKeySpec key, long counter, byte[] data) throws Exception {
        byte[] nonce = new byte[12];
        for (int i = 0; i < 8; i++) nonce[i] = (byte) (counter >>> (8 * i));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(128, nonce));
        return c.doFinal(data);
    }

    /** HKDF-SHA256 (RFC 5869) with an empty salt. */
    public static byte[] hkdf(byte[] ikm, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] okm = new byte[len], t = new byte[0];
        for (int i = 1, o = 0; o < len; i++) {
            mac.update(t);
            mac.update(info);
            mac.update((byte) i);
            t = mac.doFinal();
            int n = Math.min(t.length, len - o);
            System.arraycopy(t, 0, okm, o, n);
            o += n;
        }
        return okm;
    }
}
