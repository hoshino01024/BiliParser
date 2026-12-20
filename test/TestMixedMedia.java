import app.biliparse.model.Parsed;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 混合媒体（一条推文里既有视频又有图片）的解析回归测试。
 *
 * 背景：X/推特的一条推文可以同时带 1 张图 + 1 个视频。
 * fxTwitter 的 media.all 会同时返回 photo 和 video 两项。
 * 以前的代码把图片收进临时 list 后，只在「没有视频」时才赋给 p.images，
 * 于是「有视频」时图片被整段丢弃 —— 用户表现为「只解析出视频」。
 *
 * fixture 是从真实接口抓的（api.fxtwitter.com/starcasting9/status/2134235461346574608）。
 */
public class TestMixedMedia {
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
        String fixture = args.length > 0
                ? args[0]
                : "fixture-mixed.json";
        JSONObject root = new JSONObject(new String(
                Files.readAllBytes(Paths.get(fixture)), "UTF-8"));
        JSONObject tweet = root.getJSONObject("tweet");

        // ---- 混合媒体：1 张图 + 1 个视频 ----
        Parsed p = new Parsed();
        MixedMedia.parseFxMedia(tweet, p);

        ok("视频直链非空", p.fileUrl != null && !p.fileUrl.isEmpty());
        eq("图片保留 1 张", p.images == null ? -1 : p.images.size(), 1);
        eq("图片 URL 是原图", p.images == null || p.images.isEmpty() ? null : p.images.get(0),
                "https://pbs.twimg.com/media/HZ5T1LmaQAEG5gf.png?name=orig");
        ok("标记为混合媒体", p.mixed);
        eq("kind 仍是视频", p.kind, "video");
        eq("宽高取自视频项", p.width + "x" + p.height, "720x910");
        ok("封面是视频缩略图",
                p.cover != null && p.cover.contains("amplify_video_thumb"));

        // 视频直链应挑 formats 里码率最高的 mp4（2176000），而不是顶层 url
        ok("视频挑了最高码率档", p.fileUrl.contains("720x910"));
        ok("视频不是 m3u8", !p.fileUrl.contains(".m3u8"));

        // ---- 纯图集（只有图片）仍然是图集，不是混合 ----
        JSONObject photoOnly = new JSONObject(tweet.toString());
        photoOnly.getJSONObject("media").put("all",
                new org.json.JSONArray()
                        .put(photoOnly.getJSONObject("media").getJSONArray("all").getJSONObject(0)));
        Parsed p2 = new Parsed();
        MixedMedia.parseFxMedia(photoOnly, p2);
        ok("纯图集 kind=images", "images".equals(p2.kind));
        eq("纯图集 1 张", p2.images.size(), 1);
        ok("纯图集不是混合", !p2.mixed);
        eq("纯图集无视频", p2.fileUrl, "");

        // ---- 纯视频（只有视频）仍然正常 ----
        JSONObject videoOnly = new JSONObject(tweet.toString());
        videoOnly.getJSONObject("media").put("all",
                new org.json.JSONArray()
                        .put(videoOnly.getJSONObject("media").getJSONArray("all").getJSONObject(1)));
        Parsed p3 = new Parsed();
        MixedMedia.parseFxMedia(videoOnly, p3);
        ok("纯视频有直链", p3.fileUrl != null && !p3.fileUrl.isEmpty());
        eq("纯视频无图片", p3.images.size(), 0);
        ok("纯视频不是混合", !p3.mixed);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
