package app.biliparse;

import app.biliparse.model.Parsed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析接口抽象：一个接口可以支持多个平台，统一产出 {@link Parsed}。
 * 上层只关心是 DASH（需要合并）、单文件 mp4，还是图文。
 *
 * 现有接口（2026-11-29 手机网络实测）：
 * - B 站官方     DASH 全画质（需合并）
 * - BugPk B 站   单 mp4 1080
 * - BugPk 抖音    单 mp4 原画 / 图集 / 实况
 * - 星之阁 抖音   720p 兜底
 * - BugPk 快手    单 mp4 / 图集
 * - BugPk 小红书  图文 images[] / 视频
 * - BugPk 微博    原链 + weibo Referer（代理链国内不通，已解包）
 * - vxTwitter    X / 推特（国内可用）
 * - fxTwitter    X 兜底（部分网络不可达）
 * - tikwm        TikTok 免 key（视频 CDN 国内多不通）
 */
public abstract class Provider {

    // 预编译高频正则（链接提取在解析路径上反复调用）
    static final Pattern RE_URL = Pattern.compile("https?://[^\\s，。、\"']+");
    static final Pattern RE_BV = Pattern.compile("BV[0-9A-Za-z]{10}");
    static final Pattern RE_ID19 = Pattern.compile("\\b(\\d{19})\\b");
    static final Pattern RE_TWEET = Pattern.compile("(?:twitter|x)\\.com/([^/\\s]+)/status/(\\d+)");

    public final String id;
    public final String name;
    /** 支持的平台 key，可以是多个；"*" 表示任意平台（聚合接口）。 */
    public final List<String> platforms;

    protected Provider(String id, String name, String... platforms) {
        this.id = id;
        this.name = name;
        this.platforms = new ArrayList<>();
        for (String p : platforms) this.platforms.add(p);
    }

    public boolean supports(String platform) {
        return platforms.contains("*") || platforms.contains(platform);
    }

    public String platformLabel() {
        StringBuilder sb = new StringBuilder();
        for (String p : platforms) {
            if ("*".equals(p)) return "全平台";
            if (sb.length() > 0) sb.append("/");
            sb.append(Platforms.label(p));
        }
        return sb.toString();
    }

    public abstract Parsed parse(String text, BiliApi api) throws Exception;

    /** 返回毫秒耗时；失败抛异常。 */
    public abstract long test(BiliApi api) throws Exception;

    // ---------------- 注册表 ----------------

    private static final List<Provider> ALL = new ArrayList<>();

    static {
        ALL.add(new BiliOfficial());
        ALL.add(new Bugpk("bili"));
        ALL.add(new Bugpk("douyin"));
        ALL.add(new XingzhigeDouyin());
        ALL.add(new KuaishouLocal());
        ALL.add(new BugpkKuaishou());
        ALL.add(new BugpkXhs());
        ALL.add(new BugpkWeibo());
        ALL.add(new TwitterSyn());
        ALL.add(new Twitter("vx", "vxTwitter", "https://api.vxtwitter.com/"));
        ALL.add(new Twitter("fx", "fxTwitter", "https://api.fxtwitter.com/"));
        ALL.add(new Twitter("fixvx", "fixvx X", "https://api.fixvx.com/"));
        ALL.add(new Tikwm());
    }

    public static List<Provider> all() {
        return new ArrayList<>(ALL);
    }

    public static List<String> ids() {
        List<String> out = new ArrayList<>();
        for (Provider p : ALL) out.add(p.id);
        return out;
    }

    public static Provider byId(String id) {
        for (Provider p : ALL) if (p.id.equals(id)) return p;
        return null;
    }

    public static List<Provider> forPlatform(String platform) {
        List<Provider> out = new ArrayList<>();
        for (Provider p : ALL) if (p.supports(platform)) out.add(p);
        return out;
    }

    public static String platformOf(String text) {
        return Platforms.detect(text);
    }

    // ---------------- 自动策略：预算 + 竞速 ----------------

    /** 第一轮：只试测速最快的那一个，最多等这么久（毫秒）。 */
    private static final long FIRST_ROUND_BUDGET_MS = 12_000L;
    /** 整条解析链的总预算（毫秒）：超了就收手，绝不无限等。 */
    private static final long TOTAL_BUDGET_MS = 45_000L;
    /** 失败接口的惩罚耗时（毫秒）：让它沉底，别每次都排在第一个白等一轮超时。 */
    private static final long FAIL_PENALTY_MS = 15_000L;
    /** 第二轮并发竞速时最多同时试几个接口（别把第三方打爆）。 */
    private static final int RACE_MAX = 3;

    /**
     * 自动策略：手动指定优先，其余按测速缓存从快到慢。
     *
     * 预算：整条链最多 TOTAL_BUDGET_MS（45 秒）。
     * 第一轮只试测速最快的那一个，最多等 FIRST_ROUND_BUDGET_MS（12 秒）；
     * 它失败后，剩下的接口并发竞速，谁先成功用谁（谁先成功就返回，其余取消）。
     * 手动指定（manual）保持串行单接口行为，不并发。
     *
     * 每次尝试的耗时会写回缓存（失败写惩罚值），下次排序更准。
     */
    public static Parsed parseAuto(String text, BiliApi api, ParseConfig cfg) throws Exception {
        String platform = Platforms.detect(text);
        if (Platforms.YOUTUBE.equals(platform) || Platforms.INSTAGRAM.equals(platform)) {
            throw new Exception(Platforms.label(platform) + " 国内直连不可用（CDN 被墙），暂不支持");
        }
        List<Provider> candidates = forPlatform(platform);
        if (candidates.isEmpty()) {
            throw new Exception("识别不出平台：目前支持 B 站 / 抖音 / 快手 / 小红书 / 微博 / X / TikTok");
        }

        boolean manual = "manual".equals(cfg.strategy());
        List<Provider> ordered = orderCandidates(candidates, platform, cfg, manual);
        long deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS;

        // 并发写（竞速时多个线程同时记错），所以用同步 map
        Map<String, Exception> errors = Collections.synchronizedMap(new LinkedHashMap<String, Exception>());
        ExecutorService pool = Executors.newFixedThreadPool(1 + RACE_MAX, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "biliparse-parse");
                t.setDaemon(true);   // 卡在 socket 读上的线程不该拖住进程
                return t;
            }
        });
        try {
            if (manual) {
                // 手动指定：串行，不并发
                for (Provider p : ordered) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        errors.put(p.name, timeoutError(0));
                        break;
                    }
                    Parsed r = tryOne(pool, p, text, api, cfg, platform, left, errors);
                    if (r != null) return r;
                }
            } else {
                Provider first = ordered.get(0);
                long left = deadline - System.currentTimeMillis();
                // 只有一个接口时没有「换下一个」这条退路，直接给满预算
                long budget = ordered.size() == 1 ? left : Math.min(FIRST_ROUND_BUDGET_MS, left);
                Parsed r = tryOne(pool, first, text, api, cfg, platform, budget, errors);
                if (r != null) return r;

                // 第二轮：剩下的接口并发竞速，谁先成功用谁
                List<Provider> rest = new ArrayList<>(
                        ordered.subList(1, Math.min(ordered.size(), 1 + RACE_MAX)));
                r = race(pool, rest, text, api, cfg, platform, deadline, errors);
                if (r != null) return r;
            }
        } finally {
            pool.shutdownNow();
        }
        // 全失败时把每个接口的报错都带上，方便用户判断是链接问题、接口问题还是网络问题
        throw buildFailure(platform, errors, deadline);
    }

    /** 候选排序：手动指定的排第一，其余按测速耗时从快到慢。 */
    private static List<Provider> orderCandidates(List<Provider> candidates, String platform,
                                                  ParseConfig cfg, boolean manual) {
        List<Provider> ordered = new ArrayList<>();
        if (manual) {
            Provider chosen = byId(cfg.provider(platform));
            if (chosen != null && chosen.supports(platform)) ordered.add(chosen);
        }
        List<Provider> rest = new ArrayList<>(candidates);
        rest.removeAll(ordered);
        Collections.sort(rest, new Comparator<Provider>() {
            @Override
            public int compare(Provider a, Provider b) {
                long sa = cfg.speed(a.id);
                long sb = cfg.speed(b.id);
                if (sa <= 0 && sb <= 0) return 0;
                if (sa <= 0) return 1;
                if (sb <= 0) return -1;
                return Long.compare(sa, sb);
            }
        });
        ordered.addAll(rest);

        // 快手有本地解析（不走第三方接口）：自动模式下永远排第一个试
        if (!manual && Platforms.KUAISHOU.equals(platform)) {
            for (int i = 0; i < ordered.size(); i++) {
                if ("kuaishou_local".equals(ordered.get(i).id)) {
                    ordered.add(0, ordered.remove(i));
                    break;
                }
            }
        }
        return ordered;
    }

    /**
     * 试一个接口，最多等 budgetMs。成功返回 Parsed，失败返回 null（错误记进 errors）。
     * 超时 / 失败都会写回测速缓存：失败用惩罚值 max(旧值, 15 秒)，让它沉底。
     */
    private static Parsed tryOne(ExecutorService pool, Provider p, String text, BiliApi api,
                                 ParseConfig cfg, String platform, long budgetMs,
                                 Map<String, Exception> errors) {
        Future<Parsed> f = pool.submit((Callable<Parsed>) () -> {
            long t0 = System.currentTimeMillis();
            Parsed r = p.parse(text, api);
            cfg.recordSpeed(p.id, System.currentTimeMillis() - t0);
            return r;
        });
        try {
            Parsed r = f.get(Math.max(1L, budgetMs), TimeUnit.MILLISECONDS);
            if (r == null) {
                errors.put(p.name, new Exception("接口没有返回结果"));
                markFailed(cfg, p);
                return null;
            }
            r.providerId = p.id;
            if (Platforms.UNKNOWN.equals(r.platform)) r.platform = platform;
            return r;
        } catch (TimeoutException te) {
            f.cancel(true);
            errors.put(p.name, timeoutError(budgetMs));
            markFailed(cfg, p);
            return null;
        } catch (ExecutionException ee) {
            Throwable c = ee.getCause();
            errors.put(p.name, c instanceof Exception ? (Exception) c : new Exception(String.valueOf(c)));
            markFailed(cfg, p);
            return null;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            errors.put(p.name, new Exception("解析被中断"));
            markFailed(cfg, p);
            return null;
        }
    }

    /**
     * 第二轮：并发竞速，谁先成功用谁；总预算用完就收手。
     * 成功即返回，其余 Future 全部取消。
     */
    private static Parsed race(ExecutorService pool, List<Provider> rest, String text, BiliApi api,
                               ParseConfig cfg, String platform, long deadline,
                               Map<String, Exception> errors) throws Exception {
        if (rest.isEmpty()) return null;
        CompletionService<Parsed> cs = new ExecutorCompletionService<>(pool);
        Map<Future<Parsed>, Provider> owner = new HashMap<>();
        Parsed winner = null;
        for (final Provider p : rest) {
            Future<Parsed> f = cs.submit((Callable<Parsed>) () -> {
                try {
                    long t0 = System.currentTimeMillis();
                    Parsed r = p.parse(text, api);
                    cfg.recordSpeed(p.id, System.currentTimeMillis() - t0);
                    return r;
                } catch (Exception e) {
                    errors.put(p.name, e);
                    // 被取消（另一个接口赢了）的接口是健康的，不能给它记失败惩罚。
                    // 否则健康的接口仅仅因为输掉竞速就被沉到速度排序底部。
                    if (!Thread.currentThread().isInterrupted()) markFailed(cfg, p);
                    throw e;
                }
            });
            owner.put(f, p);
        }
        try {
            // 必须记录「还有几个任务没消费」：poll(timeout) 在队列空时会阻塞到 timeout 用完，
            // 不计数的话所有接口秒内全失败后还会干等到 45 秒总预算（把预算当成最短等待了）。
            int remaining = rest.size();
            while (remaining > 0) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                Future<Parsed> f = cs.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) break;   // 总预算用完
                remaining--;            // 消费一个就减一个，全消费完立即退出
                Provider p = owner.get(f);
                try {
                    Parsed r = f.get();
                    if (r != null) {
                        r.providerId = p.id;
                        if (Platforms.UNKNOWN.equals(r.platform)) r.platform = platform;
                        winner = r;
                        break;
                    }
                    if (p != null) errors.put(p.name, new Exception("接口没有返回结果"));
                } catch (ExecutionException ee) {
                    // 失败原因已经在提交任务时记进 errors 了
                } catch (CancellationException ce) {
                    // 被取消，忽略
                }
            }
        } finally {
            // 谁先成功谁赢，剩下的全部取消
            for (Future<Parsed> f : owner.keySet()) f.cancel(true);
        }
        if (winner == null) {
            // 没轮到的（超时 / 卡住）也补一条说明
            for (Provider p : rest) {
                if (!errors.containsKey(p.name)) errors.put(p.name, timeoutError(0));
            }
        }
        return winner;
    }

    /** 失败退速：惩罚值 = max(旧值, 15 秒)，让坏接口沉底。 */
    private static void markFailed(ParseConfig cfg, Provider p) {
        try {
            cfg.recordSpeed(p.id, Math.max(cfg.speed(p.id), FAIL_PENALTY_MS));
        } catch (Throwable ignored) {
        }
    }

    private static Exception timeoutError(long budgetMs) {
        if (budgetMs <= 0) return new Exception("已超过解析总预算");
        return new Exception("接口超时（超过 " + (budgetMs / 1000) + " 秒）");
    }

    /** 全失败时的报错：把每个接口的原因都列出来，而不是只报最后一个。 */
    private static Exception buildFailure(String platform, Map<String, Exception> errors, long deadline) {
        StringBuilder sb = new StringBuilder();
        sb.append("识别为「").append(Platforms.label(platform)).append("」，");
        // errors 是并发写的同步 map，遍历时必须自己加锁
        synchronized (errors) {
            if (errors.isEmpty()) {
                sb.append("所有接口都失败了");
            } else {
                sb.append("所有接口都失败了：");
                boolean first = true;
                for (Map.Entry<String, Exception> e : errors.entrySet()) {
                    if (!first) sb.append("；");
                    first = false;
                    Exception ex = e.getValue();
                    sb.append(e.getKey()).append("→")
                            .append(ex.getMessage() == null ? ex.toString() : ex.getMessage());
                }
            }
        }
        if (System.currentTimeMillis() >= deadline) {
            sb.append("（已超过 ").append(TOTAL_BUDGET_MS / 1000).append(" 秒总预算）");
        }
        return new Exception(sb.toString());
    }

    // ---------------- 工具 ----------------

    static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    /**
     * 取字段，JSON null 也当空串（Android 的 optString 会把 null 变成 "null"）。
     * 值是对象/数组时也当空：否则微博 / TikTok 这类接口会把整段 JSON 当成作者名显示出来。
     */
    static String str(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        if (v instanceof JSONObject || v instanceof JSONArray) return "";
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }

    static long num(JSONObject o, String key) {
        if (o == null) return 0;
        Object v = o.opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 从作者对象里挑第一个非空 ID（各平台命名不一，容错）。
     * 注意：author 可能是字符串（快手 BugPk 就是），返回空串。
     */
    static String firstId(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            String v = str(o, k);
            if (!v.isEmpty() && !"0".equals(v)) return v;
        }
        return "";
    }

    /** 拼各平台作者主页 URL；拿不到 ID 就返回空串，按钮自动隐藏。 */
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

    /** X/Twitter 语义映射：favorite=点赞、retweet=转发、bookmark=收藏、views.count=播放。 */
    static void fillXStats(Parsed p, JSONObject o) {
        if (o == null) return;
        p.likeCount = pick(p.likeCount, numAny(o, "favorite_count", "favoriteCount", "likes"));
        p.forwardCount = pick(p.forwardCount, numAny(o, "retweet_count", "retweetCount", "shares"));
        p.commentCount = pick(p.commentCount, numAny(o, "reply_count", "replyCount", "comments"));
        p.favoriteCount = pick(p.favoriteCount, numAny(o, "bookmark_count", "bookmarkCount"));
        JSONObject views = o.optJSONObject("views");
        if (views != null) p.viewCount = pick(p.viewCount, num(views, "count"));
    }

    /** 依次尝试多个候选字段名，取第一个非零值（各平台/接口字段命名不一，容错用）。 */
    static long numAny(JSONObject o, String... keys) {
        if (o == null) return 0;
        for (String k : keys) {
            long v = num(o, k);
            if (v != 0) return v;
        }
        return 0;
    }

    /**
     * 从「扁平结构」里尽力提取通用统计（播放/点赞/评论/转发/收藏）。
     * 各平台字段名不同，这里把常见候选都列上；没有的字段保持 0。
     */
    /** 只写非零值：用于多次 fillStats 叠加（先具体层、后兜底层，不被 0 覆盖）。 */
    private static long pick(long current, long candidate) {
        return candidate > 0 ? candidate : current;
    }

    static void fillStats(Parsed p, JSONObject o) {
        if (o == null) return;
        // 全部用局部变量，无共享状态（解析在线程池并发跑，不能用静态槽）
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
        // 嵌套对象：X syndication 的 views.count / B站 stat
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

        p.viewCount = view;
        p.likeCount = like;
        p.commentCount = comment;
        p.forwardCount = fwd;
        p.favoriteCount = fav;
        p.coinCount = coin;
        p.danmakuCount = danmaku;
    }

    static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            Object v = a.opt(i);
            if (v instanceof String) {
                String s = (String) v;
                if (s.startsWith("http")) out.add(s);
            }
        }
        return out;
    }

    static String https(String url) {
        if (url == null) return "";
        if (url.startsWith("//")) return "https:" + url;
        if (url.startsWith("http://")) return "https://" + url.substring(7);
        return url;
    }

    static String get(String url, String ua) throws Exception {
        return get(url, ua, null);
    }

    /**
     * 解析用的第三方接口超时：这里等的是 JSON 返回，不是大文件，
     * 所以比通用下载短得多（原来 15s/25s，被墙时会白等 40 秒）。
     */
    private static final int API_CONNECT_MS = 6000;
    private static final int API_READ_MS = 10000;

    static String get(String url, String ua, String referer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(API_CONNECT_MS);
            c.setReadTimeout(API_READ_MS);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Accept", "application/json, */*");
            if (referer != null) c.setRequestProperty("Referer", referer);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new Exception("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String body = new String(bos.toByteArray(), "UTF-8").trim();
            if (body.isEmpty()) throw new Exception("HTTP " + code + " 空响应");
            return body;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 取 JSON，带重试。鉴权拦截/限流通常返回 200 的 HTML 页面或 Cloudflare 挑战页，
     * 所以除了异常，「不是 JSON」也算失败；每次失败间隔 400ms 再试。
     */
    static JSONObject getJson(String url, String ua, int tries) throws Exception {
        Exception last = null;
        for (int i = 0; i < Math.max(1, tries); i++) {
            try {
                String body = get(url, ua, null);
                String t = body.trim();
                if (t.startsWith("<")) throw new Exception("接口返回网页（被拦截或限流）");
                return new JSONObject(t);
            } catch (Exception e) {
                last = e;
                if (i + 1 < tries) {
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }
        throw last == null ? new Exception("接口无响应") : last;
    }

    static String firstLink(String text) {
        String link = Platforms.firstLink(text);
        return link == null ? (text == null ? "" : text.trim()) : link;
    }

    /** 跟随短链跳转（小红书 xhslink、微博 t.cn 这类要落到带参数的完整地址）。 */
    static String resolveRedirect(String url, String ua) {
        String cur = url;
        try {
            for (int i = 0; i < 5; i++) {
                HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", ua);
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || (code != 301 && code != 302 && code != 303 && code != 307 && code != 308)) {
                    return cur;
                }
                cur = new URL(new URL(cur), loc).toString();
            }
        } catch (Exception ignored) {
        }
        return cur;
    }

    static String biliLink(String text) {
        Matcher m = RE_URL.matcher(text == null ? "" : text);
        while (m.find()) {
            String u = m.group();
            if (u.contains("bilibili.com") || u.contains("b23.tv")) return u;
        }
        Matcher bv = RE_BV.matcher(text == null ? "" : text);
        if (bv.find()) return "https://www.bilibili.com/video/" + bv.group();
        return text == null ? "" : text.trim();
    }

    static String douyinLink(String text) {
        Matcher m = RE_URL.matcher(text == null ? "" : text);
        while (m.find()) {
            String u = m.group();
            if (u.contains("douyin.com")) return u;
        }
        Matcher id = RE_ID19.matcher(text == null ? "" : text);
        if (id.find()) return "https://www.douyin.com/video/" + id.group(1);
        return text == null ? "" : text.trim();
    }

    // ---------------- 具体接口 ----------------

    /** B 站官方：画质最全，DASH 需要合并。 */
    static class BiliOfficial extends Provider {
        BiliOfficial() {
            super("bili_official", "B 站官方", "bili");
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            BiliApi.Resolved r = api.parseInput(text);
            JSONObject view = api.getView(r.bvid);
            JSONArray pages = view.optJSONArray("pages");
            long cidLocal = view.optLong("cid", 0);
            if (pages != null && pages.length() > 0) {
                int idx = Math.min(Math.max(0, r.page - 1), pages.length() - 1);
                JSONObject p = pages.optJSONObject(idx);
                if (p != null) cidLocal = p.optLong("cid", cidLocal);
            }
            JSONObject play = api.getPlayUrl(r.bvid, cidLocal, 127);
            JSONObject dash = play.optJSONObject("dash");
            if (dash == null) throw new Exception("没有 DASH 流（可能是付费/地区限制）");

            Parsed p = new Parsed();
            p.platform = Platforms.BILI;
            p.bvid = r.bvid;
            p.cid = cidLocal;
            p.dash = dash;
            p.qualities = BiliApi.qualities(dash);
            p.title = Net.s(view, "title");
            JSONObject owner = view.optJSONObject("owner");
            p.author = owner == null ? "" : Net.s(owner, "name");
            if (owner != null) {
                p.authorMid = Net.s(owner, "mid");
                p.authorHomeUrl = homeUrl(Platforms.BILI, p.authorMid);
            }
            p.cover = https(Net.s(view, "pic"));
            p.durationMs = view.optLong("duration", 0) * 1000;
            fillStats(p, view); // B站 stat：view/like/favorite/reply/coin/share/danmaku
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            api.getView("BV1bqy5zJE3W");
            return System.currentTimeMillis() - t;
        }
    }

    /** BugPk 公开接口：B 站 / 抖音，返回单个带音轨的 mp4（抖音还有图集和实况）。 */
    static class Bugpk extends Provider {
        final String plat;

        Bugpk(String platform) {
            super("bugpk_" + platform, "BugPk " + ("bili".equals(platform) ? "B站" : "抖音"), platform);
            this.plat = platform;
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = "bili".equals(plat) ? biliLink(text) : douyinLink(text);
            String endpoint = "bili".equals(plat)
                    ? "https://api.bugpk.com/api/bilibili?url="
                    : "https://api.bugpk.com/api/douyin?url=";
            JSONObject j = new JSONObject(get(endpoint + enc(link), Net.MOBILE_UA, "https://api.bugpk.com/"));
            if (j.optInt("code", 0) != 200) throw new Exception(str(j, "msg").isEmpty() ? "接口返回异常" : str(j, "msg"));
            JSONObject d = j.optJSONObject("data");
            if (d == null) throw new Exception("接口返回为空");

            Parsed p = new Parsed();
            p.platform = plat;
            p.title = firstNonEmpty(str(d, "title"), str(d, "desc"));
            p.cover = https(str(d, "cover"));
            JSONObject author = d.optJSONObject("author");
            p.author = author != null ? str(author, "name") : str(d, "auther");
            if (p.author.isEmpty()) {
                JSONObject user = d.optJSONObject("user");
                if (user != null) p.author = str(user, "name");
            }
            String aid = firstId(author, "sec_uid", "uid", "user_id", "id", "mid");
            if (aid.isEmpty()) {
                JSONObject user = d.optJSONObject("user");
                aid = firstId(user, "sec_uid", "uid", "user_id", "id", "mid");
            }
            if (aid.isEmpty()) aid = firstId(d, "sec_uid", "uid", "user_id", "author_id");
            if ("bili".equals(plat)) {
                p.authorMid = aid;
                p.authorHomeUrl = homeUrl(Platforms.BILI, aid);
            } else {
                p.authorHomeUrl = homeUrl(Platforms.DOUYIN, aid);
            }

            List<String> imgs = strings(d.optJSONArray("images"));
            String type = str(d, "type");
            p.fileUrl = https(str(d, "url"));
            if (p.fileUrl.isEmpty()) {
                JSONArray videos = d.optJSONArray("videos");
                if (videos != null && videos.length() > 0) {
                    JSONObject v = videos.optJSONObject(0);
                    if (v != null) {
                        p.fileUrl = https(str(v, "url"));
                        if (p.durationMs == 0) p.durationMs = num(v, "duration") * 1000;
                    }
                }
            }
            JSONArray backups = d.optJSONArray("video_backup");
            if (p.fileUrl.isEmpty() && backups != null && backups.length() > 0) {
                p.fileUrl = https(str(backups.optJSONObject(0), "url"));
            }
            if (p.fileUrl.isEmpty() && imgs.isEmpty()) throw new Exception("没拿到播放地址");

            if (p.fileUrl.isEmpty() || "image".equals(type) || "live".equals(type)) {
                if (!imgs.isEmpty()) {
                    p.kind = "images";
                    p.images = imgs;
                }
            }
            if (p.durationMs == 0) p.durationMs = (long) (d.optDouble("duration", 0) * 1000);
            p.width = (int) num(d, "width");
            p.height = (int) num(d, "height");
            fillStats(p, d);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            String sample = "bili".equals(plat)
                    ? "https://www.bilibili.com/video/BV1bqy5zJE3W"
                    : "https://www.douyin.com/video/7707660433071700410";
            long t = System.currentTimeMillis();
            parse(sample, api);
            return System.currentTimeMillis() - t;
        }
    }

    /** 星之阁：抖音 720p 兜底。 */
    static class XingzhigeDouyin extends Provider {
        XingzhigeDouyin() {
            super("xingzhige_douyin", "星之阁 抖音", Platforms.DOUYIN);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = douyinLink(text);
            JSONObject j = new JSONObject(get("https://api.xingzhige.com/API/douyin/?url=" + enc(link), Net.MOBILE_UA));
            if (j.optInt("code", -1) != 0) throw new Exception(str(j, "msg").isEmpty() ? "接口返回异常" : str(j, "msg"));
            JSONObject d = j.optJSONObject("data");
            JSONObject item = d == null ? null : d.optJSONObject("item");
            if (item == null) throw new Exception("接口返回为空");

            Parsed p = new Parsed();
            p.platform = Platforms.DOUYIN;
            p.title = firstNonEmpty(str(item, "title"), str(item, "desc"));
            p.cover = https(str(item, "cover"));
            JSONObject author = d.optJSONObject("author");
            if (author != null) {
                p.author = str(author, "name");
                String uid = firstId(author, "sec_uid", "uid", "user_id", "id");
                if (uid.isEmpty()) uid = firstId(item, "sec_uid", "uid", "user_id");
                p.authorHomeUrl = homeUrl(Platforms.DOUYIN, uid);
            }
            p.fileUrl = https(str(item, "url"));
            List<String> imgs = strings(item.optJSONArray("images"));
            if (p.fileUrl.isEmpty() && !imgs.isEmpty()) {
                p.kind = "images";
                p.images = imgs;
            }
            if (p.fileUrl.isEmpty() && p.images.isEmpty()) throw new Exception("没拿到播放地址");
            fillStats(p, item);
            fillStats(p, d); // item 没有时退回 data 层
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://www.douyin.com/video/7707660433071700410", api);
            return System.currentTimeMillis() - t;
        }
    }

    /** 快手本地解析：直接读分享页里内嵌的数据，不依赖任何第三方接口。 */
    static class KuaishouLocal extends Provider {
        KuaishouLocal() {
            super("kuaishou_local", "快手本地", Platforms.KUAISHOU);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            return KuaishouApi.parse(text);
        }

        @Override
        public long test(BiliApi api) throws Exception {
            return KuaishouApi.ping();
        }
    }

    /** BugPk 快手：第三方接口兜底（本地解析失败时用）。 */
    static class BugpkKuaishou extends Provider {
        BugpkKuaishou() {
            super("bugpk_kuaishou", "BugPk 快手", Platforms.KUAISHOU);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = firstLink(text);
            JSONObject j = new JSONObject(get("https://api.bugpk.com/api/kuaishou?url=" + enc(link),
                    Net.MOBILE_UA, "https://api.bugpk.com/"));
            if (j.optInt("code", 0) != 200) throw new Exception(str(j, "msg").isEmpty() ? "接口返回异常" : str(j, "msg"));
            JSONObject d = j.optJSONObject("data");
            if (d == null) throw new Exception("接口返回为空");

            Parsed p = new Parsed();
            p.platform = Platforms.KUAISHOU;
            p.title = firstNonEmpty(str(d, "title"), str(d, "caption"));
            // 快手 author 通常是字符串，但有些接口返回对象；先判类型，避免把整段 JSON 当作者名
            Object authorObj = d.opt("author");
            if (authorObj instanceof JSONObject) {
                p.author = str((JSONObject) authorObj, "name");
            } else {
                p.author = str(d, "author");
            }
            p.cover = https(str(d, "cover"));
            p.fileUrl = https(str(d, "url"));
            // 快手 BugPk 的 author 常是字符串没有 ID，只有当它是对象且带 id 时才填
            p.authorHomeUrl = homeUrl("kuaishou", firstId(d.optJSONObject("author"), "eid", "userEid", "user_id", "id"));
            List<String> imgs = strings(d.optJSONArray("images"));
            if (p.fileUrl.isEmpty() && !imgs.isEmpty()) {
                p.kind = "images";
                p.images = imgs;
            }
            if (p.fileUrl.isEmpty() && p.images.isEmpty()) throw new Exception("没拿到播放地址");
            fillStats(p, d);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://www.kuaishou.com/f/X7XA0IJXjQwr5mQ", api);
            return System.currentTimeMillis() - t;
        }
    }

    /** BugPk 小红书：图文 images[] / 视频（需要带 xsec_token 的完整分享链接）。 */
    static class BugpkXhs extends Provider {
        BugpkXhs() {
            super("bugpk_xhs", "BugPk 小红书", Platforms.XHS);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = firstLink(text);
            if (link.contains("xhslink.com")) link = resolveRedirect(link, Net.MOBILE_UA);
            JSONObject j = new JSONObject(get("https://api.bugpk.com/api/xhsjx?url=" + enc(link),
                    Net.MOBILE_UA, "https://api.bugpk.com/"));
            if (j.optInt("code", 0) != 200) {
                String msg = str(j, "msg");
                if (msg.contains("规范")) msg = "链接不规范：请从小红书「分享」复制完整链接（要带 xsec_token）";
                throw new Exception(msg.isEmpty() ? "接口返回异常" : msg);
            }
            JSONObject d = j.optJSONObject("data");
            if (d == null) throw new Exception("接口返回为空");

            Parsed p = new Parsed();
            p.platform = Platforms.XHS;
            p.title = firstNonEmpty(str(d, "title"), str(d, "desc"));
            JSONObject author = d.optJSONObject("author");
            if (author != null) {
                p.author = str(author, "name");
                String uid = firstId(author, "user_id", "uid", "id", "red_id");
                if (uid.isEmpty()) uid = firstId(d, "user_id", "author_id");
                p.authorHomeUrl = homeUrl(Platforms.XHS, uid);
            }
            p.cover = https(str(d, "cover"));
            List<String> imgs = strings(d.optJSONArray("images"));
            p.fileUrl = https(str(d, "url"));
            if (!imgs.isEmpty()) {
                p.kind = "images";
                p.images = imgs;
            } else if (p.fileUrl.isEmpty()) {
                throw new Exception("没拿到图片或播放地址");
            }
            fillStats(p, d);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://www.xiaohongshu.com/explore/6a840ef900000000270231e6", api);
            return System.currentTimeMillis() - t;
        }
    }

    /** BugPk 微博：接口给的代理链国内超时，这里解出原链，靠 weibo Referer 直连。 */
    static class BugpkWeibo extends Provider {
        BugpkWeibo() {
            super("bugpk_weibo", "BugPk 微博", Platforms.WEIBO);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = firstLink(text);
            if (link.contains("t.cn") || link.contains("weibo.cn")) link = resolveRedirect(link, Net.MOBILE_UA);
            JSONObject j = new JSONObject(get("https://api.bugpk.com/api/weibo?url=" + enc(link),
                    Net.MOBILE_UA, "https://api.bugpk.com/"));
            if (j.optInt("code", 0) != 200) throw new Exception(str(j, "msg").isEmpty() ? "接口返回异常" : str(j, "msg"));
            JSONObject d = j.optJSONObject("data");
            if (d == null) throw new Exception("接口返回为空");

            Parsed p = new Parsed();
            p.platform = Platforms.WEIBO;
            p.title = firstNonEmpty(str(d, "title"), str(d, "desc"));
            JSONObject author = d.optJSONObject("author");
            if (author != null) {
                p.author = str(author, "name");
                String uid = firstId(author, "id", "uid", "user_id");
                p.authorHomeUrl = homeUrl(Platforms.WEIBO, uid);
            }
            p.cover = https(Net.unwrapProxy(str(d, "cover")));
            p.fileUrl = https(Net.unwrapProxy(str(d, "url")));
            if (p.fileUrl.isEmpty()) {
                JSONArray backups = d.optJSONArray("video_backup");
                if (backups != null && backups.length() > 0) {
                    p.fileUrl = https(Net.unwrapProxy(str(backups.optJSONObject(0), "url")));
                }
            }
            if (p.fileUrl.isEmpty()) throw new Exception("没拿到播放地址");
            p.durationMs = num(d, "duration"); // 微博接口是毫秒
            fillStats(p, d);
            // 微博常把统计放在 numbers 对象里
            JSONObject numbers = d.optJSONObject("numbers");
            if (numbers != null) fillStats(p, numbers);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://weibo.com/tv/show/1034:4607838526570537", api);
            return System.currentTimeMillis() - t;
        }
    }

    /**
     * X 官方 syndication 嵌入接口：不需要 key，也不经过 Cloudflare 镜像（vx/fx 经常 403），
     * 是目前最稳的推文解析路线。token 算法来自冻结的嵌入页脚本，必须和 JS 一致。
     */
    static class TwitterSyn extends Provider {
        TwitterSyn() {
            super("twitter_syn", "X 嵌入接口", Platforms.TWITTER);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            Matcher m = RE_TWEET.matcher(text == null ? "" : text);
            if (!m.find()) throw new Exception("没识别出推文链接");
            String id = m.group(2);
            String token = xToken(id);
            String url = "https://cdn.syndication.twimg.com/tweet-result?id=" + id + "&lang=zh-cn&token=" + token;
            JSONObject j = new JSONObject(get(url, Net.MOBILE_UA));
            if (j.length() == 0) throw new Exception("推文数据为空（可能已删除或受保护）");
            String type = str(j, "__typename");
            if (!type.isEmpty() && !"Tweet".equals(type)) throw new Exception("推文不存在或已删除");

            Parsed p = new Parsed();
            p.platform = Platforms.TWITTER;
            p.title = oneLine(str(j, "text"));
            JSONObject user = j.optJSONObject("user");
            if (user != null) {
                p.author = firstNonEmpty(str(user, "name"), str(user, "screen_name"));
                String handle = firstNonEmpty(str(user, "screen_name"), str(user, "id_str"));
                p.authorHomeUrl = homeUrl(Platforms.TWITTER, handle);
            }

            JSONArray details = j.optJSONArray("mediaDetails");
            if (details == null || details.length() == 0) throw new Exception("这条推文没有图片或视频");

            List<String> imgs = new ArrayList<>();
            for (int i = 0; i < details.length(); i++) {
                JSONObject d = details.optJSONObject(i);
                if (d == null) continue;
                String kind = str(d, "type");
                String thumb = https(str(d, "media_url_https"));
                if ("video".equals(kind) || "animated_gif".equals(kind)) {
                    JSONObject vi = d.optJSONObject("video_info");
                    JSONArray variants = vi == null ? null : vi.optJSONArray("variants");
                    String best = "";
                    String hls = "";
                    long bestBitrate = -1;
                    if (variants != null) {
                        for (int k = 0; k < variants.length(); k++) {
                            JSONObject v = variants.optJSONObject(k);
                            if (v == null) continue;
                            String ct = str(v, "content_type").toLowerCase(Locale.US);
                            String u = https(str(v, "url"));
                            if (u.isEmpty()) continue;
                            if (ct.contains("mpegurl") || u.contains(".m3u8")) {
                                if (hls.isEmpty()) hls = u;
                                continue;
                            }
                            if (!ct.contains("mp4") && !u.contains(".mp4")) continue;
                            long br = num(v, "bitrate");
                            if (br >= bestBitrate) {
                                bestBitrate = br;
                                best = u;
                            }
                        }
                    }
                    // 动图（animated_gif）在 X 上就是无声 mp4：标成 gif，播放器会循环
                    if (best.isEmpty() && !hls.isEmpty()) best = hls;
                    if (!best.isEmpty() && p.fileUrl.isEmpty()) {
                        p.fileUrl = best;
                        if ("animated_gif".equals(kind)) p.kind = "gif";
                        p.cover = firstNonEmpty(thumb, p.cover);
                        p.durationMs = num(vi, "duration_millis");
                        JSONObject sizes = d.optJSONObject("sizes");
                        JSONObject large = sizes == null ? null : sizes.optJSONObject("large");
                        if (large != null) {
                            p.width = (int) num(large, "w");
                            p.height = (int) num(large, "h");
                        }
                    }
                    // 注意：视频的 thumb 是视频封面（同一张 media_url_https），
                    // 不能当成独立图片塞进图集 —— 否则会出现「1 张重复图」。
                } else if (!thumb.isEmpty()) {
                    imgs.add(thumb);
                }
            }
            if (p.fileUrl.isEmpty()) {
                if (imgs.isEmpty()) throw new Exception("这条推文没有可下载的媒体");
                p.kind = "images";
                p.images = imgs;
                p.cover = imgs.get(0);
            } else if (!imgs.isEmpty()) {
                // 混合媒体：既有视频又有图片
                p.images = imgs;
                p.mixed = true;
            }
            // X：favorite_count=点赞，retweet_count=转发，reply_count=评论，
            // bookmark_count=收藏，views.count=播放，quote_count 忽略
            fillXStats(p, j);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://x.com/Interior/status/463440424141459456", api);
            return System.currentTimeMillis() - t;
        }
    }

    /**
     * 从一条媒体项里挑视频直链。
     * fx 系接口的 media.all[].formats 里有多个 mp4 档位（320/480/720 等），
     * 顶层 url 只是其中一档；这里从 formats 里挑码率最高的 mp4，
     * 挑不到再退回顶层 url。
     */
    static String pickVideo(JSONObject it, String fallback) {
        JSONArray formats = it.optJSONArray("formats");
        if (formats != null) {
            String best = "";
            long bestBitrate = -1;
            for (int i = 0; i < formats.length(); i++) {
                JSONObject f = formats.optJSONObject(i);
                if (f == null) continue;
                String ct = str(f, "content_type").toLowerCase(Locale.US);
                String u = https(str(f, "url"));
                if (u.isEmpty()) continue;
                if (!ct.contains("mp4") && !u.contains(".mp4")) continue;
                long br = num(f, "bitrate");
                if (br >= bestBitrate) {
                    bestBitrate = br;
                    best = u;
                }
            }
            if (!best.isEmpty()) return best;
        }
        return fallback == null ? "" : fallback;
    }

    /**
     * 解析 fx 系接口（api.fxtwitter.com 等）返回的 tweet.media 结构。
     * 抽成静态方法是为了能离线单测：混合媒体（视频 + 图片）必须两边都留住。
     */
    static void parseFxMedia(JSONObject tweet, Parsed p) {
        JSONObject media = tweet.optJSONObject("media");
        String video = "";
        List<String> imgs = new ArrayList<>();
        if (media != null) {
            JSONArray all = media.optJSONArray("all");
            if (all != null) {
                for (int i = 0; i < all.length(); i++) {
                    JSONObject it = all.optJSONObject(i);
                    if (it == null) continue;
                    String type = str(it, "type");
                    String url = https(str(it, "url"));
                    if ("video".equals(type) || "gif".equals(type)) {
                        if (video.isEmpty()) {
                            video = pickVideo(it, url);
                            p.cover = firstNonEmpty(https(str(it, "thumbnail_url")), p.cover);
                            p.width = (int) num(it, "width");
                            p.height = (int) num(it, "height");
                        }
                    } else if (!url.isEmpty()) {
                        imgs.add(url);
                    }
                }
            }
            if (video.isEmpty() && !imgs.isEmpty()) {
                p.kind = "images";
                p.images = imgs;
                p.cover = imgs.get(0);
            } else if (!video.isEmpty() && !imgs.isEmpty()) {
                // 混合媒体：视频 + 图片（实测 fxTwitter 对「视频+图」推文
                // media.all 会同时返回 photo 和 video 两项）。
                // 以前图片被收进 imgs 后就再也没赋给 p.images —— 有视频时图片全丢。
                p.images = imgs;
                p.mixed = true;
            }
            JSONObject a = tweet.optJSONObject("author");
            if (a != null) p.cover = firstNonEmpty(p.cover, https(str(a, "avatar_url")));
        }
        p.fileUrl = video;
    }

    /** 推文嵌入接口的 token：((id/1e15)*π) 的 base36 表示，去掉 0 和点号。 */
    static String xToken(String id) {
        double v;
        try {
            v = Double.parseDouble(id) / 1e15 * Math.PI;
        } catch (Exception e) {
            return "";
        }
        long ip = (long) v;
        double rest = v - ip;
        if (rest <= 0) return Long.toString(ip, 36).replace("0", "");
        for (int n = 1; n <= 24; n++) {
            double x = rest;
            int[] d = new int[n];
            for (int i = 0; i < n; i++) {
                x *= 36;
                d[i] = (int) x;
                x -= d[i];
            }
            if (x * 36 >= 18) {
                int i = n - 1;
                while (i >= 0 && d[i] == 35) {
                    d[i] = 0;
                    i--;
                }
                if (i >= 0) d[i]++;
            }
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < n; i++) cur.append(Character.forDigit(d[i], 36));
            if (ip + parseBase36(cur.toString()) == v) {
                return (Long.toString(ip, 36) + cur).replace("0", "").replace(".", "");
            }
        }
        return "";
    }

    static double parseBase36(String s) {
        double acc = 0;
        double scale = 1;
        for (int i = 0; i < s.length(); i++) {
            scale /= 36;
            acc += Character.digit(s.charAt(i), 36) * scale;
        }
        return acc;
    }

    /**
     * X / 推特：vx / fx / fixvx 三个免 key 镜像，字段结构不同，统一在这里适配。
     * 实测（2026-11-29 手机网络）：vx / fixvx 对浏览器 UA 一律 403（Cloudflare），
     * 换成 vxTwitter 自己的 bot UA 就 200；fx 不挑 UA。所以按域名分别给 UA。
     */
    static class Twitter extends Provider {
        /** vx / fixvx 只放行这个 UA，浏览器 UA 会被 Cloudflare 挡成 403。 */
        private static final String BOT_UA = "vxTwitter/1.0 (+https://github.com/dylanpdx/BetterTwitFix)";
        final String base;

        Twitter(String key, String name, String base) {
            super("twitter_" + key, name, Platforms.TWITTER);
            this.base = base;
        }

        /** vx 系（含 fixvx fork）返回的是同一种扁平结构。 */
        private boolean isVx() {
            return base.contains("vxtwitter") || base.contains("fixvx");
        }

        private String ua() {
            return isVx() ? BOT_UA : Net.MOBILE_UA;
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            Matcher m = RE_TWEET.matcher(text == null ? "" : text);
            if (!m.find()) throw new Exception("没识别出推文链接");
            String user = m.group(1);
            String id = m.group(2);
            // 镜像被限流时换一次重试；getJson 会把「返回网页」也当失败
            JSONObject j = getJson(base + user + "/status/" + id, ua(), 2);

            Parsed p = new Parsed();
            p.platform = Platforms.TWITTER;
            if (isVx()) {
                p.title = oneLine(str(j, "text"));
                p.author = firstNonEmpty(str(j, "user_name"), str(j, "user_screen_name"));
                String handle = firstNonEmpty(str(j, "user_screen_name"), str(j, "user_id"));
                p.authorHomeUrl = homeUrl(Platforms.TWITTER, handle);
                p.cover = https(str(j, "user_profile_image_url"));
            JSONArray media = j.optJSONArray("media_extended");
            String video = "";
            List<String> imgs = new ArrayList<>();
            if (media != null) {
                for (int i = 0; i < media.length(); i++) {
                    JSONObject it = media.optJSONObject(i);
                    if (it == null) continue;
                    String type = str(it, "type");
                    String url = https(str(it, "url"));
                    if ("video".equals(type) || "gif".equals(type)) {
                        if (video.isEmpty()) {
                            video = pickVideo(it, url);
                            p.cover = firstNonEmpty(https(str(it, "thumbnail_url")), p.cover);
                            JSONObject size = it.optJSONObject("size");
                            p.width = (int) num(size, "width");
                            p.height = (int) num(size, "height");
                        }
                    } else if (!url.isEmpty()) {
                        imgs.add(url);
                    }
                }
                if (video.isEmpty()) {
                    List<String> all = strings(j.optJSONArray("mediaURLs"));
                    if (!imgs.isEmpty()) {
                        p.kind = "images";
                        p.images = imgs;
                        p.cover = imgs.get(0);
                    } else if (!all.isEmpty()) {
                        p.kind = "images";
                        p.images = all;
                        p.cover = all.get(0);
                    }
                } else if (!imgs.isEmpty()) {
                    // 混合媒体：一条推文里既有视频又有图片。
                    // 以前图片被收进 imgs 后就再也没赋给 p.images —— 有视频时图片全丢。
                    p.images = imgs;
                    p.mixed = true;
                }
            }
            p.fileUrl = video;
        } else {
                JSONObject tweet = j.optJSONObject("tweet");
                if (tweet == null) throw new Exception("推文不存在或接口异常");
                p.title = oneLine(str(tweet, "text"));
                JSONObject a = tweet.optJSONObject("author");
                if (a != null) {
                    p.author = firstNonEmpty(str(a, "name"), str(a, "screen_name"));
                    String handle = firstNonEmpty(str(a, "screen_name"), str(a, "id_str"));
                    p.authorHomeUrl = homeUrl(Platforms.TWITTER, handle);
                }
                parseFxMedia(tweet, p);
            }
            if (p.fileUrl.isEmpty() && p.images.isEmpty()) throw new Exception("这条推文没有可下载的媒体");
            // vx 扁平结构 / fx 的 tweet 嵌套结构都试一遍
            fillXStats(p, j);
            JSONObject tweetObj = j.optJSONObject("tweet");
            if (tweetObj != null) fillXStats(p, tweetObj);
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://x.com/Interior/status/463440424141459456", api);
            return System.currentTimeMillis() - t;
        }
    }

    /** tikwm：TikTok 免 key，返回无水印 play / 有水印 wmplay。 */
    static class Tikwm extends Provider {
        /** 实测：裸域更稳（www 偶尔返回非 JSON），但慢，5–7s，所以放最后兜底。 */
        private static final String[] HOSTS = {
                "https://tikwm.com/api/?url=",
                "https://www.tikwm.com/api/?url=",
        };

        Tikwm() {
            super("tikwm", "tikwm TikTok", Platforms.TIKTOK);
        }

        @Override
        public Parsed parse(String text, BiliApi api) throws Exception {
            String link = firstLink(text);
            JSONObject d = null;
            Exception last = null;
            for (String host : HOSTS) {
                try {
                    JSONObject r = getJson(host + enc(link), Net.MOBILE_UA, 2);
                    if (r.optInt("code", -1) != 0) {
                        String msg = str(r, "msg");
                        last = new Exception(msg.isEmpty() ? "接口返回异常" : msg);
                        continue;
                    }
                    JSONObject dd = r.optJSONObject("data");
                    if (dd == null) {
                        last = new Exception("接口返回为空");
                        continue;
                    }
                    d = dd;
                    break;
                } catch (Exception e) {
                    last = e;
                }
            }
            if (d == null) throw last == null ? new Exception("接口无响应") : last;

            Parsed p = new Parsed();
            p.platform = Platforms.TIKTOK;
            p.title = str(d, "title");
            JSONObject author = d.optJSONObject("author");
            if (author != null) {
                p.author = str(author, "nickname");
                String uid = firstNonEmpty(str(author, "unique_id"), str(author, "id"));
                p.authorHomeUrl = homeUrl(Platforms.TIKTOK, uid);
            }
            p.cover = https(str(d, "origin_cover"));
            if (p.cover.isEmpty()) p.cover = https(str(d, "cover"));
            p.fileUrl = https(str(d, "hdplay"));
            if (p.fileUrl.isEmpty()) p.fileUrl = https(str(d, "play"));
            if (p.fileUrl.isEmpty()) p.fileUrl = https(str(d, "wmplay"));
            if (p.fileUrl.isEmpty()) throw new Exception("没拿到播放地址");
            p.durationMs = num(d, "duration") * 1000;
            p.width = (int) num(d, "width");
            p.height = (int) num(d, "height");
            fillStats(p, d); // play_count/digg_count/comment_count/share_count/collect_count
            return p;
        }

        @Override
        public long test(BiliApi api) throws Exception {
            long t = System.currentTimeMillis();
            parse("https://www.tiktok.com/@scout2015/video/6718335390845095173", api);
            return System.currentTimeMillis() - t;
        }
    }

    static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
