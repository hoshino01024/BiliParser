package app.biliparse;

import app.biliparse.model.Parsed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * B 站个人主页本地解析：从分享链（b23.tv / space.bilibili.com / m.bilibili.com/space）
 * 拿到 mid，再读公开接口拿作者资料与作品列表。纯本地，不依赖第三方解析服务。
 *
 * 实测（2026-12）：
 * - 作品列表用 App UA + Referer m.bilibili.com 调 x/space/arc/search 可直出 code 0，
 *   无需 WBI 签名（web UA 会 412）；每页 30 条，pn 翻页。
 * - 作者资料用 x/web-interface/card（昵称/头像/签名/粉丝/关注/作品总数）。
 */
public final class BiliSpaceApi {

    /** B站 Android App UA：web UA 调 arc/search 会 412。 */
    private static final String APP_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.0.0 "
            + "Mobile Safari/537.36 BiliDroid/7.60.0 (bbcallen@gmail.com)";
    private static final String REFERER = "https://m.bilibili.com/";
    private static final int PAGE_SIZE = 30;
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private static final int MAX_HOPS = 5;

    private BiliSpaceApi() {
    }

    /** 主页解析结果：作者信息 + 作品列表。 */
    public static final class SpaceResult {
        public String title = "";      // 昵称 + "的主页"
        public String author = "";
        public String cover = "";      // 头像
        public String bio = "";        // 签名
        public String mid = "";
        public long fans = 0;
        public long following = 0;
        public long totalWorks = 0;
        public final List<Parsed> works = new ArrayList<>();
        public int page = 1;
        public boolean hasMore = false;
    }

    /** 文本层面快判：是不是 B 站个人主页链接（b23.tv 可能是视频，需实际解析后确认）。 */
    public static boolean looksLikeSpace(String text) {
        String link = Provider.firstLink(text);
        if (link == null || link.isEmpty()) return false;
        String low = link.toLowerCase(Locale.ROOT);
        return low.contains("b23.tv") || low.contains("/space/")
                || low.contains("space.bilibili.com");
    }

    /** 把作品 bvid 拼成完整视频链接（点开作品时交给主解析链路拿 DASH/清晰度）。 */
    public static String workUrl(String bvid) {
        if (bvid == null || bvid.isEmpty()) return "";
        return "https://www.bilibili.com/video/" + bvid;
    }

    /** 解析第 1 页；会先解析短链拿 mid，再拉作者资料和作品列表。 */
    public static SpaceResult parseSpace(String text) throws Exception {
        String link = Provider.firstLink(text);
        if (link == null || link.isEmpty()) throw new Exception("没找到 B 站链接");
        String mid = resolveMid(link);
        return parseSpaceByMid(mid, 1);
    }

    /** 加载更多：按已知 mid 拉下一页作品（不重复拉作者资料）。 */
    public static SpaceResult parseMore(String mid, int page) throws Exception {
        return parseSpaceByMid(mid, page);
    }

    private static SpaceResult parseSpaceByMid(String mid, int page) throws Exception {
        if (mid == null || mid.isEmpty()) throw new Exception("没拿到 B 站用户 mid");
        SpaceResult out = new SpaceResult();
        out.mid = mid;
        out.page = page;
        JSONObject card = card(mid);
        if (card != null) {
            out.author = Net.s(card, "name");
            out.cover = https(Net.s(card, "face"));
            out.bio = Net.s(card, "sign");
            out.fans = card.optLong("fans", 0);
            out.following = card.optLong("attention", 0);
            out.totalWorks = card.optLong("video_count", 0);
        }
        JSONObject data = arcSearch(mid, page);
        JSONObject list = data == null ? null : data.optJSONObject("list");
        JSONArray vlist = list == null ? null : list.optJSONArray("vlist");
        if (vlist == null || vlist.length() == 0) {
            throw new Exception(page > 1 ? "没有更多作品了" : "这个主页没有公开作品");
        }
        for (int i = 0; i < vlist.length(); i++) {
            Parsed p = fromVlist(vlist.optJSONObject(i));
            if (p != null) out.works.add(p);
        }
        if (out.works.isEmpty()) throw new Exception("作品列表解析失败");
        if (out.author.isEmpty()) out.author = out.works.get(0).author;
        out.title = out.author.isEmpty() ? "B 站主页" : out.author + "的主页";
        // 用 tlist 里各类作品数之和或当前页条数判断还有没有下一页
        JSONObject tlist = list == null ? null : list.optJSONObject("tlist");
        long total = 0;
        if (tlist != null) {
            Iterator<String> keys = tlist.keys();
            while (keys.hasNext()) {
                JSONObject t = tlist.optJSONObject(keys.next());
                if (t != null) total += t.optLong("count", 0);
            }
        }
        if (total > 0) {
            out.totalWorks = total;
            out.hasMore = (long) page * PAGE_SIZE < total;
        } else {
            out.hasMore = vlist.length() >= PAGE_SIZE;
        }
        return out;
    }

    /**
     * 跟随跳转，从最终落点 URL 的「路径」里抠出数字 mid。
     * 关键：绝不能从页面 HTML body 里搜 /space/<id> —— 视频页里一定带 UP 主主页链接，
     * 那样会把 b23.tv 视频短链误判成个人主页（v3.3.7 的真 bug）。
     * 只有落点 URL 本身是 space 页面才认；视频页直接抛异常让上层落回单视频解析。
     */
    private static String resolveMid(String link) throws Exception {
        String cur = link;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            String m = midFromUrl(cur);
            if (!m.isEmpty()) return m;
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", APP_UA);
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) break;
                    cur = new URI(cur).resolve(loc).toString();
                    continue;
                }
                // 到此为止：最终 URL 不是 space 页 → 这就是视频/其他链接，落回单作品解析
                throw new Exception("这不是 B 站个人主页链接");
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("B 站链接跳转次数过多");
    }

    /** 只匹配 URL 路径形式的 mid（space.bilibili.com/<mid> 或 /space/<mid>），不扫整个文档。 */
    private static String midFromUrl(String s) {
        if (s == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:space\\.bilibili\\.com/|m\\.bilibili\\.com/space/|/space/)(\\d{5,20})")
                .matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private static JSONObject card(String mid) throws Exception {
        try {
            String body = get("https://api.bilibili.com/x/web-interface/card?mid=" + mid);
            JSONObject j = new JSONObject(body);
            if (j.optInt("code", -1) != 0) return null;
            JSONObject d = j.optJSONObject("data");
            return d == null ? null : d.optJSONObject("card");
        } catch (Throwable ignored) {
            return null; // 作者资料拿不到不影响作品列表
        }
    }

    private static JSONObject arcSearch(String mid, int page) throws Exception {
        String url = "https://api.bilibili.com/x/space/arc/search?mid=" + mid
                + "&ps=" + PAGE_SIZE + "&pn=" + page + "&order=pubdate";
        String body = get(url);
        JSONObject j;
        try {
            j = new JSONObject(body);
        } catch (Throwable t) {
            throw new Exception("B 站作品列表返回异常（可能被限流，稍后再试）");
        }
        if (j.optInt("code", -1) != 0) {
            throw new Exception(str(j, "message").isEmpty() ? "B 站作品列表获取失败" : str(j, "message"));
        }
        return j.optJSONObject("data");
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

    /** "01:00" / "1:02:03" → 秒。 */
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

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(7000);
            c.setReadTimeout(9000);
            c.setRequestProperty("User-Agent", APP_UA);
            c.setRequestProperty("Referer", REFERER);
            c.setRequestProperty("Accept", "application/json");
            int code = c.getResponseCode();
            if (code >= 400) throw new Exception("B 站接口 HTTP " + code);
            return read(c);
        } finally {
            c.disconnect();
        }
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY) break;
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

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
}
