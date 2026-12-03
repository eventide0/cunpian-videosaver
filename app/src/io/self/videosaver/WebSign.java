package io.self.videosaver;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 抖音网页版 x-secsdk-web-signature（ArgusSecurityPlugin 签名）的纯 Java 移植。
 *
 * 算法：signature = md5(f"{uifid}_{timestamp}_{SALT}_{canonical_query}")，
 * 其中 canonical_query 复刻浏览器 URLSearchParams.toString() 的序列化：
 * 只有 * - . _ 以及字母数字和 ~ 不转义，其余（含空格、非 ASCII）按 UTF-8 百分号编码。
 *
 * 与 Python 参考实现 pkg2/websign_yu.py 的行为要点完全一致：
 *   1. query 先按 & 拆分，空段丢弃，每段按第一个 = 拆成 name/value，两边各自百分号解码。
 *   2. 解码后如果还没有 uifid，就追加一个；如果已经有了，绝不追加第二个。
 *   3. timestamp（整秒）总是追加在 uifid 之后（即使 query 里已经有 timestamp，也照样追加）。
 *   4. 被哈希的 query 与线上发送的 query 是同一串字节，签名参数追加在最后。
 */
public final class WebSign {

    /** secsdk VM 字符串表常量（douyin_web 项目，id 34）。 */
    public static final String SALT = "A96D855A08C0A9707F8BEF0D9A527E4E";
    public static final String SIGNATURE_PARAM = "x-secsdk-web-signature";
    public static final String UIFID_PARAM = "uifid";
    public static final String TIMESTAMP_PARAM = "timestamp";

    private WebSign() {
    }

    /** 签名结果。 */
    public static final class Result {
        /** 线上真正要发的 query 串（末尾带 &amp;x-secsdk-web-signature=xxx）。 */
        public final String signedQuery;
        /** 签名值本身（32 位小写十六进制）。 */
        public final String signature;

        Result(String signedQuery, String signature) {
            this.signedQuery = signedQuery;
            this.signature = signature;
        }
    }

    // ==========================================================
    // 对外 API
    // ==========================================================

    /**
     * 签名，timestamp 取当前整秒。
     *
     * @param query 已经拼好的 query 串（不含签名参数）
     * @param uifid UIFID cookie 值
     */
    public static Result sign(String query, String uifid) {
        return sign(query, uifid, System.currentTimeMillis() / 1000L);
    }

    /**
     * 签名，timestamp 由调用方给定（测试对拍用固定值）。
     *
     * @param query            已经拼好的 query 串（不含签名参数）
     * @param uifid            UIFID cookie 值
     * @param timestampSeconds 整秒时间戳
     */
    public static Result sign(String query, String uifid, long timestampSeconds) {
        String stamp = Long.toString(timestampSeconds);
        List<String[]> pairs = parsePairs(query);
        boolean hasUifid = false;
        for (int i = 0; i < pairs.size(); i++) {
            if (UIFID_PARAM.equals(pairs.get(i)[0])) {
                hasUifid = true;
                break;
            }
        }
        if (!hasUifid) {
            pairs.add(new String[]{UIFID_PARAM, uifid});
        }
        pairs.add(new String[]{TIMESTAMP_PARAM, stamp});
        String hashed = encodePairs(pairs);
        String signature = md5Hex(uifid + "_" + stamp + "_" + SALT + "_" + hashed);
        return new Result(hashed + "&" + SIGNATURE_PARAM + "=" + signature, signature);
    }

    /** 只要签名值，不要拼好的 query。 */
    public static String signature(String query, String uifid, long timestampSeconds) {
        return sign(query, uifid, timestampSeconds).signature;
    }

    /**
     * 返回 secsdk 真正参与哈希的那串 query。
     */
    public static String canonicalQuery(String query) {
        return encodePairs(parsePairs(query));
    }

    // ==========================================================
    // query 解析 / 序列化
    // ==========================================================

    /**
     * 拆分 query：按 & 分段，空段丢弃，每段按第一个 = 拆成 name/value，两边各自百分号解码。
     */
    public static List<String[]> parsePairs(String query) {
        List<String[]> out = new ArrayList<String[]>();
        if (query == null) {
            return out;
        }
        String[] parts = query.split("&", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.length() == 0) {
                continue;
            }
            int eq = part.indexOf('=');
            String name;
            String value;
            if (eq < 0) {
                name = part;
                value = "";
            } else {
                name = part.substring(0, eq);
                value = part.substring(eq + 1);
            }
            out.add(new String[]{unquote(name), unquote(value)});
        }
        return out;
    }

    /**
     * 序列化成 URLSearchParams.toString() 的样子：
     * 只有 * - . _ 以及字母数字和 ~ 不转义，其余按 UTF-8 百分号编码（空格是 %20，不是 +）。
     */
    public static String encodePairs(List<String[]> pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            String[] p = pairs.get(i);
            sb.append(ABogus.percentEncodeParam(p[0]));
            sb.append('=');
            sb.append(ABogus.percentEncodeParam(p[1]));
        }
        return sb.toString();
    }

    // ==========================================================
    // 百分号解码（复刻 Python urllib.parse.unquote）
    // ==========================================================

    /**
     * Python urllib.parse.unquote 的等价实现。
     *
     * Python 的做法是：先按 ASCII 段/非 ASCII 段切分，只在 ASCII 段内部做 %XX 解码，
     * 解出来的字节再按 UTF-8 解码（非法序列替换成 U+FFFD）。这里完全照搬，
     * 包括“%XX 组不会跨过非 ASCII 字符”这个细节。
     */
    public static String unquote(String s) {
        if (s == null || s.indexOf('%') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c < 0x80) {
                int j = i;
                while (j < n && s.charAt(j) < 0x80) {
                    j++;
                }
                out.append(decodeAsciiRun(s.substring(i, j)));
                i = j;
            } else {
                int cp = s.codePointAt(i);
                out.appendCodePoint(cp);
                i += Character.charCount(cp);
            }
        }
        return out.toString();
    }

    /** 解码一段纯 ASCII 文本中的 %XX，然后按 UTF-8 解码。 */
    private static String decodeAsciiRun(String run) {
        ByteBuffer buf = ByteBuffer.allocate(run.length());
        int i = 0;
        int n = run.length();
        while (i < n) {
            char c = run.charAt(i);
            if (c == '%' && i + 2 < n && isHex(run.charAt(i + 1)) && isHex(run.charAt(i + 2))) {
                buf.put((byte) ((hexVal(run.charAt(i + 1)) << 4) | hexVal(run.charAt(i + 2))));
                i += 3;
            } else {
                buf.put((byte) c);
                i++;
            }
        }
        byte[] bytes = new byte[buf.position()];
        buf.flip();
        buf.get(bytes);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            // REPLACE 模式下不会走到这里
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return c - 'A' + 10;
    }

    // ==========================================================
    // MD5
    // ==========================================================

    /** MD5 小写十六进制。 */
    public static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }
}
