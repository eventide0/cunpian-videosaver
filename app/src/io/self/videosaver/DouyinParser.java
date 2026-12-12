package io.self.videosaver;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抖音解析器：
 * 短链→数字id → ttwid → iesdouyin 分享页 SSR(_ROUTER_DATA) → play_addr.uri → snssdk play 无水印 302。
 * 坑：play 接口必须传 uri 不能传数字 id；分享页必须带 ttwid；UA 用移动 Chrome。
 */
public class DouyinParser implements Parser {

    /**
     * 兼容四种形态：/share/video/{id}、/video/{id}、/share/note/{id}、/share/slides/{id}。
     * 坑（2026-12-03 实测）：抖音把「图文 + 视频剪辑」的作品分享成 /share/slides/{id}/ 这种路径，
     * 之前只认 video|note → 短链跳转后认不出 id，报「没找到视频 id」。
     */
    private static final Pattern ID_IN_URL = Pattern.compile("/(?:share/)?(video|note|slides)/(\\d+)");
    private static final Pattern MODAL_ID = Pattern.compile("[?&]modal_id=(\\d+)");
    private static final Pattern ROUTER_DATA = Pattern.compile("window\\._ROUTER_DATA\\s*=\\s*(\\{.*\\})\\s*</script>");
    private static final Pattern TTWID = Pattern.compile("ttwid=([^;\\s]+)");
    /** 页面/接口自身的错误标记，用于把"风控/改版"和"链接错了"分开报。 */
    private static final Pattern PAGE_ERROR = Pattern.compile("抱歉出错了|页面不存在|视频不存在");

    /** 进程内缓存；解析失败即置空重取（见 parse() 的 attempt 循环）。 */
    private static volatile String sTtwid;

    @Override
    public boolean match(String url) {
        String s = url.toLowerCase(java.util.Locale.ROOT);
        return s.contains("douyin.com") || s.contains("iesdouyin.com");
    }

    @Override
    public ParseResult parse(String rawUrl) throws Exception {
        String url = firstUrl(rawUrl);
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", Http.MOBILE_UA);

        // 1) 先从原文里直接取 id（短链没有 id，才走跳转）
        String kind = null, id = null;
        String resolved = url;                 // 跟到最终地址（分享参数都在这）
        Matcher modal = MODAL_ID.matcher(url);
        if (modal.find()) { kind = "video"; id = modal.group(1); }
        if (id == null) {
            Matcher direct = ID_IN_URL.matcher(url);
            if (direct.find()) { kind = direct.group(1); id = direct.group(2); }
        }
        if (id == null) {
            String pageUrl = Http.resolveRedirects(url, h, 5);
            resolved = pageUrl;
            Matcher m = ID_IN_URL.matcher(pageUrl);
            if (!m.find()) {
                // 用户主页 / 话题页这类根本不是单个作品，直接说清楚，免得他以为 App 坏了
                if (pageUrl.contains("/user/") || pageUrl.contains("/share/user")) {
                    throw new Exception("这是用户主页链接，只支持单个作品的链接（v.douyin.com 短链 / douyin.com/video/数字id / ?modal_id=数字id）");
                }
                throw new Exception("没找到视频 id（支持 v.douyin.com 短链 / douyin.com/video/数字id / ?modal_id=数字id）：" + pageUrl);
            }
            kind = m.group(1);
            id = m.group(2);
        }

        // 2) ttwid + 3) 分享页 SSR；失败一次就丢掉缓存的 ttwid 重来，避免一条死 cookie 拖死整个进程
        //
        // 网页版 detail 接口（图文里夹视频剪辑的作品只有它给视频流）与分享页并行跑，
        // 避免两次往返串行叠加；普通视频作品不触发它（分享页已有完整视频）。
        final String webId = id;
        final boolean webHint = "note".equals(kind) || "slides".equals(kind)
                || resolved.contains("contains_video_type_clip=1")
                || url.contains("contains_video_type_clip=1");
        final JSONArray[] webImgs = new JSONArray[1];
        /** 并行接口被内容策略过滤时留下的原因码（story_25_filter = 限时日常），用于事后说人话。 */
        final String[] webFilter = new String[1];
        Thread webThread = null;
        if (webId != null && webHint) {
            webThread = new Thread(new Runnable() { @Override public void run() {
                try {
                    JSONObject root = DouyinWebApi.detail(webId);
                    JSONObject det = root.optJSONObject("aweme_detail");
                    if (det != null) webImgs[0] = det.optJSONArray("images");
                } catch (DouyinWebApi.FilterException fe) {
                    webFilter[0] = fe.reason;      // 过滤不是网络问题，要留下来报给用户
                } catch (Exception ignored) {
                    // 拿不到就走分享页那条路，不算解析失败
                }
            }});
            webThread.start();
        }
        final boolean webTried = (webThread != null);

        JSONObject item = null;
        String lastErr = null;
        for (int attempt = 0; attempt < 2 && item == null; attempt++) {
            String ttwid = sTtwid;
            if (ttwid == null) ttwid = sTtwid = registerTtwid();
            if (ttwid == null) throw new Exception("ttwid 注册失败（网络不通或注册接口变动）");

            String html = fetchSharePage(kind, id, ttwid);
            item = extractFirstItem(html);
            // 验证码壳说明这个 IP/会话已被风控：换 note 页只会再撞一次壳，白等一个往返。
            boolean captchaShell = PAGE_ERROR.matcher(html).find();
            if (item == null && !captchaShell && !"note".equals(kind)) {
                html = fetchSharePage("note", id, ttwid);   // 视频页拿不到时换图集页兜底
                item = extractFirstItem(html);
            }
            if (item == null) {
                sTtwid = null;                              // 关键：失效即丢弃
                lastErr = captchaShell
                        ? "分享页返回验证码壳（当前网络/IP 被抖音风控，换网络再试）"
                        : "分享页里没有视频数据（页面结构可能改版）";
                if (captchaShell) break;                     // 验证码壳重试也是壳，别再来一轮
            }
        }

        // 并行的网页版请求收尾。detail 本身已经带短超时（5s/8s），这里只需兜住线程调度，
        // 等太久没有意义：拿不到就是拿不到，用户不该为一个兜底请求多等 8 秒。
        if (webThread != null) {
            try { webThread.join(2500); } catch (InterruptedException ignored) {}
        }

        // 分享页没数据时的兜底，两级：
        //   ① 网页版 detail 接口（纯访客签名）—— 普通作品有效；
        //   ② App 端 detail 接口（六神签名，匿名可用）—— 限时日常只有它给数据。
        String detailErr = null;
        boolean fromDetail = false;
        if (item == null) {
            if (webFilter[0] == null) {
                try {
                    JSONObject root = DouyinWebApi.detail(id);
                    JSONObject det = root.optJSONObject("aweme_detail");
                    if (det != null) {
                        item = det;
                        fromDetail = true;
                    }
                } catch (DouyinWebApi.FilterException fe) {
                    webFilter[0] = fe.reason;      // 网页端明确拒绝（story_* / 私密），转 App 端再试
                } catch (Exception e) {
                    detailErr = e.getMessage();
                }
            }
            // 网页端不下发（story_25_filter）或整体失败 → 走 App 端。普通作品走不到这里。
            if (item == null) {
                JSONObject appRoot = DouyinAppApi.detail(id);
                JSONObject det = appRoot == null ? null : appRoot.optJSONObject("aweme_detail");
                if (det != null) {
                    item = det;
                    fromDetail = true;
                }
            }
        }
        if (item == null) {
            if (webFilter[0] != null) throw new Exception(filterMessage(webFilter[0]));
            String base = lastErr != null ? lastErr : "分享页解析失败";
            if (detailErr != null && !detailErr.isEmpty()) {
                base += "；网页版详情接口也没给数据（" + detailErr + "）";
            }
            throw new Exception(base);
        }

        ParseResult r = new ParseResult();
        r.platform = "抖音";
        // 「限时日常」的 desc 基本都是空的（用户直接拍、不写字），落回默认名时区分一下
        boolean isStory = item.optInt("is_story", 0) == 1;
        r.title = optString(item, "desc", isStory ? "抖音日常" : "抖音视频");
        r.author = "";
        JSONObject author = item.optJSONObject("author");
        if (author != null) r.author = author.optString("nickname", "");
        r.cover = firstOfUrlList(item.optJSONObject("video"), "cover");

        // 4) 视频：play_addr.uri → snssdk play 无水印口
        JSONObject video = item.optJSONObject("video");
        if (video != null) {
            JSONObject playAddr = video.optJSONObject("play_addr");
            if (playAddr != null) {
                String uri = playAddr.optString("uri", "");
                // 图文作品没有视频流：uri 是原声 mp3 直链，不是 video_id。
                // 拼进 play 接口只会拿到空响应，所以直接当音频给出，不造假的视频项。
                if (uri.startsWith("http://") || uri.startsWith("https://")) {
                    r.items.add(new Parser.MediaItem("音频 原声", uri, "audio", "mp3", null));
                } else if (!uri.isEmpty()) {
                    // 只要无水印那一条：带水印的 playwm 口实测更差（多 3 秒片头、只有 720p、码率更低），
                    // 没人要带水印的版本，摆在结果里反而让人分不清该下哪个。
                    r.items.addAll(videoTiers(uri, video));
                }
            }
        }

        // 这条作品含视频剪辑吗？（slides 分享链接会带 contains_video_type_clip=1）
        boolean hasVideoClip = "slides".equals(kind)
                || resolved.contains("contains_video_type_clip=1")
                || url.contains("contains_video_type_clip=1");

        // 图集：images
        // 坑（2026-12-03 实测）：抖音「图文 + 视频剪辑」的作品（分享路径是 /share/slides/），
        // 分享页 SSR 里**只有图片和原声**，视频剪辑那一段不给（slides 页本身是验证码壳，作品详情接口要签名）。
        // 所以：图文类作品改从**网页版 detail 接口**取媒体清单（带 a_bogus + uifid 签名，见 DouyinWebApi），
        // 那边的 images[] 里才有 images[i].video；拿不到就退回分享页的结果并如实告诉用户。
        boolean gotClipVideo = false;
        JSONArray images = webImgs[0];                       // 并行拿到的网页版媒体清单
        if (!fromDetail && !webTried && images == null && item.optInt("aweme_type", 0) == 2) {
            // 链接没标是图文、但 SSR 表明是图文 → 串行补一次网页版接口
            images = webImages(item, id, true);
        }
        if (images == null) images = item.optJSONArray("images");
        if (images != null) {
            for (int i = 0; i < images.length() && i < 40; i++) {
                JSONObject img = images.optJSONObject(i);
                if (img == null) continue;
                JSONObject iv = img.optJSONObject("video");
                if (iv != null) {
                    JSONObject ipa = iv.optJSONObject("play_addr");
                    String iuri = ipa != null ? ipa.optString("uri", "") : "";
                    if (!iuri.isEmpty() && !iuri.startsWith("http")) {
                        for (Parser.MediaItem mv : videoTiers(iuri, iv)) {
                            mv.label = mv.label.replaceFirst("视频", "视频 " + (i + 1));
                            r.items.add(mv);
                        }
                        gotClipVideo = true;
                        continue;
                    }
                }
                JSONArray urls = img.optJSONArray("url_list");
                if (urls != null && urls.length() > 0) {
                    r.items.add(new Parser.MediaItem("图片 " + (i + 1), urls.optString(0), "image", "jpg", null));
                }
            }
        }

        // 音乐
        JSONObject music = item.optJSONObject("music");
        if (music != null) {
            JSONObject pu = music.optJSONObject("play_url");
            String murl = firstOfUrlList(pu, "url_list");
            if (murl != null) r.items.add(new Parser.MediaItem("音乐", murl, "audio", "m4a", null));
        }

        if (hasVideoClip && !gotClipVideo) {
            // 分享页只给封面图，不给视频流 —— 如实说明，别让人以为 App 漏了
            r.note = "这条作品里夹了视频剪辑，但抖音分享页只给封面图、不给视频流，这段视频本地解析拿不到。";
        }
        if (isStory) {
            // 用户看不到「限时日常」这个标签，容易以为是自己发错了；说清楚数据是从哪来的
            String tip = "这是「限时日常」：只在抖音 App 内可见、24 小时后消失，网页端不下发；"
                       + "本条已通过 App 端接口解析。";
            r.note = (r.note == null || r.note.isEmpty()) ? tip : r.note + "\n" + tip;
        }

        if (r.items.isEmpty()) throw new Exception("解析到标题但没有可下载的媒体");
        return r;
    }

    /**
     * 图文类作品去网页版 detail 接口取媒体清单（那边才有 images[i].video = 视频剪辑）。
     * 只在「图文（aweme_type=2）」或「链接明说含视频剪辑」时调用；拿不到就返回 null，由调用方退回分享页的结果。
     */
    private static JSONArray webImages(JSONObject ssrItem, String id, boolean hasVideoClip) {
        boolean isPhoto = ssrItem.optInt("aweme_type", 0) == 2;
        if (!isPhoto && !hasVideoClip) return null;
        try {
            JSONObject root = DouyinWebApi.detail(id);
            JSONObject d = root.optJSONObject("aweme_detail");
            if (d == null) return null;
            JSONArray imgs = d.optJSONArray("images");
            return (imgs != null && imgs.length() > 0) ? imgs : null;
        } catch (Exception e) {
            return null;   // 拿不到就走分享页那条路，不算解析失败
        }
    }

    /** 探测视频档位时读的 mp4 头大小：avc1 盒可能在 8KB 之后（实测 720p 档在 offset 9009）。 */
    private static final int PROBE_HEAD_BYTES = 64 * 1024;

    /**
     * 列出这条视频能拿到的所有档位，每档一项，由用户自己选。
     *
     * 坑（2026-12-02 实测）：抖音 play 接口不带 ratio 时默认只给 720p 档，
     * 原生 1080p/1440p 的视频会被降一档；但 `ratio=1080p` 对原生只有 720p 的视频
     * 又会反降成 540p 档（576x1024），比默认档还差。
     * 所以：原生短边大于 720 才去探 1080p 档，两档分辨率相同就只留一项。
     */
    private static java.util.List<Parser.MediaItem> videoTiers(String uri, JSONObject video) {
        Map<String, String> dh = new HashMap<>();
        dh.put("User-Agent", Http.MOBILE_UA);
        dh.put("Referer", "https://www.douyin.com/");
        String base = "https://aweme.snssdk.com/aweme/v1/play/?video_id=" + uri + "&line=0";
        int nativeW = video.optInt("width", 0);
        int nativeH = video.optInt("height", 0);
        int nativeShort = (nativeW > 0 && nativeH > 0) ? Math.min(nativeW, nativeH) : nativeW;

        // 两档各自「取直链 + 探分辨率」互不依赖 → 并行跑，把两次往返叠成一次的时间。
        // 默认档一定探；高清档只在原生短边 > 720 时才探（按短边判定，竖屏 720x1280 的 height 也是 1280，
        // 原生只有 720 的加 ratio=1080p 会反降成 540p，没必要）。
        final Map<String, String> hdh = dh;
        final String hdbase = base;
        final String[] defSlot = new String[1];     // 默认档：取到的直链
        final Http.VideoInfo[] defInfo = new Http.VideoInfo[1];
        final String[] hdSlot = new String[1];       // 高清档：取到的直链
        final Http.VideoInfo[] hdInfo = new Http.VideoInfo[1];

        Thread defT = new Thread(new Runnable() { @Override public void run() {
            String u = Http.locationOf(hdbase, hdh);
            if (u == null) return;
            defSlot[0] = u;
            try { defInfo[0] = Http.probeVideo(u, hdh, PROBE_HEAD_BYTES); } catch (Exception ignored) {}
        }});
        defT.start();

        Thread hdT = null;
        if (nativeShort > 720) {
            hdT = new Thread(new Runnable() { @Override public void run() {
                String u = Http.locationOf(hdbase + "&ratio=1080p", hdh);
                if (u == null) return;
                hdSlot[0] = u;
                try { hdInfo[0] = Http.probeVideo(u, hdh, PROBE_HEAD_BYTES); } catch (Exception ignored) {}
            }});
            hdT.start();
        }

        try { defT.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if (hdT != null) {
            try { hdT.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }

        java.util.List<String> urls = new java.util.ArrayList<>();
        java.util.List<Http.VideoInfo> infos = new java.util.ArrayList<>();
        if (defSlot[0] != null) { urls.add(defSlot[0]); infos.add(defInfo[0]); }
        if (hdSlot[0] != null) { urls.add(hdSlot[0]); infos.add(hdInfo[0]); }

        // 同分辨率只留一项；按像素升序排列，最后一档最清晰
        java.util.List<Integer> keep = new java.util.ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            Http.VideoInfo vi = infos.get(i);
            boolean dup = false;
            for (int k : keep) {
                Http.VideoInfo o = infos.get(k);
                if (vi != null && o != null && vi.width > 0 && o.width > 0
                        && vi.width == o.width && vi.height == o.height) { dup = true; break; }
            }
            if (!dup) keep.add(i);
        }
        // 按像素升序（候选最多两个，但用 Comparator 保持通用；不用 lambda：android.jar 里没有 LambdaMetafactory）
        java.util.Collections.sort(keep, new java.util.Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                Http.VideoInfo x = infos.get(a), y = infos.get(b);
                long px = (x == null) ? 0L : (long) x.width * x.height;
                long py = (y == null) ? 0L : (long) y.width * y.height;
                return px < py ? -1 : (px == py ? 0 : 1);
            }
        });

        java.util.List<Parser.MediaItem> out = new java.util.ArrayList<>();
        for (int i : keep) {
            Http.VideoInfo vi = infos.get(i);
            String label = "视频 无水印";
            if (vi != null && vi.height > 0) {
                label = Http.tierLabel(vi.width, vi.height, vi.bytes);
            } else if (vi != null && vi.bytes > 0) {
                // 分辨率没解析出来时至少标体积，两档还能分得开
                label = "视频 无水印 " + Http.sizeText(vi.bytes);
            }
            out.add(new Parser.MediaItem(label, urls.get(i), "video", "mp4", null));
            Log.i("CunPian", "TIER item=" + label + " bytes=" + (vi == null ? 0 : vi.bytes)
                    + " codec=" + (vi == null ? "-" : vi.codec));
        }
        if (out.isEmpty()) {
            // 全失败就退回 play 地址（下载时再跟 302）
            out.add(new Parser.MediaItem("视频 无水印", base, "video", "mp4", null));
        }
        return out;
    }

    private static String fetchSharePage(String kind, String id, String ttwid) throws Exception {
        String url = "https://www.iesdouyin.com/share/" + kind + "/" + id + "/";
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", Http.MOBILE_UA);
        // 分享页只带访客 ttwid，不带任何用户 Cookie（登录态链路已彻底移除）。
        if (ttwid != null && !ttwid.isEmpty()) h.put("Cookie", "ttwid=" + ttwid);
        return Http.get(url, h, false);
    }

    /**
     * 把 detail 接口给的 filter_reason 翻成人话。
     * {@code story_*} 是「限时日常」类作品：网页端一律不下发，解析靠 App 端接口。
     * 走到这里说明 App 端也没取到 —— 最常见的原因是日常已过期（只保留 24 小时）。
     */
    private static String filterMessage(String reason) {
        String r = reason == null ? "" : reason;
        if (r.startsWith("story")) {
            return "这条「限时日常」没取到数据：可能已过期（日常只保留 24 小时）或作者已删除。"
                 + "刚发布的作品可以重试一次。";
        }
        return "抖音把这条作品过滤了（filter_reason=" + r + "）：多为私密 / 仅好友可见 / 已删除";
    }

    private static JSONObject extractFirstItem(String html) {
        try {
            Matcher m = ROUTER_DATA.matcher(html);
            if (!m.find()) return null;
            JSONObject root = new JSONObject(m.group(1));
            JSONObject loader = root.optJSONObject("loaderData");
            if (loader == null) return null;
            java.util.Iterator<String> keys = loader.keys();
            while (keys.hasNext()) {
                JSONObject page = loader.optJSONObject(keys.next());
                if (page == null) continue;
                JSONObject res = page.optJSONObject("videoInfoRes");
                if (res == null) continue;
                JSONArray list = res.optJSONArray("item_list");
                if (list != null && list.length() > 0) return list.optJSONObject(0);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String registerTtwid() {
        try {
            String body = "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,"
                    + "\"service\":\"www.ixigua.com\",\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                    + "\"cbUrlProtocol\":\"https\",\"union\":true}";
            Map<String, String> h = new HashMap<>();
            h.put("User-Agent", Http.MOBILE_UA);
            h.put("Content-Type", "application/json");
            StringBuilder cookies = new StringBuilder();
            Http.postCaptureCookie("https://ttwid.bytedance.com/ttwid/union/register/", body, h, cookies);
            Matcher m = TTWID.matcher(cookies);
            // 保留百分号编码原值，避免解码后再拼 Cookie 改变语义
            if (m.find()) return m.group(1);
        } catch (Exception ignored) {}
        return null;
    }

    static String firstUrl(String text) {
        Matcher m = Pattern.compile("https?://[0-9A-Za-z./?_=&%-]+").matcher(text);
        return m.find() ? m.group() : text.trim();
    }

    static String optString(JSONObject o, String key, String def) {
        if (o == null) return def;
        String v = o.optString(key, def);
        return v.isEmpty() ? def : v;
    }

    static String firstOfUrlList(JSONObject container, String key) {
        if (container == null) return null;
        JSONObject inner = key.equals("url_list") ? container : container.optJSONObject(key);
        if (inner == null) return null;
        JSONArray urls = inner.optJSONArray("url_list");
        return (urls != null && urls.length() > 0) ? urls.optString(0) : null;
    }
}
