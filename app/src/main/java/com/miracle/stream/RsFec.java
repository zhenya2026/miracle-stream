package com.miracle.stream;

/**
 * GF(2^8) Reed-Solomon FEC 解码器（RS(k+2, k)，不可约多项式 0x11D）。
 * 与电脑端 host/rs_fec.go 严格一致：
 *   P0 = XOR(D_i)
 *   P1 = XOR(alpha^i * D_i), alpha = 2
 * 支持同组丢 1 片（用 P0 或 P1）或任意丢 2 片（用 P0 + P1 闭式消元）0 延迟恢复。
 */
final class RsFec {
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255];
        }
    }

    private RsFec() {
    }

    static int mul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a & 0xFF] + LOG[b & 0xFF]];
    }

    static int inv(int a) {
        if (a == 0) return 0;
        return EXP[255 - LOG[a & 0xFF]];
    }

    /**
     * 尝试恢复组内缺失的 1 片或 2 片数据。
     *
     * @param frags   整帧分片数组（原地回填恢复出的分片）
     * @param start   本组起始分片索引
     * @param end     本组结束分片索引（不含）
     * @param p0      校验包 0（可为 null）
     * @param p1      校验包 1（可为 null）
     * @param lastLen 本组最后一片的原始长度（恢复末片时截断用）
     * @return 本次恢复出的分片数（0 / 1 / 2）
     */
    static int recoverGroup(byte[][] frags, int start, int end,
                            byte[] p0, byte[] p1, int lastLen) {
        int m1 = -1, m2 = -1;
        int missing = 0;
        for (int i = start; i < end; i++) {
            if (frags[i] == null) {
                missing++;
                if (m1 < 0) m1 = i;
                else if (m2 < 0) m2 = i;
                else return 0; // 缺 >= 3 片，无法恢复
            }
        }
        if (missing == 0) return 0;

        if (missing == 1) {
            int localIdx = m1 - start;
            if (p0 != null) {
                byte[] rec = p0.clone();
                for (int i = start; i < end; i++) {
                    if (i == m1) continue;
                    byte[] f = frags[i];
                    for (int j = 0; j < f.length && j < rec.length; j++) rec[j] ^= f[j];
                }
                frags[m1] = trimIfLast(rec, m1 == end - 1, lastLen);
                return 1;
            }
            if (p1 != null) {
                byte[] rec = p1.clone();
                for (int i = start; i < end; i++) {
                    if (i == m1) continue;
                    int coeff = EXP[i - start];
                    byte[] f = frags[i];
                    for (int j = 0; j < f.length && j < rec.length; j++) {
                        int v = f[j] & 0xFF;
                        if (v != 0) rec[j] ^= (byte) mul(coeff, v);
                    }
                }
                int invA = inv(EXP[localIdx]);
                for (int j = 0; j < rec.length; j++) {
                    int v = rec[j] & 0xFF;
                    rec[j] = v == 0 ? 0 : (byte) mul(invA, v);
                }
                frags[m1] = trimIfLast(rec, m1 == end - 1, lastLen);
                return 1;
            }
            return 0;
        }

        // missing == 2：需要 p0 和 p1 同时存在
        if (p0 == null || p1 == null) return 0;
        int len = Math.min(p0.length, p1.length);
        byte[] s0 = new byte[len];
        byte[] s1 = new byte[len];
        System.arraycopy(p0, 0, s0, 0, len);
        System.arraycopy(p1, 0, s1, 0, len);
        for (int i = start; i < end; i++) {
            if (i == m1 || i == m2) continue;
            int coeff = EXP[i - start];
            byte[] f = frags[i];
            for (int j = 0; j < f.length && j < len; j++) {
                int v = f[j] & 0xFF;
                s0[j] ^= (byte) v;
                if (v != 0) s1[j] ^= (byte) mul(coeff, v);
            }
        }
        int alphaA = EXP[m1 - start];
        int alphaB = EXP[m2 - start];
        int invDiff = inv(alphaA ^ alphaB);
        byte[] recA = new byte[len];
        byte[] recB = new byte[len];
        for (int j = 0; j < len; j++) {
            int v0 = s0[j] & 0xFF;
            int v1 = s1[j] & 0xFF;
            int db = mul(invDiff, mul(alphaA, v0) ^ v1);
            int da = v0 ^ db;
            recA[j] = (byte) da;
            recB[j] = (byte) db;
        }
        frags[m1] = trimIfLast(recA, m1 == end - 1, lastLen);
        frags[m2] = trimIfLast(recB, m2 == end - 1, lastLen);
        return 2;
    }

    private static byte[] trimIfLast(byte[] rec, boolean isLast, int lastLen) {
        int len = rec.length;
        if (isLast && lastLen > 0 && lastLen < len) len = lastLen;
        if (len == rec.length) return rec;
        byte[] out = new byte[len];
        System.arraycopy(rec, 0, out, 0, len);
        return out;
    }
}
