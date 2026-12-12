package io.self.videosaver;

import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小红书解析器（2026-12-05 PC 侧实测，探针 scripts/probe_xhs_page.py）：
 * 短链(xhslink.com|cn)第一跳 Location 就是完整笔记地址（xsec_token 在上面）→
 * 移动 UA 拉详情页 SSR(__INITIAL_STATE__) → noteData.data.noteData →
 * 视频：video.media.stream 各档位全量出（SSR 通常只有 720p）+ consumer.originVideoKey 原画；图文：imageList[].url（!h5_1080jpg JPEG）。
 * 坑：
 *  1. 桌面 UA 会被 302 到登录页，必须用移动 UA；移动 UA 全程 200 直出，不需要 Cookie。
 *  2. __INITIAL_STATE__ 是 JS 对象不是 JSON，混着 undefined，要先替换成 null 再解析。
 *  3. 死笔记/旧 token → 302 到 404-sec（error_code=300031）；无 token → 200 但 data:{} 空注水。
 *     两种都要单独报错，别笼统说"解析失败"。
 *  4. 视频流/图片 CDN（sns-video-v6/sns-webpic-qc.xhscdn.com）裸请求可下，不要 Referer。
 *  5. xsec_source 换了没用（token 绑上下文），别瞎重拼参数，保留分享链接原样最稳。
 *  6. 不碰 /api/sns/web/v1/feed 等要 x-s 签名的接口——与抖音 SSR 路线同一哲学。
 *  7. 视频 SSR 通常只有 720p 一档；更高清的走 consumer.originVideoKey（作者上传原稿，
 *     sns-video-hw|bd.xhscdn.com 裸取可达；moov 在文件尾部，64KB 头探不到宽高，用 mediaV2 自带值）。
 */
public class XhsParser implements Parser {

    /** 笔记 id 是 24 位十六进制（Mongo ObjectId 风格），四种路径形态都认。 */
    private static final Pattern NOTE_IN_URL = Pattern.compile(
            "/(?:explore|discovery/item|search_result|user/profile/[^/?#]+)/([0-9a-fA-F]{24})");
    private static final Pattern INITIAL_STATE =
            Pattern.compile("window\\.__INITIAL_STATE__\\s*=\\s*(\\{.*?\\})\\s*</script>", Pattern.DOTALL);
    /** 页面自身的错误标记：死笔记 302 到 /404/sec 带 300031；风控页另有"当前环境异常"。 */
    private static final Pattern PAGE_ERROR =
            Pattern.compile("当前笔记暂时无法浏览|当前环境异常|请完成验证");
    private static final Pattern REDIRECT_PATH = Pattern.compile("[?&]redirectPath=([^&]+)");

    /** 抖音 avc1 盒可能在 8KB 之后，小红书同样档位结构，探针头取 64KB。 */
    private static final int PROBE_HEAD_BYTES = 64 * 1024;

    /** 原画（consumer.originVideoKey）在 CDN 上的可达主机，按序试（2026-12-06 实测 hw/bd 均 206）。 */
    private static final String[] ORIGIN_HOSTS = {
            "https://sns-video-hw.xhscdn.com", "https://sns-video-bd.xhscdn.com"};

    @Override
    public boolean match(String url) {
        String s = url.toLowerCase(java.util.Locale.ROOT);
        return s.contains("xiaohongshu.com") || s.contains("xhslink.com")
                || s.contains("xhslink.cn");
    }

    @Override
    public ParseResult parse(String rawText) throws Exception {
        String url = DouyinParser.firstUrl(rawText);
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", Http.MOBILE_UA);

        // 1) 笔记地址：原文里直接认得出来就不走跳转（省一次往返）
        String noteUrl = url;
        if (!NOTE_IN_URL.matcher(url).find()) {
            // xhslink 短链：对 HEAD 回 404，只对 GET 给 30x——必须 GET 探跳转（2026-12-05 真机实测）
            String loc = Http.locationOfViaGet(url, h);
            if (loc == null || !NOTE_IN_URL.matcher(loc).find()) {
                // GET 单跳没解出再兜底：跟完全程（可能落到 /404 或登录页），从 redirectPath 参数里抢救
                String fin = Http.resolveRedirectsViaGet(url, h, 5);
                String cand = fin;
                Matcher rp = REDIRECT_PATH.matcher(fin);
                if (rp.find()) {
                    try {
                        String decoded = Uri.decode(rp.group(1));
                        if (NOTE_IN_URL.matcher(decoded).find()) cand = decoded;
                    } catch (Exception ignored) {}
                }
                if (NOTE_IN_URL.matcher(cand).find()) {
                    noteUrl = cand;
                } else if (loc != null && !loc.contains("xiaohongshu.com")) {
                    noteUrl = loc;   // 解不出笔记地址就保留第一跳，让下面的报错带上线索
                }
            } else {
                noteUrl = loc;
            }
        }
        Matcher nm = NOTE_IN_URL.matcher(noteUrl);
        if (!nm.find()) {
            throw new Exception("没找到笔记 id（支持小红书 App 分享文本 / xhslink 短链 / "
                    + "www.xiaohongshu.com 笔记链接）：" + noteUrl);
        }
        String noteId = nm.group(1);
        Log.i("CunPian", "XHS noteId=" + noteId + " url=" + noteUrl);

        // 2) 拉详情页 SSR：原址 → explore → discovery 三形态降级（同一 token，不同路径壳）
        JSONObject note = null;
        String lastHtml = "";
        for (String f : buildForms(noteUrl, noteId)) {
            String html = Http.get(f, h, false);
            lastHtml = html;
            note = extractNote(html);
            if (note != null) break;
            Log.i("CunPian", "XHS form miss: " + f);
        }

        if (note == null) {
            // 3) 错误分类：页面明说笔记不可用 / 链接缺 token / 结构空了
            if (PAGE_ERROR.matcher(lastHtml).find()) {
                throw new Exception("当前笔记暂时无法浏览（可能已删除、仅作者可见或链接太旧）");
            }
            if (paramOf(noteUrl, "xsec_token").isEmpty()) {
                throw new Exception("这条链接缺 xsec_token（小红书 2024 年起凭它放行匿名访问），"
                        + "请用小红书 App 的「分享 → 复制链接」完整文本重试");
            }
            throw new Exception("小红书页面里没有笔记数据（可能已删除、仅登录可见或页面改版）");
        }

        ParseResult r = new ParseResult();
        r.platform = "小红书";
        r.title = note.optString("title", "").trim();
        if (r.title.isEmpty()) {
            // 小红书很多笔记没有独立标题，取正文第一行
            String desc = note.optString("desc", "").trim();
            if (!desc.isEmpty()) {
                for (String line : desc.split("\n")) {
                    if (!line.trim().isEmpty()) { r.title = line.trim(); break; }
                }
            }
        }
        if (r.title.isEmpty()) r.title = "小红书笔记";
        JSONObject user = note.optJSONObject("user");
        if (user != null) {
            r.author = user.optString("nickName", "");
            if (r.author.isEmpty()) r.author = user.optString("nickname", "");
        }

        JSONArray images = note.optJSONArray("imageList");
        if (images != null && images.length() > 0) {
            JSONObject im0 = images.optJSONObject(0);
            if (im0 != null) {
                String cu = im0.optString("url", "");
                if (cu.isEmpty()) cu = im0.optString("urlDefault", "");
                cu = xhsCleanUrl(cu);   // 换 ci 原图（去水印）
                r.cover = cu.isEmpty() ? null : cu;
            }
        }

        // 4) 视频笔记：SSR 各档位全量出（像素升序）+ 原画兜底（用户口径：720 / 1080 / 最高，能出几档出几档）。
        //    2026-12-06 实测（scripts/probe_xhs_tiers|forms_tiers|origin*.py）：三形态 SSR 的 stream
        //    通常只有 720p 一档（MINI_APP 档，h264/h265 同分辨率）；更高清的在 consumer.originVideoKey
        //    ——作者上传的原始文件，sns-video-hw/bd.xhscdn.com/{key} 裸取可达（206/Range，零签名零 Cookie），
        //    分辨率是原稿（实测 2160x3834 / 1080x1920），编码 HEVC 或 H.264，文件可能上百 MB。
        //    原画宽高不探 mp4 头（moov 在文件尾部，64KB 头解析不到），直接用 SSR mediaV2 自带宽高。
        JSONObject video = note.optJSONObject("video");
        boolean gotVideo = false;
        java.util.List<int[]> tierDims = new java.util.ArrayList<>();
        if (video != null) {
            // 小红书视频优先 consumer.originVideoKey（作者上传原画，无平台水印）。
            //   2026-12-08 真机实测同一条笔记：media.stream 720p masterUrl 带「刘俊」昵称+小红书 logo 水印，
            //   originVideoKey 同分辨率(720x1280)却无水印(8.9M vs 2.7M)——旧逻辑按同分辨率去重把原画跳过了、
            //   只留带水印的流。改为：有原画就用原画，拿不到才退回带水印的转码流兜底。
            JSONObject cons = video.optJSONObject("consumer");
            String originKey = cons != null ? cons.optString("originVideoKey", "").trim() : "";
            int ow = 0, oh = 0;
            Object mv = video.opt("mediaV2");
            JSONObject mvObj = mv instanceof JSONObject ? (JSONObject) mv : null;
            if (mvObj == null && mv instanceof String) {
                try { mvObj = new JSONObject((String) mv); } catch (Exception ignored) {}
            }
            JSONObject mvv = mvObj != null ? mvObj.optJSONObject("video") : null;
            if (mvv != null) { ow = mvv.optInt("width", 0); oh = mvv.optInt("height", 0); }
            if (!originKey.isEmpty() && originKey.contains("/")) {
                for (String host : ORIGIN_HOSTS) {
                    String u = host + "/" + originKey;
                    Http.VideoInfo vi = null;
                    try { vi = Http.probeVideo(u, h, PROBE_HEAD_BYTES); } catch (Exception ignored) {}
                    if (vi == null || vi.bytes <= 0) continue;   // 这台不可达，换下一台
                    int w = ow, hh = oh;
                    if (vi.width > 0) { w = vi.width; hh = vi.height; }
                    // 原画 moov 常在文件尾，64KB 头探不到宽高时只标体积
                    String label = (w > 0 && hh > 0)
                            ? Http.tierLabel(w, hh, vi.bytes) : ("视频 " + Http.sizeText(vi.bytes));
                    Log.i("CunPian", "XHS TIER origin=" + label + " bytes=" + vi.bytes + " codec=" + vi.codec);
                    r.items.add(new Parser.MediaItem(label, u, "video", "mp4", null));
                    gotVideo = true;
                    break;   // 有原画即用，不再摆带水印的转码流
                }
            }

            // 无可用原画才退回 media.stream 转码流（小红书这档带平台水印，仅作兜底）
            if (!gotVideo) {
                JSONObject media = video.optJSONObject("media");
                JSONObject stream = media != null ? media.optJSONObject("stream") : null;
                JSONArray arr = stream != null ? stream.optJSONArray("h264") : null;
                if (arr == null || arr.length() == 0) {
                    arr = stream != null ? stream.optJSONArray("h265") : null;   // h265 只做兜底（档位同分辨率）
                }
                if (arr != null && arr.length() > 0) {
                    // 收集带直链的档位，按像素从小到大插排；同分辨率只出第一条
                    java.util.List<JSONObject> tiers = new java.util.ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject e = arr.optJSONObject(i);
                        if (e == null) continue;
                        String u = https(e.optString("masterUrl", ""));
                        if (u.isEmpty()) {
                            JSONArray bak = e.optJSONArray("backupUrls");
                            if (bak != null && bak.length() > 0) u = https(bak.optString(0, ""));
                        }
                        if (u.isEmpty()) continue;
                        int pos = 0;
                        while (pos < tiers.size()
                                && (long) e.optInt("width", 0) * e.optInt("height", 0)
                                   >= (long) tiers.get(pos).optInt("width", 0) * tiers.get(pos).optInt("height", 0)) {
                            pos++;
                        }
                        tiers.add(pos, e);
                    }
                    for (JSONObject e : tiers) {
                        String vu = https(e.optString("masterUrl", ""));
                        if (vu.isEmpty()) {
                            JSONArray bak = e.optJSONArray("backupUrls");
                            if (bak != null && bak.length() > 0) vu = https(bak.optString(0, ""));
                            if (vu.isEmpty()) continue;
                        }
                        // 档位探测拿真实宽高/大小；探测失败用 SSR 自带宽高兜底
                        int w = e.optInt("width", 0), hh = e.optInt("height", 0);
                        Http.VideoInfo vi = null;
                        try { vi = Http.probeVideo(vu, h, PROBE_HEAD_BYTES); } catch (Exception ignored) {}
                        if (vi != null && vi.width > 0) { w = vi.width; hh = vi.height; }
                        boolean dup = false;
                        for (int[] d : tierDims) if (d[0] == w && d[1] == hh) { dup = true; break; }
                        if (dup) continue;   // 同分辨率不重复摆
                        String label = Http.tierLabel(w, hh, vi == null ? 0 : vi.bytes);
                        Log.i("CunPian", "XHS TIER stream(带水印兜底)=" + label + " bytes=" + (vi == null ? 0 : vi.bytes)
                                + " codec=" + (vi == null ? "-" : vi.codec));
                        r.items.add(new Parser.MediaItem(label, vu, "video", "mp4", null));
                        gotVideo = true;
                        if (w > 0 && hh > 0) tierDims.add(new int[]{w, hh});
                    }
                }
            }
        }

        // 5) 图文笔记：imageList 全量给（!h5_1080jpg JPEG，实测魔数 ffd8）；实况照片尽力带视频。
        //    视频笔记的 imageList[0] 只是海报帧，有视频就不再摆成"图片 1"。
        int liveCount = 0, liveGot = 0;
        if (!gotVideo && images != null) {
            for (int i = 0; i < images.length() && i < 40; i++) {
                JSONObject im = images.optJSONObject(i);
                if (im == null) continue;
                // livePhoto 移动 SSR 是布尔 true，桌面 SSR 是对象——false 不能算实况
                Object lpv = im.opt("livePhoto");
                JSONObject lp = (lpv instanceof JSONObject) ? (JSONObject) lpv : null;
                boolean live = lp != null || Boolean.TRUE.equals(lpv);
                if (live) liveCount++;
                String iu = im.optString("url", "");
                if (iu.isEmpty()) iu = im.optString("urlDefault", "");
                iu = xhsCleanUrl(iu);   // 换 ci 原图（去水印）
                if (!iu.isEmpty()) {
                    r.items.add(new Parser.MediaItem("图片 " + (i + 1), iu, "image", "jpg", null));
                }
                // 实况照片的视频流：桌面 SSR 在 livePhoto.stream，移动 SSR 可能在 image 项的 stream——都试
                JSONObject vsrc = im.optJSONObject("stream");
                if (vsrc == null && lp != null) vsrc = lp.optJSONObject("stream");
                if (vsrc == null && lp != null) vsrc = lp.optJSONObject("video");
                if (vsrc != null) {
                    JSONObject ve = firstStreamEntry(vsrc, "h264");
                    if (ve == null) ve = firstStreamEntry(vsrc, "h265");
                    String vu = ve != null ? https(ve.optString("masterUrl", "")) : "";
                    if (!vu.isEmpty()) {
                        r.items.add(new Parser.MediaItem("实况 " + (liveGot + 1) + " 视频", vu,
                                "video", "mp4", null));
                        liveGot++;
                    }
                }
            }
        }
        if (liveCount > 0 && liveGot == 0) {
            r.note = "这条含实况照片（" + liveCount + " 张）：实况视频小红书没在分享页里给，只能存静态图。";
        }

        if (r.items.isEmpty()) throw new Exception("解析到笔记但没有可下载的媒体（可能页面改版）");
        return r;
    }

    /** 拉页形态：分享链接原样优先（token 绑上下文，别改参数），再补 explore/discovery 两个壳。 */
    private static String[] buildForms(String noteUrl, String noteId) {
        LinkedHashSet<String> forms = new LinkedHashSet<>();
        forms.add(noteUrl);
        String token = paramOf(noteUrl, "xsec_token");
        if (!token.isEmpty()) {
            String suffix = "?xsec_token=" + token;
            String source = paramOf(noteUrl, "xsec_source");
            if (!source.isEmpty()) suffix += "&xsec_source=" + source;
            forms.add("https://www.xiaohongshu.com/explore/" + noteId + suffix);
            forms.add("https://www.xiaohongshu.com/discovery/item/" + noteId + suffix);
        }
        return forms.toArray(new String[0]);
    }

    /** 从 SSR 里抠笔记对象：移动 H5 结构 noteData.data.noteData；桌面结构 noteDetailMap 兜底。 */
    private static JSONObject extractNote(String html) {
        Matcher m = INITIAL_STATE.matcher(html);
        if (!m.find()) return null;
        String raw = m.group(1)
                .replaceAll("\\bundefined\\b", "null")
                .replaceAll("\\bNaN\\b", "null")
                .replaceAll("\\bInfinity\\b", "null");
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject nd = root.optJSONObject("noteData");
            JSONObject data = nd != null ? nd.optJSONObject("data") : null;
            JSONObject note = data != null ? data.optJSONObject("noteData") : null;
            if (note != null && !note.optString("noteId", "").isEmpty()) return note;
            JSONObject ndm = root.optJSONObject("noteDetailMap");
            if (ndm != null) {
                Iterator<String> keys = ndm.keys();
                while (keys.hasNext()) {
                    JSONObject wrap = ndm.optJSONObject(keys.next());
                    JSONObject n = wrap != null ? wrap.optJSONObject("note") : null;
                    if (n != null && !n.optString("noteId", "").isEmpty()) return n;
                }
            }
        } catch (Exception e) {
            Log.i("CunPian", "XHS state parse fail: " + e);
        }
        return null;
    }

    /** stream.{codec}[] 里取第一条带直链的档位项（masterUrl 空了退 backupUrls[0]）。 */
    private static JSONObject firstStreamEntry(JSONObject stream, String codec) {
        JSONArray arr = stream.optJSONArray(codec);
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s == null) continue;
            if (!s.optString("masterUrl", "").isEmpty()) return s;
            JSONArray bak = s.optJSONArray("backupUrls");
            if (bak != null && bak.length() > 0 && !bak.optString(0, "").isEmpty()) return s;
        }
        return null;
    }

    /** webpic 处理档（sns-webpic-qc.xhscdn.com/{日期}/{sign}/[前缀/]imageId!处理档）是服务端处理过的展示图：
     *  会在底部烧进「小红书」白色 Logo 水印，且直链带小时签名限时（过期即 403）。
     *  换 ci.xiaohongshu.com 原图档（永久、无水印）：取路径里 {日期}/{sign}/ 之后、'!' 之前那一段
     *  整体当资源路径——**必须保留 spectrum/ 或 notes_pre_post/ 前缀**，只留裸 id 会 404。
     *  2026-12-08 真机实测：spectrum 图 `ci/{id}`=404、`ci/spectrum/{id}`=200；裸 id 图 `ci/{id}`=200。
     *  ci 裸取默认回 HEIC，必须带 ?imageView2/2/format/jpg 强制 JPEG（App 用 BitmapFactory 解码 + 存 .jpg）。
     *  路径不像 webpic（无 {日期}/{sign}/ 结构）时原样返回，别硬拼成坏链。 */
    private static final Pattern WEBPIC_RES = Pattern.compile("://[^/]+/\\d{10,14}/[0-9a-fA-F]{16,}/([^!]+)");
    private static String xhsCleanUrl(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.contains("ci.xiaohongshu.com")) return https(raw);
        Matcher m = WEBPIC_RES.matcher(raw);
        if (!m.find()) return https(raw);
        String res = m.group(1).trim();
        int cut = res.indexOf('"'); if (cut >= 0) res = res.substring(0, cut);   // 防 JSON 残留截断
        int sp = res.indexOf(' ');  if (sp >= 0) res = res.substring(0, sp);
        if (res.isEmpty()) return https(raw);
        return "https://ci.xiaohongshu.com/" + res + "?imageView2/2/format/jpg";
    }

    /** targetSdk 34 默认禁 cleartext：小红书 CDN 全线支持 https，http:// 一律升级（2026-12-05 实测 200/206）。 */
    private static String https(String u) {
        return (u != null && u.startsWith("http://")) ? "https://" + u.substring(7) : u;
    }

    /** 取 URL 里某个参数原值（保留百分号编码，不解码——token 语义不变）。 */
    private static String paramOf(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) return "";
        Matcher m = Pattern.compile("(?:^|&)" + Pattern.quote(name) + "=([^&]*)")
                .matcher(url.substring(q + 1));
        return m.find() ? m.group(1) : "";
    }
}
