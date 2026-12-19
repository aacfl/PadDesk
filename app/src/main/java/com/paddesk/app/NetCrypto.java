package com.paddesk.app;

import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Cryptographic helpers for LAN Protocol v1 (identity, fingerprints, HMAC, self-signed TLS). */
public final class NetCrypto {
    private static final SecureRandom RNG = new SecureRandom();
    private static final String TAG = "NetCrypto";

    private NetCrypto() {}

    public static String b64(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }

    public static byte[] unb64(String text) {
        if (text == null) return new byte[0];
        try {
            return Base64.decode(text, Base64.DEFAULT);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    public static byte[] randomBytes(int len) {
        byte[] b = new byte[len];
        RNG.nextBytes(b);
        return b;
    }

    public static String randomHex(int bytes) {
        return hex(randomBytes(bytes));
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** Length-prefixed canonical concatenation used by pair.prove and hello.auth. */
    public static byte[] canonical(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += 4 + (p == null ? 0 : p.length);
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            int len = p == null ? 0 : p.length;
            out[off++] = (byte) (len >>> 24);
            out[off++] = (byte) (len >>> 16);
            out[off++] = (byte) (len >>> 8);
            out[off++] = (byte) len;
            if (len > 0) {
                System.arraycopy(p, 0, out, off, len);
                off += len;
            }
        }
        return out;
    }

    public static byte[] intBytes(int value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }

    public static String fingerprint(byte[] publicKeyDer) {
        byte[] h = sha256(publicKeyDer);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append('-');
            sb.append(String.format(Locale.US, "%02X%02X", h[i * 2] & 0xff, h[i * 2 + 1] & 0xff));
        }
        return sb.toString();
    }

    public static String tokenHashPrefix(byte[] token) {
        return hex(sha256(token)).substring(0, 8);
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }

    public static KeyPair generateEcKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        try {
            kpg.initialize(new ECGenParameterSpec("secp256r1"), RNG);
        } catch (Exception e) {
            kpg.initialize(256, RNG);
        }
        return kpg.generateKeyPair();
    }

    public static PrivateKey decodePrivateKey(byte[] pkcs8) throws Exception {
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    public static java.security.PublicKey decodePublicKey(byte[] x509) throws Exception {
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(x509));
    }

    public static X509Certificate parseCertificate(byte[] der) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
    }

    /** Build a minimal DER X.509 v3 self-signed certificate for the given ECDSA key pair. */
    public static X509Certificate selfSignedCertificate(KeyPair kp, String commonName) throws Exception {
        long now = System.currentTimeMillis();
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String notBefore = fmt.format(new Date(now - 24L * 3600 * 1000));
        String notAfter = fmt.format(new Date(now + 3650L * 24 * 3600 * 1000));

        byte[] alg = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2)); // ecdsa-with-SHA256
        byte[] name = derSeq(derSet(derSeq(derOid(2, 5, 4, 3), derUtf8(commonName))));
        byte[] validity = derSeq(derUtc(notBefore), derUtc(notAfter));
        byte[] spki = kp.getPublic().getEncoded();

        byte[] basicConstraints = derSeq(derOid(2, 5, 29, 19), derBool(true), derOctet(derSeq()));
        byte[] keyUsage = derSeq(derOid(2, 5, 29, 15), derBool(true),
                derOctet(der(0x03, new byte[]{7, (byte) 0x80})));
        // critical 默认 FALSE，DER 要求省略该字段
        byte[] extKeyUsage = derSeq(derOid(2, 5, 29, 37),
                derOctet(derSeq(derOid(1, 3, 6, 1, 5, 5, 7, 3, 1), derOid(1, 3, 6, 1, 5, 5, 7, 3, 2))));
        byte[] extensions = derExplicit(3, derSeq(basicConstraints, keyUsage, extKeyUsage));

        BigInteger serial = new BigInteger(63, RNG).add(BigInteger.ONE);
        byte[] tbs = derSeq(
                derExplicit(0, derInt(BigInteger.valueOf(2))),
                derInt(serial),
                alg,
                name,
                validity,
                name,
                spki,
                extensions
        );
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(kp.getPrivate());
        signer.update(tbs);
        byte[] sig = signer.sign();
        byte[] certDer = derSeq(tbs, alg, derBitString(sig));
        return parseCertificate(certDer);
    }

    private static KeyManager[] keyManagers(KeyPair kp, X509Certificate cert) throws Exception {
        char[] pass = "paddesk".toCharArray();
        KeyStore ks;
        try {
            ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("paddesk", kp.getPrivate(), pass, new Certificate[]{cert});
        } catch (Exception e) {
            LogService.w(TAG, "PKCS12 keystore failed, trying default: " + e.getMessage());
            ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setKeyEntry("paddesk", kp.getPrivate(), pass, new Certificate[]{cert});
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        return kmf.getKeyManagers();
    }

    private static TrustManager[] trustAllManagers() {
        return new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
    }

    public static SSLContext serverSslContext(KeyPair kp, X509Certificate cert) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        // 信任由协议层校验（自签证书 + 公钥指纹固定），TLS 层仅负责加密与出示设备证书
        ctx.init(keyManagers(kp, cert), trustAllManagers(), new SecureRandom());
        return ctx;
    }

    public static SSLContext clientSslContext(KeyPair kp, X509Certificate cert) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(kp == null ? null : keyManagers(kp, cert), trustAllManagers(), new SecureRandom());
        return ctx;
    }

    public static byte[] peerCertPublicKeyDer(javax.net.ssl.SSLSocket sslSocket) {
        try {
            Certificate[] chain = sslSocket.getSession().getPeerCertificates();
            if (chain != null && chain.length > 0) return chain[0].getPublicKey().getEncoded();
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---- minimal DER encoding helpers ----

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static byte[] derLen(int len) {
        if (len < 128) return new byte[]{(byte) len};
        if (len < 256) return new byte[]{(byte) 0x81, (byte) len};
        if (len < 65536) return new byte[]{(byte) 0x82, (byte) (len >>> 8), (byte) len};
        return new byte[]{(byte) 0x83, (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
    }

    private static byte[] der(int tag, byte[]... contents) {
        byte[] body = concat(contents);
        return concat(new byte[]{(byte) tag}, derLen(body.length), body);
    }

    private static byte[] derSeq(byte[]... items) { return der(0x30, items); }
    private static byte[] derSet(byte[]... items) { return der(0x31, items); }
    private static byte[] derExplicit(int number, byte[] content) { return der(0xA0 | number, content); }
    private static byte[] derInt(BigInteger value) { return der(0x02, value.toByteArray()); }
    private static byte[] derOctet(byte[] data) { return der(0x04, data); }
    private static byte[] derBool(boolean v) { return der(0x01, new byte[]{(byte) (v ? 0xFF : 0x00)}); }
    private static byte[] derUtf8(String s) { return der(0x0C, s.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] derUtc(String s) { return der(0x17, s.getBytes(StandardCharsets.US_ASCII)); }

    private static byte[] derBitString(byte[] data) {
        byte[] body = new byte[data.length + 1];
        body[0] = 0;
        System.arraycopy(data, 0, body, 1, data.length);
        return der(0x03, body);
    }

    private static byte[] derOid(int... arcs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(40 * arcs[0] + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            if (v < 128) {
                out.write(v);
            } else {
                byte[] tmp = new byte[5];
                int n = 0;
                tmp[n++] = (byte) (v & 0x7f);
                v >>>= 7;
                while (v > 0) {
                    tmp[n++] = (byte) ((v & 0x7f) | 0x80);
                    v >>>= 7;
                }
                while (n > 0) out.write(tmp[--n]);
            }
        }
        return der(0x06, out.toByteArray());
    }
}
