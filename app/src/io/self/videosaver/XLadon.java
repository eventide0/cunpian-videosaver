package io.self.videosaver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * X-Ladon 请求头：把 {@code khronos-license_id-aid} 用自研 Feistel 结构加密后 base64。
 *
 * <p>移植自 {@code tr4cex/TikTok-Encryption} 的 {@code ladon.py}：
 * 288 字节密钥表由 MD5(随机4字节+aid) 的 hex 串起头、再迭代 34 轮扩展；
 * 每 16 字节明文用 34 轮 Feistel 变换。轮数、移位量（8 / 61）与 PKCS7 填充原样保留。
 */
final class XLadon {

    private static final int ROUNDS = 0x22;
    private static final int TABLE_BYTES = 272 + 16;

    private XLadon() {}

    private static long ror(long v, int n) {
        return (v >>> n) | (v << (64 - n));
    }

    private static long readLongLE(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static void writeLongLE(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) (v >>> (8 * i));
    }

    private static int paddingSize(int size) {
        int mod = size % 16;
        return mod > 0 ? size + (16 - mod) : size;
    }

    private static byte[] encryptBlock(byte[] table, byte[] block) {
        long data0 = readLongLE(block, 0);
        long data1 = readLongLE(block, 8);
        for (int i = 0; i < ROUNDS; i++) {
            long hash = readLongLE(table, i * 8);
            data1 = hash ^ (data0 + ror(data1, 8));
            data0 = data1 ^ ror(data0, 0x3D);
        }
        byte[] out = new byte[16];
        writeLongLE(out, 0, data0);
        writeLongLE(out, 8, data1);
        return out;
    }

    private static byte[] encrypt(String md5Hex, byte[] data) {
        byte[] table = new byte[TABLE_BYTES];
        byte[] hexBytes = md5Hex.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hexBytes, 0, table, 0, Math.min(32, hexBytes.length));

        long[] temp = new long[4 + ROUNDS];
        for (int i = 0; i < 4; i++) temp[i] = readLongLE(table, i * 8);

        long b0 = temp[0];
        long b8 = temp[1];
        // temp 前两个已取走：用队列头指针模拟 pop(0)
        int head = 2;
        for (int i = 0; i < ROUNDS; i++) {
            long x9 = b0;
            long x8 = b8;
            x8 = ror(x8, 8);
            x8 = x8 + x9;
            x8 = x8 ^ i;
            temp[4 + i] = x8;                 // 等价于 append
            x8 = x8 ^ ror(x9, 61);
            writeLongLE(table, (i + 1) * 8, x8);
            b0 = x8;
            b8 = temp[head];
            head++;
        }

        int newSize = paddingSize(data.length);
        byte[] input = new byte[newSize];
        System.arraycopy(data, 0, input, 0, data.length);
        int pad = newSize - data.length;   // 已对齐时为 0，与原实现「溢出则不加填充」一致
        for (int i = 0; i < pad; i++) input[data.length + i] = (byte) pad;

        byte[] out = new byte[newSize];
        for (int i = 0; i < newSize / 16; i++) {
            byte[] block = new byte[16];
            System.arraycopy(input, i * 16, block, 0, 16);
            byte[] enc = encryptBlock(table, block);
            System.arraycopy(enc, 0, out, i * 16, 16);
        }
        return out;
    }

    static String sign(long khronos, long licenseId, int aid) {
        byte[] rnd = new byte[4];
        new SecureRandom().nextBytes(rnd);

        String payload = khronos + "-" + licenseId + "-" + aid;
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);

        byte[] keygen = new byte[4 + String.valueOf(aid).getBytes(StandardCharsets.UTF_8).length];
        System.arraycopy(rnd, 0, keygen, 0, 4);
        byte[] aidBytes = String.valueOf(aid).getBytes(StandardCharsets.UTF_8);
        System.arraycopy(aidBytes, 0, keygen, 4, aidBytes.length);

        String md5Hex;
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(keygen);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) sb.append(String.format("%02x", b));
            md5Hex = sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("MD5 不可用", e);
        }

        byte[] enc = encrypt(md5Hex, data);
        byte[] out = new byte[4 + enc.length];
        System.arraycopy(rnd, 0, out, 0, 4);
        System.arraycopy(enc, 0, out, 4, enc.length);
        return Base64.getEncoder().encodeToString(out);
    }
}
