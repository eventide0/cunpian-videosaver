package io.self.videosaver;

/**
 * SM3 国密哈希（GB/T 32905-2016）。
 *
 * <p>移植自 {@code tr4cex/TikTok-Encryption} 的纯 Python 实现，逐位对齐：
 * IV / TJ 常量、消息填充（0x80 + 0x00… + 64bit 大端长度）、CF 压缩函数。
 * 用于 x-argus 的 bodyHash / queryHash 与密钥派生。
 */
final class Sm3 {

    private static final int[] IV = {
            1937774191, 1226093241, 388252375, (int) 3666478592L,
            (int) 2842636476L, 372324522, (int) 3817729613L, (int) 2969243214L
    };

    private static final int[] TJ = new int[64];
    static {
        for (int i = 0; i < 16; i++) TJ[i] = 2043430169;
        for (int i = 16; i < 64; i++) TJ[i] = 2055708042;
    }

    private Sm3() {}

    private static int rotl(int a, int k) {
        k = k % 32;
        if (k == 0) return a;
        return (a << k) | (a >>> (32 - k));
    }

    private static int ffj(int x, int y, int z, int j) {
        return j < 16 ? (x ^ y ^ z) : ((x & y) | (x & z) | (y & z));
    }

    private static int ggj(int x, int y, int z, int j) {
        return j < 16 ? (x ^ y ^ z) : ((x & y) | (~x & z));
    }

    private static int p0(int x) {
        return x ^ rotl(x, 9) ^ rotl(x, 17);
    }

    private static int p1(int x) {
        return x ^ rotl(x, 15) ^ rotl(x, 23);
    }

    private static int[] cf(int[] v, byte[] block, int off) {
        int[] w = new int[68];
        for (int i = 0; i < 16; i++) {
            int b = off + i * 4;
            w[i] = ((block[b] & 0xFF) << 24) | ((block[b + 1] & 0xFF) << 16)
                    | ((block[b + 2] & 0xFF) << 8) | (block[b + 3] & 0xFF);
        }
        for (int j = 16; j < 68; j++) {
            w[j] = p1(w[j - 16] ^ w[j - 9] ^ rotl(w[j - 3], 15))
                    ^ rotl(w[j - 13], 7) ^ w[j - 6];
        }
        int[] w1 = new int[64];
        for (int j = 0; j < 64; j++) w1[j] = w[j] ^ w[j + 4];

        int a = v[0], b = v[1], c = v[2], d = v[3];
        int e = v[4], f = v[5], g = v[6], h = v[7];

        for (int j = 0; j < 64; j++) {
            int ss1 = rotl(rotl(a, 12) + e + rotl(TJ[j], j), 7);
            int ss2 = ss1 ^ rotl(a, 12);
            int tt1 = ffj(a, b, c, j) + d + ss2 + w1[j];
            int tt2 = ggj(e, f, g, j) + h + ss1 + w[j];
            d = c;
            c = rotl(b, 9);
            b = a;
            a = tt1;
            h = g;
            g = rotl(f, 19);
            f = e;
            e = p0(tt2);
        }
        return new int[]{
                a ^ v[0], b ^ v[1], c ^ v[2], d ^ v[3],
                e ^ v[4], f ^ v[5], g ^ v[6], h ^ v[7]
        };
    }

    /** 返回 32 字节摘要。 */
    static byte[] hash(byte[] msg) {
        int len = msg.length;
        int padLen = ((len % 64) < 56) ? (56 - len % 64) : (120 - len % 64);
        byte[] buf = new byte[len + padLen + 8];
        System.arraycopy(msg, 0, buf, 0, len);
        buf[len] = (byte) 0x80;
        long bitLen = (long) len * 8;
        for (int i = 0; i < 8; i++) {
            buf[buf.length - 1 - i] = (byte) (bitLen >>> (8 * i));
        }

        int[] v = IV.clone();
        for (int off = 0; off < buf.length; off += 64) {
            v = cf(v, buf, off);
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[i * 4] = (byte) (v[i] >>> 24);
            out[i * 4 + 1] = (byte) (v[i] >>> 16);
            out[i * 4 + 2] = (byte) (v[i] >>> 8);
            out[i * 4 + 3] = (byte) v[i];
        }
        return out;
    }
}
