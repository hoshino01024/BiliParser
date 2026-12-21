package app.biliparse;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import app.biliparse.model.Parsed;
import app.biliparse.model.ProviderInfo;
import app.biliparse.model.Stream;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dalvik.system.DexClassLoader;

/**
 * 解析层入口。
 *
 * 两层实现：
 * 1. 热更内核：从 App 私有目录加载 {@code core.dex}（下载校验后设为只读，符合 Android 14 的动态代码要求）；
 * 2. 内置实现：classes.dex 里编译进去的那份，永远可用，热更内核出任何问题都会回落到这里。
 *
 * 界面只调这里，不直接碰 {@link Provider} / {@link BiliApi}。
 *
 * 热更内核的降级链（别再让「版本号写进去了但内核用不了」发生）：
 * <pre>
 *   下载 → 校验 sha256 → 落盘只读 → 动态加载 → 全部成功才写 coreVersion / coreSha
 *                                       ↘ 任一步失败：coreVersion 清零 + 记失败（12h 内不重试同一版本）
 * </pre>
 */
public final class Engine {

    private static final String CORE_CLASS = "app.biliparse.core.CoreImpl";

    /** 热更失败记录文件名（filesDir 根下）：内容 "版本号 失败时间戳"。 */
    private static final String FAIL_FILE = "core-fail.txt";

    /** 同一个内核版本失败后，多久之内不再自动下载重试（12 小时）。 */
    static final long CORE_RETRY_COOLDOWN_MS = 12L * 3600 * 1000;

    private static final BiliApi BUILTIN = new BiliApi();

    private static Context app;
    // 在 synchronized 的 attach/reload 里写，但被大量无锁方法读；必须 volatile 保证跨线程可见性
    private static volatile CoreApi hot;
    private static boolean tried;
    /** 最近一次热更内核异常的说明，界面上用来提示「已回退内置」。 */
    private static volatile String lastCoreError = "";
    /** 最近一次热更内核异常的原始异常，抛给上层时挂上去，别把真正的报错丢了。 */
    private static volatile Throwable lastCoreThrowable;

    private Engine() {
    }

    /** 启动时调一次（多次调用幂等）。 */
    public static synchronized void attach(Context c) {
        if (c == null) return;
        if (app == null) app = c.getApplicationContext();
        if (!tried) {
            tried = true;
            hot = loadHot(app);
        }
    }

    /** 内核文件换掉之后调用，立即生效（下次调接口就走新内核）。 */
    public static synchronized void reload() {
        if (app == null) return;
        tried = true;
        hot = loadHot(app);
    }

    public static synchronized boolean hotActive() {
        return hot != null;
    }

    public static synchronized int coreVersion() {
        return hot != null ? hot.coreVersion() : CoreVersion.CORE;
    }

    public static synchronized String coreVersionLabel() {
        return hot != null ? "热更内核 v" + hot.coreVersion() : "内置内核 v" + CoreVersion.CORE;
    }

    /** 取出并清空最近一次热更内核异常说明（界面提示用）。 */
    public static String consumeCoreError() {
        String s = lastCoreError;
        lastCoreError = "";
        return s == null ? "" : s;
    }

    /** 最近一次热更内核异常（没有则 null）。 */
    public static Throwable lastCoreThrowable() {
        return lastCoreThrowable;
    }

    /**
     * 应用刚下载好的内核：校验 sha256 → 动态加载 → 成功才落盘版本号。
     * 任何一步失败都走降级（清版本号 + 记失败），绝不留下「版本号是新的但内核不能用」的状态。
     *
     * @return true 表示内核已生效
     */
    public static synchronized boolean applyCore(Context c, int version, String expectSha) {
        if (c == null || version <= CoreVersion.CORE) return false;
        String sha = expectSha == null ? "" : expectSha.trim();
        if (sha.isEmpty()) {
            // 没有 sha256 的内核不给用：无法验证就没法确认文件没被换过
            markCoreFailedKeepOld(c, version);
            return false;
        }
        File dex = new File(new File(c.getFilesDir(), "core"), "core-" + version + ".dex");
        CoreApi impl = loadCoreFile(dex, sha);
        if (impl == null) {
            markCoreFailedKeepOld(c, version);
            return false;
        }
        // 内核内部报的版本必须和清单一致，否则说明下到的文件不是这个版本
        if (impl.coreVersion() != version || impl.coreVersion() <= CoreVersion.CORE) {
            markCoreFailedKeepOld(c, version);
            return false;
        }
        // 全部成功之后才写版本号 / sha256，避免出现「版本号是新的但内核加载不了」
        Prefs prefs = Prefs.get(c);
        prefs.setCoreVersion(version);
        prefs.setCoreSha(sha);
        clearCoreFailed(c);
        hot = impl;
        tried = true;
        return true;
    }

    /**
     * 新内核升级失败：只按新版本记冷却，不动 prefs 里指向「上一个可用内核」的版本/sha。
     *
     * 不能复用 markCoreFailed —— 那个会把 coreVersion 清零，
     * 导致一个坏的新版本连坐清掉正在正常工作的旧内核，
     * 用户下次启动被强制降级到内置层，还 12 小时拿不回来。
     */
    static synchronized void markCoreFailedKeepOld(Context c, int version) {
        if (c == null) return;
        try {
            FileOutputStream fos = new FileOutputStream(coreFailFile(c));
            try {
                fos.write((version + " " + System.currentTimeMillis()).getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 热更内核加载失败：落盘降级。
     * - 把 prefs 里的 coreVersion 清零（下次启动不会再加载这个坏内核）
     * - 记下「哪个版本、什么时候失败」，12 小时内不再自动下载同一个版本重试
     */
    static synchronized void markCoreFailed(Context c, int version) {
        if (c == null) return;
        try {
            Prefs prefs = Prefs.get(c);
            prefs.setCoreVersion(0);
            prefs.setCoreSha("");
            FileOutputStream fos = new FileOutputStream(coreFailFile(c));
            try {
                fos.write((version + " " + System.currentTimeMillis()).getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 成功装上内核后清掉失败记录。 */
    static void clearCoreFailed(Context c) {
        if (c == null) return;
        try {
            File f = coreFailFile(c);
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 同一个版本是否在冷却期内（刚失败过）。 */
    static boolean coreFailedRecently(Context c, int version) {
        if (c == null) return false;
        try {
            File f = coreFailFile(c);
            if (!f.isFile()) return false;
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                String line = r.readLine();
                if (line == null) return false;
                String[] p = line.trim().split("\\s+");
                if (p.length < 2) return false;
                int v = Integer.parseInt(p[0]);
                long at = Long.parseLong(p[1]);
                return v == version && System.currentTimeMillis() - at < CORE_RETRY_COOLDOWN_MS;
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return false;
        }
    }

    private static File coreFailFile(Context c) {
        return new File(c.getFilesDir(), FAIL_FILE);
    }

    /**
     * 热更内核文件：先比对 sha256，再只读加载。任一步失败返回 null。
     * sha256 用 prefs 里记下来的那份（下载成功时写的），磁盘上的字节必须一模一样。
     */
    private static CoreApi loadCoreFile(File dex, String expectSha) {
        try {
            if (dex == null || !dex.isFile() || dex.length() <= 0) return null;
            if (expectSha == null || expectSha.trim().isEmpty()) return null;
            String actual = Updater.sha256(dex);
            if (actual == null || !actual.equalsIgnoreCase(expectSha.trim())) return null;
            try {
                dex.setReadOnly();
            } catch (Throwable ignored) {
            }
            if (dex.canWrite()) {
                // Android 14 只允许加载只读 dex；还写得动就说明设只读失败，宁可不加载
                return null;
            }
            DexClassLoader cl = new DexClassLoader(
                    dex.getAbsolutePath(), null, null, Engine.class.getClassLoader());
            Class<?> k = Class.forName(CORE_CLASS, true, cl);
            Object o = k.getDeclaredConstructor().newInstance();
            if (!(o instanceof CoreApi)) return null;
            CoreApi impl = (CoreApi) o;
            if (impl.apiLevel() < CoreApi.API_LEVEL) return null;
            return impl;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 热更内核：文件在、sha256 对得上、只读、能加载、接口版本够 → 才算有热更内核。
     * 任何一步不过就落盘降级（清版本号 + 记失败），下次启动不会反复试同一个坏内核。
     */
    private static CoreApi loadHot(Context c) {
        try {
            Prefs prefs = Prefs.get(c);
            int v = prefs.coreVersion();
            if (v <= CoreVersion.CORE) return null;
            File dex = new File(new File(c.getFilesDir(), "core"), "core-" + v + ".dex");
            if (!dex.isFile() || dex.length() <= 0) {
                // 文件根本不在（被清了 / 没下过）：不算「失败」，清掉版本号让下次重新下即可
                try {
                    prefs.setCoreVersion(0);
                    prefs.setCoreSha("");
                } catch (Throwable ignored) {
                }
                return null;
            }
            CoreApi impl = loadCoreFile(dex, prefs.coreSha());
            if (impl == null) {
                // 文件在但校验/加载不过：这才是真失败，落盘降级 + 记冷却
                markCoreFailed(c, v);
                return null;
            }
            return impl;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 热更内核跑起来抛异常时的降级：
     * - hot 置 null（内存里立刻不用它）
     * - 落盘降级（清 coreVersion，下次启动不再加载）
     * - 记下原始异常，界面上提示「热更内核异常，已回退内置」
     */
    private static synchronized void disableHot(Throwable t) {
        hot = null;
        lastCoreThrowable = t;
        String msg = describe(t);
        lastCoreError = msg.isEmpty()
                ? "热更内核异常，已回退内置解析"
                : ("热更内核异常，已回退内置解析：" + msg);
        Context c = app;
        if (c == null) return;
        try {
            Prefs prefs = Prefs.get(c);
            int v = prefs.coreVersion();
            prefs.setCoreVersion(0);
            prefs.setCoreSha("");
            if (v > 0) markCoreFailed(c, v);
        } catch (Throwable ignored) {
        }
        toast(lastCoreError);
    }

    private static String describe(Throwable t) {        if (t == null) return "";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }

    /** 界面提示（解析跑在后台线程，必须切回主线程）。 */
    private static void toast(final String msg) {
        final Context c = app;
        if (c == null) return;
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 元信息 ----------------

    public static List<String> platforms() {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.platforms();
            } catch (Throwable ignored) {
            }
        }
        return Arrays.asList(Platforms.ALL);
    }

    public static String platformLabel(String platform) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.platformLabel(platform);
            } catch (Throwable ignored) {
            }
        }
        return Platforms.label(platform);
    }

    public static String detect(String text) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.detect(text);
            } catch (Throwable ignored) {
            }
        }
        return Platforms.detect(text);
    }

    public static String firstLink(String text) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.firstLink(text);
            } catch (Throwable ignored) {
            }
        }
        return Platforms.firstLink(text);
    }

    public static List<ProviderInfo> providers() {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.providers();
            } catch (Throwable ignored) {
            }
        }
        List<ProviderInfo> out = new ArrayList<>();
        for (Provider p : Provider.all()) out.add(info(p));
        return out;
    }

    public static List<ProviderInfo> providersFor(String platform) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.providersFor(platform);
            } catch (Throwable ignored) {
            }
        }
        List<ProviderInfo> out = new ArrayList<>();
        for (Provider p : Provider.all()) if (p.supports(platform)) out.add(info(p));
        return out;
    }

    public static ProviderInfo providerById(String id) {
        if (id == null || id.isEmpty()) return null;
        for (ProviderInfo p : providers()) {
            if (id.equals(p.id)) return p;
        }
        return null;
    }

    private static ProviderInfo info(Provider p) {
        return new ProviderInfo(p.id, p.name, p.platforms, p.platformLabel());
    }

    // ---------------- 解析 / 取流 ----------------

    /**
     * 解析入口。热更内核优先；内核抛异常时：
     * 立刻落盘降级（不再用这个内核），把原始异常记下来，
     * 再用内置解析兜一次底；内置也失败时把原始异常挂上去，别把真正的报错丢了。
     */
    public static Parsed parseAuto(String text, ParseConfig cfg) throws Exception {
        CoreApi h = hot;
        if (h != null) {
            try {
                Parsed r = h.parseAuto(text, cfg);
                if (r != null) {
                    r.coreVersion = h.coreVersion();
                    return r;
                }
            } catch (Throwable t) {
                // 关键：区分「内核代码坏了」和「解析业务失败」。
                // 粘贴无效链接、网络不通、视频被删这些都会抛 Exception，
                // 但那是正常的业务失败 —— 绝不能因此永久禁用热更内核
                // （否则用户一次断网就被降级到旧内核 12 小时）。
                // 只有 Error（LinkageError/NoSuchMethodError 等）才说明内核真的坏了。
                if (t instanceof Error) {
                    disableHot(t);
                } else {
                    // 业务失败：记住原始异常供诊断，但保留 hot 和 prefs
                    lastCoreThrowable = t;
                }
            }
        }
        try {
            Parsed r = Provider.parseAuto(text, BUILTIN, cfg);
            r.coreVersion = CoreVersion.CORE;
            return r;
        } catch (Exception e) {
            Throwable hotErr = lastCoreThrowable;
            if (hotErr != null && hotErr != e) {
                try {
                    e.addSuppressed(hotErr);
                } catch (Throwable ignored) {
                }
            }
            throw e;
        }
    }

    public static long testProvider(String id) throws Exception {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.testProvider(id);
            } catch (Throwable ignored) {
            }
        }
        Provider p = Provider.byId(id);
        if (p == null) throw new Exception("没有这个接口：" + id);
        return p.test(BUILTIN);
    }

    public static JSONObject getPlayUrl(String bvid, long cid, int qn) throws Exception {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.getPlayUrl(bvid, cid, qn);
            } catch (Throwable t) {
                // 取流失败多半是网络/风控，不是内核坏了：这里不降级，但把原始异常留住
                lastCoreThrowable = t;
            }
        }
        try {
            return BUILTIN.getPlayUrl(bvid, cid, qn);
        } catch (Exception e) {
            Throwable hotErr = lastCoreThrowable;
            if (hotErr != null && hotErr != e) {
                try {
                    e.addSuppressed(hotErr);
                } catch (Throwable ignored) {
                }
            }
            throw e;
        }
    }

    public static Stream pickStream(JSONObject dash, int qn) throws Exception {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.pickStream(dash, qn);
            } catch (Throwable ignored) {
            }
        }
        return BiliApi.pickStream(dash, qn);
    }

    public static Map<Integer, String> qnLabels() {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.qnLabels();
            } catch (Throwable ignored) {
            }
        }
        return new LinkedHashMap<>(BiliApi.QN_LABEL);
    }

    // ---------------- 请求头（UA / Referer 也会随内核热更） ----------------

    public static String uaFor(String url) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.uaFor(url);
            } catch (Throwable ignored) {
            }
        }
        return Net.uaFor(url);
    }

    public static String refererFor(String url) {
        CoreApi h = hot;
        if (h != null) {
            try {
                return h.refererFor(url);
            } catch (Throwable ignored) {
            }
        }
        return Net.refererFor(url);
    }
}
