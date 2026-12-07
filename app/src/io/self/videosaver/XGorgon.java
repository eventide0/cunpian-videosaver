package io.self.videosaver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * X-Gorgon 请求头（52 字符，形如 {@code 0404d0e40001…}）。
 *
 * <p>移植自 {@code tr4cex/TikTok-Encryption} 的 {@code gorgon.py}：
 * params / body / cookie 各取 MD5 前 4 字节，拼上 4 个零和时间戳低 4 字节，
 * 再跑 256 字节置换表 + 20 轮 nibble 变换。所有下标运算原样保留。
 */
final class XGorgon {

    private static final int LEN = 0x14;
    private static final int[] HEX_510 = {0x1E, 0x00, 0xE0, 0xE4, 0x93, 0x45, 0x01, 0xD0};

    private final int[] debug;
    private final int[] hex920;

    private XGorgon(int[] debug) {
        this.debug = debug;
        this.hex920 = buildTable();
    }

    private static String hexString(int num) {
        String s = Integer.toHexString(num & 0xFF);
        return s.length() < 2 ? "0" + s : s;
    }

    /** 字节内高低 4 位互换（原实现的 reverse）。 */
    private static int reverse(int num) {
        String s = Integer.toHexString(num & 0xFF);
        if (s.length() < 2) s = "0" + s;
        return Integer.parseInt(s.substring(1) + s.substring(0, 1), 16);
    }

    /** 8 位反转（原实现的 RBIT）。 */
    private static int rbit(int num) {
        String s = Integer.toBinaryString(num & 0xFF);
        while (s.length() < 8) s = "0" + s;
        StringBuilder sb = new StringBuilder(8);
        for (int i = 7; i >= 0; i--) sb.append(s.charAt(i));
        return Integer.parseInt(sb.toString(), 2);
    }

    private static int[] buildTable() {
        int[] t = new int[256];
        for (int i = 0; i < 256; i++) t[i] = i;
        Integer tmp = null;
        for (int i = 0; i < 256; i++) {
            int a;
            if (i == 0) a = 0;
            else if (tmp != null && tmp != 0) a = tmp;
            else a = t[i - 1];
            int b = HEX_510[i % 8];
            if (a == 0x55 && i != 1 && (tmp == null || tmp != 0x55)) a = 0;
            int c = a + i + b;
            while (c >= 0x100) c -= 0x100;
            tmp = (c < i) ? c : null;
            t[i] = t[c];
        }
        return t;
    }

    private int[] initial() {
        int[] tmpAdd = new int[LEN];
        int[] tmpHex = hex920.clone();
        for (int i = 0; i < LEN; i++) {
            int a = debug[i];
            int b = (i == 0) ? 0 : tmpAdd[i - 1];
            int c = hex920[i + 1] + b;
            while (c >= 0x100) c -= 0x100;
            tmpAdd[i] = c;
            int d = tmpHex[c];
            tmpHex[i + 1] = d;
            int e = d + d;
            while (e >= 0x100) e -= 0x100;
            int f = tmpHex[e];
            debug[i] = a ^ f;
        }
        return debug;
    }

    private int[] calculate() {
        for (int i = 0; i < LEN; i++) {
            int a = debug[i];
            int b = reverse(a);
            int c = debug[(i + 1) % LEN];
            int d = b ^ c;
            int e = rbit(d);
            int f = e ^ LEN;
            debug[i] = (~f) & 0xFF;
        }
        return debug;
    }

    private String main() {
        StringBuilder sb = new StringBuilder(52);
        sb.append("0404").append(hexString(HEX_510[7])).append(hexString(HEX_510[3]))
                .append("0001");
        // 注意顺序：先 initial() 做 20 轮置换，再 calculate() 做 nibble 变换。
        initial();
        for (int v : calculate()) sb.append(hexString(v));
        return sb.toString();
    }

    private static byte[] md5(String s) {
        try {
            return MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new RuntimeException("MD5 不可用", e);
        }
    }

    private static int[] first4(byte[] md5) {
        return new int[]{md5[0] & 0xFF, md5[1] & 0xFF, md5[2] & 0xFF, md5[3] & 0xFF};
    }

    /**
     * @param params  参与签名的 query 串（必须与真正发出去的完全一致）
     * @param data    请求体；GET 传 null
     * @param cookie  请求携带的 Cookie；没有传 null
     * @param ticket  秒级时间戳（可带小数）
     */
    static String sign(String params, String data, String cookie, double ticket) {
        int[] g = new int[LEN];
        int p = 0;
        for (int v : first4(md5(params == null ? "" : params))) g[p++] = v;
        if (data != null && !data.isEmpty()) {
            for (int v : first4(md5(data))) g[p++] = v;
        } else {
            p += 4;
        }
        if (cookie != null && !cookie.isEmpty()) {
            for (int v : first4(md5(cookie))) g[p++] = v;
        } else {
            p += 4;
        }
        p += 4;   // 4 个零
        String khronos = Long.toHexString((long) ticket);
        while (khronos.length() < 8) khronos = "0" + khronos;   // 原实现按 8 位取，这里显式补齐
        for (int i = 0; i < 4; i++) {
            g[p++] = Integer.parseInt(khronos.substring(2 * i, 2 * i + 2), 16);
        }
        return new XGorgon(g).main();
    }
}
