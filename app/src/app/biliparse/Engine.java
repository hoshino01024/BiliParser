package app.biliparse;

import android.content.Context;

import app.biliparse.model.Parsed;
import app.biliparse.model.ProviderInfo;
import app.biliparse.model.Stream;

import org.json.JSONObject;

import java.io.File;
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
 */
public final class Engine {

    private static final String CORE_CLASS = "app.biliparse.core.CoreImpl";

    private static final BiliApi BUILTIN = new BiliApi();

    private static Context app;
    // 在 synchronized 的 attach/reload 里写，但被大量无锁方法读；必须 volatile 保证跨线程可见性
    private static volatile CoreApi hot;
    private static boolean tried;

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

    /** 热更内核路径：文件存在、版本比内置高、能加载、接口版本对得上才算数。 */
    private static CoreApi loadHot(Context c) {
        try {
            Prefs prefs = Prefs.get(c);
            int v = prefs.coreVersion();
            if (v <= CoreVersion.CORE) return null;
            File dir = new File(c.getFilesDir(), "core");
            File dex = new File(dir, "core-" + v + ".dex");
            if (!dex.isFile() || dex.length() <= 0) return null;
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

    public static Parsed parseAuto(String text, ParseConfig cfg) throws Exception {
        CoreApi h = hot;
        if (h != null) {
            try {
                Parsed r = h.parseAuto(text, cfg);
                if (r != null) {
                    r.coreVersion = h.coreVersion();
                    return r;
                }
            } catch (Throwable ignored) {
                // 热更内核出错就回落内置，别让解析直接不可用
            }
        }
        Parsed r = Provider.parseAuto(text, BUILTIN, cfg);
        r.coreVersion = CoreVersion.CORE;
        return r;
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
            } catch (Throwable ignored) {
            }
        }
        return BUILTIN.getPlayUrl(bvid, cid, qn);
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
