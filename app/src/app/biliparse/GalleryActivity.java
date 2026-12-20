package app.biliparse;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 图集界面（快手图集 / 小红书图文都走这里）。
 *
 * 交互（这一版按「点击=看大图」重做，避免误触保存）：
 * - 网格里点一张 → 打开大图；长按 → 弹菜单（保存这张 / 复制链接）
 * - 大图：双击放大 2.5 倍，双指缩放，放大后单指拖动，翻页左右滑
 * - 有背景音乐时顶栏出现「动图」：点一下按图集顺序自动翻页 + 放音乐
 * - 右上角切换一行 1~5 张；⋯ 里可以保存全部 / 保存音频
 */
public class GalleryActivity extends Activity {

    public static final String EXTRA_IMAGES = "images";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_AUDIO = "audio_url";

    private Ui ui;
    private Prefs prefs;
    private final ArrayList<String> items = new ArrayList<>();
    private String artworkTitle = "";
    private String audioUrl = "";
    private int columns = 3;
    private int cellPx = 320;

    private GridView grid;
    private Adapter adapter;
    private LruCache<String, Bitmap> cache;
    private ExecutorService pool;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView columnsBtn;
    private TextView status;
    private TextView movieBtn;

    // 大图查看层
    private FrameLayout viewer;
    private FrameLayout viewerChrome;
    private TextView viewerPos;
    private TextView viewerBusy;
    private TextView viewerMovie;
    private GalleryZoom view;
    private int viewerIndex = -1;
    private boolean chromeVisible = true;
    private boolean saving;

    // 动图（自动翻页 + 音乐）
    private MediaPlayer music;
    private boolean movieMode;
    private final Runnable movieTick = new Runnable() {
        @Override
        public void run() {
            if (!movieMode || viewer.getVisibility() != View.VISIBLE) return;
            int next = viewerIndex + 1;
            if (next >= items.size()) next = 0;
            loadViewer(next);
            main.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        prefs = Prefs.get(this);
        Intent it = getIntent();
        ArrayList<String> imgs = it == null ? null : it.getStringArrayListExtra(EXTRA_IMAGES);
        if (imgs == null || imgs.isEmpty()) {
            finish();
            return;
        }
        items.addAll(imgs);
        artworkTitle = nz(it.getStringExtra(EXTRA_TITLE));
        audioUrl = nz(it.getStringExtra(EXTRA_AUDIO));
        columns = prefs.galleryColumns();
        cellPx = calcCell();

        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        cache = new LruCache<String, Bitmap>(maxKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        pool = Executors.newFixedThreadPool(4);

        applyChrome();
        build();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    @Override
    protected void onDestroy() {
        movieMode = false;
        main.removeCallbacks(movieTick);
        if (view != null) view.release();
        releaseMusic();
        pool.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (movieMode) stopMovie();
    }

    @Override
    public void onBackPressed() {
        if (viewer != null && viewer.getVisibility() == View.VISIBLE) {
            closeViewer();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        // 横竖屏切换：网格按新宽度重算，大图重新居中（之前不重算，格子还是旧宽度）
        cellPx = calcCell();
        if (grid != null) {
            grid.setNumColumns(columns);
            if (adapter != null) adapter.notifyDataSetChanged();
        }
        if (view != null) view.requestLayout();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(ui.bg);
        w.setNavigationBarColor(ui.bg);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            int flags = 0;
            if (!ui.dark) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }
    }

    // ---------------- 布局 ----------------

    private void build() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(ui.bg);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        frame.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(ui.dp(60));
        bar.setPadding(ui.dp(4), 0, ui.dp(8), 0);
        bar.addView(ui.iconButton(R.drawable.ic_arrow_back, this::finish));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView t = ui.titleMedium(artworkTitle.isEmpty() ? "图集" : artworkTitle);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titles.addView(t);
        String subText = items.size() + " 张 · 点开看大图";
        if (!audioUrl.isEmpty()) subText += " · 有背景音乐";
        TextView sub = ui.labelMedium(subText);
        sub.setTextColor(ui.muted);
        sub.setPadding(0, ui.dp(1), 0, 0);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!audioUrl.isEmpty()) {
            movieBtn = chip("动图", true);
            bar.addView(movieBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            movieBtn.setOnClickListener(v -> toggleMovie());
        }

        columnsBtn = chip(columns + " 列", false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = ui.dp(6);
        bar.addView(columnsBtn, clp);
        columnsBtn.setOnClickListener(v -> pickColumns());

        TextView more = chip("⋯", false);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = ui.dp(6);
        bar.addView(more, mlp);
        more.setOnClickListener(v -> showMenu());
        column.addView(bar);

        status = ui.labelMedium("");
        status.setTextColor(ui.accent);
        status.setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(4));
        status.setVisibility(View.GONE);
        column.addView(status);

        grid = new GridView(this);
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(ui.dp(4));
        grid.setVerticalSpacing(ui.dp(4));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setClipToPadding(false);
        grid.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(24));
        grid.setSelector(new ColorDrawable(Color.TRANSPARENT));
        grid.setVerticalScrollBarEnabled(false);
        grid.setBackgroundColor(ui.bg);
        adapter = new Adapter();
        grid.setAdapter(adapter);
        // 点击 / 长按统一交给 GridView，子项不自己抢触摸事件（之前误触保存就是这里出的问题）
        grid.setOnItemClickListener((parent, v, position, id) -> openViewer(position));
        grid.setOnItemLongClickListener((parent, v, position, id) -> {
            showItemMenu(position);
            return true;
        });
        column.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        viewer = buildViewer();
        viewer.setVisibility(View.GONE);
        frame.addView(viewer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(frame);
    }

    private TextView chip(String label, boolean accent) {
        TextView t = ui.text(label, 13, accent ? ui.accent : ui.ink2, true);
        t.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9));
        t.setBackground(ui.rippleBg(20));
        return t;
    }

    private FrameLayout buildViewer() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        view = new GalleryZoom(this);
        view.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        view.listener = new GalleryZoom.Listener() {
            @Override
            public void onTap() {
                chromeVisible = !chromeVisible;
                viewerChrome.setVisibility(chromeVisible ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onSwipe(int dir) {
                loadViewer(viewerIndex + dir);
            }
        };
        root.addView(view);

        viewerBusy = ui.text("加载中…", 13, 0xCCFFFFFF, false);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        root.addView(viewerBusy, blp);

        viewerChrome = new FrameLayout(this);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.dp(6), ui.dp(10), ui.dp(10), 0);
        TextView back = ui.text("关闭", 14, 0xFFFFFFFF, true);
        back.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        back.setBackground(ui.rippleBg(20));
        top.addView(back);
        back.setOnClickListener(v -> closeViewer());

        viewerPos = ui.text("1 / 1", 13, 0xFFFFFFFF, true);
        viewerPos.setPadding(ui.dp(10), 0, 0, 0);
        top.addView(viewerPos, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!audioUrl.isEmpty()) {
            viewerMovie = ui.text("动图", 13, 0xFFFFFFFF, true);
            viewerMovie.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
            viewerMovie.setBackground(ui.rippleBg(20));
            LinearLayout.LayoutParams mvlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mvlp.rightMargin = ui.dp(4);
            top.addView(viewerMovie, mvlp);
            viewerMovie.setOnClickListener(v -> toggleMovie());
        }

        TextView save = ui.text("保存这张", 13, 0xFFFFFFFF, true);
        save.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        save.setBackground(ui.rippleBg(20));
        top.addView(save);
        save.setOnClickListener(v -> saveOne(viewerIndex));

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.TOP;
        tlp.topMargin = ui.dp(24);
        viewerChrome.addView(top, tlp);

        TextView hint = ui.text("双击放大 · 双指缩放 · 左右滑翻页 · 单击隐藏按钮", 12, 0xB3FFFFFF, false);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = ui.dp(34);
        viewerChrome.addView(hint, hlp);

        root.addView(viewerChrome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    // ---------------- 列数与菜单 ----------------

    private int calcCell() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int usable = w - ui.dp(12) - ui.dp(4) * (columns - 1);
        return Math.max(ui.dp(60), usable / columns);
    }

    private void pickColumns() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.round(ui.surfaceContainerHigh, 28));
        panel.setPadding(ui.dp(22), ui.dp(22), ui.dp(22), ui.dp(18));

        panel.addView(ui.titleMedium("一行显示几张"));
        TextView hint = ui.labelMedium("图越密，缩略图越小；点开任意一张看大图");
        hint.setTextColor(ui.muted);
        hint.setPadding(0, ui.dp(6), 0, ui.dp(14));
        panel.addView(hint);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int n = 1; n <= 5; n++) {
            final int pick = n;
            boolean on = n == columns;
            TextView c = ui.text(n + " 列", 14, on ? ui.onAccentContainer : ui.ink2, on);
            c.setGravity(Gravity.CENTER);
            c.setBackground(on ? ui.round(ui.accentContainer, 18)
                    : ui.outline(ui.surface, 18, ui.lineStrong));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(44), 1f);
            lp.rightMargin = n == 5 ? 0 : ui.dp(6);
            row.addView(c, lp);
            c.setOnClickListener(v -> {
                setColumns(pick);
                d.dismiss();
            });
        }
        panel.addView(row);
        showSheet(d, panel);
    }

    private void showItemMenu(final int position) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.round(ui.surfaceContainerHigh, 24));
        panel.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));

        panel.addView(menuRow("看大图", () -> {
            d.dismiss();
            openViewer(position);
        }));
        panel.addView(menuRow("保存第 " + (position + 1) + " 张", () -> {
            d.dismiss();
            saveOne(position);
        }));
        panel.addView(menuRow("复制图片链接", () -> {
            d.dismiss();
            copy(items.get(position));
        }));
        showSheet(d, panel);
    }

    private void showMenu() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.round(ui.surfaceContainerHigh, 24));
        panel.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));

        panel.addView(menuRow("保存全部（" + items.size() + " 张）", () -> {
            d.dismiss();
            confirmSaveAll();
        }));
        if (!audioUrl.isEmpty()) {
            panel.addView(menuRow("保存背景音乐", () -> {
                d.dismiss();
                saveAudio();
            }));
        }
        panel.addView(menuRow("一行显示几张", () -> {
            d.dismiss();
            pickColumns();
        }));
        showSheet(d, panel);
    }

    private View menuRow(String label, Runnable action) {
        TextView t = ui.text(label, 15, ui.ink, false);
        t.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        t.setBackground(ui.rippleBg(14));
        t.setOnClickListener(v -> action.run());
        return t;
    }

    private void showSheet(Dialog d, View panel) {
        d.setContentView(panel);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = (int) (getResources().getDisplayMetrics().widthPixels * 0.88f);
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
        }
        d.show();
    }

    private void setColumns(int n) {
        columns = n;
        prefs.setGalleryColumns(n);
        cellPx = calcCell();
        columnsBtn.setText(n + " 列");
        grid.setNumColumns(n);
        adapter.notifyDataSetChanged();
    }

    private void copy(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("image", text));
            showStatus("已复制链接");
            main.postDelayed(this::hideStatus, 1800);
        } catch (Exception ignored) {
        }
    }

    // ---------------- 大图查看 ----------------

    private void openViewer(int index) {
        if (items.isEmpty()) return;
        viewerIndex = Math.max(0, Math.min(items.size() - 1, index));
        chromeVisible = true;
        viewerChrome.setVisibility(View.VISIBLE);
        viewer.setVisibility(View.VISIBLE);
        loadViewer(viewerIndex);
    }

    private void closeViewer() {
        stopMovie();
        viewer.setVisibility(View.GONE);
        viewerIndex = -1;
    }

    private void loadViewer(final int index) {
        if (items.isEmpty()) return;
        final int i = Math.max(0, Math.min(items.size() - 1, index));
        viewerIndex = i;
        view.resetZoom();
        viewerPos.setText((i + 1) + " / " + items.size());

        final String url = items.get(i);
        Bitmap thumb = cache.get(url);
        view.setImageBitmap(thumb);
        viewerBusy.setText("加载中…");
        viewerBusy.setVisibility(thumb == null ? View.VISIBLE : View.GONE);

        pool.execute(() -> {
            final Bitmap full = decodeImage(url, Math.max(1080, getResources().getDisplayMetrics().widthPixels));
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (viewerIndex != i || viewer.getVisibility() != View.VISIBLE) return;
                if (full != null) {
                    view.setImageBitmap(full);
                    viewerBusy.setVisibility(View.GONE);
                } else if (thumb == null) {
                    viewerBusy.setText("加载失败，左右滑动试试别的");
                }
            });
        });
    }

    // ---------------- 动图（自动翻页 + 音乐） ----------------

    private void toggleMovie() {
        if (movieMode) {
            stopMovie();
            return;
        }
        if (viewer.getVisibility() != View.VISIBLE) openViewer(0);
        startMovie();
    }

    private void startMovie() {
        movieMode = true;
        updateMovieLabel();
        playMusic();
        main.removeCallbacks(movieTick);
        main.postDelayed(movieTick, 1500);
    }

    private void stopMovie() {
        movieMode = false;
        main.removeCallbacks(movieTick);
        releaseMusic();
        updateMovieLabel();
        hideStatus();
    }

    private void updateMovieLabel() {
        String label = movieMode ? "暂停" : "动图";
        if (movieBtn != null) movieBtn.setText(label);
        if (viewerMovie != null) viewerMovie.setText(label);
    }

    private void playMusic() {
        if (audioUrl.isEmpty()) return;
        try {
            releaseMusic();
            music = new MediaPlayer();
            music.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("User-Agent", Net.uaFor(audioUrl));
            music.setDataSource(this, android.net.Uri.parse(audioUrl), headers);
            music.setLooping(true);
            music.setOnPreparedListener(mp -> {
                if (movieMode) mp.start();
            });
            music.setOnErrorListener((mp, what, extra) -> true);
            music.prepareAsync();
        } catch (Throwable t) {
            releaseMusic();
        }
    }

    private void releaseMusic() {
        if (music == null) return;
        try {
            if (music.isPlaying()) music.stop();
        } catch (Throwable ignored) {
        }
        try {
            music.release();
        } catch (Throwable ignored) {
        }
        music = null;
    }

    // ---------------- 保存 ----------------

    private void confirmSaveAll() {
        if (saving || items.isEmpty()) return;
        ui.dialog("保存全部", "把这 " + items.size() + " 张图片保存到相册？", "保存",
                this::saveAll, "取消");
    }

    private void saveAll() {
        if (saving) return;
        saving = true;
        showStatus("准备保存…");
        final ArrayList<String> list = new ArrayList<>(items);
        final String base = artworkTitle;
        pool.execute(() -> {
            int ok = 0;
            for (int i = 0; i < list.size(); i++) {
                final int idx = i;
                main.post(() -> showStatus("保存中 " + (idx + 1) + " / " + list.size()));
                try {
                    Downloader.saveImage(GalleryActivity.this, list.get(i),
                            (base.isEmpty() ? "image" : base) + "_" + (i + 1));
                    ok++;
                } catch (Exception ignored) {
                }
            }
            final int saved = ok;
            main.post(() -> {
                saving = false;
                showStatus("已保存 " + saved + " / " + list.size() + " 张");
                main.postDelayed(this::hideStatus, 2600);
            });
        });
    }

    private void saveOne(final int index) {
        if (index < 0 || index >= items.size()) return;
        showStatus("保存第 " + (index + 1) + " 张…");
        final String url = items.get(index);
        final String base = artworkTitle.isEmpty() ? "image" : artworkTitle;
        pool.execute(() -> {
            String msg;
            try {
                Downloader.saveImage(GalleryActivity.this, url, base + "_" + (index + 1));
                msg = "已保存第 " + (index + 1) + " 张";
            } catch (Exception e) {
                msg = "保存失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final String m = msg;
            main.post(() -> {
                showStatus(m);
                main.postDelayed(this::hideStatus, 2200);
            });
        });
    }

    private void saveAudio() {
        if (audioUrl.isEmpty() || saving) return;
        saving = true;
        showStatus("保存背景音乐…");
        final String base = artworkTitle.isEmpty() ? "audio" : artworkTitle;
        pool.execute(() -> {
            String msg;
            try {
                Downloader.saveAudio(GalleryActivity.this, audioUrl, base);
                msg = "已保存背景音乐";
            } catch (Exception e) {
                msg = "保存失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final String m = msg;
            main.post(() -> {
                saving = false;
                showStatus(m);
                main.postDelayed(this::hideStatus, 2400);
            });
        });
    }

    private void showStatus(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        if (!saving) status.setVisibility(View.GONE);
    }

    // ---------------- 图片加载 ----------------

    private void startPulse(View v) {
        Object tag = v.getTag();
        if (tag instanceof android.animation.ObjectAnimator) return;
        android.animation.ObjectAnimator a =
                android.animation.ObjectAnimator.ofFloat(v, "alpha", 1f, 0.45f);
        a.setDuration(720);
        a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        v.setTag(a);
        a.start();
    }

    private void stopPulse(View v) {
        Object tag = v.getTag();
        if (tag instanceof android.animation.ObjectAnimator) {
            ((android.animation.ObjectAnimator) tag).cancel();
            v.setTag(null);
        }
        v.setAlpha(1f);
    }

    private Bitmap decodeImage(String url, int targetPx) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(22000);
            c.setRequestProperty("User-Agent", Net.uaFor(url));
            String ref = Net.refererFor(url);
            if (ref != null) c.setRequestProperty("Referer", ref);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 24 * 1024 * 1024) break;
                bos.write(buf, 0, n);
            }
            in.close();
            byte[] data = bos.toByteArray();
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            int longest = Math.max(o.outWidth, o.outHeight);
            while (longest / (sample * 2) >= targetPx) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------------- 网格 ----------------

    private class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Cell cell;
            if (convertView instanceof Cell) {
                cell = (Cell) convertView;
            } else {
                cell = new Cell();
            }
            cell.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cellPx));
            cell.bind(position);
            return cell;
        }
    }

    /** 网格格子：只负责显示和骨架屏，触摸事件交给 GridView。 */
    private class Cell extends FrameLayout {
        final ImageView img;
        final View skel;
        final TextView bad;
        String url = "";
        int pos = -1;

        Cell() {
            super(GalleryActivity.this);
            setBackgroundColor(ui.surface2);
            ui.clipRounded(this, 10, ui.surface2);

            skel = new View(GalleryActivity.this);
            skel.setBackground(ui.round(ui.surfaceContainerHigh, 10));
            addView(skel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            img = new ImageView(GalleryActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setVisibility(View.INVISIBLE);
            addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            bad = ui.labelMedium("加载失败");
            bad.setTextColor(ui.muted);
            bad.setGravity(Gravity.CENTER);
            bad.setVisibility(View.GONE);
            addView(bad, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        void bind(int position) {
            pos = position;
            url = items.get(position);
            stopPulse(skel);
            img.setVisibility(View.INVISIBLE);
            img.setImageDrawable(null);
            bad.setVisibility(View.GONE);

            Bitmap cached = cache.get(url);
            if (cached != null) {
                show(cached);
                return;
            }
            skel.setVisibility(View.VISIBLE);
            startPulse(skel);
            load(position, url);
        }

        void show(Bitmap bm) {
            stopPulse(skel);
            skel.setVisibility(View.GONE);
            img.setImageBitmap(bm);
            img.setVisibility(View.VISIBLE);
        }

        void fail() {
            stopPulse(skel);
            skel.setVisibility(View.GONE);
            img.setVisibility(View.GONE);
            bad.setVisibility(View.VISIBLE);
        }

        private void load(final int position, final String u) {
            pool.execute(() -> {
                final Bitmap bm = decodeImage(u, cellPx * 2);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (bm != null) cache.put(u, bm);
                    if (!u.equals(url) || pos != position) return;
                    if (bm != null) show(bm);
                    else fail();
                });
            });
        }
    }

    /**
     * 大图：双击放大 / 双指缩放 / 放大后拖动 / 未放大时左右滑翻页。
     * 自己算矩阵，避免系统 ImageView 的 scaleType 互相打架。
     */
    static class GalleryZoom extends ImageView {

        interface Listener {
            void onTap();

            void onSwipe(int dir);
        }

        private final Matrix matrix = new Matrix();
        private final ScaleGestureDetector scaler;
        private final Handler handler = new Handler(Looper.getMainLooper());

        Listener listener;

        private float baseScale = 1f;
        private float zoom = 1f;
        private float tx = 0f;
        private float ty = 0f;

        private float downX, downY, lastX, lastY, totalDx, totalDy;
        private boolean dragging;
        private boolean scaling;
        private boolean moved;
        private long lastTapAt;
        private float lastTapX, lastTapY;
        private final Runnable singleTap = () -> {
            if (listener != null) listener.onTap();
        };

        GalleryZoom(Context c) {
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

        void resetZoom() {
            zoom = 1f;
            tx = 0f;
            ty = 0f;
            handler.removeCallbacks(singleTap);
            applyMatrix();
        }

        /** 清理所有 pending 回调，避免 Runnable 经 listener 持有 Activity。 */
        public void release() {
            handler.removeCallbacks(singleTap);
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
                case MotionEvent.ACTION_MOVE: {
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
                        tx += dx;
                        ty += dy;
                        clampT();
                        applyMatrix();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    dragging = false;
                    if (scaling) return true;
                    float dx = totalDx;
                    float dy = totalDy;
                    if (zoom <= 1.05f && Math.abs(dx) > uiDp(56) && Math.abs(dx) > Math.abs(dy)) {
                        if (listener != null) listener.onSwipe(dx < 0 ? 1 : -1);
                        return true;
                    }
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
            }
            return true;
        }

        private float uiDp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }
}
