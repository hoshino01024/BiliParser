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
        long a = t.add("作品A");
        ok("登记后立刻算在跑", t.isRunning());
        eq("登记后进度 0", t.pct(), 0);
        eq("登记后阶段是准备中", t.stage(), "准备中…");

        t.update(a, 40, "下载视频流", "1.2 MB");
        eq("单任务进度", t.pct(), 40);
        eq("单任务阶段", t.stage(), "下载视频流");
        eq("单任务细节", t.detail(), "1.2 MB");

        // 第二个任务（混合媒体：视频 + 图片）
        long b = t.add("作品B");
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
        long c = t2.add("C");
        long d = t2.add("D");
        t2.update(c, 100, "完成", "");
        t2.update(d, 50, "下载中", "");
        eq("完成的任务按 100 计入", t2.pct(), 75);
        eq("阶段取未完成的那个", t2.stage(), "下载中");

        // 更新一个已被移除的任务不应炸
        t2.update(c, 10, "x", "y");
        ok("更新已移除任务不炸", true);

        // ---- 保存数量统计（用户要能看到「一共存了几个」）----
        DownloadTasks t3 = new DownloadTasks();
        long v = t3.add("视频");
        long g = t3.add("图集");
        t3.setSavedCount(v, 1);
        t3.setSavedCount(g, 0);
        eq("进行中任务已存数量", t3.totalSaved(), 1);

        t3.update(v, 100, "完成", "");
        t3.remove(v);
        eq("视频任务移除后计入已完成", t3.totalSaved(), 1);
        eq("完成记录 1 条", t3.recentDone().size(), 1);
        eq("完成记录标题", t3.recentDone().get(0).title, "视频");
        eq("完成记录数量", t3.recentDone().get(0).savedCount, 1);

        t3.update(g, 50, "保存图片 1/3", "");
        t3.setSavedCount(g, 2);
        eq("进行中 + 已完成的总数", t3.totalSaved(), 3);
        eq("完成记录仍 1 条", t3.recentDone().size(), 1);

        t3.remove(g);
        eq("全部完成后总数", t3.totalSaved(), 3);
        eq("完成记录 2 条", t3.recentDone().size(), 2);
        eq("最新的在前", t3.recentDone().get(0).title, "图集");

        // 清空完成记录
        t3.clearRecent();
        eq("清空后无完成记录", t3.recentDone().size(), 0);

        // ---- 轮次语义（回归点：失败不能显示成上一轮的成功）----
        DownloadTasks t4 = new DownloadTasks();
        long r1 = t4.newRound();
        long ok = t4.add("作品");
        t4.setSavedCount(ok, 1);
        t4.remove(ok);
        eq("第一轮成功数", t4.roundSaved(), 1);
        eq("第一轮无错误", t4.roundError(), "");
        ok("第一轮有结果", t4.roundHasResult());

        // 第二轮：任务失败
        long r2 = t4.newRound();
        ok("新一轮号递增", r2 > r1);
        long bad = t4.add("失败的作品");
        t4.setError(bad, "直链已失效");
        t4.remove(bad);
        eq("第二轮成功数是 0（不是上一轮的 1）", t4.roundSaved(), 0);
        eq("第二轮有错误信息", t4.roundError(), "直链已失效");
        ok("第二轮有结果", t4.roundHasResult());

        // 第三轮：混合（一成一败）
        t4.newRound();
        long a3 = t4.add("视频");
        t4.setSavedCount(a3, 1);
        long b3 = t4.add("图集");
        t4.setError(b3, "下载失败");
        eq("第三轮进行中成功数", t4.roundSaved(), 1);
        eq("第三轮错误", t4.roundError(), "下载失败");
        t4.remove(a3);
        t4.remove(b3);
        eq("第三轮结束后成功数", t4.roundSaved(), 1);
        eq("第三轮结束后错误仍在", t4.roundError(), "下载失败");

        // 累计数不受轮次影响
        eq("累计数含所有轮次", t4.totalSaved(), 2);

        // ---- 跨轮归属（审查回归点）----
        // 任务在上一轮 add，但用户又开新一轮后才结束：
        // 它必须算到原来的轮次，不能混进新一轮。
        DownloadTasks t5 = new DownloadTasks();
        t5.newRound();                       // 第 1 轮
        long oldTask = t5.add("旧任务");
        t5.setSavedCount(oldTask, 7);
        t5.newRound();                       // 第 2 轮开始，旧任务还没结束
        ok("新一轮进行中，旧任务仍在跑", t5.isRunning());
        t5.remove(oldTask);                  // 旧任务此时才结束
        eq("旧任务算到第 1 轮，不污染第 2 轮", t5.roundSaved(), 0);
        eq("第 2 轮无错误", t5.roundError(), "");
        // 旧任务的记录在 recent 里仍带第 1 轮的标记（累计数含它）
        eq("累计数仍含旧任务", t5.totalSaved(), 7);
        // 第 2 轮自己的任务正常计数
        long newTask = t5.add("新任务");
        t5.setSavedCount(newTask, 2);
        eq("第 2 轮自己的任务", t5.roundSaved(), 2);
        t5.remove(newTask);
        eq("第 2 轮结束后的正确数量", t5.roundSaved(), 2);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
