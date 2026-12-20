package app.biliparse;

import android.util.Base64;

import java.net.URLDecoder;

/**
 * 各平台 CDN 的 UA / Referer 规则。
 * 实测：抖音直链任何 UA 都能下，但带 api.bugpk.com 的 Referer 会 403；
 * 微博原链（f.video.weibocdn.com）必须带 weibo.com 的 Referer，否则 403；
 * B 站 CDN 带 bilibili 的 Referer 最稳。
 */
public final class Net {

    /** 移动端通用 UA（第三方接口和多数 CDN 都吃）。 */
    public static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

    private Net() {
    }

    public static String uaFor(String url) {
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.US);
        if (u.contains("bilibili.com") || u.contains("bilivideo.com") || u.contains("hdslb.com")) {
            return BiliApi.UA;
        }
        // 抖音直链不挑 UA（历史上 DouyinApi.UA 与 MOBILE_UA 相同，已归并）
        return MOBILE_UA;
    }

    /** 返回 null 表示不要带 Referer（带了反而可能 403）。 */
    public static String refererFor(String url) {
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.US);
        if (u.contains("bilibili.com") || u.contains("bilivideo.com") || u.contains("hdslb.com")) {
            return "https://www.bilibili.com/";
        }
        if (u.contains("weibocdn.com") || u.contains("weibo.com") || u.contains("sinaimg.cn")) {
            return "https://weibo.com/";
        }
        if (u.contains("douyin") || u.contains("douyinvod") || u.contains("douyinpic")
                || u.contains("amemv")) {
            return "https://www.douyin.com/";
        }
        if (u.contains("xiaohongshu.com") || u.contains("xhscdn.com")) {
            return "https://www.xiaohongshu.com/";
        }
        if (u.contains("kwaicdn.com") || u.contains("yximgs.com") || u.contains("kuaishou.com")) {
            return "https://www.kuaishou.com/";
        }
        if (u.contains("tiktokcdn") || u.contains("tiktok.com")) {
            return "https://www.tiktok.com/";
        }
        return null;
    }

    /**
     * 微博接口返回的是代理链 svproxy...?proxyurl=base64(原始 CDN 地址)。
     * 代理链在国内手机网络会超时，这里解出原始地址，交给 refererFor 补 Referer。
     */
    public static String unwrapProxy(String url) {
        if (url == null || !url.contains("proxyurl=")) return url;
        try {
            String q = url.substring(url.indexOf("proxyurl=") + "proxyurl=".length());
            int amp = q.indexOf('&');
            if (amp >= 0) q = q.substring(0, amp);
            String decoded = URLDecoder.decode(q, "UTF-8");
            String orig = new String(Base64.decode(decoded, Base64.DEFAULT), "UTF-8");
            if (orig.startsWith("http")) return orig;
        } catch (Exception ignored) {
        }
        return url;
    }

    /**
     * 把异常翻译成用户能看懂的失败原因，区分「网络不通 / 内容没了 / 接口抽风」。
     */
    public static String describe(Throwable e) {
        // getMessage() 可能为 null，String.valueOf 会变成字符串 "null"，末尾回落就失效了
        String m = (e == null || e.getMessage() == null) ? "" : e.getMessage();
        String low = m.toLowerCase(java.util.Locale.US);
        if (low.contains("http 4") || low.contains("not found")
                || low.contains("404") || low.contains("410")) {
            return "内容可能已删除或设为私密（" + m + "）";
        }
        if (low.contains("http 5") || low.contains("502") || low.contains("503") || low.contains("504")) {
            return "接口暂时不可用，稍后再试（" + m + "）";
        }
        if (low.contains("超时") || low.contains("timeout") || low.contains("timed out")
                || low.contains("connect") || low.contains("reset") || low.contains("unreachable")
                || low.contains("no address") || low.contains("enotfound") || low.contains("econnrefused")
                || low.contains("etimedout") || low.contains("socket")) {
            return "网络不通或被重置，检查网络后重试（" + m + "）";
        }
        if (low.contains("解析") || low.contains("json") || low.contains("格式") || low.contains("empty")) {
            return "接口返回的内容变了，解析没接住（" + m + "）";
        }
        return m == null || m.isEmpty() ? e.toString() : m;
    }
}
