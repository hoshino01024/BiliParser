package app.biliparse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.biliparse.model.Stream;

/**
 * 下载在后台跑：离开页面、旋转屏幕都不打断，完成弹通知。
 * App 进程被杀也会尽量保住（前台服务），下载再失败也回不到「假装成功」。
 */
public class DownloadService extends Service {

    public static final String EXTRA_JSON = "download_json";

    /** 任务 JSON 里可选的「原始分享链接」：直链过期时用它重新解析一次拿新直链。 */
    public static final String KEY_SRC_URL = "srcUrl";

    private static final int NOTIF_ID = 0x5A1;
    /** 完成通知用独立 ID：前台服务的通知会随 stopSelf 被系统收走，复用 ID 会把完成提示一起带走。 */
    private static final int DONE_NOTIF_ID = 0x5A2;
    private static final String CHANNEL = "biliparse_download";

    /** 进度通知最小间隔：太密会白白吃掉 Binder IPC（原来 80ms 一次 = 12.5 次/秒）。 */
    private static final long NOTIFY_MIN_INTERVAL_MS = 350;

    /**
     * 供 MainActivity 轮询的软件内进度。
     *
     * 刻意用「任务表 + 聚合」而不是单个 boolean：
     * 一次保存可能同时跑多个任务（混合媒体 = 视频 + 图片），
     * 用单个 boolean 时，第一个任务结束就把 running 置 false，
     * 软件内进度条会提前消失，剩下的任务还在下但界面显示「已完成」。
     */
    private static final DownloadTasks TASKS = new DownloadTasks();

    /** 还有任务在跑吗（供 MainActivity 轮询用）。 */
    public static boolean isRunning() {
        return TASKS.isRunning();
    }

    /** 所有任务的聚合进度：百分比取平均，阶段取第一个未完成任务的。 */
    public static int aggregatedPct() {
        return TASKS.pct();
    }

    public static String aggregatedStage() {
        return TASKS.stage();
    }

    public static String aggregatedDetail() {
        return TASKS.detail();
    }

    /** 本轮一共保存了多少个文件（进行中的 + 已完成的）。 */
    public static int totalSaved() {
        return TASKS.roundSaved();
    }

    /** 本轮的失败原因（空 = 没失败）。 */
    public static String roundError() {
        return TASKS.roundError();
    }

    /** 本轮是否已经有任务跑完了（成功或失败）。 */
    public static boolean roundHasResult() {
        return TASKS.roundHasResult();
    }

    /**
     * 开新一轮下载。
     * 必须由「用户点一次下载」来触发，而不是每个任务各自开一轮 ——
     * 混合媒体（视频 + 图片）是同一批，要算进同一轮。
     */
    public static void startRound() {
        TASKS.newRound();
    }

    private ExecutorService pool;
    /**
     * 已投递但还没被工作线程接手的任务数。
     * 用它避免「任务表空了但还有 start intent 在途」时把服务停掉 ——
     * 那样那个任务就永远不会执行（混合媒体的图片可能静默丢）。
     */
    private final java.util.concurrent.atomic.AtomicInteger pendingStarts =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 本批下载里的错误信息：整批结束时用它发失败通知。 */
    private volatile String lastError = "";
    /** 上一次真正发系统通知的时间；百分比没变也不重复发。 */
    private long lastNotifyAt;
    private int lastNotifyPct = -1;

    @Override
    public void onCreate() {
        super.onCreate();
        channel();
        // 多任务并行：一次保存可能同时要下视频和图片，
        // 单线程池会让第二个任务干等第一个下完才开跑。
        pool = Executors.newFixedThreadPool(3);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForeground 必须在 onStartCommand 里同步调用，不能推到工作线程：
        // 1) startForegroundService 要求 5 秒内进入前台，否则系统抛
        //    ForegroundServiceDidNotStartInTimeException 直接杀进程；
        // 2) 池线程忙时（混合媒体一次占 2 个）可能排队几秒才轮到。
        notifyStart("准备中…");
        if (intent == null) {
            // 系统会用 null intent 重建被杀的 Service —— 上面已经 startForeground 了，
            // 这里直接停掉即可（不能直接 return，否则又变成「5 秒内没进前台」）。
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        final String json = intent.getStringExtra(EXTRA_JSON);
        if (json != null) {
            // 任务表在主线程同步登记：MainActivity 的轮询随时可能来问，
            // 如果等到工作线程里才登记，会有一个窗口期看到「没有任务」→ 进度条闪一下就没。
            String title = "";
            try {
                title = new JSONObject(json).optString("title", "");
            } catch (Throwable ignored) {
            }
            // 先占住「在途」计数再加任务：堵住「start 已投递但任务还没登记」
            // 这段窗口里 finishTask 误判为空、stopSelf 把在途任务丢掉的风险。
            pendingStarts.incrementAndGet();
            final long taskId = TASKS.add(title);
            try {
                pool.execute(() -> run(json, taskId));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // 服务正在停：回滚计数，别让前台通知永久卡住
                TASKS.remove(taskId);
                pendingStarts.decrementAndGet();
                throw e;
            }
        } else {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    /** 任务结束：从表里摘掉；表空了就停服务（否则前台服务会一直占着通知栏）。 */
    private void finishTask(long taskId) {
        TASKS.remove(taskId);
        // 只有「没有任务」且「没有待处理 intent」才停 —— 否则新投递的 start intent
        // 还没来得及登记任务就被停掉，那个任务永远不会执行。
        if (TASKS.isRunning() || pendingStarts.get() > 0) return;
        // 整批都结束了才发完成通知：
        // 之前是每个任务完成就发一次，混合媒体里图片先完成就会写「下载完成」，
        // 可视频还在下 —— 用户以为全下完了。
        int saved = TASKS.roundSaved();
        String err = TASKS.roundError();
        if (saved > 0 && !err.isEmpty()) {
            // 部分成功：视频失败但图片成功（或反之），不能只说「下载完成」
            notifyDone("部分完成：" + saved + " 个成功，" + err);
        } else if (saved > 0) {
            notifyDone("已保存 " + saved + " 个 · " + Downloader.destLabel(this));
        } else if (!err.isEmpty()) {
            notifyFail(err);
        }
        lastError = "";
        stopSelf();
    }
    @Override
    public void onDestroy() {
        if (pool != null) pool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void run(String json, final long taskId) {
        // title 要在 finally 里用（写持久化记录），所以提到 try 外面
        String title = "";
        try {
            TASKS.update(taskId, 0, "准备中…", "");
            notifyStart("准备中…");
            JSONObject o = new JSONObject(json);
            String kind = o.optString("kind", "video");
            title = o.optString("title", "video");
            String fileUrl = o.optString("fileUrl", "");
            String bvid = o.optString("bvid", "");
            long cid = o.optLong("cid", 0);
            int qn = o.optInt("qn", 0);
            String srcUrl = o.optString(KEY_SRC_URL, "");
            JSONArray images = o.optJSONArray("images");

            if ("images".equals(kind) && images != null && images.length() > 0) {
                int total = images.length();
                int ok = 0;
                int failed = 0;
                for (int i = 0; i < total; i++) {
                    String url = images.optString(i, "");
                    if (url.isEmpty()) {
                        failed++;
                        continue;
                    }
                    TASKS.update(taskId, i * 100 / Math.max(1, total),
                            "保存图片 " + (i + 1) + "/" + total, "");
                    TASKS.setSavedCount(taskId, ok);
                    notifyProgress(i * 100 / Math.max(1, total),
                            "保存图片 " + (i + 1) + "/" + total, "");
                    try {
                        Downloader.saveImage(this, url, title + "_" + (i + 1));
                        ok++;
                    } catch (Throwable e) {
                        // 以前直接 ignored：全部图片失败时既不记错误也不发通知，
                        // 用户看到的就是「进度一消失，什么都没有」。
                        failed++;
                        if (TASKS.savedCount(taskId) == 0) {
                            lastError = "图片保存失败";
                        }
                    }
                }
                TASKS.setSavedCount(taskId, ok);
                if (failed > 0) {
                    String msg = ok > 0
                            ? ok + " 张成功，" + failed + " 张失败"
                            : failed + " 张图片保存失败";
                    TASKS.setError(taskId, msg);
                    lastError = msg;
                }
                TASKS.update(taskId, 100, "完成", "");
                return;
            }

            if (!bvid.isEmpty()) {
                Downloader.Progress cb = (pct, stage, detail) ->
                        onTaskProgress(taskId, pct, stage, detail);

                // 稳定模式：B站 走渐进式 MP4（音画已封装好，原样复制，没有 B 帧时序问题）。
                // 拿不到渐进式地址（部分视频只有 DASH）时自动回退到下面的 DASH 流程。
                final int mode = new Prefs(this).downloadMode();
                if (mode == 0) {
                    try {
                        JSONObject prog = new BiliApi().getPlayUrlProgressive(bvid, cid, qn);
                        JSONArray durl = prog.optJSONArray("durl");
                        String url = durl != null && durl.length() > 0
                                ? Net.s(durl.optJSONObject(0), "url", "") : "";
                        if (!url.isEmpty()) {
                            Downloader.runSingle(this, url, title, cb);
                            TASKS.setSavedCount(taskId, 1);
                            return;
                        }
                    } catch (Throwable ignored) {
                        // 回退 DASH：用户仍能把这条视频下下来
                    }
                }

                JSONObject data = Engine.getPlayUrl(bvid, cid, qn);
                Stream st = pickStream(data, qn);
                if (st == null || st.videoUrl == null || st.videoUrl.isEmpty()) {
                    lastError = "没拿到播放地址";
                    TASKS.setError(taskId, lastError);
                    return;
                }
                if (mode == 1) {
                    // 高清模式：重编码去掉 B 帧，播放不卡但慢
                    new Downloader().runReencode(this, st, title, cb);
                } else {
                    new Downloader().run(this, st, title, cb);
                }
                TASKS.setSavedCount(taskId, 1);
            } else if (!fileUrl.isEmpty()) {
                // 抖音 / 微博这类直链几小时就过期：下载前用原始分享链接重新解析一次拿新直链
                String fresh = refreshLink(srcUrl);
                if (!fresh.isEmpty()) fileUrl = fresh;
                Downloader.Progress cb = (pct, stage, detail) ->
                        onTaskProgress(taskId, pct, stage, detail);
                Downloader.runSingle(this, fileUrl, title, cb);
                TASKS.setSavedCount(taskId, 1);
            } else {
                lastError = "没有可下载的内容";
                TASKS.setError(taskId, lastError);
                // 必须 return：否则会继续往下走到「已保存到…」，
                // 明明什么都没下却告诉用户「已保存到「...」」（假成功）。
                return;
            }
        } catch (Throwable e) {
            lastError = describeError(e);
            TASKS.setError(taskId, lastError);
        } finally {
            TASKS.update(taskId, 100, "完成", "");
            persistRecord(taskId, title);
            pendingStarts.decrementAndGet();
            finishTask(taskId);
        }
    }

    /** 下载记录的读-改-写必须是原子的：3 个线程并发结束时都在写同一份 JSON。 */
    private static final Object RECORD_LOCK = new Object();

    /** 把这次下载写进持久化记录（App 重开后还能看到存了几个）。 */
    private void persistRecord(long taskId, String title) {
        try {
            int count = TASKS.savedCount(taskId);
            if (count <= 0) return;
            synchronized (RECORD_LOCK) {
                Prefs prefs = Prefs.get(this);
                // 整段「读 → 算 → 写」在一把锁内完成，否则两个任务同时结束时
                // 后写的会覆盖先写的，记录里只剩一个任务的数。
                String json = DownloadLog.add(prefs.downloadsJson(), title, count,
                        System.currentTimeMillis());
                prefs.setDownloadsJson(json);
                prefs.setTotalDownloaded(prefs.totalDownloaded() + count);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 某个任务进度更新：同时写进任务表（软件内进度）和系统通知栏。 */
    private void onTaskProgress(long taskId, int pct, String stage, String detail) {
        TASKS.update(taskId, pct, stage, detail);
        notifyProgress(pct, stage, detail);
    }

    /**
     * 直链过期（403/401/429）要明确告诉用户「重新解析一下」，别只说「下载失败」。
     */
    private static String describeError(Throwable e) {
        if (e instanceof Downloader.HttpStatusException) {
            int code = ((Downloader.HttpStatusException) e).code;
            if (Downloader.isExpiredLink(code)) {
                return "直链已失效（HTTP " + code + "），请回到首页重新解析后再下载";
            }
            return "下载失败（HTTP " + code + "）";
        }
        return Net.describe(e);
    }

    /**
     * 用原始分享链接重新解析，拿一条新的直链。
     * 解析不了就返回空串，调用方继续用旧直链（说不定还能下）。
     */
    private String refreshLink(String srcUrl) {
        if (srcUrl == null || srcUrl.trim().isEmpty()) return "";
        try {
            app.biliparse.model.Parsed p = Engine.parseAuto(srcUrl, new Prefs(this));
            if (p == null) return "";
            if (p.fileUrl != null && !p.fileUrl.isEmpty()) return p.fileUrl;
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * 从 play 响应里挑视频/音频流。
     *
     * 关键：必须复用 Engine.pickStream（播放用的是同一份），
     * 别在这里另写一份 —— 之前这份只收 .mp4，而 B 站 DASH 的
     * baseUrl 全是 .m4s 分片，结果「从 DASH 走下载从未成功过」。
     */
    private Stream pickStream(JSONObject play, int qn) {
        JSONObject dash = play == null ? null : play.optJSONObject("dash");
        if (dash == null) return null;
        try {
            Stream st = Engine.pickStream(dash, qn);
            if (st != null && st.videoUrl != null && !st.videoUrl.isEmpty()) return st;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------- 通知 ----------------

    private void channel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "下载进度", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("视频/图集下载进度");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification base(String title, String text, boolean ongoing) {
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setOngoing(ongoing);
        if (text != null) b.setContentText(text);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        return b.build();
    }

    private void notifyStart(String stage) {
        try {
            startForeground(NOTIF_ID, base("下载中", stage, true));
        } catch (Throwable ignored) {
            // 没拿到通知权限时也能继续下，只是没进度条
        }
    }

    private void notifyProgress(int pct, String stage, String detail) {
        // 任务表由 onTaskProgress 负责更新；这里只发系统通知。
        // 进度回调很密（原来 80ms 一次）：百分比没变不发、且最多 350ms 一次，
        // 省掉大量无意义的 Binder IPC（12.5 次/秒 → 不到 3 次/秒）。
        //
        // 注意用的是「聚合进度」而不是单任务进度：
        // 多个任务各发各的进度，通知里显示的百分比会跟 App 内的对不上，
        // 而且「百分比没变就不发」的限流会吞掉另一个任务的同百分比更新 → 进度条卡住。
        int agg = TASKS.pct();
        long now = android.os.SystemClock.elapsedRealtime();
        if (agg == lastNotifyPct) return;
        if (now - lastNotifyAt < NOTIFY_MIN_INTERVAL_MS && agg < 100) return;
        lastNotifyAt = now;
        lastNotifyPct = agg;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        // 标题里带上「已保存几个」：用户要能在状态栏直接看到数量
        int saved = TASKS.roundSaved();
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(saved > 0 ? "下载中 " + agg + "% · 已存 " + saved : "下载中 " + agg + "%")
                .setContentText(stage)
                .setOngoing(true)
                .setProgress(100, agg, agg <= 0);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        if (detail != null && !detail.isEmpty()) b.setSubText(detail);
        nm.notify(NOTIF_ID, b.build());
    }

    /**
     * 完成通知：常驻显示，用户要能一眼看到「一共存了几个」。
     * 用另一个通知 ID —— 前台服务的通知会在 stopSelf 时被系统收走，
     * 复用同一个 ID 的话完成提示会跟着一起消失（用户反馈「下完就没了」）。
     */
    private void notifyDone(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        int saved = TASKS.totalSaved();
        String content = saved > 0 ? "已保存 " + saved + " 个 · " + text : text;
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("下载完成")
                .setContentText(text)
                // 不用 ongoing：用户要能划掉它。但也不用 autoCancel ——
                // 它得留在通知栏里，直到用户主动清理。
                .setAutoCancel(false)
                .setContentIntent(pi);     // 点通知回到 App 看记录
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        nm.notify(DONE_NOTIF_ID, b.build());
    }

    private void notifyFail(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("下载失败")
                .setContentText(text)
                .setAutoCancel(true);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        nm.notify(DONE_NOTIF_ID, b.build());
    }
}
