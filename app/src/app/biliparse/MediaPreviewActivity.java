package app.biliparse;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.VelocityTracker;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import app.biliparse.model.Stream;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 统一预览页：图片和视频混在一个列表里，左右滑动逐个看。
 *
 * 需求来源：一条推文可能同时有视频和图片。以前只能二选一
 * （主按钮是「播放视频」就看不到图，是「查看图集」就播不了视频），
 * 现在要在同一个预览里滑动看完所有内容。
 *
 * 页面顺序：视频页在最前（用户最想先看视频），图片依次往后。
 * 每页：
 * - 视频页 → 封面 + 「播放」按钮（点了进 PlayerActivity 全屏播放）
 * - 图片页 → 大图，可双指缩放 / 双击放大
 *
 * 手势：横向拖动翻页（内容跟着手指走），图片页的双指缩放优先。
 */
public class MediaPreviewActivity extends Activity {

    public static final String EXTRA_MEDIA = "media_json";
    public static final String EXTRA_TITLE = "title";

    private Ui ui;
    private PreviewMedia media;
    private PagerView pager;
    private TextView posText;
    private FrameLayout chrome;
    private boolean chromeVisible = true;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    /** 封面/缩略图缓存（按字节计上限）。 */
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(cacheKb()) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };
    /** 是否正在取 DASH 播放地址（防重复点击）。 */
    private boolean fetching = false;
    /** 每一页的加载状态，下标与 pager 页号一一对应。 */
    private final List<Page> pages = new ArrayList<>();
    /** 保存中（防重复点击）。 */
    private boolean saving = false;

    private static int cacheKb() {
        int kb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 16);
        return Math.max(2048, Math.min(kb, 24 * 1024));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        applyChrome();
        media = PreviewMedia.fromJson(getIntent().getStringExtra(EXTRA_MEDIA));
        build();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        // 清掉每页 ZoomImageView 的待触发单击回调：
        // 它持有 listener → Activity，销毁后执行会操作已销毁的 View。
        for (Page p : pages) {
            if (p.img != null) p.img.release();
            if (p.img != null) p.img.setImageDrawable(null);
        }
        pages.clear();
        if (pager != null) pager.cancelAnimations();
        cache.evictAll();
        super.onDestroy();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(Color.BLACK);
        w.setNavigationBarColor(Color.BLACK);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            w.getDecorView().setSystemUiVisibility(0);
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
        }
    }

    private void build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // intent 数据异常时（坏 JSON / 空媒体）不要建出 0 页的全黑空屏
        if (media == null || media.total() == 0) {
            TextView empty = ui.text("没有可预览的内容", 15, 0xFFFFFFFF, false);
            empty.setGravity(Gravity.CENTER);
            root.addView(empty, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            TextView close = ui.text("关闭", 14, 0xFFFFFFFF, true);
            close.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
            close.setBackground(ui.rippleBg(20));
            close.setOnClickListener(v -> finish());
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            clp.bottomMargin = ui.dp(48);
            root.addView(close, clp);
            setContentView(root);
            return;
        }

        pager = new PagerView(this);
        pager.setOnPageChanged(i -> {
            updatePos(i);
            loadPage(i);
            releaseFarPages(i);
        });
        root.addView(pager, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        chrome = buildChrome();
        root.addView(chrome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 建页
        int total = media.total();
        for (int i = 0; i < total; i++) {
            pager.addPage(media.isVideoPage(i) ? buildVideoPage() : buildImagePage(media.imageIndexOf(i)));
        }
        pager.setIndex(0);
        updatePos(0);
        loadPage(0);

        setContentView(root);
    }

    private FrameLayout buildChrome() {
        FrameLayout box = new FrameLayout(this);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(6), ui.dp(10), ui.dp(10), 0);

        TextView back = ui.text("关闭", 14, 0xFFFFFFFF, true);
        back.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        back.setBackground(ui.rippleBg(20));
        back.setOnClickListener(v -> finish());
        top.addView(back);

        posText = ui.text("1 / 1", 13, 0xFFFFFFFF, true);
        posText.setPadding(ui.dp(10), 0, 0, 0);
        top.addView(posText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView saveAll = ui.text("全部保存", 13, 0xFFFFFFFF, true);
        saveAll.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        saveAll.setBackground(ui.rippleBg(20));
        saveAll.setOnClickListener(v -> saveAll());
        top.addView(saveAll);

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.TOP;
        tlp.topMargin = ui.dp(24);
        box.addView(top, tlp);

        TextView hint = ui.text("左右滑动看全部内容 · 双击放大 · 双指缩放", 12, 0xB3FFFFFF, false);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = ui.dp(30);
        box.addView(hint, hlp);

        return box;
    }

    // ---------------- 视频页 ----------------

    private View buildVideoPage() {
        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(Color.BLACK);

        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setContentDescription("视频封面");
        page.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 中间的播放按钮
        TextView play = ui.text("▶  播放视频", 16, 0xFFFFFFFF, true);
        play.setGravity(Gravity.CENTER);
        play.setPadding(ui.dp(22), ui.dp(14), ui.dp(22), ui.dp(14));
        play.setBackground(ui.rippleBg(24));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER;
        page.addView(play, plp);
        play.setOnClickListener(v -> playVideo());

        // 底部标题
        if (!media.video.title.isEmpty()) {
            TextView t = ui.text(media.video.title, 12.5f, 0xCCFFFFFF, false);
            t.setMaxLines(2);
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.gravity = Gravity.BOTTOM;
            tlp.bottomMargin = ui.dp(60);
            tlp.leftMargin = ui.dp(16);
            tlp.rightMargin = ui.dp(16);
            page.addView(t, tlp);
        }

        // 封面：只登记，加载交给 loadPage（这里再自己起一个任务会下两次同一张图）
        final String coverUrl = media.video.cover;
        // 视频页也占 pages 里的一个位置，保证下标和 pager 的页号一一对应
        final Page vp = new Page();
        vp.url = coverUrl;
        vp.cover = cover;
        pages.add(vp);
        Bitmap c = coverUrl.isEmpty() ? null : cache.get(coverUrl);
        if (c != null) {
            cover.setImageBitmap(c);
            vp.loaded = true;
        }

        // 视频页也支持左右滑动翻页
        attachDrag(page, true);
        return page;
    }

    /**
 * 播放视频。
 * 直链为空（B 站 DASH）→ 现取一次播放地址再播。
 * 直链几小时就过期，现取现用最稳。
 */
    private void playVideo() {
        final PreviewMedia.Video v = media.video;
        if (v == null) return;
        if (v.hasUrl()) {
            launchPlayer(v.url, v.audioUrl, v.title, v.gif);
            return;
        }
        if (v.bvid.isEmpty()) {
            toast("没有可播放的地址");
            return;
        }
        if (fetching) return;
        fetching = true;
        toast("正在获取播放地址…");
        pool.execute(() -> {
            String url = "";
            String audio = "";
            try {
                JSONObject data = Engine.getPlayUrl(v.bvid, v.cid, v.qn);
                JSONObject play = data.optJSONObject("data");
                if (play == null) play = data;
                Stream st = Engine.pickStream(play.optJSONObject("dash"), v.qn);
                if (st != null) {
                    url = st.videoUrl == null ? "" : st.videoUrl;
                    audio = st.audioUrl == null ? "" : st.audioUrl;
                }
                if (url.isEmpty()) {
                    JSONArray durl = play.optJSONArray("durl");
                    if (durl != null && durl.length() > 0) {
                        JSONObject first = durl.optJSONObject(0);
                        if (first != null) url = first.optString("url", "");
                    }
                }
            } catch (Throwable ignored) {
            }
            final String fu = url, fa = audio;
            main.post(() -> {
                fetching = false;
                if (isFinishing() || isDestroyed()) return;
                if (fu.isEmpty()) {
                    toast("没拿到播放地址（可能是付费/地区限制）");
                    return;
                }
                launchPlayer(fu, fa, v.title, v.gif);
            });
        });
    }

    private void launchPlayer(String url, String audio, String title, boolean loop) {
        try {
            Intent it = new Intent(this, PlayerActivity.class);
            it.putExtra(PlayerActivity.EXTRA_VIDEO, url);
            it.putExtra(PlayerActivity.EXTRA_AUDIO, audio);
            it.putExtra(PlayerActivity.EXTRA_TITLE, title);
            it.putExtra(PlayerActivity.EXTRA_LOOP, loop);
            startActivity(it);
        } catch (Throwable ignored) {
        }
    }

    private void toast(String s) {
        try {
            android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 图片页 ----------------

    private View buildImagePage(final int imageIdx) {
        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(Color.BLACK);

        final ZoomImageView img = new ZoomImageView(this);
        img.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        img.listener = new ZoomImageView.Listener() {
            @Override
            public void onTap() {
                chromeVisible = !chromeVisible;
                chrome.setVisibility(chromeVisible ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onDrag(float dx) {
                pager.onDrag(dx);
            }

            @Override
            public void onRelease(float vx) {
                pager.onRelease(vx);
            }
        };
        page.addView(img);

        final TextView busy = ui.text("加载中…", 13, 0xCCFFFFFF, false);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        page.addView(busy, blp);

        // 懒加载：翻到这一页才下载。
        // 不做「全局代次」判断 —— 那会让视频页封面和图片页互相作废
        // （封面一加载就把图片页的代次顶掉，图片永远显示「加载中…」）。
        final String url = media.images.get(imageIdx);
        final Page page0 = new Page();
        page0.img = img;
        page0.busy = busy;
        page0.url = url;
        page0.loaded = false;
        pages.add(page0);

        Bitmap cached = cache.get(url);
        if (cached != null) {
            img.setImageBitmap(cached);
            busy.setVisibility(View.GONE);
            page0.loaded = true;
        }
        return page;
    }

    /** 一页的加载状态。 */
    private static final class Page {
        /** 图片页的图片控件；视频页为 null。 */
        ZoomImageView img;
        /** 「加载中」提示；视频页为 null。 */
        TextView busy;
        /** 视频页的封面控件；图片页为 null。 */
        ImageView cover;
        String url;
        boolean loaded;
        boolean loading;
    }

    /**
 * 释放离当前页太远的图片。
 *
 * 不释放的话，看过的每一页都常驻一张全尺寸位图
 * （10 张 1080 级图 ≈ 60MB），低配机会 OOM。
 * 缓存里还有一份，但 ImageView 的 drawable 是另一份强引用，
 * 只清 LruCache 不够 —— 必须把 View 上的 drawable 也摘掉。
 */
    private void releaseFarPages(int current) {
        for (int i = 0; i < pages.size(); i++) {
            if (Math.abs(i - current) <= 1) continue;   // 当前页和相邻页留着
            Page p = pages.get(i);
            if (p.img == null) continue;
            p.img.setImageDrawable(null);
            p.loaded = false;
            p.loading = false;
            if (p.busy != null) {
                p.busy.setText("加载中…");
                p.busy.setVisibility(View.VISIBLE);
            }
        }
    }

    /** 加载指定页（及其下一页预取）。下标与 pager 页号一一对应。 */
    private void loadPage(int pageIdx) {
        if (pageIdx < 0 || pageIdx >= pages.size()) return;
        Page cur = pages.get(pageIdx);
        if (cur.img != null) {
            loadOne(cur);
        } else if (cur.cover != null && !cur.loaded && !cur.loading && cur.url != null && !cur.url.isEmpty()) {
            // 视频页：加载封面
            cur.loading = true;
            final String u = cur.url;
            final ImageView cv = cur.cover;
            pool.execute(() -> {
                final Bitmap bm = ImgLoader.decode(u, 1080);
                main.post(() -> {
                    cur.loading = false;
                    if (isFinishing() || isDestroyed()) return;
                    if (bm != null) {
                        cache.put(u, bm);
                        cur.loaded = true;
                        cv.setImageBitmap(bm);
                    }
                });
            });
        }
        // 预取下一页，翻过去更顺
        if (pageIdx + 1 < pages.size()) {
            final Page next = pages.get(pageIdx + 1);
            if (next.img != null && !next.loaded && !next.loading) {
                next.loading = true;
                final String u = next.url;
                // 和 loadOne 用同一个目标分辨率，否则预取的图和正式加载的尺寸不一样
                final int target = Math.max(1080, getResources().getDisplayMetrics().widthPixels);
                pool.execute(() -> {
                    final Bitmap bm = ImgLoader.decode(u, target);
                    main.post(() -> {
                        // LruCache 非线程安全：put 必须回到主线程
                        if (bm != null) cache.put(u, bm);
                        next.loading = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (bm != null && !next.loaded) {
                            next.loaded = true;
                            next.img.setImageBitmap(bm);
                            next.busy.setVisibility(View.GONE);
                        }
                    });
                });
            }
        }
    }

    /** 加载一页的图片。 */
    private void loadOne(final Page p) {
        if (p == null || p.loaded || p.loading || p.url == null || p.url.isEmpty()) return;
        // 先看缓存：预取时已经把图下好放进缓存了，
        // 不查的话翻到这一页会再下一遍同一张图。
        Bitmap hit = cache.get(p.url);
        if (hit != null) {
            p.loaded = true;
            p.img.setImageBitmap(hit);
            p.busy.setVisibility(View.GONE);
            return;
        }
        p.loading = true;
        pool.execute(() -> {
            final int target = Math.max(1080, getResources().getDisplayMetrics().widthPixels);
            final Bitmap bm = ImgLoader.decode(p.url, target);
            main.post(() -> {
                p.loading = false;
                if (isFinishing() || isDestroyed()) return;
                if (bm != null) {
                    cache.put(p.url, bm);
                    p.loaded = true;
                    p.img.setImageBitmap(bm);
                    p.busy.setVisibility(View.GONE);
                } else {
                    p.busy.setText("加载失败");
                }
            });
        });
    }

    // ---------------- 拖动（视频页没有缩放，自己识别手势） ----------------

    /** 给没有缩放需求的页面（视频页）接上横向拖动。 */
    private void attachDrag(final View page, final boolean interceptChildren) {
        page.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY, lastX;
            boolean moved;
            VelocityTracker velocity;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (velocity != null) velocity.recycle();
                        velocity = VelocityTracker.obtain();
                        velocity.addMovement(ev);
                        downX = lastX = ev.getX();
                        downY = ev.getY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (velocity != null) velocity.addMovement(ev);
                        float x = ev.getX();
                        float dx = x - lastX;
                        lastX = x;
                        if (!moved && Math.abs(x - downX) > ui.dp(8)
                                && Math.abs(x - downX) > Math.abs(ev.getY() - downY)) {
                            moved = true;
                        }
                        if (moved) pager.onDrag(dx);
                        return true;
                    }
                    case MotionEvent.ACTION_UP: {
                        if (velocity != null) {
                            velocity.addMovement(ev);
                            velocity.computeCurrentVelocity(1000);
                            float vx = velocity.getXVelocity();
                            velocity.recycle();
                            velocity = null;
                            if (moved) pager.onRelease(vx);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_CANCEL:
                        if (velocity != null) {
                            velocity.recycle();
                            velocity = null;
                        }
                        pager.onCancel();
                        return true;
                }
                return false;
            }
        });
    }

    // ---------------- 其他 ----------------

    private void updatePos(int page) {
        if (posText != null) {
            posText.setText((page + 1) + " / " + Math.max(1, media.total()));
        }
    }

    /**
     * 一键保存全部：视频 + 图片。
     *
     * 视频和图片是两个任务（DownloadService 一个任务一种内容），
     * 但要算作同一批 —— 用同一个标题，DownloadLog 会把数量合并成一条记录。
     */
    private void saveAll() {
        // 防重复点击：saving 要保持到本轮真正结束，不能在方法结尾就复位
        // （原来同一个方法里置 true 又置 false，连点两下会入队两轮、重复下载）。
        if (saving) {
            toast("正在保存，请稍候");
            return;
        }
        saving = true;
        int queued = 0;
        final String title = media.title.isEmpty() ? "video" : media.title;
        try {
            // 开新一轮：本次保存的数量从头算
            DownloadService.startRound();
            // 图片
            if (!media.images.isEmpty()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("title", media.title.isEmpty() ? "video" : media.title);
                o.put("kind", "images");
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String s : media.images) arr.put(s);
                o.put("images", arr);
                o.put("srcUrl", media.srcUrl);
                startDownload(o);
                queued++;
            }
            // 视频
            if (media.video != null) {
                if (media.video.hasUrl()) {
                    // 已经有直链（单文件 mp4，自带音轨）
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("title", title);
                    o.put("kind", "video");
                    o.put("fileUrl", media.video.url);
                    o.put("images", new org.json.JSONArray());
                    o.put("srcUrl", media.srcUrl);
                    startDownload(o);
                    queued++;
                } else if (!media.video.bvid.isEmpty()) {
                    // B 站 DASH：必须走 bvid 分支 ——
                    // DownloadService 拿到 bvid 会分别下视频流和音频流再合并，
                    // 自己解析直链塞 fileUrl 只会下到无声的视频。
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("title", title);
                    o.put("kind", "video");
                    o.put("bvid", media.video.bvid);
                    o.put("cid", media.video.cid);
                    o.put("qn", media.video.qn);
                    o.put("fileUrl", "");
                    o.put("images", new org.json.JSONArray());
                    o.put("srcUrl", media.srcUrl);
                    startDownload(o);
                    queued++;
                }
            }
        } catch (Throwable ignored) {
        }
        // saving 不在这里复位 —— 延时复位，挡住连点。
        // （下载是后台任务，这里拿不到「真的开始了」的信号，
        //   用 3 秒窗口挡住误触，足够覆盖人的连点速度。）
        main.postDelayed(() -> saving = false, 3000);
        toast(queued > 0 ? "已加入下载队列（" + queued + " 项）" : "没有可保存的内容");
    }

    /** 把一个下载任务丢给后台服务。 */
    private void startDownload(org.json.JSONObject o) {
        Intent it = new Intent(this, DownloadService.class);
        it.putExtra(DownloadService.EXTRA_JSON, o.toString());
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(it);
        else startService(it);
    }
}
