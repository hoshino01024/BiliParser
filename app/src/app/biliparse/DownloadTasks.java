package app.biliparse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 下载任务表：记录同时在跑的几个下载任务，供界面轮询软件内进度。
 *
 * 为什么不用一个 volatile boolean：
 * 一次「保存全部」可能同时起多个任务（混合媒体 = 视频 + 图片）。
 * 用单个 boolean 时，第一个任务结束就置 false → 软件内进度条提前消失，
 * 剩下的任务还在下，但界面看起来像「已完成」。用户会以为没下完或者卡住了。
 *
 * 这里用「任务表 + 聚合」：
 * - 还有任务在跑 → isRunning() 为 true，界面继续显示进度
 * - 进度取所有任务的平均值
 * - 阶段/细节取第一个未完成任务的
 *
 * 纯 Java，无 Android 依赖，可以离线单测。
 */
public final class DownloadTasks {

    /** 单个任务的进度状态。 */
    public static final class State {
        public volatile int pct;
        public volatile String stage = "准备中…";
        public volatile String detail = "";
        public volatile boolean done;
    }

    private final Map<Long, State> tasks = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong(1);

    /**
     * 登记一个新任务并返回它的 id。
     * 必须在主线程（或任何线程）同步调用完再返回 —— 界面随时可能来问「有没有任务在跑」，
     * 如果登记放到后台线程，会有一个窗口期看到「没有任务」→ 进度条闪一下就没。
     */
    public long add() {
        long id = seq.getAndIncrement();
        tasks.put(id, new State());
        return id;
    }

    /** 更新某个任务的进度。任务已被移除时忽略。 */
    public void update(long id, int pct, String stage, String detail) {
        State t = tasks.get(id);
        if (t == null) return;
        t.pct = pct;
        t.stage = stage == null ? "" : stage;
        t.detail = detail == null ? "" : detail;
        // 进度到 100 就算完成：这样「已完成」的任务不会在 stage() 里抢到第一个位置
        if (pct >= 100) t.done = true;
    }

    /**
     * 标记任务已完成（进度记 100，但先留在表里）。
     * 为什么要留着：任务真正结束后到 remove 之间有个窗口，
     * 界面这时轮询到的是「已完成」而不是空白。
     */
    public void markDone(long id) {
        State t = tasks.get(id);
        if (t == null) return;
        t.pct = 100;
        t.done = true;
    }

    /** 任务结束：从表里摘掉。 */
    public void remove(long id) {
        tasks.remove(id);
    }

    /** 还有任务在跑吗。 */
    public boolean isRunning() {
        return !tasks.isEmpty();
    }

    /** 当前任务数。 */
    public int count() {
        return tasks.size();
    }

    /** 聚合进度：所有任务百分比的平均值（已完成的按 100 算）。 */
    public int pct() {
        int sum = 0, n = 0;
        for (State t : tasks.values()) {
            sum += t.done ? 100 : t.pct;
            n++;
        }
        return n == 0 ? 0 : sum / n;
    }

    /** 聚合阶段：第一个未完成任务的阶段。 */
    public String stage() {
        for (State t : tasks.values()) {
            if (!t.done) return t.stage;
        }
        return "准备中…";
    }

    /** 聚合细节：第一个未完成任务的细节。 */
    public String detail() {
        for (State t : tasks.values()) {
            if (!t.done) return t.detail;
        }
        return "";
    }

    /** 全部任务 id（测试用）。 */
    public List<Long> ids() {
        return new ArrayList<>(tasks.keySet());
    }

    public DownloadTasks() {
    }
}
