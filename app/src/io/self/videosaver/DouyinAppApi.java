package io.self.videosaver;

import android.util.Log;

import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 抖音 **App 端** 作品详情接口（{@code /aweme/v1/aweme/detail/}）。
 *
 * <p>为什么要它（2026-12-07 实测）：网页端对「限时日常（story）」一律不下发——
 * 带完整登录 Cookie 的 web detail 仍返 {@code story_25_filter}，抖音自己的网页打开
 * story 作品直接跳 {@code snssdk1128://} deeplink 拉客户端。只有 App 端接口会把
 * {@code is_story=1} 的作品原样返回。
 *
 * <p>App 端要过「六神」签名，本类用纯 Java 复刻了其中四件（x-argus / x-gorgon /
 * x-ladon / x-khronos），算法来自开源实现 {@code tr4cex/TikTok-Encryption}，
 * 不依赖 unidbg / so 库。实测匿名即可拿到 story 的 {@code aweme_detail}。
 */
final class DouyinAppApi {

    private static final String TAG = "CunPian";

    /** App 端 UA：Cronet 风格，必须与签名时假定的一致。 */
    private static final String APP_UA =
            "com.ss.android.ugc.aweme/390500 (Linux; U; Android 13; zh_CN; Pixel 6; "
            + "Build/TQ3A.230805.001; Cronet/TTNetVersion:6b6f6e6e 2024-04-10 "
            + "QuicVersion:47946d2a 2024-03-28)";

    private static final String[] HOSTS = {
            "api.amemv.com", "api3-core-c.amemv.com", "aweme.snssdk.com"
    };

    private static final int AID = 1128;
    private static final long LICENSE_ID = 1611921764L;
    private static final String SDK_VERSION_STR = "v05.01.02-alpha.7-ov-android";
    private static final int SDK_VERSION_INT = 83952160;

    /** 设备 ID 固定下来：每次换新 ID 会让风控把请求当成异常客户端。 */
    private static volatile String sDeviceId;

    private DouyinAppApi() {}

    /**
     * 由本机 Build 指纹推出一个稳定的 19 位 device_id。
     *
     * <p>不能用随机数：进程重启就换 ID，等于每次都是陌生设备，最容易撞风控。
     * 也不走 SharedPreferences：解析链路是纯静态的、拿不到 Context，用 Build 指纹做种子
     * 在同一台机器上天然恒定，且不需要任何存储权限。
     */
    private static synchronized String deviceId() {
        if (sDeviceId == null || sDeviceId.isEmpty()) {
            String seed = android.os.Build.BRAND + "|" + android.os.Build.MODEL + "|"
                    + android.os.Build.DEVICE + "|" + android.os.Build.ID + "|"
                    + android.os.Build.FINGERPRINT;
            long h;
            try {
                byte[] d = java.security.MessageDigest.getInstance("MD5")
                        .digest(seed.getBytes("UTF-8"));
                h = 0;
                for (int i = 0; i < 8; i++) h = (h << 8) | (d[i] & 0xFFL);
            } catch (Exception e) {
                h = seed.hashCode();
            }
            // 19 位十进制，落在抖音真实 device_id 的量级里
            sDeviceId = String.valueOf(1_000_000_000_000_000_000L
                    + ((h & Long.MAX_VALUE) % 8_000_000_000_000_000_000L));
        }
        return sDeviceId;
    }

    private static Map<String, String> params(String awemeId) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("aweme_id", awemeId);
        p.put("aid", String.valueOf(AID));
        p.put("app_name", "aweme");
        p.put("version_code", "390500");
        p.put("version_name", "39.5.0");
        p.put("device_platform", "android");
        p.put("os", "android");
        p.put("os_version", "13");
        p.put("ssmix", "a");
        p.put("language", "zh");
        p.put("channel", "wandoujia_aweme");
        p.put("device_type", "Pixel 6");
        p.put("device_brand", "google");
        p.put("resolution", "1080*2400");
        p.put("dpi", "420");
        p.put("host_abi", "arm64-v8a");
        p.put("manifest_version_code", "390500");
        p.put("update_version_code", "390500");
        p.put("ac", "wifi");
        p.put("is_guest_mode", "0");
        p.put("minor_status", "0");
        p.put("app_type", "normal");
        p.put("device_id", deviceId());
        return p;
    }

    private static String buildQuery(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(e.getKey()).append('=');
            try {
                // Java 的 URLEncoder 不编码 '*'，而 Python urlencode 会编成 %2A；
                // 签名基于 query 原始串，差一个字符整条签名就废，这里手动对齐。
                sb.append(URLEncoder.encode(e.getValue(), "UTF-8").replace("*", "%2A"));
            } catch (UnsupportedEncodingException ignored) {
                sb.append(e.getValue());
            }
        }
        return sb.toString();
    }

    /**
     * 取 App 端作品详情。返回整个响应 JSON（含 {@code aweme_detail}）；
     * 拿不到返回 null，由调用方决定是否退回网页链路。
     */
    static JSONObject detail(String awemeId) {
        Map<String, String> p = params(awemeId);
        String query = buildQuery(p);
        long unix = System.currentTimeMillis() / 1000L;
        double ticket = System.currentTimeMillis() / 1000.0;

        Map<String, String> h = new HashMap<>();
        try {
            h.put("x-argus", XArgus.sign(query, null, unix, AID, LICENSE_ID, 0,
                    deviceId(), p.get("version_name"), SDK_VERSION_STR, SDK_VERSION_INT));
            h.put("x-ladon", XLadon.sign(unix, LICENSE_ID, AID));
            h.put("x-gorgon", XGorgon.sign(query, null, "", ticket));
            h.put("x-khronos", String.valueOf(unix));
            h.put("x-ss-req-ticket", String.valueOf(System.currentTimeMillis()));
            h.put("x-tt-trace-id", "00-" + Long.toHexString(Long.parseLong(deviceId()))
                    + "-" + Long.toHexString(Long.parseLong(deviceId())).substring(0, 8) + "-01");
        } catch (Exception e) {
            Log.w(TAG, "APP_SIGN_FAIL " + e.getMessage());
            return null;
        }
        h.put("User-Agent", APP_UA);

        // 三个域名是同一套接口的镜像，正常情况第一个就成。给整段设个总时限：
        // 每个请求本身 5s/8s 超时，三个串起来最坏 39s，用户不该为一个兜底请求干等。
        long deadline = System.currentTimeMillis() + 15000L;
        for (String host : HOSTS) {
            if (System.currentTimeMillis() > deadline) {
                Log.i(TAG, "APP_DETAIL 超出总时限，放弃剩余域名");
                break;
            }
            String url = "https://" + host + "/aweme/v1/aweme/detail/?" + query;
            try {
                String body = Http.get(url, h, true);
                if (body == null || body.isEmpty()) {
                    Log.i(TAG, "APP_DETAIL " + host + " empty");
                    continue;
                }
                JSONObject root = new JSONObject(body);
                JSONObject det = root.optJSONObject("aweme_detail");
                Log.i(TAG, "APP_DETAIL " + host + " len=" + body.length()
                        + " aweme_detail=" + (det != null)
                        + " is_story=" + (det == null ? "-" : det.optInt("is_story", 0)));
                if (det != null) return root;
            } catch (Exception e) {
                Log.i(TAG, "APP_DETAIL " + host + " err=" + e.getMessage());
            }
        }
        return null;
    }
}
