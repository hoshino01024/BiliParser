import app.biliparse.PreviewMedia;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 统一预览页的媒体排布测试。
 *
 * 需求：一条推文同时有视频和图片时，预览页要能左右滑动看完所有内容。
 * 视频页排最前（用户最想先看视频），图片依次往后。
 */
public class TestPreviewMedia {
    static int pass = 0, fail = 0;

    static void ok(String label, boolean cond) {
        if (cond) { pass++; System.out.println("ok   " + label); }
        else { fail++; System.out.println("FAIL " + label); }
    }

    static void eq(String label, Object got, Object want) {
        boolean same = want == null ? got == null : want.equals(got);
        if (same) { pass++; System.out.println("ok   " + label); }
        else { fail++; System.out.println("FAIL " + label + " got=" + got + " want=" + want); }
    }

    public static void main(String[] args) throws Exception {
        List<String> imgs = new ArrayList<>(Arrays.asList("i1", "i2", "i3"));
        PreviewMedia.Video v = new PreviewMedia.Video(
                "http://v/x.mp4", "cover", "", "标题", false, "", 0, 0);

        // ---- 混合媒体：1 视频 + 3 图片 = 4 页 ----
        PreviewMedia m = new PreviewMedia(v, imgs, "标题");
        eq("混合总页数", m.total(), 4);
        eq("视频页下标", m.videoPage(), 0);
        ok("第 0 页是视频", m.isVideoPage(0));
        ok("第 1 页不是视频", !m.isVideoPage(1));
        eq("第 1 页对应图片 0", m.imageIndexOf(1), 0);
        eq("第 2 页对应图片 1", m.imageIndexOf(2), 1);
        eq("第 3 页对应图片 2", m.imageIndexOf(3), 2);
        eq("视频页的图片下标是 -1", m.imageIndexOf(0), -1);

        // ---- 纯图集：3 页，全是图片 ----
        PreviewMedia only = new PreviewMedia(null, imgs, "标题");
        eq("纯图集总页数", only.total(), 3);
        eq("纯图集没有视频页", only.videoPage(), -1);
        ok("纯图集第 0 页不是视频", !only.isVideoPage(0));
        eq("纯图集第 0 页对应图片 0", only.imageIndexOf(0), 0);
        eq("纯图集第 2 页对应图片 2", only.imageIndexOf(2), 2);

        // ---- 纯视频：1 页 ----
        PreviewMedia vid = new PreviewMedia(v, new ArrayList<String>(), "标题");
        eq("纯视频总页数", vid.total(), 1);
        ok("纯视频第 0 页是视频", vid.isVideoPage(0));

        // ---- 序列化往返 ----
        String json = m.toJson().toString();
        PreviewMedia back = PreviewMedia.fromJson(json);
        eq("往返后总页数", back.total(), 4);
        ok("往返后视频还在", back.video != null);
        eq("往返后视频直链", back.video.url, "http://v/x.mp4");
        eq("往返后图片数", back.images.size(), 3);
        eq("往返后图片内容", back.images.get(2), "i3");
        eq("往返后标题", back.title, "标题");

        // ---- 坏数据不炸 ----
        eq("null 不炸", PreviewMedia.fromJson(null).total(), 0);
        eq("空串不炸", PreviewMedia.fromJson("").total(), 0);
        eq("坏 JSON 不炸", PreviewMedia.fromJson("{不是json").total(), 0);
        eq("坏 JSON 无视频", PreviewMedia.fromJson("{不是json").videoPage(), -1);

        // ---- DASH：直链为空但有 bvid，播放时要能现取 ----
        PreviewMedia.Video dash = new PreviewMedia.Video(
                "", "cover", "", "B站视频", false, "BV1xx411c7mD", 12345L, 80);
        eq("DASH 没直链", dash.hasUrl(), false);
        eq("DASH 有 bvid", dash.bvid, "BV1xx411c7mD");
        eq("DASH cid", dash.cid, 12345L);
        eq("DASH 画质", dash.qn, 80);
        PreviewMedia dm = new PreviewMedia(dash, imgs, "x");
        String dj = dm.toJson().toString();
        PreviewMedia dback = PreviewMedia.fromJson(dj);
        eq("DASH 往返 bvid", dback.video.bvid, "BV1xx411c7mD");
        eq("DASH 往返 cid", dback.video.cid, 12345L);
        eq("DASH 往返 qn", dback.video.qn, 80);
        eq("DASH 往返总页数", dback.total(), 4);

        // ---- srcUrl：下载时要靠它重新解析拿新直链（抖音/微博/X 的直链几小时就过期）----
        PreviewMedia withSrc = new PreviewMedia(v, imgs, "标题", "https://x.com/u/status/123");
        eq("srcUrl 存下来了", withSrc.srcUrl, "https://x.com/u/status/123");
        String sj = withSrc.toJson().toString();
        eq("srcUrl 往返一致", PreviewMedia.fromJson(sj).srcUrl, "https://x.com/u/status/123");
        eq("默认 srcUrl 为空", new PreviewMedia(v, imgs, "t").srcUrl, "");

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
