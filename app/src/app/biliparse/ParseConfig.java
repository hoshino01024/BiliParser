package app.biliparse;

/**
 * 解析策略配置。壳用 {@link Prefs} 实现；内核只看到这个接口，
 * 这样以后改配置存储也不用动内核。
 */
public interface ParseConfig {
    /** "auto" 自动挑最快接口 / "manual" 优先用指定接口。 */
    String strategy();

    /** 手动指定的接口 id；空 = 自动。 */
    String provider(String platform);

    /** 缓存的测速耗时（毫秒），0 = 没测过。 */
    long speed(String providerId);

    /** 回写测速结果，下次排序更准。 */
    void recordSpeed(String providerId, long ms);
}
