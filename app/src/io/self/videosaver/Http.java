package io.self.videosaver;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** 极简 HTTP 工具：只做 GET/POST + 手动跟随重定向 + 收 Set-Cookie。 */
public final class Http {

    /** moov 在文件尾时，从尾部补读的字节数。 */
    private static final int TAIL_BYTES = 512 * 1024;

    /** moov 整段最多取这么大；实测抖音一条 73MB 的视频 moov 约 518KB。 */
    private static final int MOOV_MAX = 4 * 1024 * 1024;

    /** Bitmap 像素预算：解码后不超过这个像素数（4M px ≈ 16MB ARGB_8888），防止大图整张解码把内存打爆。 */
    private static final long MAX_PIXELS = 4L * 1024 * 1024;

    public static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; PLQ110) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    public static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private Http() {}

    /** 跟随重定向后的最终 URL（HEAD 逐跳）。返回最后一跳 URL；失败返回原 URL。 */
    public static String resolveRedirects(String url, Map<String, String> headers, int maxHops) {
        String cur = url;
        for (int i = 0; i < maxHops; i++) {
            HttpURLConnection c = null;
            try {
                c = open(cur, "HEAD", headers);
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && loc != null) {
                    cur = absolutize(cur, loc);
                    continue;
                }
                return cur;
            } catch (IOException e) {
                return cur;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return cur;
    }

    /** 单跳取 Location，取不到返回 null。 */
    public static String locationOf(String url, Map<String, String> headers) {
        HttpURLConnection c = null;
        try {
            c = open(url, "HEAD", headers);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) return c.getHeaderField("Location");
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * GET 版单跳取 Location。坑（2026-12-05 小红书实测）：xhslink 短链对 HEAD 回 404、
     * 只对 GET 给 30x+Location——这类短链服务必须用 GET 探跳转。
     */
    public static String locationOfViaGet(String url, Map<String, String> headers) {
        HttpURLConnection c = null;
        try {
            c = open(url, "GET", headers, false);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) return c.getHeaderField("Location");
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** GET 版逐跳跟重定向（同上，给只认 GET 的短链/网关用）。返回最终 URL；失败返回已到达的地址。 */
    public static String resolveRedirectsViaGet(String url, Map<String, String> headers, int maxHops) {
        String cur = url;
        for (int i = 0; i < maxHops; i++) {
            HttpURLConnection c = null;
            try {
                c = open(cur, "GET", headers, false);
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && loc != null) {
                    cur = absolutize(cur, loc);
                    continue;
                }
                return cur;
            } catch (IOException e) {
                return cur;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return cur;
    }

    public static String get(String url, Map<String, String> headers, boolean followRedirects) throws IOException {
        return body(open(url, "GET", headers, followRedirects));
    }

    /** 二进制下载到文件（用于先落盘视频再提取音轨）。返回写入字节数。 */
    /** 下载进度回调；total<=0 表示服务端未给 Content-Length，此时 percent=-1（改用已下载字节数显示）。 */
    public interface ProgressCallback {
        void onProgress(int percent, long done, long total);
    }

    public static long downloadToFile(String url, Map<String, String> headers, File dest) throws IOException {
        return downloadToFile(url, headers, dest, null);
    }

    /**
     * 单连接流式下载 + Range 断点续传 + 失败抖动重试。回调发生在下载线程，调用方需自行切回 UI 线程。
     *
     * 弱网优化的关键是"少传字节"：连接断了从已落盘偏移继续，绝不删文件从头重下。
     * 没有 HEAD/测速预探测 —— 那两段没有进度回调，在慢网会让 UI 长时间停在 0%。
     * gzip 或服务端忽略 Range（回 200）时退回从头覆盖，进度仍按 Content-Length 正常上报。
     */
    public static long downloadToFile(String url, Map<String, String> headers, File dest,
                                      ProgressCallback cb) throws IOException {
        IOException last = null;
        long committed = dest.exists() ? dest.length() : 0;
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection c = null;
            InputStream in = null;
            OutputStream os = null;
            boolean offsetReset = false;   // 416 已把偏移清零，catch 里不能再用磁盘旧长度覆盖回去
            try {
                Map<String, String> h = new HashMap<String, String>();
                if (headers != null) h.putAll(headers);
                if (committed > 0) h.put("Range", "bytes=" + committed + "-");
                // 下载用长超时：大文件传输间隔可能远超解析短请求的 8 秒
                c = open(url, "GET", h, true, 10000, 20000);
                int code = c.getResponseCode();
                if (code == 416) {           // 偏移越界（文件已完整）：从头重来
                    committed = 0;
                    offsetReset = true;
                    throw new IOException("HTTP 416 Range 越界");
                }
                if (code >= 400) throw new IOException("HTTP " + code);
                boolean partial = (code == 206);
                in = c.getInputStream();
                String enc = c.getContentEncoding();
                boolean gz = enc != null && enc.toLowerCase().contains("gzip");
                if (gz) in = new GZIPInputStream(in);
                long len = c.getHeaderFieldLong("Content-Length", -1);
                long offset = (partial && !gz) ? committed : 0;
                long total = gz ? -1 : (partial && len > 0 ? offset + len : len);
                os = new java.io.FileOutputStream(dest, offset > 0);
                byte[] buf = new byte[16384];
                long done = offset;
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    done += n;
                    if (cb != null) {
                        int pct = total > 0 ? (int) (done * 100 / total) : -1;
                        if (pct > 100) pct = 100;
                        cb.onProgress(pct, done, total);
                    }
                }
                os.flush();
                return done;
            } catch (IOException e) {
                last = e;
                // 416 已经把偏移清零了：这里若再按磁盘长度回填，等于没重置 → 下次还是同一个 Range 又 416
                if (!offsetReset) committed = dest.exists() ? dest.length() : 0;
                if (attempt < 2) {
                    // 抖动退避：避免弱网下重试撞在同一拥塞时刻
                    try { Thread.sleep(300 + (long) (Math.random() * 500) + attempt * 700); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
                }
            } finally {
                try { if (in != null) in.close(); } catch (IOException ignored) {}
                try { if (os != null) os.close(); } catch (IOException ignored) {}
                if (c != null) c.disconnect();
            }
        }
        throw last != null ? last : new IOException("下载失败");
    }

    /**
     * Range 取视频头部字节，用于解析 mp4 moov 里的真实分辨率。
     * 服务器忽略 Range（回 200）时只读前 maxBytes 就断开，不会把整个文件拉完。
     */
    public static byte[] fetchHead(String url, Map<String, String> headers, int maxBytes) throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        if (headers != null) h.putAll(headers);
        h.put("Range", "bytes=0-" + (maxBytes - 1));
        HttpURLConnection c = open(url, "GET", h, true);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " 无响应体");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                bos.write(buf, 0, n);
                total += n;
            }
            return bos.toByteArray();
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

/**
     * 从 mp4 头部字节里取真实编码分辨率，返回 "宽x高"；解析不到返回 null。
     * 只读 stsd 里的 avc1/hvc1/av01（编码盒）；tkhd 是显示尺寸，B站会写成 404x720 这种错值，不能用。
     */
    public static String mp4Size(byte[] b) {
        int[] wh = mp4Wh(b);
        return wh == null ? null : wh[0] + "x" + wh[1];
    }

    /** 从 mp4 头里找编码盒并读宽高；找不到返回 null。 */
    private static int[] mp4Wh(byte[] b) {
        if (b == null) return null;
        // ftyp 兼容列表里第一个 "avc1" 不是 box，需跳过；找到多个时取宽高都合理的
        // i 从 4 起：下面要回读 b[i-4] 取 box size，i<4 会读到负下标越界
        for (int i = 4; i + 36 <= b.length; i++) {
            boolean codec = (b[i] == 'a' && b[i + 1] == 'v' && b[i + 2] == 'c' && b[i + 3] == '1')
                    || (b[i] == 'h' && b[i + 1] == 'e' && b[i + 2] == 'v' && b[i + 3] == '1')
                    || (b[i] == 'h' && b[i + 1] == 'v' && b[i + 2] == 'c' && b[i + 3] == '1')
                    || (b[i] == 'a' && b[i + 1] == 'v' && b[i + 2] == '0' && b[i + 3] == '1');
            if (!codec) continue;
            int boxSize = ((b[i - 4] & 0xff) << 24) | ((b[i - 3] & 0xff) << 16)
                    | ((b[i - 2] & 0xff) << 8) | (b[i - 1] & 0xff);
            if (boxSize < 80 || boxSize > 4096) continue;
            int W = ((b[i + 28] & 0xff) << 8) | (b[i + 29] & 0xff);
            int H = ((b[i + 30] & 0xff) << 8) | (b[i + 31] & 0xff);
            if (W >= 320 && W <= 7680 && H >= 240 && H <= 4320) return new int[]{W, H};
        }
        return null;
    }

    /** 视频档位探测结果。 */
    public static final class VideoInfo {
        public int width, height;   // 0 = 没解析出来
        public long bytes;          // 文件总字节，0 = 未知
        public String codec;         // avc1 / hvc1 / av01
    }

    /**
     * 探测视频档位：一次 Range 请求同时拿到 mp4 头（读宽高/codec）和文件总大小。
     * 用来比较同一视频不同画质参数下哪个档位更清晰（抖音 play 接口默认只给 720p 档）。
     * headBytes 要够大：avc1 盒可能在 8KB 之后（实测 720p 档在 offset 9009）。
     */
    public static VideoInfo probeVideo(String url, Map<String, String> headers, int headBytes)
            throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        if (headers != null) h.putAll(headers);
        h.put("Range", "bytes=0-" + (headBytes - 1));
        HttpURLConnection c = open(url, "GET", h, true);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " 无响应体");
            VideoInfo vi = new VideoInfo();
            String cr = c.getHeaderField("Content-Range");
            if (cr != null && cr.contains("/")) {
                try {
                    vi.bytes = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
                } catch (NumberFormatException ignored) {}
            }
            if (vi.bytes <= 0) vi.bytes = c.getHeaderFieldLong("Content-Length", 0);
            byte[] buf = new byte[16384];
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            int total = 0, n;
            while (total < headBytes
                    && (n = in.read(buf, 0, Math.min(buf.length, headBytes - total))) > 0) {
                bos.write(buf, 0, n);
                total += n;
            }
            byte[] head = bos.toByteArray();
            int[] wh = mp4Wh(head);
            if (wh == null) wh = moovWh(url, headers, head, vi.bytes);
            if (wh != null) { vi.width = wh[0]; vi.height = wh[1]; }
            vi.codec = codecOf(head);
            if (vi.width == 0 && vi.bytes > headBytes) {
                // moov 在文件尾的视频：头部找不到，改读尾部再解析一次
                long start = Math.max(0L, vi.bytes - TAIL_BYTES);
                try {
                    byte[] tail = fetchRange(url, headers, start, vi.bytes - 1, TAIL_BYTES);
                    int[] tw = mp4Wh(tail);
                    if (tw != null) { vi.width = tw[0]; vi.height = tw[1]; }
                    if (vi.codec == null) vi.codec = codecOf(tail);
                } catch (IOException ignored) {}
            }
            return vi;
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

    /**
     * 头 64KB 里只有音频轨的 stsd 时（moov 有几百 KB，视频轨排在其后），
     * 按 moov 盒声明的长度整段取回来再解析。
     */
    private static int[] moovWh(String url, Map<String, String> headers, byte[] head, long total) {
        if (head == null || total <= 0) return null;
        int p = 0;
        while (p + 8 <= head.length) {
            long size = ((head[p] & 0xffL) << 24) | ((head[p + 1] & 0xffL) << 16)
                    | ((head[p + 2] & 0xffL) << 8) | (head[p + 3] & 0xffL);
            String type = new String(head, p + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if ("moov".equals(type)) {
                if (size < 16 || p + size <= head.length) return null;   // 头里就是完整 moov，问题不在这
                long end = Math.min(total - 1, p + size - 1);
                try {
                    return mp4Wh(fetchRange(url, headers, p, end, MOOV_MAX));
                } catch (IOException e) {
                    return null;
                }
            }
            if (size < 8) return null;
            p += (int) size;
        }
        return null;
    }

    /** 取指定区间字节，用于 moov 不在 64KB 头里的视频。 */
    private static byte[] fetchRange(String url, Map<String, String> headers, long start, long end, int maxBytes)
            throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        if (headers != null) h.putAll(headers);
        h.put("Range", "bytes=" + start + "-" + end);
        HttpURLConnection c = open(url, "GET", h, true);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " 无响应体");
            long want = Math.min(end - start + 1, maxBytes);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while (total < want && (n = in.read(buf, 0, (int) Math.min(buf.length, want - total))) > 0) {
                bos.write(buf, 0, n);
                total += n;
            }
            return bos.toByteArray();
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

    /** 取 mp4 头里的编码盒名（avc1/hvc1/av01）；找不到返回 null。 */
    private static String codecOf(byte[] b) {
        if (b == null) return null;
        for (int i = 4; i + 4 <= b.length; i++) {
            String s = new String(b, i, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if ("avc1".equals(s) || "hvc1".equals(s) || "hvc2".equals(s) || "av01".equals(s)) {
                int boxSize = ((b[i - 4] & 0xff) << 24) | ((b[i - 3] & 0xff) << 16)
                        | ((b[i - 2] & 0xff) << 8) | (b[i - 1] & 0xff);
                if (boxSize >= 80 && boxSize <= 4096) return s;
            }
        }
        return null;
    }

    /** 下载并解码图片为 Bitmap。reqSize>0 时按目标边长缩放（缩略图省内存），0 表示原图。 */
    public static android.graphics.Bitmap fetchBitmap(String url, Map<String, String> headers, int reqSize) throws IOException {
        HttpURLConnection c = open(url, "GET", headers, true);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " 无响应体");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 12 * 1024 * 1024) throw new IOException("图片超过 12MB");
                bos.write(buf, 0, n);
            }
            byte[] data = bos.toByteArray();
            // 先只解头部拿原始尺寸，再决定采样率：
            //  reqSize>0（缩略图）按目标边长缩；reqSize==0（全屏预览）也必须有像素预算，
            //  否则原图整张解码（抖音图集 1080x1440 起单张就 6MB+），连翻多张内存压力大。
            android.graphics.BitmapFactory.Options b = new android.graphics.BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, b);
            int sample = 1;
            if (reqSize > 0) {
                int side = Math.max(b.outWidth, b.outHeight);
                if (side > reqSize) sample = Math.max(1, side / reqSize);
            }
            long px = (long) b.outWidth * (long) b.outHeight;
            while (px > 0 && px / ((long) sample * sample) > MAX_PIXELS) sample *= 2;
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = sample;
            return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

    public static String post(String url, String jsonBody, Map<String, String> headers) throws IOException {
        HttpURLConnection c = open(url, "POST", headers, true);
        c.setDoOutput(true);
        OutputStream os = null;
        try {
            os = c.getOutputStream();
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        } finally {
            if (os != null) os.close();
        }
        return body(c);
    }

    /** 返回响应头里的全部 Set-Cookie 值。 */
    public static String postCaptureCookie(String url, String jsonBody, Map<String, String> headers,
                                           StringBuilder cookieOut) throws IOException {
        HttpURLConnection c = open(url, "POST", headers, true);
        c.setDoOutput(true);
        OutputStream os = null;
        try {
            os = c.getOutputStream();
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        } finally {
            if (os != null) os.close();
        }
        Map<String, List<String>> hf = c.getHeaderFields();
        if (hf != null) {
            for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie") && e.getValue() != null) {
                    for (String v : e.getValue()) cookieOut.append(v).append("\n");
                }
            }
        }
        return body(c);
    }

    /** GET 版：既返回正文，也把响应头里的 Set-Cookie 收进 cookieOut（换行分隔）。 */
    public static String getCaptureCookie(String url, Map<String, String> headers,
                                           StringBuilder cookieOut) throws IOException {
        HttpURLConnection c = open(url, "GET", headers, true);
        Map<String, List<String>> hf = c.getHeaderFields();
        if (hf != null && cookieOut != null) {
            for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie") && e.getValue() != null) {
                    for (String v : e.getValue()) cookieOut.append(v).append("\n");
                }
            }
        }
        return body(c);
    }

    private static String body(HttpURLConnection c) throws IOException {
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            String enc = c.getContentEncoding();
            if (enc != null && enc.toLowerCase().contains("gzip")) in = new GZIPInputStream(in);
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

    /** 解析类短请求的超时：页面/接口都是小报文，连不上就该快速失败，别让用户干等 30 秒。 */
    private static final int PARSE_CONNECT_MS = 5000;
    private static final int PARSE_READ_MS = 8000;

    private static HttpURLConnection open(String url, String method, Map<String, String> headers,
                                          boolean followRedirects) throws IOException {
        return open(url, method, headers, followRedirects, PARSE_CONNECT_MS, PARSE_READ_MS);
    }

    private static HttpURLConnection open(String url, String method, Map<String, String> headers,
                                          boolean followRedirects, int connectMs, int readMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(followRedirects);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getValue() != null) c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        return c;
    }

    private static HttpURLConnection open(String url, String method, Map<String, String> headers) throws IOException {
        return open(url, method, headers, false);
    }

    private static String absolutize(String base, String loc) {
        if (loc.startsWith("http://") || loc.startsWith("https://")) return loc;
        try {
            return new URL(new URL(base), loc).toString();
        } catch (IOException e) {
            return base;
        }
    }

    /** 按实际短边给档位名：多少就标多少，不看接口自称的档位。 */
    public static String tierName(int w, int h) {
        int s = Math.min(w, h);
        if (s >= 2000) return "4K";
        if (s >= 1080) return "1080P";
        if (s >= 720) return "720P";
        if (s >= 540) return "540P";
        if (s >= 360) return "360P";
        return "";
    }

    public static String sizeText(long bytes) {
        if (bytes <= 0) return "";
        if (bytes >= 1048576L) {
            return String.format(java.util.Locale.US, "%.1fM", bytes / 1048576.0);
        }
        return (bytes / 1024L) + "K";
    }

    /** 「视频 1080x1920 2.6M」；宽高未知时只给「视频」。 */
    public static String tierLabel(int w, int h, long bytes) {
        if (w <= 0 || h <= 0) return "视频";
        return "视频 " + w + "x" + h + (bytes > 0 ? " " + sizeText(bytes) : "");
    }
}
