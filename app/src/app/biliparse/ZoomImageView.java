package app.biliparse;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.widget.ImageView;

/**
 * 可双指缩放 / 双击放大的图片视图。
 *
 * 从 GalleryActivity 抽出来给「统一预览页」共用。
 * 手势分工：
 * - 双指捏合 → 缩放（以手指为中心缩放，保证该点画面不动）
 * - 双击 → 在 1x / 2.5x 之间切换
 * - 放大后拖动 → 平移画面
 * - 未放大时横向拖动 → 交给外层翻页（通过 onSwipe 回调）
 */
    public class ZoomImageView extends ImageView {

        public interface Listener {
            void onTap();

            /**
             * 未放大时的横向拖动 —— 交给外层分页容器处理。
             * dx 为本次位移（向右为正）。
             */
            void onDrag(float dx);

            /** 松手，vx 为横向速度（像素/秒，向右为正）。 */
            void onRelease(float vx);

            /** 手势被系统打断（来电/通知栏）：让外层回弹，别卡在半页。 */
            default void onCancel() {
                onRelease(0f);
            }
        }

        private final Matrix matrix = new Matrix();
        private final ScaleGestureDetector scaler;
        private final Handler handler = new Handler(Looper.getMainLooper());

        public Listener listener;

        private float baseScale = 1f;
        private float zoom = 1f;
        private float tx = 0f;
        private float ty = 0f;

        private float downX, downY, lastX, lastY, totalDx, totalDy;
        private boolean dragging;
        private boolean scaling;
        private boolean moved;
        /** 是否已经把拖动交给了外层分页容器（松手时必须让它回弹）。 */
        private boolean draggedOut;
        /** 速度追踪：用来判断松手时是甩动还是缓慢拖动。 */
        private VelocityTracker velocity;
        private long lastTapAt;
        private float lastTapX, lastTapY;
        private final Runnable singleTap = () -> {
            if (listener != null) listener.onTap();
        };

        public ZoomImageView(Context c) {
            super(c);
            setScaleType(ScaleType.MATRIX);
            scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    scaling = true;
                    float f = d.getScaleFactor();
                    applyZoomAbout(zoom * f, d.getFocusX(), d.getFocusY(), false);
                    return true;
                }
            });
        }

        public void resetZoom() {
            zoom = 1f;
            tx = 0f;
            ty = 0f;
            handler.removeCallbacks(singleTap);
            applyMatrix();
        }

        /** 清理所有 pending 回调，避免 Runnable 经 listener 持有 Activity。 */
        public void release() {
            handler.removeCallbacks(singleTap);
            if (velocity != null) {
                velocity.recycle();
                velocity = null;
            }
        }

        private float[] baseParams() {
            Drawable d = getDrawable();
            if (d == null || getWidth() == 0 || getHeight() == 0) return null;
            float iw = d.getIntrinsicWidth();
            float ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) return null;
            return new float[]{iw, ih};
        }

        private void recomputeBase() {
            float[] p = baseParams();
            if (p == null) {
                baseScale = 1f;
                return;
            }
            baseScale = Math.min(getWidth() / p[0], getHeight() / p[1]);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            recomputeBase();
            applyMatrix();
        }

        @Override
        public void setImageBitmap(Bitmap bm) {
            super.setImageBitmap(bm);
            resetZoom();
            recomputeBase();
            applyMatrix();
        }

        @Override
        public void setImageDrawable(Drawable d) {
            super.setImageDrawable(d);
        }

        private void applyMatrix() {
            Drawable d = getDrawable();
            if (d == null || getWidth() == 0 || getHeight() == 0) {
                return;
            }
            float iw = d.getIntrinsicWidth();
            float ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) {
                matrix.reset();
                setImageMatrix(matrix);
                return;
            }
            float s = baseScale * zoom;
            matrix.reset();
            matrix.setScale(s, s);
            // 关键：先按缩放后的尺寸把图摆到正中，再叠上手势位移（之前只绕视图中心缩放，
            // 结果 square / 宽图都贴在左上角，横向屏尤其明显）
            matrix.postTranslate((getWidth() - iw * s) / 2f + tx, (getHeight() - ih * s) / 2f + ty);
            setImageMatrix(matrix);
        }

        private void clampT() {
            float[] cur = scaledSize();
            if (cur == null) {
                tx = 0f;
                ty = 0f;
                return;
            }
            float maxX = Math.max(0, (cur[0] - getWidth()) / 2f);
            float maxY = Math.max(0, (cur[1] - getHeight()) / 2f);
            if (tx > maxX) tx = maxX;
            if (tx < -maxX) tx = -maxX;
            if (ty > maxY) ty = maxY;
            if (ty < -maxY) ty = -maxY;
        }

        /** 当前缩放后画面的实际宽高（像素）。 */
        private float[] scaledSize() {
            Drawable d = getDrawable();
            if (d == null) return null;
            float iw = d.getIntrinsicWidth();
            float ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) return null;
            float s = baseScale * zoom;
            return new float[]{iw * s, ih * s};
        }

        /** 以 (fx,fy) 为中心缩放：保证该点画面不动。 */
        private void applyZoomAbout(float targetZoom, float fx, float fy, boolean snap) {
            float tz = Math.max(1f, Math.min(4f, targetZoom));
            float f = tz / zoom;
            if (Math.abs(f - 1f) < 0.0001f) return;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            tx = f * tx + (1f - f) * (fx - cx);
            ty = f * ty + (1f - f) * (fy - cy);
            zoom = tz;
            clampT();
            applyMatrix();
        }

        private void toggleDoubleTap(float x, float y) {
            if (zoom > 1.05f) {
                zoom = 1f;
                tx = 0f;
                ty = 0f;
                applyMatrix();
            } else {
                applyZoomAbout(2.5f, x, y, false);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            scaler.onTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (velocity != null) velocity.recycle();
                    velocity = VelocityTracker.obtain();
                    velocity.addMovement(ev);
                    // 上一次单击的 320ms 延迟回调还没触发就开始新手势 →
                    // 取消它，否则拖动中控制栏会意外显隐。
                    handler.removeCallbacks(singleTap);
                    downX = lastX = ev.getX();
                    downY = lastY = ev.getY();
                    totalDx = totalDy = 0;
                    dragging = true;
                    scaling = false;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    scaling = true;
                    handler.removeCallbacks(singleTap);
                    return true;
                case MotionEvent.ACTION_POINTER_UP: {
                    // 手指抬起（还剩一根）：缩放结束。
                    // 必须在这里复位 scaling —— 原来只在 ACTION_DOWN 复位，
                    // 结果「先横拖 → 再双指缩放」的一次手势里 scaling 一直是 true，
                    // ACTION_UP 提前 return，收尾没交给外层 → 分页卡在半页。
                    if (ev.getPointerCount() <= 2) {
                        scaling = false;
                        // 缩放打断了拖动：外层可能停在半页，要让它回弹
                        if (draggedOut) {
                            draggedOut = false;
                            if (listener != null) listener.onRelease(0f);
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (velocity != null) velocity.addMovement(ev);
                    if (scaler.isInProgress() || scaling) return true;
                    float x = ev.getX();
                    float y = ev.getY();
                    float dx = x - lastX;
                    float dy = y - lastY;
                    lastX = x;
                    lastY = y;
                    totalDx += dx;
                    totalDy += dy;
                    if (Math.abs(totalDx) > uiDp(6) || Math.abs(totalDy) > uiDp(6)) moved = true;
                    if (zoom > 1.05f) {
                        // 放大状态：平移画面
                        tx += dx;
                        ty += dy;
                        clampT();
                        applyMatrix();
                    } else if (moved && Math.abs(totalDx) > Math.abs(totalDy)) {
                        // 未放大且横向拖动 → 交给外层翻页（内容跟着手指走）
                        if (listener != null) {
                            listener.onDrag(dx);
                            draggedOut = true;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    dragging = false;
                    if (velocity != null) {
                        velocity.addMovement(ev);
                        velocity.computeCurrentVelocity(1000);
                        float vx = velocity.getXVelocity();
                        velocity.recycle();
                        velocity = null;
                        if (scaling) {
                            // 缩放中的松手：也要把收尾交给外层，
                            // 否则分页会停在半页（内容卡在两页之间）。
                            scaling = false;
                            if (draggedOut) {
                                draggedOut = false;
                                if (listener != null) listener.onRelease(0f);
                            }
                            return true;
                        }
                        // 只要拖动已经交给了外层，松手就必须让它回弹 / 翻页。
                        // 否则「先横拖一点再转纵向拖」会让页面卡在两页之间。
                        if (draggedOut) {
                            draggedOut = false;
                            if (listener != null) listener.onRelease(vx);
                            return true;
                        }
                        if (moved && Math.abs(totalDx) > Math.abs(totalDy)
                                && Math.abs(totalDx) > uiDp(20)) {
                            // 松手：交给外层判断翻页还是回弹
                            if (listener != null) listener.onRelease(vx);
                            return true;
                        }
                    }
                    if (scaling) return true;
                    if (!moved) {
                        long now = System.currentTimeMillis();
                        float x = ev.getX();
                        float y = ev.getY();
                        boolean near = Math.abs(x - lastTapX) < uiDp(40) && Math.abs(y - lastTapY) < uiDp(40);
                        if (now - lastTapAt < 320 && near) {
                            handler.removeCallbacks(singleTap);
                            lastTapAt = 0;
                            toggleDoubleTap(x, y);
                        } else {
                            lastTapAt = now;
                            lastTapX = x;
                            lastTapY = y;
                            handler.removeCallbacks(singleTap);
                            handler.postDelayed(singleTap, 320);
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    dragging = false;
                    if (velocity != null) {
                        velocity.recycle();
                        velocity = null;
                    }
                    // 手势被系统打断：若之前把拖动交给了外层，必须让它回弹，
                    // 否则分页停在两页之间，后续点击位置全错乱。
                    if (draggedOut) {
                        draggedOut = false;
                        if (listener != null) listener.onCancel();
                    }
                    return true;
                }
            }
            return true;
        }

        private float uiDp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }
