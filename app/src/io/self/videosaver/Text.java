package io.self.videosaver;

/**
 * 输入文本规整。
 *
 * <p>为什么要它：用户粘贴/手打链接时，字符串里可能混进肉眼看不出来的字符 ——
 * 全角点 {@code ．}、中文句号 {@code 。}、全角冒号、零宽空格、不换行空格等。
 * 这些字符在屏幕上和半角字符长得几乎一样，但会让 {@code contains("b23.tv")}
 * 直接判假，最终报「没有匹配的解析器」，用户完全不知道自己哪里错了。
 *
 * <p>所以匹配和解析统一用规整后的文本；展示与历史仍保留原文。
 */
public final class Text {

    private Text() {}

    /** 把「看起来像网址」的全角/不可见字符统一成 ASCII。 */
    public static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);

            // 零宽字符 / 软连字符 / BOM：直接丢掉
            if (cp == 0x200B || cp == 0x200C || cp == 0x200D
                    || cp == 0xFEFF || cp == 0x00AD || cp == 0x2060) {
                continue;
            }
            // 各种「看不见的空格」统一成普通空格
            if (cp == 0x00A0 || cp == 0x3000 || cp == 0x2007 || cp == 0x202F) {
                sb.append(' ');
                continue;
            }
            // 全角 ASCII（！到 ～）→ 半角：．：／＠ 等一次性覆盖
            if (cp >= 0xFF01 && cp <= 0xFF5E) {
                sb.append((char) (cp - 0xFEE0));
                continue;
            }
            // 中文标点里最容易被当成网址字符的几个
            switch (cp) {
                case 0x3002: sb.append('.'); break;   // 。
                case 0x3001: sb.append(','); break;   // 、
                case 0x2018: case 0x2019: sb.append('\''); break;
                case 0x201C: case 0x201D: sb.append('"'); break;
                case 0x2013: case 0x2014: sb.append('-'); break;
                default: sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    /** 把非可见 ASCII 转成 U+XXXX 形式，便于在日志里定位「看不见的字符」。 */
    public static String escapeNonAscii(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c < 0x7F) sb.append(c);
            else sb.append(String.format("\\u%04X", (int) c));
        }
        return sb.toString();
    }
}
