import org.json.*;

/** 离线验证各平台作者主页 URL 生成（方法逐字复制自 Provider.java）。 */
public class TestAuthorHome {

    static final class Platforms {
        static final String BILI = "bili", DOUYIN = "douyin", KUAISHOU = "kuaishou",
                XHS = "xhs", WEIBO = "weibo", TWITTER = "twitter", TIKTOK = "tiktok";
    }

    static String str(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        if (v instanceof JSONObject || v instanceof JSONArray) return "";
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }

    static String firstId(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            String v = str(o, k);
            if (!v.isEmpty() && !"0".equals(v)) return v;
        }
        return "";
    }

    static String homeUrl(String platform, String id) {
        if (platform == null || id == null || id.isEmpty()) return "";
        switch (platform) {
            case Platforms.BILI: return "https://space.bilibili.com/" + id;
            case Platforms.KUAISHOU: return "https://c.kuaishou.com/fw/user/" + id;
            case Platforms.DOUYIN: return "https://www.douyin.com/user/" + id;
            case Platforms.XHS: return "https://www.xiaohongshu.com/user/profile/" + id;
            case Platforms.WEIBO: return "https://weibo.com/u/" + id;
            case Platforms.TWITTER: return "https://x.com/" + id;
            case Platforms.TIKTOK: return id.startsWith("@") ? "https://www.tiktok.com/" + id
                    : "https://www.tiktok.com/@" + id;
            default: return "";
        }
    }

    static int pass = 0, fail = 0;
    static void ck(boolean c, String m) { if (c) pass++; else { fail++; System.out.println("FAIL: " + m); } }

    public static void main(String[] a) throws Exception {
        ck("https://space.bilibili.com/3493273484135157".equals(homeUrl(Platforms.BILI, "3493273484135157")), "B站");
        ck("https://c.kuaishou.com/fw/user/3xdx3a5mp35ds3q".equals(homeUrl(Platforms.KUAISHOU, "3xdx3a5mp35ds3q")), "快手");
        ck("https://www.douyin.com/user/MS4wLjABAAAA".equals(homeUrl(Platforms.DOUYIN, "MS4wLjABAAAA")), "抖音");
        ck("https://www.xiaohongshu.com/user/profile/5f123".equals(homeUrl(Platforms.XHS, "5f123")), "小红书");
        ck("https://weibo.com/u/1797430134".equals(homeUrl(Platforms.WEIBO, "1797430134")), "微博");
        ck("https://x.com/scout2015".equals(homeUrl(Platforms.TWITTER, "scout2015")), "X");
        ck("https://www.tiktok.com/@scout2015".equals(homeUrl(Platforms.TIKTOK, "scout2015")), "TikTok");
        ck("https://www.tiktok.com/@scout2015".equals(homeUrl(Platforms.TIKTOK, "@scout2015")), "TikTok @ 前缀");
        ck("".equals(homeUrl(Platforms.BILI, "")), "空 ID");
        ck("".equals(homeUrl("unknown", "123")), "未知平台");

        // 真实接口字段
        JSONObject wb = new JSONObject("{\"name\":\"啾一口米\",\"id\":\"1797430134\"}");
        ck("https://weibo.com/u/1797430134".equals(homeUrl(Platforms.WEIBO,
                firstId(wb, "id", "uid", "user_id"))), "微博真实 author.id");
        JSONObject tk = new JSONObject("{\"unique_id\":\"scout2015\",\"id\":\"53279706535428096\"}");
        ck("https://www.tiktok.com/@scout2015".equals(homeUrl(Platforms.TIKTOK,
                firstId(tk, "unique_id", "id"))), "TikTok 真实 author.unique_id");
        JSONObject dy = new JSONObject("{\"sec_uid\":\"MS4wLjABAAAA\",\"uid\":\"123\"}");
        ck("https://www.douyin.com/user/MS4wLjABAAAA".equals(homeUrl(Platforms.DOUYIN,
                firstId(dy, "sec_uid", "uid", "user_id", "id"))), "抖音优先 sec_uid");
        ck("".equals(firstId(new JSONObject("{\"id\":\"0\"}"), "id")), "忽略 0 值");

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
