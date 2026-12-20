package app.biliparse.core;

import app.biliparse.CoreApi;
import app.biliparse.ParseConfig;
import app.biliparse.model.Parsed;
import app.biliparse.model.ProviderInfo;
import app.biliparse.model.Stream;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 热更内核入口：core.dex 里唯一的入口类，由壳用 DexClassLoader 反射实例化。
 *
 * 编译方式见 /root/android/build-core.sh：把解析层源码复制到 app.biliparse.core 包下，
 * 跟这个类一起打成 core.dex 发布。改了这里的代码不用重新发 APK，App 启动时自动生效。
 */
public final class CoreImpl implements CoreApi {

    private final BiliApi api = new BiliApi();

    @Override
    public int apiLevel() {
        return API_LEVEL;
    }

    @Override
    public int coreVersion() {
        return CoreBuild.VERSION;
    }

    @Override
    public List<String> platforms() {
        return Arrays.asList(Platforms.ALL);
    }

    @Override
    public String platformLabel(String platform) {
        return Platforms.label(platform);
    }

    @Override
    public String detect(String text) {
        return Platforms.detect(text);
    }

    @Override
    public String firstLink(String text) {
        return Platforms.firstLink(text);
    }

    @Override
    public List<ProviderInfo> providers() {
        List<ProviderInfo> out = new ArrayList<>();
        for (Provider p : Provider.all()) out.add(info(p));
        return out;
    }

    @Override
    public List<ProviderInfo> providersFor(String platform) {
        List<ProviderInfo> out = new ArrayList<>();
        for (Provider p : Provider.all()) if (p.supports(platform)) out.add(info(p));
        return out;
    }

    private static ProviderInfo info(Provider p) {
        return new ProviderInfo(p.id, p.name, p.platforms, p.platformLabel());
    }

    @Override
    public Parsed parseAuto(String text, ParseConfig cfg) throws Exception {
        return Provider.parseAuto(text, api, cfg);
    }

    @Override
    public long testProvider(String id) throws Exception {
        Provider p = Provider.byId(id);
        if (p == null) throw new Exception("没有这个接口：" + id);
        return p.test(api);
    }

    @Override
    public JSONObject getPlayUrl(String bvid, long cid, int qn) throws Exception {
        return api.getPlayUrl(bvid, cid, qn);
    }

    @Override
    public Stream pickStream(JSONObject dash, int qn) throws Exception {
        return BiliApi.pickStream(dash, qn);
    }

    @Override
    public Map<Integer, String> qnLabels() {
        return new LinkedHashMap<>(BiliApi.QN_LABEL);
    }

    @Override
    public String uaFor(String url) {
        return Net.uaFor(url);
    }

    @Override
    public String refererFor(String url) {
        return Net.refererFor(url);
    }
}
