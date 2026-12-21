package app.biliparse;

import app.biliparse.model.Quality;
import app.biliparse.model.Stream;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

/** B 站接口：链接解析、wbi 签名、取流地址。对应 web 版 lib/bili.mjs。 */
public class BiliApi {

    public static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final String REFERER = "https://www.bilibili.com/";

    // 预编译正则：parseInput 每次解析都调用，避免重复编译
    private static final Pattern RE_BV = Pattern.compile("BV[0-9A-Za-z]{10}", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_AV = Pattern.compile("\\bav(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PAGE = Pattern.compile("[?&]p=(\\d+)");
    private static final Pattern RE_BARE = Pattern.compile("^(\\d{1,12})$");

    private static final int[] MIXIN_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19,
            29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    };

    public static final Map<Integer, String> QN_LABEL = new LinkedHashMap<Integer, String>() {{
        put(6, "240P"); put(16, "360P"); put(32, "480P"); put(64, "720P"); put(74, "720P60");
        put(80, "1080P"); put(112, "1080P+"); put(116, "1080P60"); put(120, "4K");
        put(125, "HDR"); put(126, "杜比视界"); put(127, "8K");
    }};

    public static class ApiException extends Exception {
        /**
         * 值得重试吗？
         * 4xx 是确定性错误（链接不对 / 权限不足 / 风控），重试没有意义；
         * 5xx 是服务端临时故障，重试有意义。
         */
        public final boolean retryable;

        public ApiException(String m) {
            this(m, false);
        }

        public ApiException(String m, boolean retryable) {
            super(m);
            this.retryable = retryable;
        }
    }

    private String buvid3 = "";
    private String buvid4 = "";
    private String mixin = "";
    private long mixinAt = 0;

    // ---------- 基础 HTTP ----------

    private String cookieHeader() {
        StringBuilder sb = new StringBuilder();
        if (!buvid3.isEmpty()) sb.append("buvid3=").append(buvid3);
        if (!buvid4.isEmpty()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("buvid4=").append(buvid4);
        }
        return sb.toString();
    }

    private HttpURLConnection open(String url, boolean follow, String range) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(follow);
        // 单次超时要压到整条解析预算之内：外层一轮只给 12 秒，
        // 这里连+读各 6 秒最坏 12 秒刚好收得住，不会拖过外层预算。
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", REFERER);
        c.setRequestProperty("Origin", "https://www.bilibili.com");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        c.setRequestProperty("Accept", "*/*");
        String ck = cookieHeader();
        if (!ck.isEmpty()) c.setRequestProperty("Cookie", ck);
        if (range != null) c.setRequestProperty("Range", range);
        return c;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8").trim();
    }

    public synchronized void ensureBuvid(boolean force) {
        if (!force && !buvid3.isEmpty() && !buvid4.isEmpty()) return;
        try {
            HttpURLConnection c = open("https://api.bilibili.com/x/frontend/finger/spi", true, null);
            if (c.getResponseCode() == 200) {
                JSONObject j = new JSONObject(readAll(c.getInputStream()));
                JSONObject d = j.optJSONObject("data");
                if (d != null) {
                    // 用 Net.s：字段是 JSON null 时 optString 会返回字符串 "null"，
                    // 那样 Cookie 会带上 buvid3=null，直接触发风控
                    buvid3 = Net.s(d, "b_3", buvid3);
                    buvid4 = Net.s(d, "b_4", buvid4);
                }
            }
        } catch (Exception ignored) {
            // 拿不到指纹也继续，通常会降级到更严格的校验
        }
    }

    /** 带 412 重试的 JSON 请求 */
    private JSONObject getJson(String url, String label) throws Exception {
        Exception last = null;
        for (int i = 0; i <= 3; i++) {
            HttpURLConnection c = null;
            try {
                c = open(url, true, null);
                int code = c.getResponseCode();
                String text = code >= 400 ? readAll(c.getErrorStream() == null ? c.getInputStream() : c.getErrorStream())
                        : readAll(c.getInputStream());
                if (text.startsWith("{")) {
                    JSONObject j = new JSONObject(text);
                    if (j.optInt("code", 0) == -412) {
                        if (i == 3) throw new ApiException(riskMessage());
                        ensureBuvid(true);
                        Thread.sleep(800L * (i + 1));
                        continue;
                    }
                    return j;
                }
                if (code == 412) {
                    if (i == 3) throw new ApiException(riskMessage());
                    ensureBuvid(true);
                    Thread.sleep(1000L * (i + 1));
                    continue;
                }
                throw new ApiException(label + "返回异常（HTTP " + code + "）", code >= 500);
            } catch (ApiException e) {
                // 5xx 值得重试；4xx（风控 412 已在上面单独处理）重试没有意义
                if (!e.retryable || i == 3) throw e;
                last = e;
                Thread.sleep(600L * (i + 1));
            } catch (Exception e) {
                last = e;
                if (i == 3) break;
                Thread.sleep(600L * (i + 1));
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw new ApiException(label + "请求失败：" + (last == null ? "未知错误" : last.getMessage()));
    }

    private static String riskMessage() {
        return "B站风控拦截（412）。常见原因：网络出口不在中国大陆（开着全局代理/VPN）。请让 bilibili.com 走直连后重试。";
    }

    // ---------- wbi 签名 ----------

    // 竞速时多个 provider 会并发调到这里，用 synchronized 防止重复请求 nav
    // 和 mixin/mixinAt 的写撕裂（先写 mixin 再写 mixinAt，顺序反了会读到半新半旧的值）。
    private synchronized String mixinKey() throws Exception {
        if (!mixin.isEmpty() && System.currentTimeMillis() - mixinAt < 6 * 3600 * 1000L) return mixin;
        JSONObject j = getJson("https://api.bilibili.com/x/web-interface/nav", "wbi 密钥");
        JSONObject d = j.optJSONObject("data");
        JSONObject img = d == null ? null : d.optJSONObject("wbi_img");
        if (img == null) throw new ApiException("获取 wbi 密钥失败");
        String a = Net.s(img, "img_url");
        String b = Net.s(img, "sub_url");
        if (a.isEmpty() || b.isEmpty()) throw new ApiException("获取 wbi 密钥失败");
        String raw = name(a) + name(b);
        StringBuilder sb = new StringBuilder();
        for (int idx : MIXIN_TAB) sb.append(idx < raw.length() ? raw.charAt(idx) : "");
        mixinAt = System.currentTimeMillis();
        mixin = sb.substring(0, Math.min(32, sb.length()));
        return mixin;
    }

    private static String name(String u) {
        int slash = u.lastIndexOf('/');
        String f = slash >= 0 ? u.substring(slash + 1) : u;
        int dot = f.indexOf('.');
        return dot >= 0 ? f.substring(0, dot) : f;
    }

    static String wbiSign(Map<String, String> params, String mixin) throws Exception {
        Map<String, String> p = new LinkedHashMap<>(params);
        p.put("wts", String.valueOf(System.currentTimeMillis() / 1000));
        List<String> keys = new ArrayList<>(p.keySet());
        Collections.sort(keys);
        StringBuilder q = new StringBuilder();
        for (String k : keys) {
            String v = p.get(k).replaceAll("[!'()*]", "");
            if (q.length() > 0) q.append('&');
            q.append(enc(k)).append('=').append(enc(v));
        }
        return q + "&w_rid=" + md5(q + mixin);
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    static String md5(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    // ---------- 链接解析 ----------

    public static class Resolved {
        public String bvid;
        public int page = 1;
    }

    /** 解析数字，溢出时给友好提示而不是抛 NumberFormatException。 */
    private static long parseLong(String s, String label) throws ApiException {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new ApiException(label + "超出范围：" + s);
        }
    }

    public Resolved parseInput(String text) throws Exception {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) throw new ApiException("请输入 B 站视频链接");
        if (s.matches("(?s).*(b23\\.tv|bili2233\\.cn|bili22\\.cn).*")) s = resolveShortLink(s);

        String bvid = "";
        long aid = 0;
        int page = 1;

        // BV 号大小写不敏感：分享文案里偶见全小写 bv，识别后统一规范成大写前缀
        Matcher bv = RE_BV.matcher(s);
        if (bv.find()) bvid = "BV" + bv.group().substring(2);

        Matcher av = RE_AV.matcher(s);
        if (av.find() && bvid.isEmpty()) aid = parseLong(av.group(1), "av 号");

        Matcher pp = RE_PAGE.matcher(s);
        if (pp.find()) page = Math.max(1, (int) Math.min(Integer.MAX_VALUE, parseLong(pp.group(1), "分 P 编号")));

        if (bvid.isEmpty() && aid == 0) {
            Matcher bare = RE_BARE.matcher(s);
            if (bare.find()) aid = parseLong(bare.group(1), "av 号");
            else throw new ApiException("没识别出 BV 号 / av 号，请检查链接");
        }
        if (bvid.isEmpty()) {
            JSONObject v = getJson("https://api.bilibili.com/x/web-interface/view?aid=" + aid, "视频信息");
            if (v.optInt("code", 0) != 0) throw new ApiException(friendly(v));
            String bvidNew = Net.s(v.getJSONObject("data"), "bvid");
            if (bvidNew.isEmpty()) throw new ApiException("视频信息里没有 bvid（接口返回结构变了）");
            bvid = bvidNew;
        }
        Resolved r = new Resolved();
        r.bvid = bvid;
        r.page = page;
        return r;
    }

    private String resolveShortLink(String text) throws Exception {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:b23\\.tv|bili2233\\.cn|bili22\\.cn)/([A-Za-z0-9]+)").matcher(text);
        if (!m.find()) return text;
        String code = m.group(1);
        Exception last = null;
        // DNS 偶发失败（尤其挂着代理时）重试一次。
        // 重试次数不能多：每次尝试 × 2 个域名 × 5 跳 × 12 秒 = 120 秒，
        // 外层整条解析链只有 45 秒预算，多试也是白试。
        for (int attempt = 0; attempt < 2; attempt++) {
            String[] hosts = {"https://b23.tv/", "https://bili2233.cn/"};
            for (String host : hosts) {
                try {
                    String url = host + code;
                    String finalUrl = follow(url);
                    if (finalUrl.matches("(?s).*bilibili\\.com/video/.*")) return finalUrl;
                } catch (Exception e) {
                    last = e;
                }
            }
            if (attempt == 0) Thread.sleep(400L);
        }
        String reason = last == null ? "未知错误" : (last.getMessage() == null ? last.toString() : last.getMessage());
        throw new ApiException("短链解析失败（" + reason + "）。可以先把链接分享到浏览器打开，复制完整链接再试。");
    }

    private String follow(String url) throws Exception {
        // 跳转次数收到 3：b23.tv 正常 1-2 跳就到目标，再多跳通常是跳转环
        for (int i = 0; i < 3; i++) {
            HttpURLConnection c = open(url, false, null);
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (loc == null) return url;
            if (!loc.startsWith("http")) {
                java.net.URI base = new java.net.URI(url);
                loc = base.resolve(loc).toString();
            }
            url = loc;
            if (url.matches("(?s).*bilibili\\.com/video/.*")) return url;
        }
        return url;
    }

    // ---------- 视频信息 ----------

    public JSONObject getView(String bvid) throws Exception {
        JSONObject j = getJson("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid, "视频信息");
        if (j.optInt("code", 0) != 0) throw new ApiException(friendly(j));
        return j.getJSONObject("data");
    }

    // ---------- 取流 ----------

    public JSONObject getPlayUrl(String bvid, long cid, int qn) throws Exception {
        ensureBuvid(false);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("bvid", bvid);
        p.put("cid", String.valueOf(cid));
        p.put("fnval", "4048");
        p.put("fourk", "1");
        p.put("dm_img_list", "[]");
        p.put("dm_img_str", "V2ViR0wgMS4wIChPcGVuR0wgRVMgMi4wIENocm9taXVtKQ");
        p.put("dm_cover_img_str",
                "QU5HTEUgKEludGVsLCBJbnRlbChSKSBVSEQgR3JhcGhpY3MgNjMwICgweDAwMDAzRTlCKSBEaXJlY3QzRDExIHZzXzVfMCBwc181XzApLCBvciBzaW1pbGFy");
        p.put("dm_img_inter", "{\"ds\":[],\"wh\":[0,0,0],\"of\":[0,0,0]}");
        if (qn > 0) p.put("qn", String.valueOf(qn));
        p.put("try_look", "1");

        String qs = wbiSign(p, mixinKey());
        JSONObject j = getJson("https://api.bilibili.com/x/player/wbi/playurl?" + qs, "取流地址");
        if (j.optInt("code", 0) != 0) throw new ApiException(friendly(j));
        JSONObject d = j.optJSONObject("data");
        if (d == null || (d.optJSONObject("dash") == null && d.optJSONArray("durl") == null)) {
            throw new ApiException("该视频没有可用的播放地址（可能是付费/地区限制）");
        }
        return d;
    }

    /**
     * 稳定下载用：取渐进式 MP4（视频+音频已封装在一起，无需重封装，也没有 B 帧时序问题）。
     * fnval=0 时 B站 返回 durl 数组；清晰度上限通常 720P，但对下载稳定性来说最省事。
     */
    public JSONObject getPlayUrlProgressive(String bvid, long cid, int qn) throws Exception {
        ensureBuvid(false);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("bvid", bvid);
        p.put("cid", String.valueOf(cid));
        p.put("fnval", "0");
        p.put("fourk", "0");
        if (qn > 0) p.put("qn", String.valueOf(qn));
        p.put("try_look", "1");
        String qs = wbiSign(p, mixinKey());
        JSONObject j = getJson("https://api.bilibili.com/x/player/wbi/playurl?" + qs, "取渐进式地址");
        if (j.optInt("code", 0) != 0) throw new ApiException(friendly(j));
        JSONObject d = j.optJSONObject("data");
        if (d == null || d.optJSONArray("durl") == null || d.optJSONArray("durl").length() == 0) {
            throw new ApiException("该视频没有渐进式 MP4（可切到高清优先模式）");
        }
        return d;
    }

    private static String friendly(JSONObject j) {
        String code = Net.s(j, "code");
        if ("-404".equals(code)) return "视频不存在或已被删除";
        if ("-403".equals(code)) return "没有访问权限（可能是私有/充电视频）";
        if ("62002".equals(code)) return "视频不可见（可能是私密视频）";
        if ("62004".equals(code)) return "视频审核中";
        return "B站接口返回错误：" + Net.s(j, "message", code);
    }

    // ---------- 清晰度 ----------

    public static List<Quality> qualities(JSONObject dash) {
        List<Quality> out = new ArrayList<>();
        if (dash == null) return out;
        JSONArray videos = dash.optJSONArray("video");
        if (videos == null) return out;
        Map<Integer, Quality> byQn = new LinkedHashMap<>();
        for (int i = 0; i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v == null) continue;
            int qn = v.optInt("id", 0);
            Quality q = byQn.get(qn);
            if (q == null) {
                q = new Quality();
                q.qn = qn;
                q.label = QN_LABEL.containsKey(qn) ? QN_LABEL.get(qn) : (v.optInt("height", 0) + "P");
                q.height = v.optInt("height", 0);
                q.frameRate = Net.s(v, "frameRate");
                byQn.put(qn, q);
            }
        }
        out.addAll(byQn.values());
        Collections.sort(out, (a, b) -> b.qn - a.qn);
        return out;
    }

    public static Stream pickStream(JSONObject dash, int qn) throws Exception {
        if (dash == null) throw new ApiException("没有找到可用的视频流");
        JSONArray videos = dash.optJSONArray("video");
        if (videos == null || videos.length() == 0) throw new ApiException("没有找到可用的视频流");
        JSONObject chosen = null;
        for (int i = 0; i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v != null && v.optInt("id", 0) == qn && Net.s(v, "codecs").toLowerCase(Locale.US).startsWith("avc")) {
                chosen = v;
                break;
            }
        }
        if (chosen == null) {
            for (int i = 0; i < videos.length(); i++) {
                JSONObject v = videos.optJSONObject(i);
                if (v != null && v.optInt("id", 0) == qn) { chosen = v; break; }
            }
        }
        if (chosen == null) {
            // 请求的清晰度没有（典型场景：1080P+ 要登录，playurl 只给了低档）。
            // 不能直接拿 videos[0] —— 那通常是最低档，界面却还显示着用户选的清晰度。
            // 取「不超过请求值的最高档」（B 站播放器同款策略），实在没有就取高于请求的最低档。
            int bestBelow = -1, bestAbove = Integer.MAX_VALUE;
            for (int i = 0; i < videos.length(); i++) {
                JSONObject v = videos.optJSONObject(i);
                if (v == null) continue;
                int id = v.optInt("id", 0);
                if (id <= qn && id > bestBelow) bestBelow = id;
                if (id > qn && id < bestAbove) bestAbove = id;
            }
            int target = bestBelow > 0 ? bestBelow
                    : (bestAbove != Integer.MAX_VALUE ? bestAbove : -1);
            if (target > 0) {
                // 同一档优先 avc（解码兼容性最好）
                for (int i = 0; i < videos.length(); i++) {
                    JSONObject v = videos.optJSONObject(i);
                    if (v != null && v.optInt("id", 0) == target
                            && Net.s(v, "codecs").toLowerCase(Locale.US).startsWith("avc")) {
                        chosen = v;
                        break;
                    }
                }
                if (chosen == null) {
                    for (int i = 0; i < videos.length(); i++) {
                        JSONObject v = videos.optJSONObject(i);
                        if (v != null && v.optInt("id", 0) == target) { chosen = v; break; }
                    }
                }
            }
        }
        if (chosen == null) chosen = videos.optJSONObject(0);
        if (chosen == null) throw new ApiException("没有找到可用的视频流");

        Stream s = new Stream();
        s.videoUrl = firstUrl(chosen);

        JSONArray audios = dash.optJSONArray("audio");
        if (audios != null && audios.length() > 0) {
            JSONObject best = null;
            long bestBw = -1;
            for (int i = 0; i < audios.length(); i++) {
                JSONObject a = audios.optJSONObject(i);
                if (a == null) continue;
                long bw = a.optLong("bandwidth", 0);
                if (bw > bestBw) { bestBw = bw; best = a; }
            }
            if (best != null) s.audioUrl = firstUrl(best);
        }
        return s;
    }

    private static String firstUrl(JSONObject o) throws Exception {
        List<String> urls = new ArrayList<>();
        // 全部走 Net.s：baseUrl 为 JSON null 时 optString 会返回字符串 "null"，
        // 那样就会拿 "null" 当直链去请求，真正的 backupUrl 反而永远用不上
        String base = Net.s(o, "baseUrl");
        if (!base.isEmpty()) urls.add(base);
        String base2 = Net.s(o, "base_url");
        if (!base2.isEmpty()) urls.add(base2);
        JSONArray bu = o.optJSONArray("backupUrl");
        if (bu != null) for (int i = 0; i < bu.length(); i++) {
            String u = Net.s(bu, i);
            if (!u.isEmpty()) urls.add(u);
        }
        JSONArray bu2 = o.optJSONArray("backup_url");
        if (bu2 != null) for (int i = 0; i < bu2.length(); i++) {
            String u = Net.s(bu2, i);
            if (!u.isEmpty()) urls.add(u);
        }
        if (urls.isEmpty()) throw new ApiException("取流地址为空");
        return urls.get(0);
    }
}
