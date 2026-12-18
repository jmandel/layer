package dev.mandel.layer.remote.adb;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * SPAKE2 over edwards25519 matching BoringSSL's spake25519 (used by adbd Wireless debugging).
 */
public final class Spake2 {
    static final Edwards M = Edwards.decode(Bytes.hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"));
    static final Edwards N = Edwards.decode(Bytes.hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"));

    private final boolean alice;
    private final byte[] myName, theirName;
    private final BigInteger privateScalar, passwordScalar;
    private final byte[] passwordHash;
    public final byte[] message;

    public Spake2(boolean alice, byte[] myName, byte[] theirName, byte[] password, SecureRandom random) {
        this.alice = alice;
        this.myName = myName;
        this.theirName = theirName;
        byte[] r = new byte[64];
        random.nextBytes(r);
        privateScalar = Bytes.fromLittleEndian(r).mod(Edwards.L).shiftLeft(3);
        passwordHash = sha512(password);
        BigInteger w = Bytes.fromLittleEndian(passwordHash).mod(Edwards.L);
        for (int bit = 0; bit < 3; bit++) {
            if (w.testBit(bit)) w = w.add(Edwards.L.shiftLeft(bit));
        }
        passwordScalar = w;
        Edwards mask = (alice ? M : N).times(passwordScalar);
        message = Edwards.BASE.times(privateScalar).add(mask).encode();
    }

    /** Returns the shared 64-byte key, or null if theirMessage is not a valid curve point. */
    public byte[] finish(byte[] theirMessage) {
        Edwards qStar = Edwards.decode(theirMessage);
        if (qStar == null) return null;
        Edwards q = qStar.subtract((alice ? N : M).times(passwordScalar));
        byte[] shared = q.times(privateScalar).encode();
        ByteArrayOutputStream t = new ByteArrayOutputStream();
        if (alice) {
            field(t, myName); field(t, theirName); field(t, message); field(t, theirMessage);
        } else {
            field(t, theirName); field(t, myName); field(t, theirMessage); field(t, message);
        }
        field(t, shared);
        field(t, passwordHash);
        return sha512(t.toByteArray());
    }

    private static void field(ByteArrayOutputStream out, byte[] data) {
        long n = data.length;
        for (int i = 0; i < 8; i++) { out.write((int) (n & 0xff)); n >>= 8; }
        out.write(data, 0, data.length);
    }

    static byte[] sha512(byte[] in) {
        try { return MessageDigest.getInstance("SHA-512").digest(in); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
