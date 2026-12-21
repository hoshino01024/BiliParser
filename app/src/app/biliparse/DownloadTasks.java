package app.biliparse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 下载任务表：记录同时在跑的几个下载任务，并保留刚完成的任务结果。
 *
 * 为什么不用一个 volatile boolean：
 * 一次「保存全部」可能同时起多个任务（混合媒体 = 视频 + 图片）。
 * 用单个 boolean 时，第一个任务结束就置 false → 软件内进度条提前消失，
 * 剩下的任务还在下，但界面看起来像「已完成」。用户会以为没下完或者卡住了。
 *
 * 这里用「任务表 + 聚合 + 完成记录」：
 * - 还有任务在跑 → isRunning() 为 true，界面继续显示进度
 * - 进度取所有任务的平均值
 * - 阶段/细节取第一个未完成任务的
 * - 完成后不清空，而是挪进 recent[]，界面上继续显示「已保存 N 个」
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
        /** 这个任务最终保存了多少个文件（视频算 1，图片算张数）。 */
        public volatile int savedCount;
        /** 任务标题（作品名）。 */
        public volatile String title = "";
        /** 失败原因（空 = 没失败）。 */
        public volatile String error = "";
        /** 这个任务属于哪一轮（add 时定死，remove 时不能取当时的 currentRound）。 */
        public volatile long round;
    }

    /** 已完成任务的记录：下完后界面上还能看到「已保存 N 个」。 */
    public static final class Done {
        public final String title;
        public final int savedCount;
        public final long at;
        /** 属于哪一轮下载（用于区分「本轮」和「历史」）。 */
        public final long round;
        /** 失败原因（空 = 成功）。 */
        public final String error;

        Done(String title, int savedCount, long at, long round, String error) {
            this.title = title == null ? "" : title;
            this.savedCount = savedCount;
            this.at = at;
            this.round = round;
            this.error = error == null ? "" : error;
        }
    }

    /** 完成记录最多留几条（多了界面会很长）。 */
    private static final int MAX_DONE = 20;

    private final Map<Long, State> tasks = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong(1);
    /** 最近完成的任务（倒序：最新在前）。 */
    private final List<Done> recent = new ArrayList<>();
    /** 当前轮次：每次用户发起一批下载 +1。 */
    private volatile long currentRound = 0;

    /**
     * 登记一个新任务并返回它的 id。
     * 必须在主线程（或任何线程）同步调用完再返回 —— 界面随时可能来问「有没有任务在跑」，
     * 如果登记放到后台线程，会有一个窗口期看到「没有任务」→ 进度条闪一下就没。
     */
    public long add(String title) {
        long id = seq.getAndIncrement();
        State s = new State();
        s.title = title == null ? "" : title;
        // 轮次在 add 时定死：用户可能在上一轮还没下完时又发起新一轮，
        // 旧任务结束时不能算到新一轮头上。
        s.round = currentRound;
        tasks.put(id, s);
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

    /** 记录这个任务保存了多少个文件。 */
    public void setSavedCount(long id, int count) {
        State t = tasks.get(id);
        if (t == null) return;
        t.savedCount = count;
    }

    /** 记录这个任务失败了（原因非空）。 */
    public void setError(long id, String error) {
        State t = tasks.get(id);
        if (t == null) return;
        t.error = error == null ? "" : error;
    }

    /** 本轮是否有失败的任务，以及第一个失败原因。 */
    public String roundError() {
        for (State t : tasks.values()) {
            if (t.round == currentRound && t.error != null && !t.error.isEmpty()) return t.error;
        }
        synchronized (recent) {
            for (Done d : recent) {
                if (d.round == currentRound && d.error != null && !d.error.isEmpty()) {
                    return d.error;
                }
            }
        }
        return "";
    }

    /**
     * 本轮是否已经有任务跑完了（不管成功还是失败）。
     * 用途：任务「秒失败」时轮询可能一次都没赶上看到它在跑，
     * 靠这个方法才能知道「其实已经结束了」，而不是一直等下去。
     */
    public boolean roundHasResult() {
        synchronized (recent) {
            for (Done d : recent) {
                if (d.round == currentRound) return true;
            }
        }
        return false;
    }

    /** 某个任务保存了多少个文件（任务已移除时返回 0）。 */
    public int savedCount(long id) {
        State t = tasks.get(id);
        return t == null ? 0 : t.savedCount;
    }

    /**
     * 任务结束：从进行中的表里摘掉，挪进完成记录。
     * 挪过去而不是直接丢掉：用户要求「下完还能看到已保存几个」。
     */
    public void remove(long id) {
        State t = tasks.get(id);
        if (t == null) return;
        // 先加 recent 再从 tasks 摘掉：反过来会出现一个窗口期，
        // 该任务的计数在两张表里都不在 → 主线程读 roundSaved() 会少算 1。
        synchronized (recent) {
            // 用任务自己的 round（add 时定死），不能用 currentRound ——
            // 用户可能在它下载期间又开了新一轮，那时 currentRound 已经变了。
            recent.add(0, new Done(t.title, t.savedCount, System.currentTimeMillis(),
                    t.round, t.error));
            while (recent.size() > MAX_DONE) recent.remove(recent.size() - 1);
        }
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

    /**
     * 本轮（这一批）总共保存了多少个文件。
     *
     * 重要：只算「本轮」，不算历史累计。
     * 之前这里把 recent 里所有历史完成记录都算进来，结果第二轮下载失败时
     * 界面照样显示「下载完成 · 已保存 N 个」（N 是上一轮的数字）——
     * 失败被伪装成了成功。
     */
    public int roundSaved() {
        int sum = 0;
        // 进行中的任务也要按轮次过滤：上一轮的旧任务可能还在跑，不能算进本轮
        for (State t : tasks.values()) {
            if (t.round == currentRound) sum += t.savedCount;
        }
        synchronized (recent) {
            for (Done d : recent) {
                if (d.round == currentRound) sum += d.savedCount;
            }
        }
        return sum;
    }

    /**
     * 累计保存了多少个文件（进程生命周期内，本轮 + 历史）。
     * 只用于「总览」类展示，不用于「本轮完成」判定。
     */
    public int totalSaved() {
        int sum = 0;
        for (State t : tasks.values()) sum += t.savedCount;
        synchronized (recent) {
            for (Done d : recent) sum += d.savedCount;
        }
        return sum;
    }

    /** 当前轮次号。 */
    public long currentRound() {
        return currentRound;
    }

    /**
     * 开新一轮下载：把「本轮计数」归零。
     * 用户点一次「下载」= 一轮（可能包含视频 + 图片多个任务）。
     *
     * 注意不要在这里删 recent 里的历史 —— recent 是「最近完成的任务」列表，
     * 记录页要用；「本轮」和「历史」靠 round 字段区分（roundSaved 只算本轮）。
     */
    public long newRound() {
        currentRound++;
        return currentRound;
    }

    /** 最近完成的任务（最新在前）。 */
    public List<Done> recentDone() {
        synchronized (recent) {
            return new ArrayList<>(recent);
        }
    }

    /** 清空完成记录（用户手动清空时用）。 */
    public void clearRecent() {
        synchronized (recent) {
            recent.clear();
        }
    }

    /** 全部任务 id（测试用）。 */
    public List<Long> ids() {
        return new ArrayList<>(tasks.keySet());
    }

    public DownloadTasks() {
    }
}
