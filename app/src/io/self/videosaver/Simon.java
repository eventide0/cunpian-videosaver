package io.self.videosaver;

/**
 * Simon 分组密码（64 位分组 / 72 轮），x-argus 用它加密 protobuf 负载。
 *
 * <p>移植自 {@code tr4cex/TikTok-Encryption}：密钥扩展的常量
 * {@code 0x3DC94C3A046D678B}、每轮 {@code rotate_left(x,1) & rotate_left(x,8)} 的
 * 非线性项、以及 {@code ~key[i-4] ^ tmp ^ bit ^ 3} 的轮密钥递推全部原样保留。
 */
final class Simon {

    private static final long MASK = 0xFFFFFFFFFFFFFFFFL;
    private static final long C = 0x3DC94C3A046D678BL;

    private Simon() {}

    private static long rotl(long v, int n) {
        return (v << n) | (v >>> (64 - n));
    }

    private static long rotr(long v, int n) {
        return (v << (64 - n)) | (v >>> n);
    }

    private static int getBit(long val, int pos) {
        return ((val >>> pos) & 1L) == 1L ? 1 : 0;
    }

    private static long[] keyExpansion(long[] k) {
        long[] key = new long[72];
        System.arraycopy(k, 0, key, 0, 4);
        for (int i = 4; i < 72; i++) {
            long tmp = rotr(key[i - 1], 3);
            tmp ^= key[i - 3];
            tmp ^= rotr(tmp, 1);
            key[i] = (~key[i - 4]) ^ tmp ^ getBit(C, (i - 4) % 62) ^ 3L;
        }
        return key;
    }

    /** 加密一个 64 位分组，返回 {x_i, x_i1}。 */
    static long[] encrypt(long[] pt, long[] k) {
        long[] key = keyExpansion(k);
        long x = pt[0];
        long x1 = pt[1];
        for (int i = 0; i < 72; i++) {
            long tmp = x1;
            long f = rotl(x1, 1) & rotl(x1, 8);
            x1 = x ^ f ^ rotl(x1, 2) ^ key[i];
            x = tmp;
        }
        return new long[]{x, x1};
    }
}
