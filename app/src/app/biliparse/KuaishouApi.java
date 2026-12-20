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
        p.cover = firstUrl(photo.optJSONArray("coverUrls"));
        p.width = photo.optInt("width", 0);
        p.height = photo.optInt("height", 0);
        if (p.width <= 0 || p.height <= 0) {
            p.width = photo.optInt("photoWidth", 0);
            p.height = photo.optInt("photoHeight", 0);
        }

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
}
