package app.biliparse.model;

import java.util.ArrayList;
import java.util.List;

/** 解析接口的元信息（设置页、测速、结果卡用）。 */
public final class ProviderInfo {
    public final String id;
    public final String name;
    /** 支持的平台 key；"*" 表示全平台。 */
    public final List<String> platforms;
    /** 平台上展示用的中文串，如「B 站/抖音」。 */
    public final String platformsLabel;

    public ProviderInfo(String id, String name, List<String> platforms, String platformsLabel) {
        this.id = id;
        this.name = name;
        this.platforms = platforms == null
                ? new ArrayList<String>() : new ArrayList<>(platforms);
        this.platformsLabel = platformsLabel == null ? "" : platformsLabel;
    }

    public boolean supports(String platform) {
        return platforms.contains("*") || platforms.contains(platform);
    }

    @Override
    public String toString() {
        return id + "(" + name + ")";
    }
}
