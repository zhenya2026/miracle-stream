package com.miracle.stream;

import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-128-GCM 小工具。GameStream 各通道（RTSP 加密帧、控制信封、视频包）都是
 * key=launch 的 rikey、12 字节 IV、16 字节 tag，且 tag 与密文分开放置，
 * 所以这里把加密结果拆成 cipher/tag 两段，解密时再拼回去。
 */
final class Crypto {
    static final class Encrypted {
        final byte[] cipher;
        final byte[] tag;

        Encrypted(byte[] cipher, byte[] tag) {
            this.cipher = cipher;
            this.tag = tag;
        }
    }

    private Crypto() {
    }

    static Encrypted gcmEncrypt(byte[] key, byte[] iv, byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        byte[] out = cipher.doFinal(plain); // 密文 || tag
        byte[] body = Arrays.copyOf(out, out.length - 16);
        byte[] tag = Arrays.copyOfRange(out, out.length - 16, out.length);
        return new Encrypted(body, tag);
    }

    static byte[] gcmDecrypt(byte[] key, byte[] iv, byte[] cipherBytes, int off, int len,
                             byte[] tag, int tagOff) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        byte[] in = new byte[len + 16];
        System.arraycopy(cipherBytes, off, in, 0, len);
        System.arraycopy(tag, tagOff, in, len, 16);
        return cipher.doFinal(in);
    }

    /** IV 前 4 字节放小端序号，尾部两字节放通道标识（如 'C','R'）。 */
    static byte[] ivWithSeq(long seq, char byte10, char byte11) {
        byte[] iv = new byte[12];
        putLe32(iv, 0, seq);
        iv[10] = (byte) byte10;
        iv[11] = (byte) byte11;
        return iv;
    }

    static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    static void putLe32(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static long le32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    static void putBe16(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    static void putBe32(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    static int be16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static long be32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }
}
