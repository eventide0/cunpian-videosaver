package io.self.videosaver;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 应用内更新检查。
 *
 * 设计要点：**不申请安装权限**。Android 8.0+ 只要 App 自己发起安装（静默或调起系统安装器），
 * 就必须有 REQUEST_INSTALL_PACKAGES —— 这条是系统级强制、绕不过去。所以这里只负责
 * 「发现新版本 + 给出下载直链」，下载与安装交给浏览器/系统：浏览器本来就有"安装未知应用"
 * 授权，用户零门槛，也不用去 ColorOS 的特殊权限里翻半天。
 *
 * 源按顺序探测，第一个「可用且版本更新」的胜出：
 *  1) PRIMARY_BASE —— 国内对象存储/CDN（留空则跳过；填上即启用、优先级更高）
 *  2) GitHub Releases（国内直连实测可通：首包约 0.9s、390 KB/s）
 */
public final class Update {

    /**
     * 国内主源基址。启用方式：把 APK 放到该目录下，并放一个 version.txt（内容：一行版本号）。
     *  例：https://your-bucket.oss-cn-shanghai.aliyuncs.com/cunpian
     *  该目录需含：version.txt（"0.5.9"）、cunpian-latest.apk
     */
    public static final String PRIMARY_BASE = "";

    private static final String TAG = "CunPian";
    private static final String GITHUB_LATEST =
            "https://api.github.com/repos/eventide0/cunpian-videosaver/releases/latest";

    /** 一次检查的结果。 */
    public static final class Info {
        public String version = "";
        public String notes = "";       // 手写的一句摘要（发布说明第一行）
        public String notesFull = "";   // 完整说明（详情弹层用，已去掉 markdown 符号）
        public String apkUrl = "";
        public long size;
        public String source = "";
    }

    private Update() {}

    private interface Source {
        String name();
        Info fetch() throws Exception;
    }

    /** 检查更新：有新版返回 Info，没有（或都不可达）返回 null。 */
    public static Info check(String installedVersion) {
        for (Source s : sources()) {
            Info info;
            try {
                info = s.fetch();
            } catch (Exception e) {
                Log.i(TAG, "UPDATE src " + s.name() + " fail: " + e);
                continue;
            }
            if (info == null || info.version.isEmpty() || info.apkUrl.isEmpty()) continue;
            info.source = s.name();
            Log.i(TAG, "UPDATE src " + info.source + " v" + info.version + " 本机 v" + installedVersion);
            if (isNewer(info.version, installedVersion)) return info;
        }
        return null;
    }

    private static Source[] sources() {
        if (PRIMARY_BASE.isEmpty()) return new Source[]{github()};
        return new Source[]{primary(), github()};
    }

    // ---------- 国内主源 ----------

    private static Source primary() {
        return new Source() {
            @Override public String name() { return "国内源"; }

            @Override public Info fetch() throws Exception {
                String base = PRIMARY_BASE.endsWith("/")
                        ? PRIMARY_BASE.substring(0, PRIMARY_BASE.length() - 1) : PRIMARY_BASE;
                String[] lines = httpGet(base + "/version.txt", null).trim().split("\n");
                Info info = new Info();
                String v = lines[0].trim();
                info.version = v.startsWith("v") ? v.substring(1) : v;
                if (lines.length > 1) {
                    info.notes = firstLine(lines[1]);
                    info.notesFull = cleanBody(lines[1]);
                }
                info.apkUrl = base + "/cunpian-latest.apk";
                return info;
            }
        };
    }

    // ---------- GitHub Releases ----------

    private static Source github() {
        return new Source() {
            @Override public String name() { return "GitHub"; }

            @Override public Info fetch() throws Exception {
                String body = httpGet(GITHUB_LATEST, "application/vnd.github+json");
                JSONObject o = new JSONObject(body);
                Info info = new Info();
                String tag = o.optString("tag_name", "");
                info.version = tag.startsWith("v") ? tag.substring(1) : tag;
                String releaseBody = o.optString("body", "");
                info.notes = firstLine(releaseBody);
                info.notesFull = cleanBody(releaseBody);
                JSONArray assets = o.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        if (a.optString("name", "").endsWith(".apk")) {
                            info.apkUrl = a.optString("browser_download_url", "");
                            info.size = a.optLong("size", 0);
                            break;
                        }
                    }
                }
                return info;
            }
        };
    }

    /**
 * 更新说明只取**第一行**（发版时手写的那一句人话），并去掉 markdown 符号。
 * 发布页上的完整说明照旧保留在 Release 正文里，网页上还是能看到全部内容。
 * 若第一行只是标题样式（如"存片 v0.5.9"），视为没有说明，返回空串。
 */
    static String firstLine(String body) {
        if (body == null) return "";
        String s = body.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl);
        s = s.replaceAll("^#+\\s*", "")      // 标题
                .replaceAll("^[-*]\\s*", "")    // 列表
                .replaceAll("[*`]", "")          // 强调 / 代码
                .trim();
        if (s.matches("^(存片\\s*)?v?\\d+(\\.\\d+)*$")) return "";   // 纯标题行 → 不当说明
        return s;
    }

    /**
     * 完整说明去掉 markdown 符号（详情弹层直接显示，别让 ## 和 ** 露出来）。
     * 同时丢掉对用户没用的部分：markdown 标题行（本次修复/功能/外观/其它）、与弹层标题重复的版本行、
     * 下载直链、签名方式、依赖与体积这类发布运营信息。只留"改了什么"的条目。
     */
    static String cleanBody(String body) {
        if (body == null) return "";
        String[] ls = body.split("\n");
        StringBuilder sb = new StringBuilder();
        int blank = 0;
        for (String raw : ls) {
            String t = raw.trim();
            if (t.isEmpty()) {
                blank++;
                if (blank > 1) continue;
                sb.append("\n");
                continue;
            }
            blank = 0;
            if (t.matches("^-{3,}$") || t.matches("^={3,}$")) continue;
            // markdown 标题（### 本次修复 / **功能** …）整行去掉，只留内容
            if (t.matches("^#{1,6}\\s+.*") || t.matches("^\\*\\*[^*]+\\*\\*$")) continue;
            String l = t.replaceAll("^#{1,6}\\s*", "")
                    .replaceAll("^[-*+]\\s+", "")
                    .replaceAll("\\*\\*", "")
                    .replaceAll("`", "")
                    .trim();
            if (l.isEmpty()) continue;
            // 发布运营/内部信息，对用户是废话（先匹配再列表符化，否则匹配不到）
            if (l.matches("^(存片\\s*v?\\d[\\d.]*.*|下载[:：].*|备用直链.*|仓库[:：].*|APK\\b.*|.*零第三方依赖.*|.*APK 约.*)$")) continue;
            if (!l.startsWith("· ")) l = "· " + l;
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append("\n");
            sb.append(l);
        }
        return sb.toString().trim();
    }

    // ---------- 版本比较 ----------

    /** a 是否比 b 新（按 . 分段比数字）。 */
    public static boolean isNewer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? num(x[i]) : 0;
            int yi = i < y.length ? num(y[i]) : 0;
            if (xi != yi) return xi > yi;
        }
        return false;
    }

    private static int num(String s) {
        if (s == null) return 0;
        String t = s.trim();
        int i = 0;
        while (i < t.length() && Character.isDigit(t.charAt(i))) i++;
        try {
            return Integer.parseInt(t.substring(0, i));
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------- HTTP ----------

    private static String httpGet(String url, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "CunPian-Update");
            if (accept != null) c.setRequestProperty("Accept", accept);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
