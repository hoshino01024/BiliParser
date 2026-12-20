package app.biliparse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * GitHub 直连不通时的备用通道。
 *
 * 国内网络经常把 raw.githubusercontent.com、cdn.jsdelivr.net、github.com 的
 * Releases 下载一起 reset（TCP 层直接断），但 api.github.com 一般还能通。
 * 所以这里按「原地址 → jsDelivr → GitHub Contents API → Releases API」给出候选，
 * 调用方逐个试，第一个成功的就用。
 */
public final class Mirror {

    /** 一个候选地址 + 它需要的 Accept 头。 */
    public static final class Ep {
        public final String url;
        public final String accept;

        Ep(String url, String accept) {
            this.url = url;
            this.accept = accept;
        }

        @Override
        public String toString() {
            return url;
        }
    }

    private static final String UA = Net.MOBILE_UA;

    private Mirror() {
    }

    /** 候选地址列表，第一个永远是原地址。 */
    public static List<Ep> candidates(String rawUrl) {
        List<Ep> out = new ArrayList<Ep>();
        String u = norm(rawUrl);
        if (u.isEmpty()) return out;
        out.add(new Ep(u, "*/*"));

        String[] p = parseRaw(u);
        if (p != null) {
            add(out, new Ep("https://cdn.jsdelivr.net/gh/" + p[0] + "/" + p[1] + "@" + p[2] + "/" + p[3], "*/*"));
            add(out, new Ep("https://api.github.com/repos/" + p[0] + "/" + p[1] + "/contents/" + p[3]
                    + "?ref=" + p[2], "application/vnd.github.raw"));
        }
        return out;
    }

    /**
     * Releases 下载地址 → 换成 Releases API 的 assets 接口（要先查 asset id）。
     * 不是 Releases 地址或查不到就返回 null。
     */
    public static Ep releaseAsset(String rawUrl) {
        String[] p = parseRelease(norm(rawUrl));
        if (p == null) return null;
        try {
            String api = "https://api.github.com/repos/" + p[0] + "/" + p[1] + "/releases/tags/" + p[2];
            JSONObject j = new JSONObject(read(api, "application/vnd.github+json", 12000, 15000));
            JSONArray assets = j.optJSONArray("assets");
            if (assets == null) return null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                if (!p[3].equals(a.optString("name", ""))) continue;
                long id = a.optLong("id", 0);
                if (id <= 0) continue;
                return new Ep("https://api.github.com/repos/" + p[0] + "/" + p[1] + "/releases/assets/" + id,
                        "application/octet-stream");
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static HttpURLConnection open(Ep ep, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(ep.url).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", ep.accept);
        c.setInstanceFollowRedirects(true);
        return c;
    }

    /** 一次性读成字符串（小文件用）。 */
    public static String read(String url, String accept, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = open(new Ep(norm(url), accept), connectMs, readMs);
        try {
            int code = c.getResponseCode();
            if (code != 200 && code != 206) throw new Exception("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    // ---------------- 地址解析 ----------------

    private static String norm(String url) {
        String u = url == null ? "" : url.trim();
        if (u.startsWith("http://")) u = "https://" + u.substring(7);
        return u;
    }

    private static void add(List<Ep> out, Ep ep) {
        for (Ep e : out) {
            if (e.url.equals(ep.url)) return;
        }
        out.add(ep);
    }

    /** raw.githubusercontent.com/{owner}/{repo}/{ref}/{path} → [owner, repo, ref, path] */
    private static String[] parseRaw(String u) {
        String host = "raw.githubusercontent.com/";
        int i = u.indexOf("://");
        if (i < 0) return null;
        String rest = u.substring(i + 3);
        if (!rest.startsWith(host)) return null;
        String[] seg = rest.substring(host.length()).split("/");
        if (seg.length < 4) return null;
        StringBuilder path = new StringBuilder();
        for (int k = 3; k < seg.length; k++) {
            if (k > 3) path.append('/');
            path.append(seg[k]);
        }
        return new String[]{seg[0], seg[1], seg[2], path.toString()};
    }

    /** github.com/{owner}/{repo}/releases/download/{tag}/{file} → [owner, repo, tag, file] */
    private static String[] parseRelease(String u) {
        String host = "github.com/";
        int i = u.indexOf("://");
        if (i < 0) return null;
        String rest = u.substring(i + 3);
        if (!rest.startsWith(host)) return null;
        String[] seg = rest.substring(host.length()).split("/");
        if (seg.length < 6) return null;
        if (!"releases".equals(seg[2]) || !"download".equals(seg[3])) return null;
        return new String[]{seg[0], seg[1], seg[4], seg[5]};
    }
}
