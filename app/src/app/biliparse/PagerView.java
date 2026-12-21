package app.biliparse;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * 横向分页容器：左右拖动翻页。
 *
 * 为什么自己写：项目零依赖、不用 Gradle，系统 framework 里没有 ViewPager
 * （androidx 的要引依赖），所以手写一个够用的。
 *
 * 职责划分（重要）：
 * 容器**不抢触摸事件** —— 每一页自己识别手势（图片页要双指缩放、视频页要自己拖），
 * 识别出横向拖动后调 {@link Page#onDrag(float)} 把位移交给容器。
 * 这样图片的缩放和翻页不会互相打架。
 *
 * 行为：
 * - 拖动：内容跟着手指走（1:1），到头有阻尼
 * - 松手：位移过半或速度够快 → 翻页，否则回弹
 */
public class PagerView extends FrameLayout {

    /** 页面要实现的接口：把手势结果交给容器。 */
    public interface Page {
        /** 横向拖动，dx 为本次位移（向右为正）。 */
        void onDrag(float dx);

        /** 松手，vx 为横向速度（像素/秒，向右为正）。 */
        void onRelease(float vx);
    }

    public interface OnPageChanged {
        void onPageChanged(int index);
    }

    /** 内容容器：横向排列所有页面。 */
    private LinearLayout content;
    /** 页面宽度（= 容器宽）。 */
    private int pageWidth;
    /** 当前页。 */
    private int index;
    /** 当前偏移（像素，正数 = 内容左移，露出下一页）。 */
    private float offset;

    private OnPageChanged listener;
    private int count;
    /** 是否正在拖动（用于忽略过期的松手事件）。 */
    private boolean dragging;

    public PagerView(Context c) {
        super(c);
        content = new LinearLayout(c);
        content.setOrientation(LinearLayout.HORIZONTAL);
        // 宽度由页面数决定（见 onSizeChanged），不能是 MATCH_PARENT ——
        // 那样 LinearLayout 会被父容器宽度限制，N 页挤在一屏里。
        addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public PagerView(Context c, AttributeSet a) {
        this(c);
    }

    public void setOnPageChanged(OnPageChanged l) {
        listener = l;
    }

    public int getIndex() {
        return index;
    }

    public int getCount() {
        return count;
    }

    /** 加一页。页面会拿到容器引用，通过 Page 接口回调手势。 */
    public void addPage(View v) {
        content.addView(v, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        count++;
        // 页数变了：content 宽度要跟着变（页宽 × 页数）
        if (pageWidth > 0) {
            for (int i = 0; i < content.getChildCount(); i++) {
                View c = content.getChildAt(i);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.getLayoutParams();
                lp.width = pageWidth;
                c.setLayoutParams(lp);
            }
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) content.getLayoutParams();
            clp.width = count * pageWidth;
            content.setLayoutParams(clp);
        }
    }

    /** 跳到指定页（无动画）。 */
    public void setIndex(int i) {
        index = Math.max(0, Math.min(count - 1, i));
        offset = 0f;
        applyOffset();
    }

    private void applyOffset() {
        content.setTranslationX(-offset);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        pageWidth = w;
        // 旋转屏幕：页宽变了，offset 必须按新页宽重算。
        // 否则 offset 还是旧像素值（旧宽 × index），显示的是别的页，位置文字也对不上。
        offset = index * (float) w;
        // 每页宽度 = 容器宽，content 总宽 = 页数 × 页宽
        for (int i = 0; i < content.getChildCount(); i++) {
            View c = content.getChildAt(i);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.getLayoutParams();
            lp.width = w;
            c.setLayoutParams(lp);
        }
        FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) content.getLayoutParams();
        clp.width = count * w;
        content.setLayoutParams(clp);
        applyOffset();
    }

    /**
 * 翻页判定（纯逻辑，抽出来便于离线单测）。
 *
 * @param index    当前页
 * @param count    总页数
 * @param offset   内容左移量（第 index 页对应 index * pageWidth）
 * @param pageWidth 页宽
 * @param vx       松手时的横向速度（向右为正）
 * @return 目标页
 */
    public static int targetFor(int index, int count, float offset, int pageWidth, float vx) {
        if (count <= 1) return 0;
        float dx = offset - index * (float) pageWidth;   // 相对当前页的位移
        int target = index;
        // 甩动优先：速度够大就翻一页（哪怕没到一半）
        if (Math.abs(vx) > 400) {
            target = vx < 0 ? index + 1 : index - 1;
        } else if (Math.abs(dx) > pageWidth * 0.28f) {
            target = dx > 0 ? index + 1 : index - 1;
        }
        return Math.max(0, Math.min(count - 1, target));
    }

    /**
     * 到头阻尼：内容只能被拉出 1/4 屏。
     * @param next 想移动到的偏移
     * @param max  最大偏移（(count-1) * pageWidth）
     */
    public static float applyDamping(float next, float max) {
        if (next < 0) return next * 0.25f;
        if (next > max) return max + (next - max) * 0.25f;
        return next;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // 销毁瞬间若正在翻页动画，Runnable 会继续跑完并持有 listener→Activity
        cancelAnimations();
    }

    /** 取消正在跑的翻页动画（Activity.onDestroy 也可调用）。 */
    public void cancelAnimations() {
        if (snapAnim != null) {
            removeCallbacks(snapAnim);
            snapAnim = null;
        }
    }

    /** 横向拖动（由页面调用）。 */
    public void onDrag(float dx) {
        if (count <= 1) return;
        dragging = true;
        // 用户接管了：停掉正在跑的翻页动画，否则内容会被动画继续拉动。
        if (snapAnim != null) {
            removeCallbacks(snapAnim);
            snapAnim = null;
        }
        float max = (count - 1) * (float) pageWidth;
        offset = applyDamping(offset - dx, max);
        applyOffset();
    }

    /** 松手（由页面调用）。vx 为横向速度，向右为正。 */
    public void onRelease(float vx) {
        if (count <= 1) return;
        dragging = false;
        snapTo(targetFor(index, count, offset, pageWidth, vx));
    }

    /** 取消拖动（页面收到 CANCEL 时调用）。 */
    public void onCancel() {
        dragging = false;
        snapTo(index);
    }

    public boolean isDragging() {
        return dragging;
    }

    /** 弹到目标页（带一个短动画）。 */
    public void snapTo(final int target) {
        final int t = Math.max(0, Math.min(count - 1, target));
        final float from = offset;
        final float to = t * (float) pageWidth;
        final int fromIndex = index;
        index = t;
        if (listener != null && t != fromIndex) listener.onPageChanged(t);
        if (from == to) {
            applyOffset();
            return;
        }
        // 先停掉上一个动画：不然快速连续滑动时两个动画会同时改 offset，页面会抖。
        removeCallbacks(snapAnim);
        final long start = android.os.SystemClock.uptimeMillis();
        post(snapAnim = new Runnable() {
            @Override
            public void run() {
                long now = android.os.SystemClock.uptimeMillis();
                float p = Math.min(1f, (now - start) / 220f);
                float e = 1f - (1f - p) * (1f - p);   // ease out
                offset = from + (to - from) * e;
                applyOffset();
                if (p < 1f) postDelayed(this, 16);
            }
        });
    }

    /** 当前正在跑的翻页动画（同一时间只允许一个）。 */
    private Runnable snapAnim;
}
