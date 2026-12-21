import org.json.*;
import app.biliparse.model.Parsed;
import java.util.*;

/** 离线验证 fillStats 各平台统计字段提取（方法逐字复制自 Provider.java）。 */
public class TestStats {

    // ---- 以下复制自 Provider.java ----
    static long num(JSONObject o, String key) {
        if (o == null) return 0;
        Object v = o.opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0; }
    }

    static long numAny(JSONObject o, String... keys) {
        if (o == null) return 0;
        for (String k : keys) { long v = num(o, k); if (v != 0) return v; }
        return 0;
    }

    static long pick(long current, long candidate) {
        return candidate > 0 ? candidate : current;
    }

    static void fillStats(Parsed p, JSONObject o) {
        if (o == null) return;
        long view = pick(p.viewCount, numAny(o, "view", "view_count", "viewCount", "play_count", "playCount",
                "views", "play", "viewsCount", "read_count", "browse_count"));
        long like = pick(p.likeCount, numAny(o, "like", "like_count", "likeCount", "digg_count", "diggCount",
                "favorite_count", "favourite_count", "likes", "loved_count", "upvote_count"));
        long comment = pick(p.commentCount, numAny(o, "comment", "comment_count", "commentCount", "reply", "reply_count",
                "replyCount", "comments"));
        long fwd = pick(p.forwardCount, numAny(o, "share", "share_count", "shareCount", "forward", "forward_count",
                "retweet_count", "retweetCount", "shares"));
        long fav = pick(p.favoriteCount, numAny(o, "favorite", "favorite_count", "favoriteCount", "favourite_count",
                "collect", "collect_count", "collectCount", "bookmark_count", "bookmarkCount"));
        long coin = p.coinCount, danmaku = p.danmakuCount;
        JSONObject stat = o.optJSONObject("stat");
        if (stat != null) {
            view = pick(view, num(stat, "view"));
            like = pick(like, num(stat, "like"));
            comment = pick(comment, num(stat, "reply"));
            fav = pick(fav, num(stat, "favorite"));
            coin = pick(coin, num(stat, "coin"));
            danmaku = pick(danmaku, num(stat, "danmaku"));
            fwd = pick(fwd, num(stat, "share"));
        }
        JSONObject views = o.optJSONObject("views");
        if (views != null) view = pick(view, num(views, "count"));
        p.viewCount = view; p.likeCount = like; p.commentCount = comment;
        p.forwardCount = fwd; p.favoriteCount = fav; p.coinCount = coin; p.danmakuCount = danmaku;
    }

    static void fillXStats(Parsed p, JSONObject o) {
        if (o == null) return;
        p.likeCount = pick(p.likeCount, numAny(o, "favorite_count", "favoriteCount", "likes"));
        p.forwardCount = pick(p.forwardCount, numAny(o, "retweet_count", "retweetCount", "shares"));
        p.commentCount = pick(p.commentCount, numAny(o, "reply_count", "replyCount", "comments"));
        p.favoriteCount = pick(p.favoriteCount, numAny(o, "bookmark_count", "bookmarkCount"));
        JSONObject views = o.optJSONObject("views");
        if (views != null) p.viewCount = pick(p.viewCount, num(views, "count"));
    }
    // ---- 复制结束 ----

    static int pass = 0, fail = 0;
    static void ck(boolean c, String m) { if (c) pass++; else { fail++; System.out.println("FAIL: " + m); } }

    public static void main(String[] a) throws Exception {
        // B站：嵌套 stat
        JSONObject bili = new JSONObject("{\"stat\":{\"view\":193,\"like\":5,\"favorite\":2,\"reply\":3,\"coin\":1,\"share\":4,\"danmaku\":7}}");
        Parsed p1 = new Parsed(); fillStats(p1, bili);
        ck(p1.viewCount == 193, "B站播放 193");
        ck(p1.likeCount == 5, "B站点赞 5");
        ck(p1.favoriteCount == 2, "B站收藏 2");
        ck(p1.commentCount == 3, "B站评论 3");
        ck(p1.coinCount == 1, "B站投币 1");
        ck(p1.forwardCount == 4, "B站分享 4");
        ck(p1.danmakuCount == 7, "B站弹幕 7");

        // Tikwm：扁平 digg/play/collect
        JSONObject tk = new JSONObject("{\"play_count\":161468,\"digg_count\":35286,\"comment_count\":5695,\"share_count\":2224,\"collect_count\":670}");
        Parsed p2 = new Parsed(); fillStats(p2, tk);
        ck(p2.viewCount == 161468, "TikTok播放");
        ck(p2.likeCount == 35286, "TikTok点赞(digg)");
        ck(p2.commentCount == 5695, "TikTok评论");
        ck(p2.forwardCount == 2224, "TikTok分享");
        ck(p2.favoriteCount == 670, "TikTok收藏(collect)");

        // X：favorite=点赞、bookmark=收藏、views.count=播放
        JSONObject x = new JSONObject("{\"favorite_count\":100,\"retweet_count\":20,\"reply_count\":15,\"bookmark_count\":8,\"views\":{\"count\":9999}}");
        Parsed p3 = new Parsed(); fillXStats(p3, x);
        ck(p3.likeCount == 100, "X点赞(favorite)");
        ck(p3.forwardCount == 20, "X转发(retweet)");
        ck(p3.commentCount == 15, "X评论");
        ck(p3.favoriteCount == 8, "X收藏(bookmark)");
        ck(p3.viewCount == 9999, "X播放(views.count)");

        // 多候选容错：view_count / likeCount 混用
        JSONObject mix = new JSONObject("{\"view_count\":500,\"likeCount\":42,\"replyCount\":6}");
        Parsed p4 = new Parsed(); fillStats(p4, mix);
        ck(p4.viewCount == 500, "容错 view_count");
        ck(p4.likeCount == 42, "容错 likeCount");
        ck(p4.commentCount == 6, "容错 replyCount");

        // 多次调用不被 0 覆盖：先填具体层，再填空的兜底层
        JSONObject good = new JSONObject("{\"like\":88}");
        JSONObject zero = new JSONObject("{\"like\":0,\"view\":0}");
        Parsed p5 = new Parsed(); fillStats(p5, good); fillStats(p5, zero);
        ck(p5.likeCount == 88, "多次填充不被 0 覆盖");

        // 空对象不炸
        Parsed p6 = new Parsed(); fillStats(p6, new JSONObject()); fillStats(p6, null);
        ck(p6.viewCount == 0 && p6.likeCount == 0, "空对象安全");

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
