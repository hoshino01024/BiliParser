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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快手本地解析：不依赖任何第三方解析接口，全部在手机上完成。
 *
 * 链路：分享短链 → 302 到 /fw/photo/<photoId> 页面 → 页面内嵌 window.INIT_STATE
 * → atlas.list（图集，每张只给相对路径，要拼 CDN 域名）/ single（单图+背景音乐）/ mainMvUrls（视频）。
 *
 * 页面结构变了会退到正则兜底；两条路都不行才报错，交给第三方接口兜底。
 */
public final class KuaishouApi {

    /** 分享页给 iPhone UA 最稳定（会输出 SSR 的 INIT_STATE）。 */
    static final String UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";

    private static final String REFERER = "https://www.kuaishou.com/";
    // 跳转次数收到 4：快手分享页正常 1-2 跳就出数据，
    // 再多跳基本是跳转环，而每次跳的超时都要算进整条解析链的 45 秒预算里。
    private static final int MAX_HOPS = 4;
    private static final int MAX_BODY = 8 * 1024 * 1024;

    private static final Pattern IMG_PATH = Pattern.compile(
            "\"(/ufile/[^\"\\s]+\\.(?:jpg|jpeg|png|gif|webp))\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern CDN_HOST = Pattern.compile(
            "\"cdn\"\\s*:\\s*\"([a-z0-9.-]+\\.(?:yximgs|kwimgs|kwaidc)\\.com)\"", Pattern.CASE_INSENSITIVE);

    private KuaishouApi() {
    }

    public static Parsed parse(String text) throws Exception {
        String link = Provider.firstLink(text);
        if (link == null || link.isEmpty()) throw new Exception("没找到快手链接");
        Page page = fetch(link, null);
        String html = page.body;
        if (!hasState(html) && !page.url.equals(link)) {
            // 有时第一跳给的是「打开 App」中转页，用落点再取一次
            Page again = fetch(page.url, REFERER);
            if (hasState(again.body)) {
                html = again.body;
                page = again;
            }
        }
        Parsed p = fromState(html);
        if (p == null) p = fromHtml(html);
        if (p == null) {
            throw new Exception(page.url.contains("/fw/photo/")
                    ? "快手页面结构变了，没拿到图片（内容可能已删除或仅 App 可见）"
                    : "快手链接没有跳到作品页");
        }
        p.platform = Platforms.KUAISHOU;
        if (p.providerId.isEmpty()) p.providerId = "kuaishou_local";
        if (p.title.isEmpty()) p.title = "快手作品";
        return p;
    }

    /** 测速：连通性探测（本地解析没有第三方接口可测，就测快手分享域）。 */
    public static long ping() throws Exception {
        long t = System.currentTimeMillis();
        Page p = fetch("https://www.kuaishou.com/", null);
        if (p.body == null || p.body.isEmpty()) throw new Exception("空响应");
        return System.currentTimeMillis() - t;
    }

    // ---------------- INIT_STATE ----------------

    private static boolean hasState(String html) {
        return html != null && html.contains("window.INIT_STATE");
    }

    private static Parsed fromState(String html) {
        String raw = initStateJson(html);
        if (raw == null) return null;
        JSONObject st;
        try {
            st = new JSONObject(raw);
        } catch (Throwable t) {
            return null;
        }
        Iterator<String> keys = st.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            JSONObject v = st.optJSONObject(k);
            if (v == null) continue;
            JSONObject photo = v.optJSONObject("photo");
            if (photo == null) continue;
            JSONObject atlas = v.optJSONObject("atlas");
            if (atlas == null) {
                JSONObject ext = photo.optJSONObject("ext_params");
                if (ext != null) atlas = ext.optJSONObject("atlas");
            }
            Parsed p = build(atlas, v.optJSONObject("single"), photo);
            if (p != null) return p;
        }
        return null;
    }

    /** 从 window.INIT_STATE = {...} 里抠出完整 JSON（花括号配对，跳过字符串里的括号）。 */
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

    // ---------------- 组数据 ----------------

    private static Parsed build(JSONObject atlas, JSONObject single, JSONObject photo) {
        Parsed p = new Parsed();
        p.platform = Platforms.KUAISHOU;
        p.title = Net.s(photo, "caption");
        p.author = Net.s(photo, "userName");
        p.authorMid = Net.s(photo, "userEid");
        p.authorHomeUrl = p.authorMid.isEmpty() ? "" : "https://c.kuaishou.com/fw/user/" + p.authorMid;
        p.cover = firstUrl(photo.optJSONArray("coverUrls"));
        p.width = photo.optInt("width", 0);
        p.height = photo.optInt("height", 0);
        if (p.width <= 0 || p.height <= 0) {
            p.width = photo.optInt("photoWidth", 0);
            p.height = photo.optInt("photoHeight", 0);
        }
        // 作品统计（快手单作品页字段）
        p.viewCount = photo.optLong("viewCount", 0);
        p.likeCount = photo.optLong("likeCount", 0);
        p.commentCount = photo.optLong("commentCount", 0);
        p.forwardCount = photo.optLong("forwardCount", 0);
        p.favoriteCount = photo.optLong("collectCount", 0);

        List<String> imgs = new ArrayList<>();
        if (atlas != null) {
            JSONArray list = atlas.optJSONArray("list");
            String host = firstCdn(atlas.optJSONArray("cdn"));
            if (host.isEmpty()) host = firstCdnObj(atlas.optJSONArray("cdnList"));
            if (host.isEmpty()) host = "p23.a.yximgs.com";
            if (list != null && list.length() > 0) {
                for (int i = 0; i < list.length(); i++) {
                    String path = Net.s(list, i);
                    if (path.isEmpty()) continue;
                    imgs.add(path.startsWith("http") ? path : "https://" + host + path);
                }
            }
        }

        // 单图 + 背景音乐：图集没给 list 时，图就是封面原图
        if (imgs.isEmpty() && single != null) {
            String u = Net.s(single, "url");
            if (u.isEmpty()) u = firstUrl(photo.optJSONArray("coverUrls"));
            if (!u.isEmpty()) imgs.add(u);
        }

        if (!imgs.isEmpty()) {
            p.kind = "images";
            p.images = imgs;
            p.galleryKind = atlas != null && atlas.optInt("type", 1) == 1 ? "atlas" : "long";
            p.audioUrl = audioOf(atlas);
            if (p.audioUrl.isEmpty()) p.audioUrl = audioOf(single);
            return p;
        }

        JSONArray mv = photo.optJSONArray("mainMvUrls");
        if (mv != null && mv.length() > 0) {
            String u = urlOf(mv.opt(0));
            if (!u.isEmpty()) {
                p.kind = "video";
                p.fileUrl = u;
                long dur = photo.optLong("duration", 0);
                if (dur > 0) p.durationMs = dur;
                return p;
            }
        }
        return null;
    }

    /** 图集背景音乐：atlas.music 是相对路径，要拼 musicCdnList[0].cdn。 */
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

    // ---------------- 正则兜底 ----------------

    private static Parsed fromHtml(String html) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        Matcher m = IMG_PATH.matcher(html);
        while (m.find()) paths.add(m.group(1));
        if (paths.isEmpty()) return null;

        String host = "p23.a.yximgs.com";
        Matcher h = CDN_HOST.matcher(html);
        if (h.find()) host = h.group(1);

        Parsed p = new Parsed();
        p.platform = Platforms.KUAISHOU;
        p.kind = "images";
        for (String path : paths) p.images.add("https://" + host + path);
        p.title = jsonString(html, "caption");
        p.author = jsonString(html, "userName");
        p.cover = p.images.get(0);
        return p;
    }

    private static String jsonString(String html, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(html);
        if (!m.find()) return "";
        return unescape(m.group(1));
    }

    private static String unescape(String s) {
        if (s == null || s.indexOf('\\') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'r': break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (Exception e) {
                            sb.append("\\u");
                        }
                    }
                    break;
                default: sb.append(n);
            }
        }
        return sb.toString();
    }

    // ---------------- HTTP（自动跟跳转 + 带 cookie） ----------------

    private static final class Page {
        String url;
        String body;
    }

    private static Page fetch(String url, String referer) throws Exception {
        Map<String, String> cookies = new LinkedHashMap<>();
        String cur = url;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            Page out = new Page();
            try {
                // 单跳压到 6s：外层一轮只给 12 秒，
                // 连+读各 6 秒刚好收住，不会拖过整条解析链的总预算。
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                c.setRequestProperty("Referer", hop == 0 && referer != null ? referer : REFERER);
                if (!cookies.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (Map.Entry<String, String> e : cookies.entrySet()) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(e.getKey()).append('=').append(e.getValue());
                    }
                    c.setRequestProperty("Cookie", sb.toString());
                }
                int code = c.getResponseCode();
                grabCookies(c, cookies);
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) throw new Exception("HTTP " + code + "（没有跳转地址）");
                    cur = new URI(cur).resolve(loc).toString();
                    continue;
                }
                if (code >= 400) throw new Exception("快手页面 HTTP " + code);
                out.url = cur;
                out.body = read(c);
                return out;
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("快手链接跳转次数过多");
    }

    private static void grabCookies(HttpURLConnection c, Map<String, String> jar) {
        for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            if (!e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String v : e.getValue()) {
                if (v == null) continue;
                int semi = v.indexOf(';');
                String kv = semi >= 0 ? v.substring(0, semi) : v;
                int eq = kv.indexOf('=');
                if (eq > 0) jar.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
            }
        }
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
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

    // ---------------- 主页批量（本地，不依赖第三方接口） ----------------

    /** 主页批量解析结果：作者信息 + 作品列表。 */
    public static final class ProfileResult {
        public String title = "";   // 主页标题（作者昵称）
        public String author = "";
        public String cover = "";   // 头像
        public String bio = "";     // 简介（user_text）
        public String userId = "";  // 数字 userId
        public String eid = "";     // 字符串 eid（主页 id）
        public boolean verified = false;
        public long fans = 0;       // 粉丝数（ownerCount.fan）
        public long totalLikes = 0; // 获赞数（ownerCount.like）
        public long following = 0;  // 关注数（ownerCount.follow）
        public int workCount = 0;   // 作者声明的作品数（ownerCount.photo），可能 > feeds 数
        public final List<Parsed> works = new ArrayList<>();
        /** 是否还有下一页（pcursor != no_more）。 */
        public boolean hasMore = false;
    }

    /** 用 photoId 拼单作品页：点开主页作品时重新解析，拿准确的视频/图集地址。 */
    public static String workUrl(String photoId) {
        if (photoId == null || photoId.isEmpty()) return "";
        return "https://c.kuaishou.com/fw/photo/" + photoId;
    }

    /**
     * 判断一段文本是不是「快手主页分享链」。
     * 主页链落点是 /fw/user/<id>，参数是 subBiz=PROFILE；作品链落点是 /fw/photo/。
     * 这里只做文本/URL 层面的快判，真正的判定在 fetch 之后看落点和 INIT_STATE 结构。
     */
    public static boolean looksLikeProfile(String text) {
        String link = Provider.firstLink(text);
        if (link == null || link.isEmpty()) return false;
        String low = link.toLowerCase(Locale.ROOT);
        return low.contains("subbiz=profile") || low.contains("/fw/user/")
                || low.contains("/profile/") || low.contains("/u/");
    }

    /**
     * 解析快手主页分享链，返回主页作品列表（纯本地，从 INIT_STATE 抠数据）。
     * 分享短链 v.kuaishou.com/xxx 会跳到 /fw/user/<id>，页面内嵌 INIT_STATE，
     * 其中一个键下挂着 feeds 数组（键名被混淆，按结构递归找）。
     */
    public static ProfileResult parseProfile(String text) throws Exception {
        String link = Provider.firstLink(text);
        if (link == null || link.isEmpty()) throw new Exception("没找到快手链接");
        Page page = fetch(link, null);
        String html = page.body;
        if (!hasState(html) && !page.url.equals(link)) {
            Page again = fetch(page.url, REFERER);
            if (hasState(again.body)) {
                html = again.body;
                page = again;
            }
        }
        JSONObject st = stateObject(html);
        if (st == null) {
            throw new Exception(page.url.contains("/fw/user/")
                    ? "快手主页结构变了，没拿到作品列表"
                    : "这不是快手主页链接（主页链以 v.kuaishou.com 分享，落点 /fw/user/）");
        }
        JSONArray feeds = findFeeds(st, 0);
        if (feeds == null || feeds.length() == 0) {
            throw new Exception("快手主页没有公开作品（或需登录）");
        }

        ProfileResult out = new ProfileResult();
        // 从 feeds 里取真实作者的 eid/userId，避免把「推荐用户」当成主页主人
        String ownerEid = "";
        String ownerUid = "";
        for (int i = 0; i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            if (f == null) continue;
            ownerEid = Net.s(f, "userEid");
            ownerUid = Net.s(f, "userId");
            if (!ownerEid.isEmpty() || !ownerUid.isEmpty()) break;
        }
        fillAuthor(st, out, ownerEid, ownerUid);
        fillOwnerCount(st, out);
        for (int i = 0; i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            if (f == null) continue;
            Parsed p = fromFeed(f);
            if (p == null) continue;
            p.providerId = "kuaishou_local";
            p.photoId = Net.s(f, "photoId");
            if (out.author.isEmpty()) out.author = Net.s(f, "userName");
            if (out.cover.isEmpty()) {
                JSONArray heads = f.optJSONArray("headUrls");
                String head = firstUrl(heads);
                if (head.isEmpty()) head = firstUrl(f.optJSONArray("coverUrls"));
                out.cover = head;
            }
            out.works.add(p);
        }
        if (out.works.isEmpty()) throw new Exception("主页作品都没能解析出地址");
        if (out.title.isEmpty()) {
            out.title = out.author.isEmpty() ? "快手主页" : out.author + "的主页";
        }
        out.hasMore = hasMore(st);
        return out;
    }

    /** 递归找 ownerCount（粉丝/获赞/关注/作品数），填进 ProfileResult。 */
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

    /**
     * 从 INIT_STATE 递归找作者资料（键名被混淆，按结构识别 profile 对象：
     * 同时含 user_name / user_id / eid / headurl）。
     */
    private static void fillAuthor(Object node, ProfileResult out, String ownerEid, String ownerUid) {
        if (node == null) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String name = Net.s(o, "user_name");
            String uid = Net.s(o, "user_id");
            String eid = Net.s(o, "eid");
            if (!name.isEmpty() && (!uid.isEmpty() || !eid.isEmpty())) {
                // 只认主页主人的资料（eid/userId 和 feeds 里的作者一致）
                boolean isOwner = (!ownerEid.isEmpty() && ownerEid.equals(eid))
                        || (!ownerUid.isEmpty() && ownerUid.equals(uid));
                if (isOwner) {
                    out.author = name;
                    if (out.cover.isEmpty()) {
                        out.cover = firstUrl(o.optJSONArray("headurls"));
                        if (out.cover.isEmpty()) out.cover = Net.s(o, "headurl");
                        if (out.cover.isEmpty()) out.cover = firstUrl(o.optJSONArray("bigHeadUrls"));
                    }
                    if (out.bio.isEmpty()) out.bio = Net.s(o, "user_text");
                    out.userId = uid;
                    out.eid = eid;
                    if (o.has("verified")) out.verified = o.optBoolean("verified", false);
                    // 不急着返回：同一作者可能在别处还有带简介/头像的更完整副本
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

    /** 从 window.INIT_STATE 里抠出并解析成 JSONObject。 */
    private static JSONObject stateObject(String html) {
        String raw = initStateJson(html);
        if (raw == null) return null;
        try {
            return new JSONObject(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 递归找「作品列表数组」：元素是对象且带 photoId/mainMvUrls/singlePicture。
     * INIT_STATE 的键名被混淆（如 tusjoh.0sftu0...），只能按结构识别，不能按固定 key。
     * 限制深度和节点数，避免异常大的页面把解析拖死。
     */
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

    /** 找 pcursor 判断还有没有下一页（no_more / 空 = 到底了）。 */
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

    /**
     * 把一个 feed 作品对象转成 Parsed。结构复用单作品页的 build()（封面/图集/视频/音乐一致），
     * 但主页 feed 里图集字段藏得更深，且视频作品可能同时带 coverUrls，
     * 所以按「视频 → 图集 → 单图」优先级判断，别把视频误判成一张封面图。
     */
    private static Parsed fromFeed(JSONObject f) {
        Parsed p = new Parsed();
        p.platform = Platforms.KUAISHOU;
        p.photoId = Net.s(f, "photoId");
        p.photoType = Net.s(f, "photoType");
        p.title = Net.s(f, "caption");
        p.author = Net.s(f, "userName");
        p.authorMid = Net.s(f, "userEid");
        p.cover = firstUrl(f.optJSONArray("coverUrls"));
        p.width = f.optInt("width", 0);
        p.height = f.optInt("height", 0);
        // 作品统计：播放/点赞/评论/转发
        p.viewCount = f.optLong("viewCount", 0);
        p.likeCount = f.optLong("likeCount", 0);
        p.commentCount = f.optLong("commentCount", 0);
        p.forwardCount = f.optLong("forwardCount", 0);

        JSONObject ext = f.optJSONObject("ext_params");

        // 视频判别：主页 feed 里视频作品的 mainMvUrls 常常是空的（字段不全），
        // photoType 才是可靠标志（VIDEO / NORMAL_VIDEO / SHORT_VIDEO 等）。
        // 只要 photoType 含 VIDEO，就按视频看待；直链留给点开时重解析去拿。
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

        // 图集：atlas.list（可能在 ext_params 里）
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

        // 单图：coverUrls 原图（singlePicture=true 的作品就是一张图 + 背景音乐）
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
        // 连封面都没有，但 photoType 明确的作品也保留（至少角标和历史能对）
        if (!p.photoType.isEmpty()) {
            p.kind = looksVideo ? "video" : "images";
            return p;
        }
        return null;
    }
}
