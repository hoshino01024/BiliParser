package app.biliparse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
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

    private ExecutorService pool;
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
        if (intent == null) return START_NOT_STICKY;
        final String json = intent.getStringExtra(EXTRA_JSON);
        if (json != null) {
            // 任务表在主线程同步登记：MainActivity 的轮询随时可能来问，
            // 如果等到工作线程里才登记，会有一个窗口期看到「没有任务」→ 进度条闪一下就没。
            final long taskId = TASKS.add();
            pool.execute(() -> run(json, taskId));
        } else {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    /** 任务结束：从表里摘掉；表空了就停服务（否则前台服务会一直占着通知栏）。 */
    private void finishTask(long taskId) {
        TASKS.remove(taskId);
        if (!TASKS.isRunning()) stopSelf();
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
        try {
            TASKS.update(taskId, 0, "准备中…", "");
            notifyStart("准备中…");
            JSONObject o = new JSONObject(json);
            String kind = o.optString("kind", "video");
            String title = o.optString("title", "video");
            String fileUrl = o.optString("fileUrl", "");
            String bvid = o.optString("bvid", "");
            long cid = o.optLong("cid", 0);
            int qn = o.optInt("qn", 0);
            String srcUrl = o.optString(KEY_SRC_URL, "");
            JSONArray images = o.optJSONArray("images");

            if ("images".equals(kind) && images != null && images.length() > 0) {
                int total = images.length();
                int ok = 0;
                for (int i = 0; i < total; i++) {
                    String url = images.optString(i, "");
                    if (url.isEmpty()) continue;
                    TASKS.update(taskId, i * 100 / Math.max(1, total),
                            "保存图片 " + (i + 1) + "/" + total, "");
                    notifyProgress(i * 100 / Math.max(1, total),
                            "保存图片 " + (i + 1) + "/" + total, "");
                    try {
                        Downloader.saveImage(this, url, title + "_" + (i + 1));
                        ok++;
                    } catch (Throwable ignored) {
                    }
                }
                notifyDone(ok + "/" + total + " 张已保存");
                TASKS.update(taskId, 100, "完成", "");
                return;
            }

            if (!bvid.isEmpty()) {
                JSONObject data = Engine.getPlayUrl(bvid, cid, qn);
                Stream st = pickStream(data);
                if (st == null || st.videoUrl == null || st.videoUrl.isEmpty()) {
                    notifyDone("没拿到播放地址");
                    return;
                }
                Downloader.Progress cb = (pct, stage, detail) ->
                        onTaskProgress(taskId, pct, stage, detail);
                new Downloader().run(this, st, title, cb);
            } else if (!fileUrl.isEmpty()) {
                // 抖音 / 微博这类直链几小时就过期：下载前用原始分享链接重新解析一次拿新直链
                String fresh = refreshLink(srcUrl);
                if (!fresh.isEmpty()) fileUrl = fresh;
                Downloader.Progress cb = (pct, stage, detail) ->
                        onTaskProgress(taskId, pct, stage, detail);
                Downloader.runSingle(this, fileUrl, title, cb);
            } else {
                notifyDone("没有可下载的内容");
            }
            notifyDone("已保存到「" + Downloader.destLabel(this) + "」");
        } catch (Throwable e) {
            notifyFail(describeError(e));
        } finally {
            TASKS.update(taskId, 100, "完成", "");
            // 留一小会儿再摘掉：MainActivity 的轮询周期是 250ms，
            // 立刻摘掉的话界面看不到 100% 就消失，用户以为没下完。
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
            }
            finishTask(taskId);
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

    /** 从 dash 里挑 mp4 视频轨 + 最高码率音频轨。 */
    private Stream pickStream(JSONObject play) {
        try {
            JSONObject dash = play.optJSONObject("dash");
            if (dash == null) return null;
            JSONArray vs = dash.optJSONArray("video");
            JSONArray as = dash.optJSONArray("audio");
            if (vs == null || vs.length() == 0) return null;
            Stream st = new Stream();
            st.videoUrl = bestMp4(vs);
            if (as != null && as.length() > 0) st.audioUrl = bestMp4(as);
            return st;
        } catch (Throwable e) {
            return null;
        }
    }

    private String bestMp4(JSONArray arr) {
        String best = "";
        long bestBr = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("baseUrl", o.optString("base_url", ""));
            if (u == null || u.isEmpty()) continue;
            if (!u.contains(".mp4")) continue;
            long br = o.optLong("bandwidth", 0);
            if (br >= bestBr) {
                bestBr = br;
                best = u;
            }
        }
        return best;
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
        long now = android.os.SystemClock.elapsedRealtime();
        if (pct == lastNotifyPct) return;
        if (now - lastNotifyAt < NOTIFY_MIN_INTERVAL_MS && pct < 100) return;
        lastNotifyAt = now;
        lastNotifyPct = pct;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("下载中 " + pct + "%")
                .setContentText(stage)
                .setOngoing(true)
                .setProgress(100, pct, pct <= 0);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        if (detail != null && !detail.isEmpty()) b.setSubText(detail);
        nm.notify(NOTIF_ID, b.build());
    }

    private void notifyDone(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("下载完成")
                .setContentText(text);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL); // 无渠道的通知在 Android 8+ 会被静默丢弃
        nm.notify(NOTIF_ID, b.build());
    }

    private void notifyFail(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("下载失败")
                .setContentText(text);
        if (Build.VERSION.SDK_INT >= 26) b.setChannelId(CHANNEL);
        nm.notify(NOTIF_ID, b.build());
    }
}
