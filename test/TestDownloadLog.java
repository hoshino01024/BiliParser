import app.biliparse.DownloadLog;

import java.util.List;

/**
 * 下载记录的回归测试。
 *
 * 背景：用户要求「下完在状态栏显示下载完成数量」并且要能在软件里看到。
 * 通知栏的提示会被清掉，所以记录要落盘持久化。
 */
public class TestDownloadLog {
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

    public static void main(String[] args) {
        // 空
        eq("空记录解析", DownloadLog.parse("[]").size(), 0);
        eq("空记录总数", DownloadLog.totalCount("[]"), 0);
        eq("null 不炸", DownloadLog.parse(null).size(), 0);
        eq("坏 JSON 不炸", DownloadLog.parse("{不是 json").size(), 0);

        // 加一条
        String j = DownloadLog.add("[]", "测试视频", 1, 1000L);
        List<DownloadLog.Item> items = DownloadLog.parse(j);
        eq("加一条后 1 条", items.size(), 1);
        eq("标题", items.get(0).title, "测试视频");
        eq("数量", items.get(0).count, 1);
        eq("时间", items.get(0).at, 1000L);
        eq("总数", DownloadLog.totalCount(j), 1);

        // 再加一条不同的：最新的在前
        j = DownloadLog.add(j, "第二个视频", 3, 2000L);
        items = DownloadLog.parse(j);
        eq("两条", items.size(), 2);
        eq("最新的在前", items.get(0).title, "第二个视频");
        eq("总数累加", DownloadLog.totalCount(j), 4);

        // 同标题重复下载：合并计数而不是加一条
        j = DownloadLog.add(j, "第二个视频", 2, 3000L);
        items = DownloadLog.parse(j);
        eq("同标题合并后仍 2 条", items.size(), 2);
        eq("同标题计数累加", items.get(0).count, 5);
        eq("合并后总数", DownloadLog.totalCount(j), 6);

        // 空标题也要能记
        j = DownloadLog.add(j, "", 1, 4000L);
        items = DownloadLog.parse(j);
        eq("空标题也能加", items.size(), 3);
        eq("空标题存成空串", items.get(0).title, "");

        // 超过上限时丢最旧的
        String big = "[]";
        for (int i = 0; i < DownloadLog.MAX + 5; i++) {
            big = DownloadLog.add(big, "作品" + i, 1, i);
        }
        eq("超过上限后截断", DownloadLog.parse(big).size(), DownloadLog.MAX);
        eq("保留的是最新的", DownloadLog.parse(big).get(0).title,
                "作品" + (DownloadLog.MAX + 4));

        // 序列化回来能再解析（往返一致）
        String round = DownloadLog.toJson(DownloadLog.parse(j));
        eq("往返一致", DownloadLog.parse(round).size(), DownloadLog.parse(j).size());
        eq("往返后总数一致", DownloadLog.totalCount(round), DownloadLog.totalCount(j));

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
