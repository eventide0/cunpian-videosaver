package io.self.videosaver;

import java.nio.charset.StandardCharsets;

/**
 * 抖音网页版 A-Bogus 签名算法的纯 Java 移植（无任何第三方依赖，兼容 Java 8）。
 *
 * 算法与 Python 参考实现 pkg2/abogus_classic.py 逐字节一致：
 *   1. params + suffix 先做 UTF-8 百分号编码（等价 Python urllib.parse.quote(s, safe="")），
 *      再按 latin-1 取字节，做 SM3；SM3 结果再做一次 SM3。
 *   2. UA 用 RC4（key = 0x00 0x01 0x0E）加密，走变体 base64（SHIFT_S3 表），再做 SM3。
 *   3. 把时间戳、参数散列、UA 散列、环境指纹等拼成一串字节，末尾追加一个 XOR 校验位。
 *   4. 整串用 RC4（key = 0x79）加密，前面拼 12 字节随机前缀，最后走变体 base64（SHIFT_S4 表）。
 *
 * 注意：Java 的 URLEncoder 不能用 —— 它把空格编成 "+"、保留 "*"、并且会转义 "~"，
 * 与 Python 的 quote 行为不一致。这里的 percentEncode 自己实现，与 Python 保持一致。
 */
public final class ABogus {

    /** 默认环境指纹（Python 参考实现中的默认值）。 */
    public static final String DEFAULT_WINDOW_ENV =
            "1536|747|1536|834|0|30|0|0|1536|834|1536|864|1525|747|24|24|Win32";
    /** 默认后缀。 */
    public static final String DEFAULT_SUFFIX = "cus";
    /** 默认参数：[magic_byte, arg2, arg3]。 */
    public static final int[] DEFAULT_ARGUMENTS = {0, 1, 14};
    public static final int DEFAULT_AID = 6383;
    public static final int DEFAULT_PAGE_ID = 6241;

    /** 变体 base64 字母表（SHIFT_S3，用于 UA 中间态）。 */
    private static final String SHIFT_S3 =
            "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe";
    /** 变体 base64 字母表（SHIFT_S4，最终输出）。 */
    private static final String SHIFT_S4 =
            "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe";

    private ABogus() {
    }

    // ==========================================================
    // 对外 API
    // ==========================================================

    /**
     * 生产用签名：时间戳取当前毫秒，随机数取自随机源。
     *
     * @param params 已拼好的 query 串（不含 ? ，不含 a_bogus）
     * @param ua     浏览器 UA
     * @return a_bogus 签名值
     */
    public static String sign(String params, String ua) {
        return sign(params, ua, DEFAULT_WINDOW_ENV, DEFAULT_SUFFIX, DEFAULT_ARGUMENTS,
                DEFAULT_AID, DEFAULT_PAGE_ID, System.currentTimeMillis(), null);
    }

    /**
     * 可注入时间戳与随机序列的签名（测试对拍用）。
     *
     * @param params      query 串
     * @param ua          浏览器 UA
     * @param startTimeMs 注入的起始毫秒时间戳
     * @param randomPlan  注入的随机序列，长度 10，消费顺序固定：
     *                    [0] end_time 增量(2..20)
     *                    [1] 第 0 轮 rand_val(0..10000)，[2] choice([3,1])，[3] choice([0,5,45])
     *                    [4..6] 第 1 轮，[7..9] 第 2 轮
     *                    传 null 表示使用真实随机源
     * @return a_bogus 签名值
     */
    public static String sign(String params, String ua, long startTimeMs, int[] randomPlan) {
        return sign(params, ua, DEFAULT_WINDOW_ENV, DEFAULT_SUFFIX, DEFAULT_ARGUMENTS,
                DEFAULT_AID, DEFAULT_PAGE_ID, startTimeMs, randomPlan);
    }

    /**
     * 完整可注入版本。
     *
     * @return a_bogus 签名值
     */
    public static String sign(String params, String ua, String windowEnv, String suffix,
                              int[] arguments, int aid, int pageId,
                              long startTimeMs, int[] randomPlan) {
        byte[] hashParams = sm3(sm3SumStr(params + suffix));
        byte[] hashSuffix = sm3(sm3SumStr(suffix));

        byte[] uaRc4 = rc4(new byte[]{0, 1, 14}, ua.getBytes(StandardCharsets.UTF_8));
        String uaEncrypted = rawEncode(uaRc4, SHIFT_S3);
        byte[] hashUa = sm3(uaEncrypted.getBytes(StandardCharsets.ISO_8859_1));

        RandomSource rnd = new RandomSource(randomPlan);
        long startTime = startTimeMs;
        long endTime = startTime + rnd.randint(2, 20);

        int[] b = new int[73];
        b[8] = 3;
        b[18] = 44;

        // 起始时间戳拆成 6 个字节
        b[20] = (int) ((startTime >>> 24) & 0xFF);
        b[21] = (int) ((startTime >>> 16) & 0xFF);
        b[22] = (int) ((startTime >>> 8) & 0xFF);
        b[23] = (int) (startTime & 0xFF);
        b[24] = (int) ((startTime >>> 32) & 0xFF);
        b[25] = (int) ((startTime >>> 40) & 0xFF);

        // arguments
        int a0 = arguments[0];
        int a1 = arguments[1];
        int a2 = arguments[2];
        b[26] = (a0 >>> 24) & 0xFF;
        b[27] = (a0 >>> 16) & 0xFF;
        b[28] = (a0 >>> 8) & 0xFF;
        b[29] = a0 & 0xFF;
        b[30] = (a1 / 256) & 0xFF;
        b[31] = (a1 % 256) & 0xFF;
        b[32] = (a1 >>> 24) & 0xFF;
        b[33] = (a1 >>> 16) & 0xFF;
        b[34] = (a2 >>> 24) & 0xFF;
        b[35] = (a2 >>> 16) & 0xFF;
        b[36] = (a2 >>> 8) & 0xFF;
        b[37] = a2 & 0xFF;

        // SM3 散列片段
        b[38] = hashParams[21] & 0xFF;
        b[39] = hashParams[22] & 0xFF;
        b[40] = hashSuffix[21] & 0xFF;
        b[41] = hashSuffix[22] & 0xFF;
        b[42] = hashUa[21] & 0xFF;
        b[43] = hashUa[22] & 0xFF;

        // 结束时间戳拆成 6 个字节
        b[44] = (int) ((endTime >>> 24) & 0xFF);
        b[45] = (int) ((endTime >>> 16) & 0xFF);
        b[46] = (int) ((endTime >>> 8) & 0xFF);
        b[47] = (int) (endTime & 0xFF);
        b[48] = b[8];
        b[49] = (int) ((endTime >>> 32) & 0xFF);
        b[50] = (int) ((endTime >>> 40) & 0xFF);

        // pageId / aid
        b[51] = pageId;
        b[52] = (pageId >>> 24) & 0xFF;
        b[53] = (pageId >>> 16) & 0xFF;
        b[54] = (pageId >>> 8) & 0xFF;
        b[55] = pageId & 0xFF;
        b[56] = aid;
        b[57] = aid & 0xFF;
        b[58] = (aid >>> 8) & 0xFF;
        b[59] = (aid >>> 16) & 0xFF;
        b[60] = (aid >>> 24) & 0xFF;

        // 环境指纹：Python 侧取的是每个字符的码点，这里同样取码点
        int[] envChars = codePoints(windowEnv);
        b[64] = envChars.length;
        b[65] = envChars.length & 0xFF;
        b[66] = (envChars.length >>> 8) & 0xFF;

        b[69] = 0;
        b[70] = b[69] & 0xFF;
        b[71] = (b[69] >>> 8) & 0xFF;

        // XOR 校验位
        b[72] = b[18] ^ b[20] ^ b[26] ^ b[30] ^ b[38] ^ b[40] ^ b[42] ^ b[21]
                ^ b[27] ^ b[31] ^ b[35] ^ b[39] ^ b[41] ^ b[43] ^ b[22]
                ^ b[28] ^ b[32] ^ b[36] ^ b[23] ^ b[29] ^ b[33] ^ b[37]
                ^ b[44] ^ b[45] ^ b[46] ^ b[47] ^ b[48] ^ b[49] ^ b[50]
                ^ b[24] ^ b[25] ^ b[52] ^ b[53] ^ b[54] ^ b[55] ^ b[57]
                ^ b[58] ^ b[59] ^ b[60] ^ b[65] ^ b[66] ^ b[70] ^ b[71];

        int[] bb = new int[44];
        bb[0] = b[18]; bb[1] = b[20]; bb[2] = b[52]; bb[3] = b[26]; bb[4] = b[30];
        bb[5] = b[34]; bb[6] = b[58]; bb[7] = b[38];
        bb[8] = b[40]; bb[9] = b[53]; bb[10] = b[42]; bb[11] = b[21]; bb[12] = b[27];
        bb[13] = b[54]; bb[14] = b[55]; bb[15] = b[31];
        bb[16] = b[35]; bb[17] = b[57]; bb[18] = b[39]; bb[19] = b[41]; bb[20] = b[43];
        bb[21] = b[22]; bb[22] = b[28]; bb[23] = b[32];
        bb[24] = b[60]; bb[25] = b[36]; bb[26] = b[23]; bb[27] = b[29]; bb[28] = b[33];
        bb[29] = b[37]; bb[30] = b[44]; bb[31] = b[45];
        bb[32] = b[59]; bb[33] = b[46]; bb[34] = b[47]; bb[35] = b[48]; bb[36] = b[49];
        bb[37] = b[50]; bb[38] = b[24]; bb[39] = b[25];
        bb[40] = b[65]; bb[41] = b[66]; bb[42] = b[70]; bb[43] = b[71];

        byte[] core = new byte[bb.length + envChars.length + 1];
        int pos = 0;
        for (int i = 0; i < bb.length; i++) {
            core[pos++] = (byte) bb[i];
        }
        for (int i = 0; i < envChars.length; i++) {
            core[pos++] = (byte) envChars[i];
        }
        core[pos] = (byte) b[72];

        // RC4(key = 0x79)
        byte[] rc4Out = rc4(new byte[]{121}, core);

        // 12 字节随机前缀
        byte[] prefix = new byte[12];
        for (int round = 0; round < 3; round++) {
            int randVal = rnd.randint(0, 10000);
            int opt0 = rnd.choice31();
            int opt1 = rnd.choice045();
            int base = round * 4;
            prefix[base] = (byte) ((randVal & 255 & 170) | (opt0 & 85));
            prefix[base + 1] = (byte) ((randVal & 255 & 85) | (opt0 & 170));
            prefix[base + 2] = (byte) (((randVal >> 8) & 255 & 170) | (opt1 & 85));
            prefix[base + 3] = (byte) (((randVal >> 8) & 255 & 85) | (opt1 & 170));
        }

        // Python 侧是 latin-1 的 str 拼接后再 latin-1 编码，字节完全等价
        byte[] finalBytes = new byte[prefix.length + rc4Out.length];
        System.arraycopy(prefix, 0, finalBytes, 0, prefix.length);
        System.arraycopy(rc4Out, 0, finalBytes, prefix.length, rc4Out.length);

        return rawEncode(finalBytes, SHIFT_S4);
    }

    // ==========================================================
    // SM3 (GB/T 32905-2016)
    // ==========================================================

    private static final int[] SM3_IV = {
            0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600,
            0xa96f30bc, 0x163138aa, 0xe38dee4d, 0xb0fb0e4e
    };
    private static final int SM3_T0 = 0x79cc4519;
    private static final int SM3_T1 = 0x7a879d8a;

    /** SM3 摘要，输出 32 字节。 */
    public static byte[] sm3(byte[] data) {
        long bitLen = (long) data.length * 8L;
        int zeros = (56 - ((data.length + 1) % 64) + 64) % 64;
        int total = data.length + 1 + zeros + 8;

        byte[] msg = new byte[total];
        System.arraycopy(data, 0, msg, 0, data.length);
        msg[data.length] = (byte) 0x80;
        for (int i = 0; i < 8; i++) {
            msg[total - 1 - i] = (byte) (bitLen >>> (8 * i));
        }

        int[] reg = new int[8];
        System.arraycopy(SM3_IV, 0, reg, 0, 8);
        for (int off = 0; off < total; off += 64) {
            compress(reg, msg, off);
        }

        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[4 * i] = (byte) (reg[i] >>> 24);
            out[4 * i + 1] = (byte) (reg[i] >>> 16);
            out[4 * i + 2] = (byte) (reg[i] >>> 8);
            out[4 * i + 3] = (byte) reg[i];
        }
        return out;
    }

    private static void compress(int[] reg, byte[] block, int off) {
        int[] w = new int[68];
        int[] w1 = new int[64];
        for (int i = 0; i < 16; i++) {
            int p = off + i * 4;
            w[i] = ((block[p] & 0xFF) << 24) | ((block[p + 1] & 0xFF) << 16)
                    | ((block[p + 2] & 0xFF) << 8) | (block[p + 3] & 0xFF);
        }
        for (int j = 16; j < 68; j++) {
            int p = p1(w[j - 16] ^ w[j - 9] ^ rotl(w[j - 3], 15));
            w[j] = p ^ rotl(w[j - 13], 7) ^ w[j - 6];
        }
        for (int j = 0; j < 64; j++) {
            w1[j] = w[j] ^ w[j + 4];
        }

        int a = reg[0], b = reg[1], c = reg[2], d = reg[3];
        int e = reg[4], f = reg[5], g = reg[6], h = reg[7];
        for (int j = 0; j < 64; j++) {
            int t = (j <= 15) ? SM3_T0 : SM3_T1;
            int ss1 = rotl((rotl(a, 12) + e + rotl(t, j)) & 0xFFFFFFFF, 7);
            int ss2 = ss1 ^ rotl(a, 12);
            int ff = (j <= 15) ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c));
            int gg = (j <= 15) ? (e ^ f ^ g) : ((e & f) | ((~e) & g));
            int tt1 = (ff + d + ss2 + w1[j]) & 0xFFFFFFFF;
            int tt2 = (gg + h + ss1 + w[j]) & 0xFFFFFFFF;
            d = c;
            c = rotl(b, 9);
            b = a;
            a = tt1;
            h = g;
            g = rotl(f, 19);
            f = e;
            e = p0(tt2);
        }

        reg[0] ^= a;
        reg[1] ^= b;
        reg[2] ^= c;
        reg[3] ^= d;
        reg[4] ^= e;
        reg[5] ^= f;
        reg[6] ^= g;
        reg[7] ^= h;
    }

    private static int rotl(int x, int n) {
        n = n % 32;
        return ((x << n) | (x >>> (32 - n))) & 0xFFFFFFFF;
    }

    private static int p0(int x) {
        return x ^ rotl(x, 9) ^ rotl(x, 17);
    }

    private static int p1(int x) {
        return x ^ rotl(x, 15) ^ rotl(x, 23);
    }

    // ==========================================================
    // RC4
    // ==========================================================

    /** RC4 流加密（对称）。 */
    public static byte[] rc4(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) {
            s[i] = i;
        }
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xFF)) % 256;
            int t = s[i];
            s[i] = s[j];
            s[j] = t;
        }
        byte[] out = new byte[data.length];
        int i2 = 0;
        int j2 = 0;
        for (int k = 0; k < data.length; k++) {
            i2 = (i2 + 1) % 256;
            j2 = (j2 + s[i2]) % 256;
            int t = s[i2];
            s[i2] = s[j2];
            s[j2] = t;
            out[k] = (byte) (data[k] ^ s[(s[i2] + s[j2]) % 256]);
        }
        return out;
    }

    // ==========================================================
    // 变体 base64（无 padding，每 3 字节出 4 字符）
    // ==========================================================

    /** 变体 base64 编码。 */
    public static String rawEncode(byte[] data, String table) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int n1 = data[i] & 0xFF;
            int n2 = (i + 1 < data.length) ? (data[i + 1] & 0xFF) : 0;
            int n3 = (i + 2 < data.length) ? (data[i + 2] & 0xFF) : 0;
            int encoded = (n1 << 16) | (n2 << 8) | n3;
            sb.append(table.charAt((encoded >>> 18) & 0x3F));
            sb.append(table.charAt((encoded >>> 12) & 0x3F));
            sb.append(table.charAt((encoded >>> 6) & 0x3F));
            sb.append(table.charAt(encoded & 0x3F));
        }
        return sb.toString();
    }

    // ==========================================================
    // 百分号编码（复刻 Python urllib.parse.quote）
    // ==========================================================

    /**
     * Python urllib.parse.quote(s, safe="") 的等价实现：
     * 永远保留 A-Z a-z 0-9 _ . - ~，其余（含空格、非 ASCII）按 UTF-8 百分号编码。
     */
    public static String percentEncodeStrict(String s) {
        return percentEncode(s, false);
    }

    /**
     * Python urllib.parse.quote(s, safe="*-._") 的等价实现：
     * 在永远保留的字符之外额外保留 "*"（"~" 本来就在永远保留集合里）。
     */
    public static String percentEncodeParam(String s) {
        return percentEncode(s, true);
    }

    private static String percentEncode(String s, boolean keepStar) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(raw.length * 3);
        for (int i = 0; i < raw.length; i++) {
            int c = raw[i] & 0xFF;
            if (isAlwaysSafe(c) || (keepStar && c == '*')) {
                sb.append((char) c);
            } else {
                sb.append('%');
                sb.append(hexUpper(c >>> 4));
                sb.append(hexUpper(c & 0x0F));
            }
        }
        return sb.toString();
    }

    private static boolean isAlwaysSafe(int c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-' || c == '~';
    }

    private static char hexUpper(int v) {
        return "0123456789ABCDEF".charAt(v & 0x0F);
    }

    /**
     * Python 参考里的 _sm3_sum_str：先百分号编码，再按 latin-1 取字节，然后 SM3。
     * 编码结果本身是纯 ASCII，所以 latin-1 与 ASCII 取字节结果相同。
     */
    public static byte[] sm3SumStr(String s) {
        String encoded = percentEncodeStrict(s);
        return sm3(encoded.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ==========================================================
    // 工具
    // ==========================================================

    private static int[] codePoints(String s) {
        int count = s.codePointCount(0, s.length());
        int[] out = new int[count];
        int idx = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (cp > 0xFF) {
                throw new IllegalArgumentException(
                        "windowEnv 必须只含 ASCII 字符（Python 参考实现同样只接受 0..255 的字节）");
            }
            out[idx++] = cp;
            i += Character.charCount(cp);
        }
        return out;
    }

    /** 随机源：既能用注入的固定序列做对拍，也能用真实随机做生产。 */
    private static final class RandomSource {
        private final int[] plan;
        private int idx = 0;
        private final java.util.Random rnd = new java.util.Random();

        RandomSource(int[] plan) {
            this.plan = plan;
        }

        int randint(int lo, int hi) {
            if (plan != null) {
                return take();
            }
            return lo + rnd.nextInt(hi - lo + 1);
        }

        int choice31() {
            if (plan != null) {
                return take();
            }
            return rnd.nextBoolean() ? 3 : 1;
        }

        int choice045() {
            if (plan != null) {
                return take();
            }
            int[] opts = {0, 5, 45};
            return opts[rnd.nextInt(opts.length)];
        }

        private int take() {
            if (plan == null) {
                throw new IllegalStateException("no plan");
            }
            if (idx >= plan.length) {
                throw new IllegalStateException("random plan exhausted");
            }
            return plan[idx++];
        }
    }
}
