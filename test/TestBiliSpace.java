import org.json.*;
import app.biliparse.model.Parsed;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 离线验证 B 站个人主页解析纯逻辑（方法逐字复制自 BiliSpaceApi.java）。 */
public class TestBiliSpace {

    private static String str(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }

    private static String https(String u) {
        if (u == null || u.isEmpty()) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://")) return "https://" + u.substring(7);
        return u;
    }

    private static long parseLength(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            String[] parts = s.split(":");
            long out = 0;
            for (String part : parts) out = out * 60 + Long.parseLong(part.trim());
            return out;
        } catch (Exception e) {
            return 0;
        }
    }

    private static Parsed fromVlist(JSONObject v) {
        if (v == null) return null;
        String bvid = str(v, "bvid");
        if (bvid.isEmpty()) return null;
        Parsed p = new Parsed();
        p.platform = Platforms.BILI;
        p.bvid = bvid;
        p.title = str(v, "title");
        p.author = str(v, "author");
        p.cover = https(str(v, "pic"));
        p.viewCount = v.optLong("play", 0);
        p.commentCount = v.optLong("comment", 0);
        p.danmakuCount = v.optLong("video_review", 0);
        long sec = parseLength(str(v, "length"));
        if (sec > 0) p.durationMs = sec * 1000;
        p.providerId = "bili_space_local";
        return p;
    }

    private static String midFromUrl(String s) {
        if (s == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:space\\.bilibili\\.com/|m\\.bilibili\\.com/space/|/space/)(\\d{5,20})")
                .matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private static boolean looksLikeSpace(String text) {
        String link = firstLink(text);
        if (link == null || link.isEmpty()) return false;
        String low = link.toLowerCase(Locale.ROOT);
        return low.contains("b23.tv") || low.contains("/space/") || low.contains("space.bilibili.com");
    }

    private static String firstLink(String s) {
        if (s == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://[^\\s，。、；：！？\"'（）()【】《》「」『』…—～·]+").matcher(s);
        return m.find() ? m.group() : "";
    }

    static final class Platforms { static final String BILI = "bili"; }

    static int pass = 0, fail = 0;
    static void ck(boolean c, String m) { if (c) pass++; else { fail++; System.out.println("FAIL: " + m); } }

    public static void main(String[] a) throws Exception {
        // 主页识别
        ck(looksLikeSpace("【一只铃音喵l-v-l的个人空间-哔哩哔哩】 https://b23.tv/ljHPqFe"), "b23.tv 识别为主页候选");
        ck(looksLikeSpace("https://space.bilibili.com/3493273484135157/video"), "space.bilibili.com 识别");
        ck(looksLikeSpace("https://m.bilibili.com/space/3493273484135157?plat_id=1"), "m.bilibili.com/space 识别");
        ck(!looksLikeSpace("https://www.bilibili.com/video/BV1bqy5zJE3W"), "单视频链接不误判为主页");
        ck(!looksLikeSpace("没有链接"), "纯文本安全");

        // mid 提取
        ck("3493273484135157".equals(midFromUrl("https://m.bilibili.com/space/3493273484135157?plat_id=1")), "m 空间提取 mid");
        ck("3493273484135157".equals(midFromUrl("https://space.bilibili.com/3493273484135157/video")), "web 空间提取 mid");
        ck("".equals(midFromUrl("https://www.bilibili.com/video/BV1bqy5zJE3W")), "视频页不提取 mid");
        ck("".equals(midFromUrl("https://m.bilibili.com/video/BV1bqy5zJE3W?spm_id_from=333.999")), "m 视频页不提取 mid");
        ck("".equals(midFromUrl("https://b23.tv/ljHPqFe")), "b23.tv 短链本身不提取 mid（需跟随跳转）");

        // 时长解析
        ck(parseLength("01:00") == 60, "01:00 → 60");
        ck(parseLength("1:02:03") == 3723, "1:02:03 → 3723");
        ck(parseLength("bad") == 0, "非法时长 → 0");

        // 真实作品列表 fixture
        java.io.File f = new java.io.File("test/fixture-bili-vlist.json");
        if (!f.exists()) f = new java.io.File("/tmp/bili-vlist.json");
        if (!f.exists()) {
            System.out.println("(跳过 vlist fixture：文件不存在)");
        } else {
            JSONObject root = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONArray vlist = root.optJSONObject("data").optJSONObject("list").optJSONArray("vlist");
            ck(vlist != null && vlist.length() == 30, "vlist 30 条 (实际 " + (vlist == null ? -1 : vlist.length()) + ")");
            int withStats = 0;
            for (int i = 0; vlist != null && i < vlist.length(); i++) {
                Parsed p = fromVlist(vlist.optJSONObject(i));
                ck(p != null, "第" + i + "条可解析");
                if (p == null) continue;
                ck(!p.bvid.isEmpty() && p.bvid.startsWith("BV"), "第" + i + "条 bvid 合法");
                ck(!p.title.isEmpty(), "第" + i + "条有标题");
                ck(p.cover.startsWith("https://"), "第" + i + "条封面 https");
                ck(p.viewCount > 0, "第" + i + "条有播放数");
                ck(p.durationMs > 0, "第" + i + "条有时长");
                if (p.commentCount > 0 && p.danmakuCount > 0) withStats++;
            }
            System.out.println("带评论+弹幕的作品数: " + withStats);
        }
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
