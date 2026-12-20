package app.biliparse;

import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

/**
 * 平台识别：把一个链接（或一整段分享文案）映射成平台 key，并给平台中文名。
 * 新增平台只改这里 + 接口注册表即可。
 */
public final class Platforms {

    public static final String BILI = "bili";
    public static final String DOUYIN = "douyin";
    public static final String KUAISHOU = "kuaishou";
    public static final String XHS = "xhs";
    public static final String WEIBO = "weibo";
    public static final String YOUTUBE = "youtube";
    public static final String TIKTOK = "tiktok";
    public static final String TWITTER = "twitter";
    public static final String INSTAGRAM = "instagram";
    public static final String BILIBILI_LIVE = "bili_live";
    public static final String UNKNOWN = "unknown";

    /** 界面上列出的平台（顺序即设置页顺序）。 */
    public static final String[] ALL = {
            BILI, DOUYIN, KUAISHOU, XHS, WEIBO, TIKTOK, YOUTUBE, TWITTER, INSTAGRAM
    };

    // 预编译正则：这些方法在解析路径上被高频调用，避免每次 Pattern.compile
    // 链接末尾的标点要一起排掉：中文分享文案里的「。！？」和半角标点都不属于 URL，
    // 漏排会让 "https://…/！" 把感叹号一起带进请求，接口直接 400。
    private static final Pattern LINK = Pattern.compile(
            "https?://[^\\s，。、；：！？\"'（）()【】《》「」『』…—～·]+");
    private static final Pattern BV = Pattern.compile("\\bBV[0-9A-Za-z]{10}\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern BV_LOOSE = Pattern.compile("(?s).*\\bbv[0-9a-z]{10}\\b.*");
    private static final Pattern BARE19 = Pattern.compile("\\d{19}");
    private static final Pattern IMAGE_EXT = Pattern.compile("(?i).*\\.(jpg|jpeg|png|gif|webp)(\\?.*)?$");

    private Platforms() {
    }

    public static String label(String p) {
        if (p == null) return "未知平台";
        switch (p) {
            case BILI: return "B 站";
            case DOUYIN: return "抖音";
            case KUAISHOU: return "快手";
            case XHS: return "小红书";
            case WEIBO: return "微博";
            case YOUTUBE: return "YouTube";
            case TIKTOK: return "TikTok";
            case TWITTER: return "X / 推特";
            case INSTAGRAM: return "Instagram";
            case BILIBILI_LIVE: return "B 站直播";
            default: return "未知平台";
        }
    }

    /**
     * 各平台 App 的包名：用来从本 App 直接跳到对应平台去复制链接。
     * 找不到（没装）时返回空串，调用方应回退到网页版。
     */
    private static final String[][] APP_PACKAGES = {
            {BILI, "tv.danmaku.bili"},
            {DOUYIN, "com.ss.android.ugc.aweme"},
            {KUAISHOU, "com.smile.gifmaker"},
            {XHS, "com.xingin.xhs"},
            {WEIBO, "com.sina.weibo"},
            {TIKTOK, "com.zhiliaoapp.musically"},
            {TWITTER, "com.twitter.android"},
            {INSTAGRAM, "com.instagram.android"},
            {YOUTUBE, "com.google.android.youtube"},
    };

    /** 该平台 App 的包名；未装则返回空串。 */
    public static String appPackage(String platform) {
        if (platform == null) return "";
        for (String[] row : APP_PACKAGES) {
            if (row[0].equals(platform)) return row[1];
        }
        return "";
    }

    /** 该平台的官网（App 没装时的兜底跳转目标）。 */
    public static String appWeb(String platform) {
        if (platform == null) return "";
        switch (platform) {
            case BILI: return "https://www.bilibili.com";
            case DOUYIN: return "https://www.douyin.com";
            case KUAISHOU: return "https://www.kuaishou.com";
            case XHS: return "https://www.xiaohongshu.com";
            case WEIBO: return "https://m.weibo.cn";
            case TIKTOK: return "https://www.tiktok.com";
            case TWITTER: return "https://x.com";
            case INSTAGRAM: return "https://www.instagram.com";
            case YOUTUBE: return "https://m.youtube.com";
            default: return "";
        }
    }

    /** 从整段文本判断平台；识别不出返回 UNKNOWN（交给聚合接口兜底）。 */
    public static String detect(String text) {
        String s = text == null ? "" : text.toLowerCase(Locale.US);
        if (s.contains("bilibili.com") || s.contains("b23.tv") || hasBv(s)) return BILI;
        if (s.contains("douyin.com") || s.contains("iesdouyin.com")) return DOUYIN;
        if (s.contains("kuaishou.com") || s.contains("gifshow.com")) return KUAISHOU;
        if (s.contains("xiaohongshu.com") || s.contains("xhslink.com")) return XHS;
        if (s.contains("weibo.com") || s.contains("weibo.cn") || s.contains("//t.cn/")) return WEIBO;
        if (s.contains("tiktok.com")) return TIKTOK;
        if (s.contains("youtube.com") || s.contains("youtu.be")) return YOUTUBE;
        if (s.contains("twitter.com") || s.contains("//x.com/")) return TWITTER;
        if (s.contains("instagram.com")) return INSTAGRAM;
        // 没有域名时才把「纯 19 位数字」当抖音作品 id（X 的推文 id 也是 19 位，不能放前面）
        if (BARE19.matcher(s.trim()).matches()) return DOUYIN;
        return UNKNOWN;
    }

    private static boolean hasBv(String s) {
        return BV_LOOSE.matcher(s).matches();
    }

    /** 从整段分享文案里挑出可解析的链接；纯 B 站 BV 号也补成链接。 */
    public static String firstLink(String text) {
        String s = text == null ? "" : text;
        Matcher m = LINK.matcher(s);
        while (m.find()) {
            String u = trimTail(m.group());
            // 排除纯图片/头像之类明显不是作品的链接
            if (u.isEmpty()) continue;
            if (IMAGE_EXT.matcher(u).matches()) continue;
            return u;
        }
        Matcher bv = BV.matcher(s);
        if (bv.find()) return "https://www.bilibili.com/video/BV" + bv.group().substring(2);
        return null;
    }

    /**
     * 砍掉链接末尾的标点。分享文案里 URL 后面常跟着「。」「！」「，」，
     * 正则已经排掉一部分，剩下的（半角 . , ! ? 等）在这里统一处理，
     * 免得 "https://x.com/a." 这种把句号带进请求。
     */
    private static String trimTail(String u) {
        int end = u.length();
        while (end > 0) {
            char c = u.charAt(end - 1);
            if (c == '.' || c == ',' || c == '!' || c == '?' || c == ';' || c == ':'
                    || c == ')' || c == ']' || c == '}' || c == '>' || c == '"' || c == '\''
                    || c == '、' || c == '，' || c == '。' || c == '；' || c == '：'
                    || c == '！' || c == '？' || c == '）' || c == '」' || c == '』'
                    || c == '》' || c == '】') {
                end--;
                continue;
            }
            break;
        }
        return u.substring(0, end);
    }
}
