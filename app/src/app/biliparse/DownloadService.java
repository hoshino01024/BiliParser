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

    private static final int NOTIF_ID = 0x5A1;
    private static final String CHANNEL = "biliparse_download";

    /** 供 MainActivity 轮询的软件内进度。 */
    public static volatile boolean running = false;
    public static volatile int pct = 0;
    public static volatile String stage = "";
    public static volatile String detail = "";

    private ExecutorService pool;

    @Override
    public void onCreate() {
        super.onCreate();
        channel();
        pool = Executors.newSingleThreadExecutor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        final String json = intent.getStringExtra(EXTRA_JSON);
        if (json != null) {
            pool.execute(() -> run(json, startId));
        } else {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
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

    private void run(String json, final int startId) {
        running = true;
        try {
            notifyStart("准备中…");
            JSONObject o = new JSONObject(json);
            String kind = o.optString("kind", "video");
            String title = o.optString("title", "video");
            String fileUrl = o.optString("fileUrl", "");
            String bvid = o.optString("bvid", "");
            long cid = o.optLong("cid", 0);
            int qn = o.optInt("qn", 0);
            JSONArray images = o.optJSONArray("images");

            if ("images".equals(kind) && images != null && images.length() > 0) {
                int total = images.length();
                int ok = 0;
                for (int i = 0; i < total; i++) {
                    String url = images.optString(i, "");
                    if (url.isEmpty()) continue;
                    notifyProgress(i * 100 / Math.max(1, total),
                            "保存图片 " + (i + 1) + "/" + total, "");
                    try {
                        Downloader.saveImage(this, url, title + "_" + (i + 1));
                        ok++;
                    } catch (Throwable ignored) {
                    }
                }
                notifyDone(ok + "/" + total + " 张已保存");
                stopSelf(startId);
                return;
            }

            if (!bvid.isEmpty()) {
                JSONObject data = Engine.getPlayUrl(bvid, cid, qn);
                Stream st = pickStream(data);
                if (st == null || st.videoUrl == null || st.videoUrl.isEmpty()) {
                    notifyDone("没拿到播放地址");
                    stopSelf(startId);
                    return;
                }
                Downloader.Progress cb = (pct, stage, detail) ->
                        notifyProgress(pct, stage, detail);
                new Downloader().run(this, st, title, cb);
            } else if (!fileUrl.isEmpty()) {
                Downloader.Progress cb = (pct, stage, detail) ->
                        notifyProgress(pct, stage, detail);
                Downloader.runSingle(this, fileUrl, title, cb);
            } else {
                notifyDone("没有可下载的内容");
            }
            notifyDone("已保存到「" + Downloader.destLabel(this) + "」");
        } catch (Throwable e) {
            notifyFail(Net.describe(e));
        } finally {
            running = false;
            stopSelf(startId);
        }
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
        DownloadService.pct = pct;
        DownloadService.stage = stage;
        DownloadService.detail = detail == null ? "" : detail;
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
