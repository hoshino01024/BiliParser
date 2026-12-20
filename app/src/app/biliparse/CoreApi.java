package app.biliparse;

import app.biliparse.model.Parsed;
import app.biliparse.model.ProviderInfo;
import app.biliparse.model.Stream;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;

/**
 * 解析内核接口：内置实现（classes.dex）和热更内核（core.dex）都实现它。
 *
 * 壳只依赖这个接口 + model 包里的数据类，所以下载一张 core.dex 就能换掉整套解析逻辑，
 * 不用安装新 APK。接口一旦改动必须提升 {@link #API_LEVEL}，旧内核会被自动忽略。
 */
public interface CoreApi {

    /** 壳要求的内核接口版本。 */
    int API_LEVEL = 1;

    /** 内核自己声明的接口版本。 */
    int apiLevel();

    /** 内核版本号（大于内置版本才会被采用）。 */
    int coreVersion();

    List<String> platforms();

    String platformLabel(String platform);

    String detect(String text);

    String firstLink(String text);

    List<ProviderInfo> providers();

    List<ProviderInfo> providersFor(String platform);

    Parsed parseAuto(String text, ParseConfig cfg) throws Exception;

    long testProvider(String id) throws Exception;

    JSONObject getPlayUrl(String bvid, long cid, int qn) throws Exception;

    Stream pickStream(JSONObject dash, int qn) throws Exception;

    Map<Integer, String> qnLabels();

    String uaFor(String url);

    String refererFor(String url);
}
