package app.biliparse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 预览页的媒体项：一个视频 + 若干图片（顺序即展示顺序）。
 *
 * 为什么要一个统一的模型：
 * 一条推文可能同时带视频和图片。以前只能二选一（看图集 或 播视频），
 * 现在要在一个预览里左右滑动看到全部内容 —— 所以得先有一个能同时装下两者的结构。
 *
 * 纯 JSON（只依赖 org.json），可离线单测。
 */
public final class PreviewMedia {

    /** 视频页。 */
    public static final class Video {
        /** 视频直链（mp4 / m3u8）。空 = 需要现取（B 站 DASH）。 */
        public final String url;
        /** 封面图。 */
        public final String cover;
        /** 独立的音轨（B 站 DASH 才有）。 */
        public final String audioUrl;
        public final String title;
        /** 动图（无声 mp4，循环播放）。 */
        public final boolean gif;
        /** B 站 DASH：取直链要用的信息（url 为空时才需要）。 */
        public final String bvid;
        public final long cid;
        public final int qn;

        public Video(String url, String cover, String audioUrl, String title, boolean gif,
                   String bvid, long cid, int qn) {
            this.url = url == null ? "" : url;
            this.cover = cover == null ? "" : cover;
            this.audioUrl = audioUrl == null ? "" : audioUrl;
            this.title = title == null ? "" : title;
            this.gif = gif;
            this.bvid = bvid == null ? "" : bvid;
            this.cid = cid;
            this.qn = qn;
        }

        /** 直链是否已经有了。 */
        public boolean hasUrl() {
            return !url.isEmpty();
        }
    }

    /** 视频项（可能为 null —— 纯图集）。 */
    public final Video video;
    /** 图片列表（顺序即左右滑动的顺序）。 */
    public final List<String> images;
    public final String title;
    /**
     * 原始分享链接。
     * 下载时要用它重新解析拿新直链 —— 抖音/微博/X 的直链几小时就过期，
     * 直接用旧直链下载必然失败。
     */
    public final String srcUrl;

    public PreviewMedia(Video video, List<String> images, String title) {
        this(video, images, title, "");
    }

    public PreviewMedia(Video video, List<String> images, String title, String srcUrl) {
        this.video = video;
        this.images = images == null ? new ArrayList<String>() : images;
        this.title = title == null ? "" : title;
        this.srcUrl = srcUrl == null ? "" : srcUrl;
    }

    /** 视频页排在最前（用户最想先看视频），图片依次往后。 */
    public int total() {
        return (video != null ? 1 : 0) + images.size();
    }

    /** 第 i 页是什么：0 = 视频，1 = 图片。 */
    public boolean isVideoPage(int i) {
        return video != null && i == 0;
    }

    /** 第 i 页对应的图片下标（视频页返回 -1）。 */
    public int imageIndexOf(int page) {
        if (video != null && page == 0) return -1;
        return video != null ? page - 1 : page;
    }

    /** 视频页的下标（没有视频返回 -1）。 */
    public int videoPage() {
        return video != null ? 0 : -1;
    }

    // ---------------- 序列化 ----------------

    /** 序列化成 JSON（传给预览页 Intent）。 */
    public JSONObject toJson() throws Exception {
        JSONObject o = new JSONObject();
        if (video != null) {
            JSONObject v = new JSONObject();
            v.put("url", video.url);
            v.put("cover", video.cover);
            v.put("audioUrl", video.audioUrl);
            v.put("title", video.title);
            v.put("gif", video.gif);
            v.put("bvid", video.bvid);
            v.put("cid", video.cid);
            v.put("qn", video.qn);
            o.put("video", v);
        }
        JSONArray arr = new JSONArray();
        for (String s : images) arr.put(s);
        o.put("images", arr);
        o.put("title", title);
        o.put("srcUrl", srcUrl);
        return o;
    }

    /**
     * 把一个解析结果转成预览媒体（统一入口：主页列表页和主界面共用）。
     * B 站 DASH 只传 bvid/cid，直链由预览页播放时现取；其余直链已经在手。
     *
     * @param srcUrl 原始分享链接，下载时用它重新解析拿新直链（快手图集用不到，但保留语义）
     */
    public static PreviewMedia fromParsed(app.biliparse.model.Parsed p, String title, String srcUrl) {
        app.biliparse.model.Parsed r = p;
        java.util.List<String> imgs = new java.util.ArrayList<>();
        if (r.images != null) {
            for (String s : r.images) if (s != null && !s.isEmpty()) imgs.add(s);
        }
        Video video = null;
        if (r.fileUrl != null && !r.fileUrl.isEmpty()) {
            video = new Video(r.fileUrl, r.cover, "".equals(r.audioUrl) ? "" : r.audioUrl,
                    title, "gif".equals(r.kind), "", 0, 0);
        } else if (r.isDash()) {
            video = new Video("", r.cover, "", title, false, r.bvid, r.cid, 0);
        }
        return new PreviewMedia(video, imgs, title, srcUrl == null ? "" : srcUrl);
    }

    /** 从 JSON 还原。 */
    public static PreviewMedia fromJson(String json) {
        if (json == null || json.isEmpty()) return new PreviewMedia(null, new ArrayList<String>(), "");
        try {
            JSONObject o = new JSONObject(json);
            Video v = null;
            JSONObject vo = o.optJSONObject("video");
            if (vo != null) {
                v = new Video(
                        str(vo, "url"),
                        str(vo, "cover"),
                        str(vo, "audioUrl"),
                        str(vo, "title"),
                        vo.optBoolean("gif", false),
                        str(vo, "bvid"),
                        vo.optLong("cid", 0),
                        vo.optInt("qn", 0));
            }
            List<String> imgs = new ArrayList<>();
            JSONArray arr = o.optJSONArray("images");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "");
                    if (s != null && !s.isEmpty()) imgs.add(s);
                }
            }
            return new PreviewMedia(v, imgs, str(o, "title"), str(o, "srcUrl"));
        } catch (Exception e) {
            return new PreviewMedia(null, new ArrayList<String>(), "");
        }
    }

    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }
}
