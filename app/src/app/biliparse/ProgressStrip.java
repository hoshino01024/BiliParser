package app.biliparse;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 圆角进度条：圆头轨道 + 强调色填充，进度用短动画平滑过去，避免数字跳变。 */
public class ProgressStrip extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final int trackColor;
    private int fillColor;
    private final float radius;

    private float shown = 0f;   // 当前绘制的 0..100
    private float target = 0f;
    private ValueAnimator anim;

    public ProgressStrip(Context c, int trackColor, int fillColor) {
        super(c);
        this.trackColor = trackColor;
        this.fillColor = fillColor;
        this.radius = dp(5);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setProgress(float p) {
        float next = Math.max(0f, Math.min(100f, p));
        target = next;
        if (next <= shown) {           // 归零/回退时直接就位，不要倒着动画
            if (anim != null) anim.cancel();
            shown = next;
            invalidate();
            return;
        }
        if (anim != null) anim.cancel();
        anim = ValueAnimator.ofFloat(shown, target);
        anim.setDuration(260);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            shown = (Float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    /** 动态取色：封面主色覆盖进度条填充色。 */
    public void setFillColor(int color) {
        this.fillColor = color;
        invalidate();
    }

    public void reset() {
        if (anim != null) anim.cancel();
        shown = 0f;
        target = 0f;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (anim != null) anim.cancel();
        shown = 0f;
        target = 0f;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float rr = Math.min(radius, h / 2f);
        if (w <= 0 || h <= 0) return;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(trackColor);
        rect.set(0, 0, w, h);
        canvas.drawRoundRect(rect, rr, rr, paint);

        float fw = w * shown / 100f;
        if (fw > 0.5f) {
            rect.set(0, 0, Math.max(fw, h), h);   // 极小时也露出一个圆头
            paint.setColor(fillColor);
            canvas.drawRoundRect(rect, rr, rr, paint);
        }
    }
}
