package dev.mandel.layer.remote.adb;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Layer's local Wireless Debugging identity: RSA-2048 key + self-signed X.509 cert
 * kept in private app storage, ADB RSAPublicKey formatter, and TLS 1.3 client context.
 */
public final class AdbKey {
    private final PrivateKey privateKey;
    private final X509Certificate cert;

    private AdbKey(PrivateKey key, X509Certificate cert) {
        this.privateKey = key;
        this.cert = cert;
    }

    /** Loads the ADB key from dir, creating it on first use. */
    public static synchronized AdbKey load(File dir) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        File keyFile = new File(dir, "adbkey.pk8"), certFile = new File(dir, "adbkey.crt");
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        if (keyFile.exists() && certFile.exists()) {
            PrivateKey k = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(keyFile.toPath())));
            X509Certificate c = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(Files.readAllBytes(certFile.toPath())));
            return new AdbKey(k, c);
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048, new SecureRandom());
        KeyPair pair = g.generateKeyPair();
        byte[] der = selfSigned(pair);
        Files.write(keyFile.toPath(), pair.getPrivate().getEncoded());
        Files.write(certFile.toPath(), der);
        return new AdbKey(pair.getPrivate(), (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
    }

    /** Formats the public key in adb's RSAPublicKey wire struct for pairing. */
    public String adbPublicKey() {
        RSAPublicKey pub = (RSAPublicKey) cert.getPublicKey();
        BigInteger n = pub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        byte[] s = new byte[4 + 4 + 256 + 256 + 4];
        Bytes.putIntLE(s, 0, 64);
        Bytes.putIntLE(s, 4, n0inv.intValue());
        System.arraycopy(Bytes.toLittleEndian(n, 256), 0, s, 8, 256);
        System.arraycopy(Bytes.toLittleEndian(rr, 256), 0, s, 264, 256);
        Bytes.putIntLE(s, 520, pub.getPublicExponent().intValue());
        return Base64.getEncoder().encodeToString(s) + " layer@phone";
    }

    /** TLS 1.3 context presenting our client cert to adbd on 127.0.0.1. */
    SSLContext tls() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(new KeyManager[] { new OneKey() }, new TrustManager[] { new AnyServer() }, new SecureRandom());
        return ctx;
    }

    private final class OneKey extends X509ExtendedKeyManager {
        @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return "adb"; }
        @Override public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine e) { return "adb"; }
        @Override public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[] { cert }; }
        @Override public PrivateKey getPrivateKey(String alias) { return privateKey; }
        @Override public String[] getClientAliases(String t, Principal[] i) { return new String[] { "adb" }; }
        @Override public String[] getServerAliases(String t, Principal[] i) { return null; }
        @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return null; }
    }

    private static final class AnyServer implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    private static byte[] selfSigned(KeyPair pair) throws Exception {
        byte[] sha256WithRsa = seq(oid(1, 2, 840, 113549, 1, 1, 11), new byte[] { 0x05, 0x00 });
        byte[] name = seq(set(seq(oid(2, 5, 4, 3), tlv(0x0c, "layer".getBytes(StandardCharsets.UTF_8)))));
        long now = System.currentTimeMillis();
        byte[] validity = seq(time(new Date(now - 86_400_000L)), time(new Date(now + 20L * 365 * 86_400_000L)));
        byte[] tbs = seq(
            tlv(0xa0, tlv(0x02, new byte[] { 2 })),
            tlv(0x02, new byte[] { 1 }),
            sha256WithRsa, name, validity, name,
            pair.getPublic().getEncoded()
        );
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pair.getPrivate());
        sig.update(tbs);
        byte[] s = sig.sign();
        return seq(tbs, sha256WithRsa, tlv(0x03, Bytes.concat(new byte[] { 0 }, s)));
    }

    private static byte[] time(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x18, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] oid(int... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(parts[0] * 40 + parts[1]);
        for (int i = 2; i < parts.length; i++) {
            int v = parts[i];
            byte[] tmp = new byte[5];
            int n = 0;
            do { tmp[n++] = (byte) (v & 0x7f); v >>>= 7; } while (v != 0);
            for (int j = n - 1; j >= 0; j--) o.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, o.toByteArray());
    }

    private static byte[] seq(byte[]... parts) { return tlv(0x30, Bytes.concat(parts)); }
    private static byte[] set(byte[]... parts) { return tlv(0x31, Bytes.concat(parts)); }

    private static byte[] tlv(int tag, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = body.length;
        if (n < 128) o.write(n);
        else if (n < 256) { o.write(0x81); o.write(n); }
        else { o.write(0x82); o.write(n >> 8); o.write(n & 0xff); }
        o.write(body, 0, n);
        return o.toByteArray();
    }
}
