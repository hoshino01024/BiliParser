package app.biliparse;

import android.content.Context;
import android.content.SharedPreferences;

/** 应用设置：解析策略、接口偏好、测速缓存、下载目录、主题。 */
public class Prefs implements ParseConfig {

    private static final String FILE = "settings";

    private final SharedPreferences sp;

    public Prefs(Context c) {
        sp = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static Prefs get(Context c) {
        return new Prefs(c);
    }

    /** auto：自动选最快；manual：优先用指定接口，失败仍会自动换。 */
    public String strategy() {
        return sp.getString("strategy", "auto");
    }

    public void setStrategy(String v) {
        sp.edit().putString("strategy", v).apply();
    }

    public String provider(String platform) {
        return sp.getString("provider_" + platform, "");
    }

    public void setProvider(String platform, String id) {
        sp.edit().putString("provider_" + platform, id).apply();
    }

    public String downloadTree() {
        return sp.getString("download_tree", "");
    }

    public void setDownloadTree(String v) {
        sp.edit().putString("download_tree", v).apply();
    }

    public String theme() {
        return sp.getString("theme", "system");
    }

    public void setTheme(String v) {
        sp.edit().putString("theme", v).apply();
    }

    /** 强调色预设：default(蓝) / teal / vermilion / indigo / green。 */
    public String accent() {
        return sp.getString("accent", "default");
    }

    public void setAccent(String v) {
        sp.edit().putString("accent", v == null ? "default" : v).apply();
    }

    /** 是否启用「封面取色」动态强调色。 */
    public boolean dynamicColor() {
        return sp.getBoolean("dynamic_color", false);
    }

    public void setDynamicColor(boolean on) {
        sp.edit().putBoolean("dynamic_color", on).apply();
    }

    /** 图集一行显示几张（1~5，默认 3）。 */
    public int galleryColumns() {
        int n = sp.getInt("gallery_columns", 3);
        return n < 1 || n > 5 ? 3 : n;
    }

    public void setGalleryColumns(int n) {
        if (n < 1) n = 1;
        if (n > 5) n = 5;
        sp.edit().putInt("gallery_columns", n).apply();
    }

    public long speed(String id) {
        return sp.getLong("speed_" + id, 0);
    }

    public void setSpeed(String id, long ms) {
        sp.edit().putLong("speed_" + id, ms).apply();
    }

    /** ParseConfig：解析内核回写测速结果。 */
    @Override
    public void recordSpeed(String providerId, long ms) {
        setSpeed(providerId, ms);
    }

    /** 当前启用的热更内核版本；0 表示只用内置。 */
    public int coreVersion() {
        return sp.getInt("core_version", 0);
    }

    public void setCoreVersion(int v) {
        sp.edit().putInt("core_version", v).apply();
    }

    public String coreSha() {
        return sp.getString("core_sha", "");
    }

    public void setCoreSha(String sha) {
        sp.edit().putString("core_sha", sha == null ? "" : sha).apply();
    }

    public long coreCheckAt() {
        return sp.getLong("core_check_at", 0);
    }

    public void setCoreCheckAt(long at) {
        sp.edit().putLong("core_check_at", at).apply();
    }

    public void clearSpeeds() {
        SharedPreferences.Editor e = sp.edit();
        for (String k : sp.getAll().keySet()) {
            if (k.startsWith("speed_")) e.remove(k);
        }
        e.apply();
    }

    // ---------------- 更新 ----------------

    /** 自定义更新源；空 = 用 Updater.DEFAULT_SOURCE。 */
    public String updateSource() {
        return sp.getString("update_source", "");
    }

    public void setUpdateSource(String v) {
        sp.edit().putString("update_source", v == null ? "" : v.trim()).apply();
    }

    /** 上次检查到的清单原文。 */
    public String cachedUpdate() {
        return sp.getString("update_json", "");
    }

    public void setCachedUpdate(String json) {
        sp.edit().putString("update_json", json == null ? "" : json)
                .putLong("update_check_at", System.currentTimeMillis()).apply();
    }

    public long updateCheckAt() {
        return sp.getLong("update_check_at", 0);
    }

    /** 「跳过此版本」的 versionCode。 */
    public int skippedVersion() {
        return sp.getInt("update_skip", 0);
    }

    public void setSkippedVersion(int v) {
        sp.edit().putInt("update_skip", v).apply();
    }

    // ---------------- 画质 / 历史 ----------------

    /** 上次选的画质（0 = 默认）。 */
    public int qn() {
        return sp.getInt("qn", 0);
    }

    public void setQn(int v) {
        sp.edit().putInt("qn", v).apply();
    }

    /**
     * 下载模式：0 = 稳定优先（B站走渐进式 MP4，不重封装，播放最稳，清晰度通常 ≤720P）；
     * 1 = 高清优先（DASH 取流后重编码去掉 B 帧，清晰度不丢，但慢且耗电）。
     */
    public int downloadMode() {
        return sp.getInt("download_mode", 0);
    }

    public void setDownloadMode(int v) {
        sp.edit().putInt("download_mode", v).apply();
    }

    /** 解析历史：JSON 数组，[{url,title,platform,at}]，最多 10 条。 */
    public String historyJson() {
        return sp.getString("history", "[]");
    }

    public void setHistoryJson(String json) {
        sp.edit().putString("history", json == null ? "[]" : json).apply();
    }

    // ---------------- 下载记录 ----------------

    /**
     * 下载完成记录：JSON 数组，[{title,count,at}]。
     * 持久化是为了 App 重开后还能看到「一共存了几个文件」——
     * 通知栏的常驻提示会被用户清掉，软件里的记录是兜底。
     */
    public String downloadsJson() {
        return sp.getString("downloads", "[]");
    }

    public void setDownloadsJson(String json) {
        sp.edit().putString("downloads", json == null ? "[]" : json).apply();
    }

    /** 累计保存的文件总数（跨 App 重启累计）。 */
    public int totalDownloaded() {
        return sp.getInt("downloads_total", 0);
    }

    public void addTotalDownloaded(int n) {
        if (n <= 0) return;
        sp.edit().putInt("downloads_total", totalDownloaded() + n).apply();
    }

    /** 直接设置累计数（调用方在锁内已算好，避免读-改-写竞态）。 */
    public void setTotalDownloaded(int n) {
        sp.edit().putInt("downloads_total", Math.max(0, n)).apply();
    }
}
