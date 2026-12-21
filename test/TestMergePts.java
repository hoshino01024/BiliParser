import java.util.Arrays;

/** 下载合并的时间戳回归：B站 DASH 的 B 帧让解码顺序 PTS 回退，必须映射成单调时间轴。 */
public class TestMergePts {
    static int pass, fail;

    static void ok(String name, boolean cond) {
        if (cond) { pass++; System.out.println("ok   " + name); }
        else { fail++; System.out.println("FAIL " + name); }
    }

    static void strictlyIncreasing(String name, long[] in) {
        long[] out = MonotonicPts.run(in);
        ok(name + " 长度不变", out.length == in.length);
        boolean mono = true;
        for (int i = 1; i < out.length; i++) if (out[i] < out[i - 1]) mono = false;
        ok(name + " 单调不减", mono);
        long[] a = in.clone(), b = out.clone();
        Arrays.sort(a);
        ok(name + " 保留全部原始时间点", Arrays.equals(a, b));
    }

    public static void main(String[] args) {
        // 真实 B站 DASH 流（avc1.64001F，25fps）前 8 个样本的解码顺序 PTS：
        // I(0) P(0.16) B(0.08) B(0.04) B(0.12) P(0.48) B(0.32) B(0.24)
        long[] real = {0, 2560, 1280, 640, 1920, 7680, 5120, 3840};
        long[] mapped = MonotonicPts.run(real);
        ok("真实样本首帧仍是 0", mapped[0] == 0);
        ok("真实样本末帧仍是最大 PTS", mapped[mapped.length - 1] == 7680);
        ok("真实样本按 640 步长排列", mapped[1] == 640 && mapped[2] == 1280 && mapped[3] == 1920);
        strictlyIncreasing("真实样本", real);

        // 无 B 帧：排序前后完全一致，不能引入回归
        long[] plain = {0, 40000, 80000, 120000, 160000};
        ok("无 B 帧时原样返回", Arrays.equals(plain, MonotonicPts.run(plain)));

        // 单帧 / 空轨
        strictlyIncreasing("单帧", new long[]{12345});
        strictlyIncreasing("空轨", new long[]{});

        // 重复 PTS（某些编码器的异常流）：映射后仍不减，调用方再兜底 +1 即可
        strictlyIncreasing("重复 PTS", new long[]{0, 40000, 40000, 80000});

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
