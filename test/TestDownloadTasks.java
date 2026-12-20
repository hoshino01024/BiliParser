import app.biliparse.DownloadTasks;

/**
 * 下载任务表的回归测试。
 *
 * 背景：软件内下载进度以前靠一个 volatile boolean 驱动。
 * 两个问题：
 * 1. boolean 在工作线程里才置 true，界面轮询可能先看到 false → 进度条闪一下就没
 * 2. 一次保存起多个任务时（混合媒体 = 视频 + 图片），
 *    第一个任务结束就置 false → 进度条提前消失，剩下的任务还在下
 *
 * 这里用任务表 + 聚合修掉两个问题。
 */
public class TestDownloadTasks {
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
        DownloadTasks t = new DownloadTasks();

        // 空表
        ok("空表不算在跑", !t.isRunning());
        eq("空表进度 0", t.pct(), 0);

        // 登记一个任务后立刻就有状态（无竞态窗口）
        long a = t.add();
        ok("登记后立刻算在跑", t.isRunning());
        eq("登记后进度 0", t.pct(), 0);
        eq("登记后阶段是准备中", t.stage(), "准备中…");

        t.update(a, 40, "下载视频流", "1.2 MB");
        eq("单任务进度", t.pct(), 40);
        eq("单任务阶段", t.stage(), "下载视频流");
        eq("单任务细节", t.detail(), "1.2 MB");

        // 第二个任务（混合媒体：视频 + 图片）
        long b = t.add();
        ok("两个任务都在跑", t.isRunning());
        eq("任务数 2", t.count(), 2);
        t.update(b, 0, "保存图片 1/1", "");

        // 聚合进度取平均
        eq("聚合进度取平均", t.pct(), 20);

        // 第一个任务结束 —— 关键回归点：第二个还在跑，isRunning 必须仍为 true
        t.remove(a);
        ok("一个结束后仍在跑（回归点）", t.isRunning());
        eq("剩余一个任务", t.count(), 1);
        eq("剩余任务进度", t.pct(), 0);
        eq("剩余任务阶段", t.stage(), "保存图片 1/1");

        // 第二个任务也结束
        t.remove(b);
        ok("全部结束后不算在跑", !t.isRunning());
        eq("全部结束后任务数 0", t.count(), 0);
        eq("全部结束后进度 0", t.pct(), 0);

        // 已完成的任务按 100 计入平均
        DownloadTasks t2 = new DownloadTasks();
        long c = t2.add();
        long d = t2.add();
        t2.update(c, 100, "完成", "");
        t2.update(d, 50, "下载中", "");
        eq("完成的任务按 100 计入", t2.pct(), 75);
        eq("阶段取未完成的那个", t2.stage(), "下载中");

        // 更新一个已被移除的任务不应炸
        t2.update(c, 10, "x", "y");
        ok("更新已移除任务不炸", true);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
