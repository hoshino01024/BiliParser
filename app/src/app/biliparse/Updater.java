package app.biliparse;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 更新检查与安装。
 *
 * 更新源是一个静态 JSON（可以放 GitHub raw / Releases 附件 / 任意静态服务器）：
 * {
 *   "versionCode": 14, "versionName": "2.7",
 *   "apkUrl": "https://.../BiliParser.apk",
 *   "size": 70284, "sha256": "…",
 *   "changelog": "修复…", "force": false
 * }
 */
public final class Updater {

    /**
     * 默认更新源：国内 Cloudflare Pages（api.荃运荟.cn），国内直连可正常检查更新/下载。
     * GitHub raw 留作备用，设置页里的「更新源」可以覆盖。
     */
    public static final String DEFAULT_SOURCE =
            "https://api.荃运荟.cn/biliparser/update.json";

    /** 默认解析内核清单（跟 update.json 同目录）。 */
    public static final String DEFAULT_CORE_SOURCE =
            "https://api.荃运荟.cn/biliparser/core.json";

    /** 自动检查内核清单的最小间隔（6 小时）：手动点「热更新」不受此限制。 */
    public static final long CORE_CHECK_INTERVAL_MS = 6L * 3600 * 1000;

    private static final String UA = Net.MOBILE_UA;

    public interface Progress {
        void onProgress(int pct, long done, long total);
    }

    public static class Info {
        public int versionCode;
        public String versionName = "";
        public String apkUrl = "";
        public long size = 0;
        public String sha256 = "";
        public String changelog = "";
        public boolean force = false;
        /** 清单是否通过签名校验（自定义源可能没签）。 */
        public boolean signed = true;
        /** 原始 JSON，缓存用。 */
        public String raw = "";

        public boolean newerThan(int code) {
            return versionCode > code;
        }

        public String sizeLabel() {
            if (size <= 0) return "";
            if (size < 1024 * 1024) return String.format(Locale.US, "%.0f KB", size / 1024.0);
            return String.format(Locale.US, "%.1f MB", size / 1024.0 / 1024.0);
        }
    }

    private Updater() {
    }

    // ---------------- 源与缓存 ----------------

    public static String source(Context c) {
        String s = Prefs.get(c).updateSource();
        if (s == null) return DEFAULT_SOURCE;
        s = s.trim();
        return s.isEmpty() ? DEFAULT_SOURCE : s;
    }

    public static boolean isCustomSource(Context c) {
        String s = Prefs.get(c).updateSource();
        return s != null && !s.trim().isEmpty() && !s.trim().equals(DEFAULT_SOURCE);
    }

    /** 上次检查到的清单（不发网络请求，启动时先拿它弹窗）。 */
    public static Info cached(Context c) {
        String raw = Prefs.get(c).cachedUpdate();
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            return parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    public static void cache(Context c, Info info) {
        if (info == null || info.raw.isEmpty()) return;
        Prefs.get(c).setCachedUpdate(info.raw);
    }

    // ---------------- 检查 ----------------

    /** 取一个静态文件（更新清单 / 内核清单用）。直连不通会自动换镜像通道。 */
    public static String getText(String url) throws Exception {
        if (url == null || url.trim().isEmpty()) throw new Exception("地址为空");
        Exception last = null;
        for (Mirror.Ep ep : Mirror.candidates(url)) {
            try {
                return getTextOnce(ep);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("地址为空") : last;
    }

    private static String getTextOnce(Mirror.Ep ep) throws Exception {
        HttpURLConnection c = Mirror.open(ep, 12000, 15000);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null || code >= 400) throw new Exception("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            // try-with-resources：read 抛异常时也会关流（只 disconnect 不保证释放 fd）
            try (InputStream src = in) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = src.read(buf)) > 0) bos.write(buf, 0, n);
            }
            String body = new String(bos.toByteArray(), "UTF-8").trim();
            if (body.isEmpty()) throw new Exception("返回空内容");
            return body;
        } finally {
            c.disconnect();
        }
    }

    public static Info fetch(String url) throws Exception {
        String body = getText(url);
        if (body.startsWith("<")) throw new Exception("更新源返回的是网页，不是 JSON");
        Info info = parse(body);
        info.raw = body;
        return info;
    }

    /**
     * 取清单并验签。
     *
     * <p>默认源必须验签通过 —— 那是官方发布通道，签名能证明清单确实是我们发的。
     * 自定义源（用户自建镜像/图床）允许没有签名，但界面会提示这一点，
     * 因为用户自己填的地址本来就不该由我们的公钥担保。
     */
    public static Info fetchVerified(Context c, String url) throws Exception {
        String body = getText(url);
        if (body.startsWith("<")) throw new Exception("更新源返回的是网页，不是 JSON");
        if (!ManifestSig.verify(body)) {
            if (isCustomSource(c)) {
                // 自定义源没有签名：允许，但记账（界面会显示「未签名」）
                Info info = parse(body);
                info.raw = body;
                info.signed = false;
                return info;
            }
            throw new Exception("更新清单签名校验失败，已拒绝（可能是网络被劫持或源被篡改）");
        }
        Info info = parse(body);
        info.raw = body;
        info.signed = true;
        return info;
    }

    // ---------------- 解析内核（core.dex，免安装热更） ----------------

    public static class CoreInfo {
        public int coreVersion;
        public int apiLevel = 1;
        public String url = "";
        public long size = 0;
        public String sha256 = "";
        public String changelog = "";
        /** 清单是否通过签名校验（自定义源可能没签）。 */
        public boolean signed = true;
    }

    /** 内核清单地址：默认跟更新清单同目录的 core.json。 */
    public static String coreSource(Context c) {
        String s = source(c);
        int i = s.lastIndexOf("update.json");
        if (i >= 0) return s.substring(0, i) + "core.json";
        return DEFAULT_CORE_SOURCE;
    }

    public static CoreInfo fetchCore(Context c) throws Exception {
        String body = getText(coreSource(c));
        if (body.startsWith("<")) throw new Exception("内核清单返回的是网页，不是 JSON");
        // 内核是要动态加载执行的代码，签名是唯一能证明「这份清单是我们发的」的手段。
        // sha256 与内核文件同源，攻破源就能一起换掉；签名必须用不在源上的私钥才有意义。
        if (!ManifestSig.verify(body)) {
            if (isCustomSource(c)) {
                CoreInfo ci = parseCore(body);
                ci.signed = false;
                return ci;
            }
            throw new Exception("内核清单签名校验失败，已拒绝加载");
        }
        CoreInfo ci = parseCore(body);
        ci.signed = true;
        return ci;
    }

    public static CoreInfo parseCore(String json) throws Exception {
        JSONObject j = new JSONObject(json);
        CoreInfo i = new CoreInfo();
        i.coreVersion = j.optInt("coreVersion", j.optInt("core_version", 0));
        i.apiLevel = j.optInt("apiLevel", j.optInt("api_level", 1));
        i.url = str(j, "url", str(j, "dexUrl", str(j, "dex_url", "")));
        i.size = j.optLong("size", 0);
        i.sha256 = str(j, "sha256", "").toLowerCase(Locale.US);
        i.changelog = str(j, "changelog", "");
        if (i.coreVersion <= 0) throw new Exception("内核清单里没有 coreVersion");
        if (i.url.isEmpty()) throw new Exception("内核清单里没有 url");
        // 内核是要动态加载执行的代码，没有 sha256 就没有任何东西能证明它没被换过 → 拒绝
        if (i.sha256.isEmpty()) throw new Exception("内核清单里没有 sha256，拒绝加载无法校验的内核");
        return i;
    }

    /**
     * 检查并启用更新的内核。返回启用的版本号（0 = 没有更新或不需要）。
     * 下载后校验大小和 sha256，落盘设只读，然后立即 reload —— 不用重启、不用安装。
     *
     * 降级链（顺序不能反）：
     *   下载 → 校验 → 落盘只读 → 动态加载 → 全部成功才写版本号；
     *   任一步失败都清掉版本号并记录失败，12 小时内不再自动重试同一个版本。
     */
    public static int checkAndApplyCore(Context c) throws Exception {
        // 用户在更新页手动点「热更新」→ 强制检查；启动时的后台自动检查 → 走节流和冷却期
        boolean manual = (c instanceof UpdateActivity);
        return checkAndApplyCore(c, manual);
    }

    /**
     * @param manual true = 用户手动触发：跳过检查节流，也允许重试刚失败过的版本。
     */
    public static int checkAndApplyCore(Context c, boolean manual) throws Exception {
        Prefs prefs = Prefs.get(c);
        long last = prefs.coreCheckAt();
        if (!manual && last > 0 && System.currentTimeMillis() - last < CORE_CHECK_INTERVAL_MS) {
            // 最近才查过：别每次开 App 都打一次网络
            return 0;
        }
        // 先记时间再发请求：网络失败也不要每次开 App 都重试
        prefs.setCoreCheckAt(System.currentTimeMillis());
        CoreInfo info = fetchCore(c);
        if (info.coreVersion <= Engine.coreVersion()) return 0;
        if (info.apiLevel > CoreApi.API_LEVEL) {
            throw new Exception("内核接口版本 " + info.apiLevel + " 比 App 新，要先更新 App");
        }
        // 同一个版本刚失败过：别再自动下一遍、下一遍还是失败（用户手动点时绕过）
        if (!manual && Engine.coreFailedRecently(c, info.coreVersion)) {
            throw new Exception("内核 v" + info.coreVersion + " 上次加载失败，12 小时内不再自动重试");
        }
        File dir = new File(c.getFilesDir(), "core");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建内核目录");

        // 内核是要动态执行的代码，域名也要限制：签名的清单不能指向任意地址
        if (info.signed && !apkHostAllowed(info.url)) {
            throw new Exception("内核地址不在允许的域名列表里，已拒绝下载");
        }

        File tmp = new File(dir, "core-" + info.coreVersion + ".tmp");
        downloadTo(info.url, tmp, info.size, info.sha256);
        File dest = new File(dir, "core-" + info.coreVersion + ".dex");
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) throw new Exception("内核文件落盘失败");
        try {
            dest.setReadOnly();
        } catch (Throwable ignored) {
        }
        if (dest.canWrite()) {
            dest.delete();
            throw new Exception("无法把内核设为只读（系统不允许动态加载可写 dex）");
        }
        // 关键：加载成功之后才让 Engine 写版本号；加载失败走降级，不留坏状态
        if (!Engine.applyCore(c, info.coreVersion, info.sha256)) {
            dest.delete();
            throw new Exception("内核下载成功但加载失败，已回退内置解析（不会影响使用）");
        }

        // 旧内核清掉，只留当前版本
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.getName().startsWith("core-") && !f.getName().equals(dest.getName())) {
                    f.delete();
                }
            }
        }
        return Engine.coreVersion();
    }

    private static void downloadTo(String url, File dest, long expectSize, String expectSha) throws Exception {
        Exception last = null;
        for (Mirror.Ep ep : Mirror.candidates(url)) {
            try {
                downloadToOnce(ep, dest);
                last = null;
                break;
            } catch (Exception e) {
                last = e;
                if (dest.exists()) dest.delete();
            }
        }
        if (last != null) throw last;
        if (expectSize > 0 && dest.length() != expectSize) {
            long actual = dest.length(); // 先记下来，delete 之后 length() 恒为 0
            dest.delete();
            throw new Exception("内核大小不对（" + actual + " / " + expectSize + "）");
        }
        if (!expectSha.isEmpty() && !sha256(dest).equalsIgnoreCase(expectSha)) {
            dest.delete();
            throw new Exception("内核 sha256 校验失败");
        }
    }

    private static void downloadToOnce(Mirror.Ep ep, File dest) throws Exception {
        HttpURLConnection c = Mirror.open(ep, 15000, 30000);
        try {
            int code = c.getResponseCode();
            if (code != 200 && code != 206) throw new Exception("内核下载失败（HTTP " + code + "）");
            // try-with-resources：网络抖动/磁盘满时异常路径也会关掉两个句柄
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
    }

    public static Info parse(String json) throws Exception {
        JSONObject j = new JSONObject(json);
        Info i = new Info();
        i.versionCode = j.optInt("versionCode", j.optInt("version_code", 0));
        i.versionName = str(j, "versionName", str(j, "version_name", ""));
        i.apkUrl = str(j, "apkUrl", str(j, "apk_url", str(j, "apk", "")));
        i.size = j.optLong("size", 0);
        i.sha256 = str(j, "sha256", "").toLowerCase(Locale.US);
        i.changelog = str(j, "changelog", str(j, "notes", ""));
        i.force = j.optBoolean("force", false);
        if (i.versionCode <= 0) throw new Exception("清单里没有 versionCode");
        // APK 是要装到用户手机上的东西，没有 sha256 就等于不校验：
        // 清单被劫持就能让用户装上另一个包。强制要求校验值。
        if (i.sha256.isEmpty()) throw new Exception("清单里没有 sha256，拒绝安装无法校验的 APK");
        if (!i.sha256.matches("[0-9a-f]{64}")) throw new Exception("清单里的 sha256 格式不对");
        return i;
    }

    private static String str(JSONObject o, String key, String def) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return def;
        String s = String.valueOf(v);
        return "null".equals(s) ? def : s;
    }

    public static int installedCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    public static String installedName(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------- 下载 ----------------

    public static File apkFile(Context c, int versionCode) {
        File dir = new File(c.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "BiliParser-" + versionCode + ".apk");
    }

    /**
     * 允许下载安装包的域名。
     *
     * <p>签名保证「清单是我们发的」，但清单里的 apkUrl 仍可能指向任意地址 ——
     * 限制一下域名，能挡掉「清单被改后指向攻击者服务器」这条路（虽然有签名时这已经很难）。
     * 自定义更新源的用户自己填地址，不受此限制（他们自己负责）。
     */
    private static final String[] APK_HOSTS = {
            "github.com", "www.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "raw.githubusercontent.com",
            "ghproxy.net", "gh-proxy.com", "mirror.ghproxy.com", "ghfast.top",
            "api.荃运荟.cn", "api.xn--pl1a5b634c.cn",
    };

    static boolean apkHostAllowed(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.US);
        for (String h : APK_HOSTS) {
            if (u.contains("//" + h + "/") || u.contains("//" + h + ":") || u.endsWith("//" + h)) {
                return true;
            }
        }
        return false;
    }

    /** 下载 APK，校验大小和 sha256（清单给了就校验）。网络抖动或校验失败最多试 3 次。 */
    public static File download(Context c, Info info, File dest, Progress cb) throws Exception {
        if (info.apkUrl.isEmpty()) throw new Exception("清单里没有 apkUrl");
        // 自定义更新源由用户自己负责域名；官方清单只允许从已知域名下载
        if (info.signed && !apkHostAllowed(info.apkUrl)) {
            throw new Exception("安装包地址不在允许的域名列表里，已拒绝下载");
        }
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return downloadOnce(info, dest, cb);
            } catch (Exception e) {
                last = e;
                if (dest.exists()) dest.delete();
                if (attempt < 3) {
                    try {
                        Thread.sleep(1500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw last == null ? new Exception("下载失败") : last;
    }

    private static File downloadOnce(Info info, File dest, Progress cb) throws Exception {
        Exception last = null;
        for (Mirror.Ep ep : Mirror.candidates(info.apkUrl)) {
            try {
                fetchTo(ep, dest, cb, info.size);
                last = null;
                break;
            } catch (Exception e) {
                last = e;
                if (dest.exists()) dest.delete();
            }
        }
        if (last != null) {
            // github.com 的 Releases 下载被 reset 时，改走 Releases API 的 assets 接口
            Mirror.Ep asset = Mirror.releaseAsset(info.apkUrl);
            if (asset != null) {
                fetchTo(asset, dest, cb, info.size);
                last = null;
            }
        }
        if (last != null) throw last;

        if (info.size > 0 && dest.length() != info.size) {
            long actual = dest.length(); // 先记下来，delete 之后 length() 恒为 0
            dest.delete();
            throw new Exception("安装包大小不对（" + actual + " / " + info.size + "）");
        }
        // sha256 在 parse() 里已强制要求，这里仍做一次防御性判断，
        // 免得以后有人改了解析逻辑，这里悄悄变成「不校验」。
        if (info.sha256.isEmpty()) {
            dest.delete();
            throw new Exception("安装包没有校验值，拒绝安装");
        }
        String actual = sha256(dest);
        if (!actual.equalsIgnoreCase(info.sha256)) {
            dest.delete();
            throw new Exception("安装包校验失败，文件可能被改过");
        }
        return dest;
    }

    private static void fetchTo(Mirror.Ep ep, File dest, Progress cb, long expectSize) throws Exception {
        HttpURLConnection c1 = Mirror.open(ep, 15000, 30000);
        try {
            int code = c1.getResponseCode();
            if (code != 200 && code != 206) throw new Exception("下载失败（HTTP " + code + "）");
            long total = c1.getContentLengthLong();
            if (total <= 0 && expectSize > 0) total = expectSize;
            // try-with-resources：异常路径也要关流，避免批量下载失败时耗尽 fd
            try (InputStream in = c1.getInputStream();
                 FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                long done = 0;
                int n;
                int lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (cb != null && total > 0) {
                        int pct = (int) (done * 100 / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            cb.onProgress(pct, done, total);
                        }
                    }
                }
            }
        } finally {
            c1.disconnect();
        }
    }

    public static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    /** 另存一份到「下载/BiliParser」，返回给人看的位置说明。 */
    public static String saveToDownloads(Context c, File src, String displayName) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
            cv.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
            cv.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/BiliParser");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("无法写入下载目录");
            OutputStream os = c.getContentResolver().openOutputStream(uri);
            if (os == null) throw new Exception("无法写入下载目录");
            copy(src, os);
            cv.clear();
            cv.put(MediaStore.Downloads.IS_PENDING, 0);
            c.getContentResolver().update(uri, cv, null, null);
            return "下载/BiliParser/" + displayName;
        }
        File dir = new File(c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "BiliParser");
        if (dir == null || (!dir.exists() && !dir.mkdirs())) throw new Exception("无法创建下载目录");
        File dst = new File(dir, displayName);
        FileOutputStream fos = new FileOutputStream(dst);
        copy(src, fos);
        return dst.getAbsolutePath();
    }

    private static void copy(File src, OutputStream os) throws Exception {
        FileInputStream in = new FileInputStream(src);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            in.close();
            os.close();
        }
    }

    // ---------------- 安装 ----------------

    /** Android 8+ 需要「安装未知应用」授权。 */
    public static boolean canInstall(Context c) {
        if (Build.VERSION.SDK_INT >= 26) {
            return c.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    public static void openInstallPermission(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    /** 调系统安装器。apk 必须在 cache/update 目录下（ApkProvider 只暴露这个目录）。 */
    public static void install(Context c, File apk) throws Exception {
        Uri uri = ApkProvider.uriFor(c, apk);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }
}
