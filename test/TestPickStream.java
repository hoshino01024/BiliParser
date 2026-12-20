import org.json.JSONObject;

/**
 * pickStream 清晰度选择的回归测试。
 *
 * 背景：原来请求的清晰度不存在时会静默回落到 videos[0]（通常是最低档），
 * 界面却还显示用户选的清晰度。现已改成「取不超过请求值的最高档」。
 *
 * 跑法见 README（要先按 TestNetS 的方式编出 BiliApi）。
 */
public class TestPickStream {
    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond) {
        if (cond) { System.out.println("ok   " + name); pass++; }
        else { System.out.println("FAIL " + name); fail++; }
    }

    /** 拼一个 dash：条目按 (id, codecs, url) 给。 */
    static JSONObject dash(String... entries) throws Exception {
        StringBuilder videos = new StringBuilder("[");
        for (int i = 0; i < entries.length; i++) {
            String[] p = entries[i].split("\\|");   // id|codecs|url
            if (i > 0) videos.append(",");
            videos.append("{\"id\":").append(p[0])
                  .append(",\"codecs\":\"").append(p[1])
                  .append("\",\"baseUrl\":\"").append(p[2]).append("\"}");
        }
        videos.append("]");
        JSONObject d = new JSONObject();
        d.put("video", new org.json.JSONArray(videos.toString()));
        return d;
    }

    static String url(JSONObject dash, int qn) throws Exception {
        return app.biliparse.BiliApi.pickStream(dash, qn).videoUrl;
    }

    public static void main(String[] args) throws Exception {
        // 1) 精确命中 + avc 优先：同档有 avc 和 hevc 时必须拿 avc
        JSONObject d1 = dash("64|hev|u_hevc", "64|avc1|u_avc");
        ok("同档 avc 优先", "u_avc".equals(url(d1, 64)));

        // 2) 精确命中但只有 hevc：也得拿到（不能因为没 avc 就失败）
        JSONObject d2 = dash("80|hev|u_hevc");
        ok("只有 hevc 时精确命中", "u_hevc".equals(url(d2, 80)));

        // 3) 请求值不存在 → 取不超过请求值的最高档（原来是 videos[0]=最低档）
        //    条目故意按从高到低排，模拟 B 站真实返回顺序
        JSONObject d3 = dash("112|avc|u112", "80|avc|u80", "64|avc|u64", "32|avc|u32");
        ok("请求 100 → 拿到 80", "u80".equals(url(d3, 100)));
        ok("请求 64 → 精确拿到 64", "u64".equals(url(d3, 64)));
        ok("请求 8 → 拿到最低档 32", "u32".equals(url(d3, 8)));

        // 4) 请求值低于全部档位 → 取高于请求值的最低档（而不是 videos[0]=112）
        JSONObject d4 = dash("112|avc|u112", "80|avc|u80");
        ok("请求 16 → 拿到 80（高于请求的最低档）", "u80".equals(url(d4, 16)));

        // 5) 回落选档时同样 avc 优先
        JSONObject d5 = dash("80|hev|u_hevc", "80|avc|u_avc", "64|avc|u64");
        ok("回落档位也 avc 优先", "u_avc".equals(url(d5, 100)));

        // 6) 只有高于请求值的档位时的 avc 优先
        JSONObject d6 = dash("80|hev|u_hevc", "80|avc|u_avc");
        ok("向上取档也 avc 优先", "u_avc".equals(url(d6, 16)));

        // 7) 空 video 数组 → 抛异常而不是 NPE
        JSONObject empty = new JSONObject("{\"video\":[]}");
        boolean threw = false;
        try { app.biliparse.BiliApi.pickStream(empty, 80); }
        catch (Exception e) { threw = true; }
        ok("空 video 抛异常", threw);

        // 8) dash 为 null → 抛异常
        threw = false;
        try { app.biliparse.BiliApi.pickStream(null, 80); }
        catch (Exception e) { threw = true; }
        ok("dash=null 抛异常", threw);

        // 9) 有 audio 时取带宽最高的一路
        JSONObject d9 = dash("64|avc|u64");
        d9.put("audio", new org.json.JSONArray("["
                + "{\"id\":30232,\"bandwidth\":67000,\"baseUrl\":\"a_low\"},"
                + "{\"id\":30280,\"bandwidth\":320000,\"baseUrl\":\"a_high\"}]"));
        ok("audio 取带宽最高", "a_high".equals(app.biliparse.BiliApi.pickStream(d9, 64).audioUrl));

        // 10) 没有 audio（老视频 durl 场景之外的纯视频轨）→ audioUrl 为空
        JSONObject d10 = dash("64|avc|u64");
        ok("无 audio 时 audioUrl 空",
                app.biliparse.BiliApi.pickStream(d10, 64).audioUrl == null
                        || app.biliparse.BiliApi.pickStream(d10, 64).audioUrl.isEmpty());

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
