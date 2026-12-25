package com.miracle.stream;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 客户端身份：RSA-2048 自签证书（CN=NVIDIA GameStream Client，SHA256withRSA）。
 * 安卓标准库没有生成 X.509 证书的公开 API，这里手写最小 DER 编码，不引第三方库。
 */
final class Certs {
    final PrivateKey privateKey;
    final X509Certificate certificate;
    final byte[] certDer;
    final String certPem;

    private Certs(PrivateKey privateKey, byte[] certDer) throws Exception {
        this.privateKey = privateKey;
        this.certDer = certDer;
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        this.certificate = (X509Certificate) cf.generateCertificate(
                new java.io.ByteArrayInputStream(certDer));
        this.certPem = toPem(certDer);
    }

    /** 从 filesDir 读已有身份，没有就生成并落盘。证书即凭据，丢了要重新配对。 */
    static Certs loadOrCreate(File dir) throws Exception {
        File keyFile = new File(dir, "client-key.pkcs8");
        File certFile = new File(dir, "client-cert.der");
        if (keyFile.exists() && certFile.exists()) {
            byte[] keyBytes = readAll(keyFile);
            byte[] certBytes = readAll(certFile);
            PrivateKey key = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
            return new Certs(key, certBytes);
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        KeyPair pair = gen.generateKeyPair();
        byte[] der = buildSelfSigned(pair);
        writeAll(keyFile, pair.getPrivate().getEncoded());
        writeAll(certFile, der);
        return new Certs(pair.getPrivate(), der);
    }

    byte[] sign(byte[] data) throws Exception {
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(data);
        return sig.sign();
    }

    static boolean verify(PublicKey publicKey, byte[] data, byte[] signature) throws Exception {
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initVerify(publicKey);
        sig.update(data);
        return sig.verify(signature);
    }

    /**
     * 取证书 DER 里 signatureValue BIT STRING 的内容（原始签名字节，RSA-2048 为 256 字节）。
     * 配对哈希用的就是这串字节，不是证书摘要。
     */
    static byte[] signatureBytes(byte[] certDer) {
        int[] pos = {0};
        expectTag(certDer, pos, 0x30);          // Certificate SEQUENCE
        readLength(certDer, pos);
        skipTlv(certDer, pos);                  // tbsCertificate
        skipTlv(certDer, pos);                  // signatureAlgorithm
        expectTag(certDer, pos, 0x03);          // signatureValue BIT STRING
        int len = readLength(certDer, pos);
        // 首字节是未用位数（0），跳过
        byte[] out = new byte[len - 1];
        System.arraycopy(certDer, pos[0] + 1, out, 0, len - 1);
        return out;
    }

    static X509Certificate parsePem(String pem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(
                new java.io.ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
    }

    static String toPem(byte[] der) {
        String b64 = Base64.encodeToString(der, Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder();
        sb.append("-----BEGIN CERTIFICATE-----\n");
        for (int i = 0; i < b64.length(); i += 64) {
            sb.append(b64, i, Math.min(i + 64, b64.length())).append('\n');
        }
        sb.append("-----END CERTIFICATE-----\n");
        return sb.toString();
    }

    // ---------- 最小 DER 编码 ----------

    private static byte[] buildSelfSigned(KeyPair pair) throws Exception {
        byte[] algId = sequence(concat(oid(1, 2, 840, 113549, 1, 1, 11), tlv(0x05, new byte[0])));
        byte[] name = distinguishedName("NVIDIA GameStream Client");

        SecureRandom rnd = new SecureRandom();
        byte[] serial = new byte[8];
        rnd.nextBytes(serial);
        serial[0] &= 0x7F;
        if (serial[0] == 0) serial[0] = 1;

        long now = System.currentTimeMillis();
        byte[] validity = sequence(concat(
                utcTime(new Date(now - 86400000L)),
                utcTime(new Date(now + 10L * 365 * 86400000L))));

        byte[] tbs = sequence(concat(
                tlv(0xA0, tlv(0x02, new byte[]{2})),       // version v3
                tlv(0x02, serial),                          // serialNumber
                algId,
                name,                                       // issuer
                validity,
                name,                                       // subject
                pair.getPublic().getEncoded()));            // subjectPublicKeyInfo（已是 DER）

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pair.getPrivate());
        sig.update(tbs);
        byte[] signature = sig.sign();

        byte[] bitString = new byte[signature.length + 1];
        bitString[0] = 0; // 未用位数
        System.arraycopy(signature, 0, bitString, 1, signature.length);

        return sequence(concat(tbs, algId, tlv(0x03, bitString)));
    }

    private static byte[] distinguishedName(String cn) {
        byte[] atv = sequence(concat(oid(2, 5, 4, 3),
                tlv(0x0C, cn.getBytes(StandardCharsets.UTF_8)))); // UTF8String
        return sequence(tlv(0x31, atv)); // SEQUENCE { SET { ATV } }
    }

    private static byte[] utcTime(Date date) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] oid(int... arcs) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            int[] stack = new int[5];
            int n = 0;
            stack[n++] = v & 0x7F;
            v >>>= 7;
            while (v > 0) {
                stack[n++] = 0x80 | (v & 0x7F);
                v >>>= 7;
            }
            for (int j = n - 1; j >= 0; j--) body.write(stack[j]);
        }
        return tlv(0x06, body.toByteArray());
    }

    private static byte[] sequence(byte[] body) {
        return tlv(0x30, body);
    }

    private static byte[] tlv(int tag, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        writeLength(out, body.length);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static void writeLength(ByteArrayOutputStream out, int len) {
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        }
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    // ---------- DER 读取（只为取 signatureValue） ----------

    private static void expectTag(byte[] der, int[] pos, int tag) {
        if ((der[pos[0]] & 0xFF) != tag) {
            throw new IllegalArgumentException("DER 标签不符: 期望 " + tag + " 实际 " + (der[pos[0]] & 0xFF));
        }
        pos[0]++;
    }

    private static int readLength(byte[] der, int[] pos) {
        int first = der[pos[0]++] & 0xFF;
        if (first < 128) return first;
        int count = first & 0x7F;
        int len = 0;
        for (int i = 0; i < count; i++) len = (len << 8) | (der[pos[0]++] & 0xFF);
        return len;
    }

    private static void skipTlv(byte[] der, int[] pos) {
        pos[0]++; // tag
        int len = readLength(der, pos);
        pos[0] += len;
    }

    // ---------- 文件 ----------

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeAll(File file, byte[] data) throws Exception {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
                out.flush();
                out.getFD().sync();
            }
            tmp.delete();
        }
    }
}
