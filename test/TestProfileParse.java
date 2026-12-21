import org.json.*;
import app.biliparse.model.Parsed;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 离线验证快手主页分享链解析：用真实抓取的 INIT_STATE fixture 跑纯逻辑。 */
public class TestProfileParse {

    // ---- 以下方法逐字复制自 KuaishouApi.java（改源码后需同步） ----

    private static String initStateJson(String html) {
        int i = html.indexOf("window.INIT_STATE");
        if (i < 0) return null;
        int s = html.indexOf('{', i);
        if (s < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int k = s; k < html.length(); k++) {
            char c = html.charAt(k);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return html.substring(s, k + 1);
                }
            }
        }
        return null;
    }

    private static JSONObject stateObject(String html) {
        String raw = initStateJson(html);
        if (raw == null) return null;
        try {
            return new JSONObject(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONArray findFeeds(Object node, int depth) {
        if (node == null || depth > 14) return null;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            if (arr.length() > 0) {
                JSONObject first = arr.optJSONObject(0);
                if (first != null && (first.has("photoId") || first.has("mainMvUrls")
                        || first.has("singlePicture"))) {
                    return arr;
                }
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONArray hit = findFeeds(arr.opt(i), depth + 1);
                if (hit != null) return hit;
            }
        } else if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                JSONArray hit = findFeeds(obj.opt(keys.next()), depth + 1);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static boolean hasMore(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("pcursor".equals(k)) {
                    String v = Net.s(obj, k);
                    return !v.isEmpty() && !"no_more".equals(v);
                }
                if (hasMore(obj.opt(k))) return true;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                if (hasMore(arr.opt(i))) return true;
            }
        }
        return false;
    }

    private static String audioOf(JSONObject atlas) {
        if (atlas == null) return "";
        String path = Net.s(atlas, "music");
        if (path.isEmpty()) return "";
        if (path.startsWith("http")) return path;
        String host = firstCdnObj(atlas.optJSONArray("musicCdnList"));
        if (host.isEmpty()) host = "tymov2.a.kwimgs.com";
        return "https://" + host + path;
    }

    private static String urlOf(Object o) {
        if (o == null) return "";
        if (o instanceof String) return (String) o;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            String u = Net.s(j, "url");
            if (!u.isEmpty()) return u;
            String cdn = Net.s(j, "cdn");
            String path = Net.s(j, "path");
            if (!path.isEmpty()) return path.startsWith("http") ? path : "https://" + cdn + path;
        }
        return "";
    }

    private static String firstUrl(JSONArray arr) {
        if (arr == null) return "";
        for (int i = 0; i < arr.length(); i++) {
            String u = urlOf(arr.opt(i));
            if (!u.isEmpty()) return u;
        }
        return "";
    }

    private static String firstCdn(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        for (int i = 0; i < arr.length(); i++) {
            String s = Net.s(arr, i);
            if (!s.isEmpty()) return s;
        }
        return "";
    }

    private static String firstCdnObj(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        for (int i = 0; i < arr.length(); i++) {
            JSONObject j = arr.optJSONObject(i);
            if (j != null) {
                String s = Net.s(j, "cdn");
                if (!s.isEmpty()) return s;
            }
        }
        return "";
    }

    private static Parsed fromFeed(JSONObject f) {
        Parsed p = new Parsed();
        p.platform = Platforms.KUAISHOU;
        p.photoId = Net.s(f, "photoId");
        p.photoType = Net.s(f, "photoType");
        p.title = Net.s(f, "caption");
        p.author = Net.s(f, "userName");
        p.cover = firstUrl(f.optJSONArray("coverUrls"));
        p.width = f.optInt("width", 0);
        p.height = f.optInt("height", 0);
        p.viewCount = f.optLong("viewCount", 0);
        p.likeCount = f.optLong("likeCount", 0);
        p.commentCount = f.optLong("commentCount", 0);
        p.forwardCount = f.optLong("forwardCount", 0);
        JSONObject ext = f.optJSONObject("ext_params");

        boolean looksVideo = p.photoType.toUpperCase(Locale.ROOT).contains("VIDEO");
        JSONArray mv = f.optJSONArray("mainMvUrls");
        String mvUrl = "";
        if (mv != null && mv.length() > 0) mvUrl = urlOf(mv.opt(0));
        if (looksVideo || !mvUrl.isEmpty()) {
            p.kind = "video";
            if (!mvUrl.isEmpty()) p.fileUrl = mvUrl;
            long dur = f.optLong("duration", 0);
            if (dur > 0) p.durationMs = dur;
            return p;
        }

        JSONObject atlas = f.optJSONObject("atlas");
        if (atlas == null && ext != null) atlas = ext.optJSONObject("atlas");
        List<String> imgs = new ArrayList<>();
        String host = "p23.a.yximgs.com";
        if (atlas != null) {
            JSONArray list = atlas.optJSONArray("list");
            String h = firstCdn(atlas.optJSONArray("cdn"));
            if (h.isEmpty()) h = firstCdnObj(atlas.optJSONArray("cdnList"));
            if (!h.isEmpty()) host = h;
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    String path = Net.s(list, i);
                    if (path.isEmpty()) continue;
                    imgs.add(path.startsWith("http") ? path : "https://" + host + path);
                }
            }
        }

        if (imgs.isEmpty() && !p.cover.isEmpty()) imgs.add(p.cover);

        if (!imgs.isEmpty()) {
            p.kind = "images";
            p.images = imgs;
            p.galleryKind = (atlas != null && atlas.optInt("type", 1) == 1) ? "atlas" : "long";
            if (ext != null) {
                JSONObject single = ext.optJSONObject("single");
                p.audioUrl = audioOf(single);
            }
            if (p.audioUrl.isEmpty() && atlas != null) p.audioUrl = audioOf(atlas);
            return p;
        }
        if (!p.photoType.isEmpty()) {
            p.kind = looksVideo ? "video" : "images";
            return p;
        }
        return null;
    }

    static final class ProfileResult {
        String author = "", cover = "", bio = "", userId = "", eid = "";
        boolean verified = false;
        long fans = 0, totalLikes = 0, following = 0;
        int workCount = 0;
    }

    private static void fillOwnerCount(Object node, ProfileResult out) {
        if (node == null) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject oc = o.optJSONObject("ownerCount");
            if (oc != null && (oc.has("fan") || oc.has("photo"))) {
                out.fans = oc.optLong("fan", 0);
                out.totalLikes = oc.optLong("like", 0);
                out.following = oc.optLong("follow", 0);
                out.workCount = oc.optInt("photo", 0);
                return;
            }
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                fillOwnerCount(o.opt(keys.next()), out);
                if (out.fans > 0 || out.workCount > 0) return;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                fillOwnerCount(arr.opt(i), out);
                if (out.fans > 0 || out.workCount > 0) return;
            }
        }
    }

    private static void fillAuthor(Object node, ProfileResult out, String ownerEid, String ownerUid) {
        if (node == null) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String name = Net.s(o, "user_name");
            String uid = Net.s(o, "user_id");
            String eid = Net.s(o, "eid");
            if (!name.isEmpty() && (!uid.isEmpty() || !eid.isEmpty())) {
                boolean isOwner = (!ownerEid.isEmpty() && ownerEid.equals(eid))
                        || (!ownerUid.isEmpty() && ownerUid.equals(uid));
                if (isOwner) {
                    out.author = name;
                    if (out.cover.isEmpty()) {
                        out.cover = firstUrl(o.optJSONArray("headurls"));
                        if (out.cover.isEmpty()) out.cover = Net.s(o, "headurl");
                    }
                    if (out.bio.isEmpty()) out.bio = Net.s(o, "user_text");
                    out.userId = uid;
                    out.eid = eid;
                    if (!out.bio.isEmpty() && !out.cover.isEmpty()) return;
                }
            }
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                fillAuthor(o.opt(keys.next()), out, ownerEid, ownerUid);
                if (!out.author.isEmpty() && !out.bio.isEmpty() && !out.cover.isEmpty()) return;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                fillAuthor(arr.opt(i), out, ownerEid, ownerUid);
                if (!out.author.isEmpty() && !out.bio.isEmpty() && !out.cover.isEmpty()) return;
            }
        }
    }

    // ---- 依赖桩：Net.s / Platforms ----
    static final class Net {
        static String s(JSONObject o, String k) {
            if (o == null) return "";
            Object v = o.opt(k);
            if (v == null || v == JSONObject.NULL) return "";
            String s = String.valueOf(v);
            return "null".equals(s) ? "" : s;
        }
        static String s(JSONArray a, int i) {
            if (a == null) return "";
            Object v = a.opt(i);
            if (v == null || v == JSONObject.NULL) return "";
            String s = String.valueOf(v);
            return "null".equals(s) ? "" : s;
        }
    }
    static final class Platforms { static final String KUAISHOU = "kuaishou"; }

    static String fixturePath(String name) {
        java.io.File f = new java.io.File(name);
        if (f.exists()) return f.getPath();
        java.io.File inTest = new java.io.File("test/" + name);
        if (inTest.exists()) return inTest.getPath();
        return "/tmp/" + name;
    }

    static int pass = 0, fail = 0;
    static void ck(boolean c, String m) {
        if (c) pass++;
        else { fail++; System.out.println("FAIL: " + m); }
    }

    /** 真实视频号主页：验证 photoType=VIDEO 且 mainMvUrls 空时，15 条全判成视频。 */
    static void testVideoFixture() throws Exception {
        java.io.File vf = new java.io.File(fixturePath("fixture-video-profile.json"));
        if (!vf.exists()) {
            System.out.println("(跳过视频号 fixture：文件不存在)");
            return;
        }
        String html = new String(java.nio.file.Files.readAllBytes(vf.toPath()), StandardCharsets.UTF_8);
        JSONObject st = stateObject("<script>window.INIT_STATE = " + html + "</script>");
        ck(st != null, "视频号 stateObject 解析");
        JSONArray feeds = findFeeds(st, 0);
        ck(feeds != null && feeds.length() == 15, "视频号作品数=15 (实际 " + (feeds == null ? -1 : feeds.length()) + ")");
        int videos = 0;
        for (int i = 0; feeds != null && i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            ck("VIDEO".equals(Net.s(f, "photoType")), "视频号第" + i + "条 photoType=VIDEO");
            Parsed p = fromFeed(f);
            ck(p != null && "video".equals(p.kind), "视频号第" + i + "条判成视频 (实际 " + (p == null ? "null" : p.kind) + ")");
            if (p != null && "video".equals(p.kind)) videos++;
            ck(p != null && !p.cover.isEmpty(), "视频号第" + i + "条有封面");
            ck(p != null && p.viewCount > 0, "视频号第" + i + "条播放数>0");
        }
        System.out.println("视频号: " + videos + "/15 判成视频");
        // 作者统计：jojo玩转龙虾 粉丝1553/作品44/关注1
        ProfileResult au = new ProfileResult();
        String oe = "", ou = "";
        for (int i = 0; feeds != null && i < feeds.length(); i++) {
            oe = Net.s(feeds.optJSONObject(i), "userEid");
            ou = Net.s(feeds.optJSONObject(i), "userId");
            if (!oe.isEmpty() || !ou.isEmpty()) break;
        }
        fillAuthor(st, au, oe, ou);
        ck("jojo玩转龙虾".equals(au.author), "视频号作者名: " + au.author);
        fillOwnerCount(st, au);
        ck(au.fans == 1553, "视频号粉丝=1553 (实际 " + au.fans + ")");
        ck(au.workCount == 44, "视频号作品数=44 (实际 " + au.workCount + ")");
    }

    public static void main(String[] a) throws Exception {
        String html = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get(fixturePath("fixture-album-profile.json"))), StandardCharsets.UTF_8);
        String page = "<script>window.INIT_STATE = " + html + "</script>";
        JSONObject st = stateObject(page);
        ck(st != null, "stateObject 解析 INIT_STATE");
        JSONArray feeds = findFeeds(st, 0);
        ck(feeds != null, "findFeeds 找到作品数组");
        int n = feeds == null ? -1 : feeds.length();
        ck(n == 15, "作品数=15 (实际 " + n + ")");
        // 作者信息（按 feed 里的 owner eid 匹配）
        String ownerEid = "", ownerUid = "";
        for (int i = 0; i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            ownerEid = Net.s(f, "userEid");
            ownerUid = Net.s(f, "userId");
            if (!ownerEid.isEmpty() || !ownerUid.isEmpty()) break;
        }
        ProfileResult author = new ProfileResult();
        fillAuthor(st, author, ownerEid, ownerUid);
        ck("羊村懒大王".equals(author.author), "作者昵称正确: " + author.author);
        ck(!author.bio.isEmpty(), "作者简介非空: " + author.bio);
        ck(ownerEid.equals(author.eid), "作者 eid 匹配: " + author.eid);
        ck(!author.cover.isEmpty() && author.cover.startsWith("https://"), "作者头像 https: " + author.cover);

        // 主页统计：粉丝 314033 / 作品 420 / 关注 26
        fillOwnerCount(st, author);
        ck(author.fans == 314033, "粉丝数=314033 (实际 " + author.fans + ")");
        ck(author.workCount == 420, "作品数=420 (实际 " + author.workCount + ")");
        ck(author.following == 26, "关注数=26 (实际 " + author.following + ")");

        int imgs = 0, vids = 0, withAudio = 0;
        for (int i = 0; feeds != null && i < feeds.length(); i++) {
            Parsed p = fromFeed(feeds.optJSONObject(i));
            ck(p != null, "第" + i + "条可解析");
            if (p == null) continue;
            ck("images".equals(p.kind) || "video".equals(p.kind), "第" + i + "条 kind 合法: " + p.kind);
            ck(!p.title.isEmpty(), "第" + i + "条有标题");
            ck(!p.photoId.isEmpty(), "第" + i + "条有 photoId（用于重解析）");
            ck(!p.photoType.isEmpty(), "第" + i + "条有 photoType（角标判别）");
            ck(p.viewCount > 0, "第" + i + "条播放数>0: " + p.viewCount);
            ck(p.likeCount > 0, "第" + i + "条点赞数>0: " + p.likeCount);
            if ("images".equals(p.kind)) {
                imgs++;
                ck(!p.images.isEmpty(), "第" + i + "图集有图");
                for (String u : p.images) ck(u.startsWith("https://"), "第" + i + "图 URL https: " + u);
                if (!p.audioUrl.isEmpty()) withAudio++;
            } else {
                vids++;
                // 主页视频直链常为空，点开时重解析拿；不强制校验 fileUrl
            }
        }
        System.out.println("类型统计: 图=" + imgs + " 视频=" + vids + " 带音乐=" + withAudio);

        // 模拟视频作品：photoType=VIDEO、mainMvUrls 为空 → 仍应判成视频（角标用 photoType）
        JSONObject fakeVideo = new JSONObject();
        fakeVideo.put("photoId", "123456789");
        fakeVideo.put("photoType", "VIDEO");
        fakeVideo.put("caption", "测试视频");
        fakeVideo.put("coverUrls", new JSONArray().put("https://p.a.yximgs.com/x.jpg"));
        Parsed fv = fromFeed(fakeVideo);
        ck(fv != null && "video".equals(fv.kind), "photoType=VIDEO 判成视频（即使无直链）");

        // 真实视频号 fixture（jojo玩转龙虾）：15 条全 photoType=VIDEO、mainMvUrls 全空
        testVideoFixture();
        System.out.println("hasMore=" + hasMore(st));
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
