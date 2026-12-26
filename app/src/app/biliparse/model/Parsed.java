package app.biliparse.model;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析结果：视频和图文共用的模型。
 * 放在壳里，内置解析和热更内核（core.dex）都往这里面填，界面只认这个类型。
 */
public final class Parsed {
    public String platform = "unknown";
    /** video：单个/合并视频；images：图文（小红书、抖音图集等） */
    public String kind = "video";
    public List<String> images = new ArrayList<>();
    public String providerId = "";
    public String title = "";
    public String author = "";
    /** 作者主页 ID：B站 owner.mid、快手 userEid。非空时结果卡显示「进入主页」按钮。 */
    public String authorMid = "";
    /** 作者主页完整 URL（各平台尽力提取；本 App 不能本地拉主页时用系统跳转打开）。 */
    public String authorHomeUrl = "";
    public String cover = "";
    public long durationMs = 0;
    public int width = 0;
    public int height = 0;

    /** B 站官方接口：DASH 音视频分离 */
    public String bvid = "";
    public long cid = 0;
    public JSONObject dash;
    public List<Quality> qualities = new ArrayList<>();

    /** 第三方接口：单个 mp4（自带音轨） */
    public String fileUrl = "";

    /** 图集自带的背景音乐（快手图集/动图作品有；没有就是空串） */
    public String audioUrl = "";
    /** 图集作品的作品类型，给界面决定按钮：atlas（多图）/ long（长图）/ mixed */
    public String galleryKind = "";
    /** 混合媒体：同时有视频（fileUrl）和图片（images），X 推文会出现这种情况。 */
    public boolean mixed = false;

    /** 由哪个内核解析出来的版本号（0 = 内置） */
    public int coreVersion = 0;

    /** 快手主页作品：作品的 photoId，点开时用它重新解析拿准确地址（主页 feed 字段不全）。 */
    public String photoId = "";
    /** 快手主页作品：原始 photoType（VIDEO / SINGLE_PICTURE / ATLAS…），角标据此判断类型。 */
    public String photoType = "";
    /**
     * 作品统计（尽力而为：各平台字段有就填，没有就 0）。
     * viewCount 播放 / likeCount 点赞 / commentCount 评论 / forwardCount 转发分享 /
     * favoriteCount 收藏 / coinCount B站投币 / danmakuCount B站弹幕。
     */
    public long viewCount = 0;
    public long likeCount = 0;
    public long commentCount = 0;
    public long forwardCount = 0;
    public long favoriteCount = 0;
    public long coinCount = 0;
    public long danmakuCount = 0;

    public boolean isDash() {
        return dash != null;
    }

    /** 纯图集（只有图片，没有视频）。混合媒体返回 false，让主按钮走视频入口。 */
    public boolean isGallery() {
        return "images".equals(kind) && !images.isEmpty() && !mixed;
    }
}
