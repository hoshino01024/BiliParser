import app.biliparse.PagerView;

/**
 * 横向分页的翻页判定与阻尼。
 *
 * 抽成静态方法是为了能离线单测 —— 这段数学最容易写错：
 * offset 是「内容左移量」，第 index 页对应 index * pageWidth，
 * 相对位移 = offset - index * pageWidth，符号搞反就会往回翻。
 */
public class TestPagerMath {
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

    /** 浮点比较（单测里 eq 用 equals 比不出 500.0 和 500）。 */
    static void feq(String label, float got, float want) {
        if (Math.abs(got - want) < 0.5f) { pass++; System.out.println("ok   " + label); }
        else { fail++; System.out.println("FAIL " + label + " got=" + got + " want=" + want); }
    }

    static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.5f;
    }

    public static void main(String[] args) {
        final int W = 1080;   // 页宽
        final int N = 4;     // 4 页

        // ---- 往左滑（内容左移，offset 变大）→ 下一页 ----
        // 当前第 0 页，拖了 400px（超过 28% = 302）
        eq("左拖过半 → 第 1 页",
                PagerView.targetFor(0, N, 400, W, 0), 1);
        // 当前第 2 页，往左拖 → 第 3 页
        eq("第 2 页左拖 → 第 3 页",
                PagerView.targetFor(2, N, 2 * W + 400, W, 0), 3);

        // ---- 往右滑（offset 变小）→ 上一页 ----
        eq("右拖过半 → 上一页",
                PagerView.targetFor(1, N, 1 * W - 400, W, 0), 0);

        // ---- 没拖够 → 留在当前页 ----
        eq("小幅拖动留在当前页",
                PagerView.targetFor(1, N, 1 * W + 100, W, 0), 1);

        // ---- 甩动优先：速度够大就翻，哪怕没到一半 ----
        eq("快速左甩 → 下一页（没到一半）",
                PagerView.targetFor(0, N, 50, W, -800), 1);
        eq("快速右甩 → 上一页",
                PagerView.targetFor(2, N, 2 * W - 50, W, 800), 1);
        // 速度小则看位移
        eq("慢速不甩 → 看位移",
                PagerView.targetFor(0, N, 50, W, -100), 0);

        // ---- 到头不能翻出去 ----
        eq("第 0 页右甩也不越界",
                PagerView.targetFor(0, N, -100, W, 800), 0);
        eq("最后一页左甩也不越界",
                PagerView.targetFor(N - 1, N, (N - 1) * W + 100, W, -800), N - 1);

        // ---- 只有一页时不动 ----
        eq("单页不动", PagerView.targetFor(0, 1, 500, W, -900), 0);

        // ---- 阻尼 ----
        feq("往左拖到底（正常范围）不阻尼",
                PagerView.applyDamping(500, 3 * W), 500);
        feq("往右超出起点 → 阻尼到 1/4",
                PagerView.applyDamping(-400, 3 * W), -100);
        feq("往左超出终点 → 阻尼",
                PagerView.applyDamping(3 * W + 400, 3 * W), 3 * W + 100);
        feq("正好在边界不阻尼",
                PagerView.applyDamping(0, 3 * W), 0);
        feq("正好在最大边界不阻尼",
                PagerView.applyDamping(3 * W, 3 * W), 3 * W);

        // ---- 拖动累积：从 0 页往左拖（手指 dx 为负 → offset 变大） ----
        float offset = 0;
        offset = PagerView.applyDamping(offset - (-100), 3 * W);   // 手指左移 100
        feq("左拖后 offset 变大（内容左移）", offset, 100);
        offset = PagerView.applyDamping(offset - (-100), 3 * W);   // 再左移 100
        feq("继续左拖 offset 累积", offset, 200);
        offset = PagerView.applyDamping(offset - 100, 3 * W);      // 手指右移 100
        feq("右拖回来 offset 减小", offset, 100);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
