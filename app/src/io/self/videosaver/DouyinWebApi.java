package io.self.videosaver;

import android.util.Log;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抖音**网页版**作品详情接口（带 a_bogus + x-secsdk-web-signature 签名）。
 *
 * <p>为什么需要它（2026-12-03 实测）：抖音「图文 + 视频剪辑」的作品，分享链接是
 * {@code /share/slides/{id}/}；这类作品的<b>视频流只在网页版 detail 接口里</b>：
 * <ul>
 *   <li>slides 分享页 → 验证码壳（TTGCaptcha），任何 UA 都拿不到 SSR 数据；</li>
 *   <li>note 分享页（App 的兜底）→ 有 SSR，但只有图 + 原声 mp3，全文扫不到任何 mp4；</li>
 *   <li>作品详情接口 → 裸调 403，要 a_bogus 签名 + uifid 访客身份串。</li>
 * </ul>
 *
 * <p>签名两件套都是纯计算，已按开源实现（{@code YuKnight/douyin-sign-} 的算法）翻成 Java，
 * 并与 Python 参考实现<b>逐字节对拍</b>过：
 * <ul>
 *   <li>{@code a_bogus}：SM3×3 + RC4 + 变体 base64（{@link ABogus}）；</li>
 *   <li>{@code x-secsdk-web-signature}：{@code md5(uifid_timestamp_SALT_query)}（{@link WebSign}）。</li>
 * </ul>
 *
 * <p><b>uifid 不用浏览器</b>：它是服务端签发的访客身份串，但用爬虫 UA 请求一次首页，
 * 服务端就会下发 {@code Set-Cookie: UIFID_TEMP}（同一次响应里还有 ttwid）。
 * 缺 ttwid 时接口会静默返回 200 + 空 body（风控），所以 ttwid 必须一起带上。
 */
final class DouyinWebApi {

    /** 网页版 API 的 UA：a_bogus 是对 UA 签的，签的 UA 必须与发的一致。 */
    private static final String API_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    /** 能让边缘节点下发 UIFID_TEMP 的 UA（普通浏览器 UA 只会拿到 acrawler 挑战页）。 */
    private static final String[] MINT_UAS = {
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
            "Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)",
            "Mozilla/5.0 (compatible; Baiduspider/2.0; +http://www.baidu.com/search/spider.html)",
    };

    private static final String HOME_URL = "https://www.douyin.com/";
    private static final String DETAIL_URL = "https://www.douyin.com/aweme/v1/web/aweme/detail/";

    private static final Pattern UIFID = Pattern.compile("UIFID_TEMP=([0-9a-fA-F]+)");
    private static final Pattern TTWID = Pattern.compile("ttwid=([^;\\s]+)");

    /** 进程内缓存（uifid 与账号无关、与 IP 无关，实测可长期复用）。 */
    private static volatile String sUifid;
    private static volatile String sTtwid;

    private DouyinWebApi() {}

    /**
     * 作品被抖音内容策略过滤（私密 / 仅好友可见 / 限时日常未公开等）。
     * {@code filter_reason} 就是服务端给的原因码，调用方据此说人话。
     */
    static final class FilterException extends Exception {
        final String reason;

        FilterException(String reason) {
            super("detail_filter:" + reason);
            this.reason = reason == null ? "" : reason;
        }
    }

    /**
     * 取作品详情（返回整个响应的 JSON，含 aweme_detail）。
     * 缓存的 uifid/ttwid 失效或被风控时清空重铸再试一次；两次都失败抛异常，
     * 调用方据此决定是否降级到分享页结果。
     */
    static JSONObject detail(String awemeId) throws Exception {
        Exception lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return detailOnce(awemeId);
            } catch (FilterException fe) {
                throw fe;          // 过滤是确定性结果，重铸 uifid 也没用
            } catch (Exception e) {
                lastErr = e;
                // 失效即丢弃缓存，下一轮重铸新的 uifid + ttwid
                sUifid = null;
                sTtwid = null;
            }
        }
        throw lastErr != null ? lastErr : new Exception("网页版详情接口失败");
    }

    private static JSONObject detailOnce(String awemeId) throws Exception {
        // 纯访客链路：uifid + ttwid 全是自己铸的。登录 Cookie 对 story 无用
        // （抖音不向网页端下发这类作品），所以不采集、也不携带任何用户 Cookie。
        String uifid = uifid();
        String ttwid = ttwid();

        String params = "device_platform=webapp&aid=6383&channel=channel_pc_web"
                + "&aweme_id=" + awemeId
                + "&pc_client_type=1&version_code=190500&version_name=19.5.0"
                + "&cookie_enabled=true&screen_width=1536&screen_height=864"
                + "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome"
                + "&browser_version=130.0.0.0&browser_online=true&engine_name=Blink"
                + "&engine_version=130.0.0.0&os_name=Windows&os_version=10"
                + "&cpu_core_num=8&device_memory=8&platform=PC&downlink=10"
                + "&effective_type=4g&round_trip_time=50";

        // a_bogus 要百分号编码后进 query（query 里的 '+' 会被当成空格）
        String aBogus = ABogus.sign(params, API_UA);
        String query = params + "&a_bogus=" + ABogus.percentEncodeParam(aBogus);
        long nowSec = System.currentTimeMillis() / 1000L;
        WebSign.Result ws = WebSign.sign(query, uifid, nowSec);

        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", API_UA);
        h.put("Accept", "application/json, text/plain, */*");
        h.put("Referer", "https://www.douyin.com/");
        h.put("Origin", "https://www.douyin.com");
        h.put("uifid", uifid);
        h.put("x-secsdk-web-signature", ws.signature);
        h.put("x-secsdk-web-expire", String.valueOf(nowSec));
        String cookie = (ttwid == null || ttwid.isEmpty()) ? "" : "ttwid=" + ttwid;
        if (!cookie.isEmpty()) h.put("Cookie", cookie);

        String body = Http.get(DETAIL_URL + "?" + ws.signedQuery, h, true);
        Log.i("CunPian", "WEB_DETAIL bodyLen=" + (body == null ? -1 : body.length())
                + " head=" + (body == null ? "" : body.substring(0, Math.min(120, body.length()))));
        if (body == null || body.isEmpty()) {
            throw new Exception("网页版详情接口返回空（多半是缺 ttwid 或被风控）");
        }
        try {
            JSONObject root = new JSONObject(body);
            if (root.optJSONObject("aweme_detail") == null) {
                // 被内容策略过滤：服务端会给 filter_detail（如 story_25_filter = 限时日常）
                JSONObject filter = root.optJSONObject("filter_detail");
                if (filter != null) {
                    throw new FilterException(filter.optString("filter_reason", "unknown"));
                }
                throw new Exception("网页版详情接口未返回 aweme_detail（status_code=" + root.optInt("status_code", -1) + "）");
            }
            return root;
        } catch (FilterException fe) {
            throw fe;
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().startsWith("网页版详情接口")) throw e;
            throw new Exception("网页版详情接口返回的不是 JSON：" + body.substring(0, Math.min(80, body.length())));
        }
    }

    /** 访客身份串：服务端签发，用爬虫 UA 请求首页就能拿到（一次请求同时拿 ttwid）。 */
    private static synchronized String uifid() throws Exception {
        if (sUifid != null && !sUifid.isEmpty()) return sUifid;
        for (String ua : MINT_UAS) {
            try {
                Map<String, String> h = new HashMap<>();
                h.put("User-Agent", ua);
                h.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                StringBuilder cookies = new StringBuilder();
                Http.getCaptureCookie(HOME_URL, h, cookies);
                String cs = cookies.toString();
                Matcher mu = UIFID.matcher(cs);
                if (mu.find()) {
                    sUifid = mu.group(1);
                    Matcher mt = TTWID.matcher(cs);
                    if (mt.find()) sTtwid = mt.group(1);
                    return sUifid;
                }
            } catch (Exception ignored) {
                // 换下一个 UA 试
            }
        }
        throw new Exception("拿不到访客身份串（uifid）：抖音首页没下发 UIFID_TEMP");
    }

    /** ttwid：与 uifid 同一次响应里下发；没有就单独注册一个。 */
    private static synchronized String ttwid() throws Exception {
        if (sTtwid != null && !sTtwid.isEmpty()) return sTtwid;
        StringBuilder cookies = new StringBuilder();
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", API_UA);
        h.put("Content-Type", "application/json");
        Http.postCaptureCookie("https://ttwid.bytedance.com/ttwid/union/register/",
                "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,\"service\":\"www.ixigua.com\","
                        + "\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                        + "\"cbUrlProtocol\":\"https\",\"union\":true}",
                h, cookies);
        Matcher mt = TTWID.matcher(cookies.toString());
        if (mt.find()) sTtwid = mt.group(1);
        return sTtwid == null ? "" : sTtwid;
    }
}
