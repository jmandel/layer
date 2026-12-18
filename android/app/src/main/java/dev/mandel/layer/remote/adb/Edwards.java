package dev.mandel.layer.remote.adb;

import java.math.BigInteger;

/**
 * Points on edwards25519 (-x^2 + y^2 = 1 + d*x^2*y^2 over GF(2^255 - 19)) in
 * extended coordinates (X:Y:Z:T), x = X/Z, y = Y/Z, x*y = T/Z.
 */
final class Edwards {
    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    static final BigInteger L = BigInteger.ONE.shiftLeft(252)
        .add(new BigInteger("27742317777372353535851937790883648493"));
    static final BigInteger D = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.shiftLeft(1).mod(P);
    private static final BigInteger SQRT_M1 = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);

    static final Edwards ZERO = new Edwards(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    static final Edwards BASE = decode(Bytes.hex("5866666666666666666666666666666666666666666666666666666666666666"));

    final BigInteger x, y, z, t;

    private Edwards(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
        this.x = x; this.y = y; this.z = z; this.t = t;
    }

    Edwards add(Edwards q) {
        BigInteger a = y.subtract(x).multiply(q.y.subtract(q.x)).mod(P);
        BigInteger b = y.add(x).multiply(q.y.add(q.x)).mod(P);
        BigInteger c = t.multiply(D2).multiply(q.t).mod(P);
        BigInteger d = z.shiftLeft(1).multiply(q.z).mod(P);
        BigInteger e = b.subtract(a), f = d.subtract(c), g = d.add(c), h = b.add(a);
        return new Edwards(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P)
        );
    }

    Edwards negate() {
        return new Edwards(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P));
    }

    Edwards subtract(Edwards q) { return add(q.negate()); }

    Edwards times(BigInteger n) {
        Edwards r = ZERO;
        for (int i = n.bitLength() - 1; i >= 0; i--) {
            r = r.add(r);
            if (n.testBit(i)) r = r.add(this);
        }
        return r;
    }

    byte[] encode() {
        BigInteger zi = z.modInverse(P);
        BigInteger ax = x.multiply(zi).mod(P), ay = y.multiply(zi).mod(P);
        byte[] out = Bytes.toLittleEndian(ay, 32);
        if (ax.testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    static Edwards decode(byte[] in) {
        if (in == null || in.length != 32) return null;
        byte[] b = in.clone();
        boolean sign = (b[31] & 0x80) != 0;
        b[31] &= 0x7f;
        BigInteger y = Bytes.fromLittleEndian(b);
        if (y.compareTo(P) >= 0) return null;
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger x2 = u.multiply(v.modInverse(P)).mod(P);
        BigInteger x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
        if (!x.multiply(x).mod(P).equals(x2)) {
            x = x.multiply(SQRT_M1).mod(P);
            if (!x.multiply(x).mod(P).equals(x2)) return null;
        }
        if (x.testBit(0) != sign) x = P.subtract(x).mod(P);
        return new Edwards(x, y, BigInteger.ONE, x.multiply(y).mod(P));
    }
}
