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

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
    /** 网格缩略图：固定 4 线程 + 有界队列，满了丢最老（保证用户当前看到的先下）。 */
    private ThreadPoolExecutor pool;
    /** 大图解码：单线程；翻页靠代次作废旧任务，避免并发解大图。 */
    private ExecutorService viewerPool;
    /** 保存图片/音频：单线程独立池，不跟缩略图抢队列（缩略图队列满了会丢任务）。 */
    private ExecutorService savePool;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** 正在下载的缩略图任务：URL → 任务（只在主线程读写）。 */
    private final java.util.Map<String, ImgTask> running = new java.util.HashMap<>();
    /** 每个 URL 当前有几个格子在等（主线程读写）。 */
    private final java.util.Map<String, Integer> demand = new java.util.HashMap<>();
    /** 被队列挤掉、但还有人等的任务，等有位置了再补排（主线程读写）。 */
    private final java.util.List<ImageJob> retry = new ArrayList<>();
    /** 大图代次：翻页后旧的解码任务直接作废，不解码也不用。 */
    private volatile int viewerGen = 0;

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
        pool = newGridPool();
        viewerPool = Executors.newSingleThreadExecutor();
        savePool = Executors.newSingleThreadExecutor();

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
        main.removeCallbacksAndMessages(null);
        if (view != null) view.release();
        releaseMusic();
        pool.shutdownNow();
        if (viewerPool != null) viewerPool.shutdownNow();
        if (savePool != null) savePool.shutdownNow();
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
        bar.addView(ui.iconButton(R.drawable.ic_arrow_back, "返回", this::finish));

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

        // 代次：翻页后上一页的任务直接作废（解码前就检查，不再白解一张大图）
        final int gen = ++viewerGen;
        final int target = Math.max(1080, getResources().getDisplayMetrics().widthPixels);
        // 大图页接管这张图 → 网格那边同一张图的缩略图任务没必要再下了
        cancelGridTask(url);
        viewerPool.execute(() -> {
            if (gen != viewerGen) return;   // 已经翻页 → 不解码
            final Bitmap full = decodeImage(url, target);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (gen != viewerGen || viewerIndex != i || viewer.getVisibility() != View.VISIBLE) return;
                if (full != null) {
                    view.setImageBitmap(full);
                    viewerBusy.setVisibility(View.GONE);
                    // 网格那个任务被取消了，这里顺带给它补一张缩略图
                    Bitmap th = thumbOf(full);
                    if (th != null) {
                        cache.put(url, th);
                        applyThumb(url, th);
                    }
                } else {
                    if (thumb == null) viewerBusy.setText("加载失败，左右滑动试试别的");
                    applyThumb(url, null);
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
        savePool.execute(() -> {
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
        savePool.execute(() -> {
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
        savePool.execute(() -> {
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

    /** 缩略图目标宽度的下限 / 上限（像素）。 */
    private static final int THUMB_MIN_W = 240;
    private static final int THUMB_MAX_W = 1440;
    /** 单张图片超过这个体积就只走 CDN 缩略图，不再拉原图。 */
    private static final long MAX_ORIGINAL_BYTES = 8L * 1024 * 1024;
    /** BufferedInputStream 的标记上限：够回退重读图片头即可。 */
    private static final int MARK_LIMIT = 4 * 1024 * 1024;

    /** 网格缩略图用的线程池：4 线程 + 16 队列，满了丢最老。 */
    private ThreadPoolExecutor newGridPool() {
        return new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(16),
                new java.util.concurrent.RejectedExecutionHandler() {
                    @Override
                    public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
                        if (e.isShutdown()) return;
                        // 队列满了：丢掉队首（最老、最可能已经没人要的那个），
                        // 把它登记到 retry，等有位置了再补排 —— 不递归，避免死循环
                        for (int i = 0; i < 32; i++) {
                            if (e.getQueue().offer(r)) return;    // 腾出位置了 → 放进去
                            Runnable old = e.getQueue().poll();
                            if (old == null) break;
                            if (old instanceof ImageJob) ((ImageJob) old).cancel();
                        }
                        // 还是放不下 → 登记进 retry，等有空位再补排，别把任务丢掉
                        if (r instanceof ImageJob) ((ImageJob) r).cancel();
                    }
                });
    }

    /**
     * 一次缩略图下载：同一个 URL 同时只会存在一个任务。
     * 任务对象里的字段要么在主线程读写，要么是 volatile。
     */
    private class ImgTask {
        final String url;
        final int targetPx;
        /** 等这张图的格子（带代次，结果回来时校验）。 */
        final java.util.List<Waiter> waiters = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 还有格子在等这张图吗？主线程写，后台线程读。 */
        volatile boolean wanted = true;
        /** 被队列淘汰 / 被大图页接管后作废。 */
        volatile boolean cancelled;
        /** 被大图页接管：这张图由大图页负责，网格别再下了。 */
        volatile boolean takenOver = false;

        ImgTask(String url, int targetPx) {
            this.url = url;
            this.targetPx = targetPx;
        }
    }

    /** 等某张图的格子 + 发起请求时的代次（过期结果直接丢弃）。 */
    private class Waiter {
        final Cell cell;
        final int gen;

        Waiter(Cell cell, int gen) {
            this.cell = cell;
            this.gen = gen;
        }
    }

    /** 缩略图下载任务：排队期间没人要了就在开跑前放弃，不浪费流量。 */
    private class ImageJob implements Runnable {
        final ImgTask task;

        ImageJob(ImgTask task) {
            this.task = task;
        }

        /** 被队列挤掉时作废（主线程调用）。 */
        void cancel() {
            task.cancelled = true;
            running.remove(task.url, task);
            // 还有格子在等这张图 → 记下来，等有位置了再补排（别让那一格一直转圈）
            if (task.wanted && !retry.contains(this)) retry.add(this);
        }

        @Override
        public void run() {
            if (task.cancelled || task.takenOver || !task.wanted) {
                // 排队这一会儿已经没人要这张图了 → 直接放弃，别下
                main.post(() -> {
                    running.remove(task.url, task);
                    flushRetry();
                });
                return;
            }
            final Bitmap bm = decodeImage(task.url, task.targetPx);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                running.remove(task.url, task);
                if (bm != null) cache.put(task.url, bm);
                for (Waiter w : task.waiters) {
                    Cell c = w.cell;
                    if (w.gen != c.gen) continue;          // 格子已经换图了 → 过期结果
                    if (!task.url.equals(c.url)) continue;
                    if (bm != null) c.show(bm);
                    else c.fail();
                }
                flushRetry();
            });
        }
    }

    /** 有位置了：把刚才被挤掉、但还有人等的任务补排回去。 */
    private void flushRetry() {
        while (!retry.isEmpty()) {
            ImageJob j = retry.remove(0);
            if (!j.task.wanted) continue;                 // 没人要了 → 算了
            if (j.task.takenOver) continue;               // 大图页接管了 → 不重复下
            if (running.get(j.task.url) != null) continue; // 已经有人重新发起了
            j.task.cancelled = false;
            running.put(j.task.url, j.task);
            try {
                pool.execute(j);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                running.remove(j.task.url, j.task);
                j.task.cancelled = true;
                break;                                     // 队列还是满的，等下轮
            }
        }
    }

    /** 请求一张缩略图：已经在下就排队等，不重复下载。 */
    private void request(String u, Cell cell, int gen) {
        ImgTask t = running.get(u);
        if (t != null && !t.cancelled) {
            t.waiters.add(new Waiter(cell, gen));
            return;
        }
        if (t != null) running.remove(u);   // 旧任务已作废，重开一个
        ImgTask nt = new ImgTask(u, thumbTarget());
        nt.waiters.add(new Waiter(cell, gen));
        nt.wanted = demand.get(u) != null;
        running.put(u, nt);
        try {
            pool.execute(new ImageJob(nt));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            running.remove(u, nt);
            nt.cancelled = true;
        }
    }

    /** 有一个格子开始等这张图。 */
    private void acquireUrl(String u) {
        Integer c = demand.get(u);
        demand.put(u, c == null ? 1 : c + 1);
        ImgTask t = running.get(u);
        if (t != null) t.wanted = true;
    }

    /** 没有格子再等这张图了（格子被复用去显示别的图）。 */
    private void releaseUrl(String u) {
        if (u == null || u.isEmpty()) return;
        Integer c = demand.get(u);
        if (c == null) return;
        if (c <= 1) {
            demand.remove(u);
            ImgTask t = running.get(u);
            if (t != null) t.wanted = false;   // 后台线程看到就会放弃这次下载
        } else {
            demand.put(u, c - 1);
        }
    }

    /** 网格这一格要显示的缩略图宽度（像素）：按格子实际大小，不再乘 2 放大到 4 倍面积。 */
    private int thumbTarget() {
        return Math.max(THUMB_MIN_W, Math.min(THUMB_MAX_W, cellPx));
    }

    /** 大图页接管某张图后，把网格那边同一张图的任务作废（避免两处重复下载）。 */
    private void cancelGridTask(String url) {
        ImgTask t = running.get(url);
        if (t != null) {
            t.takenOver = true;
            t.cancelled = true;
        }
    }

    /** 大图解出来的图顺带给网格补一张缩略图（网格那个任务已经被取消）。 */
    private void applyThumb(String url, Bitmap bm) {
        ImgTask t = running.get(url);
        if (t == null) return;
        running.remove(url, t);
        t.cancelled = true;
        for (Waiter w : t.waiters) {
            Cell c = w.cell;
            if (w.gen != c.gen) continue;
            if (!url.equals(c.url)) continue;
            if (bm != null) c.show(bm);
            else c.fail();
        }
    }

    /** 从大图缩出网格用的缩略图。 */
    private Bitmap thumbOf(Bitmap full) {
        try {
            int t = Math.max(120, cellPx);
            int w = full.getWidth(), h = full.getHeight();
            float k = (float) t / Math.max(w, h);
            int nw = Math.max(1, Math.round(w * k));
            int nh = Math.max(1, Math.round(h * k));
            return Bitmap.createScaledBitmap(full, nw, nh, true);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 给认得出的 CDN 拼缩略图参数（快手 yximgs / 小红书 xhscdn 等）。
     * 拼不出来就原样返回，走原来的地址。
     */
    private static String thumbUrl(String url, int targetPx) {
        if (url == null || url.isEmpty()) return url;
        String u = url.toLowerCase(java.util.Locale.US);
        boolean cdn = u.contains("yximgs.com") || u.contains("kwimgs.com") || u.contains("kwaidc.com")
                || u.contains("xhscdn.com") || u.contains("douyinpic.com");
        if (!cdn) return url;
        if (u.contains("imageview2")) return url;   // 已经是缩略图地址
        int w = Math.max(THUMB_MIN_W, Math.min(THUMB_MAX_W, targetPx));
        return url + (url.contains("?") ? "&" : "?") + "imageView2/2/w/" + w;
    }

    private HttpURLConnection openImage(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(22000);
        c.setRequestProperty("User-Agent", Net.uaFor(url));
        String ref = Net.refererFor(url);
        if (ref != null) c.setRequestProperty("Referer", ref);
        c.setInstanceFollowRedirects(true);
        return c;
    }

    /**
     * 下载并解码一张图。
     *
     * - 采样：最长边收敛到 targetPx（原来 while 条件算错，竖图会原尺寸解码成几十 MB）。
     * - 内存：不再把整张原图搬进堆，用 BufferedInputStream mark/reset 读两遍
     *   （第一遍只读文件头算 inSampleSize，第二遍按采样解码），峰值只剩解码出来的位图。
     * - 体积：先看 content-length，太大就退回更小的缩略图地址。
     */
    private Bitmap decodeImage(String rawUrl, int targetPx) {
        HttpURLConnection c = null;
        String url = thumbUrl(rawUrl, targetPx);
        try {
            c = openImage(url);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return null;
            long len = c.getContentLengthLong();
            if (len > MAX_ORIGINAL_BYTES) {
                // 还是太大 → 再退一步，要更小的缩略图
                String small = thumbUrl(rawUrl, Math.max(THUMB_MIN_W, targetPx / 2));
                if (!small.equals(url)) {
                    c.disconnect();
                    url = small;
                    c = openImage(url);
                    code = c.getResponseCode();
                    if (code != 200 && code != 206) return null;
                }
            }

            java.io.BufferedInputStream in =
                    new java.io.BufferedInputStream(c.getInputStream(), 128 * 1024);
            in.mark(MARK_LIMIT);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int longest = Math.max(o.outWidth, o.outHeight);
            int sample = 1;
            // 最长边 / sample 收敛到 targetPx（原来写成 longest/(sample*2) >= target，
            // 最长边很大时只算得出 sample=1，3000px 的原图会原尺寸解码成 36MB）
            while (longest / sample > targetPx && sample < 64) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            try {
                in.reset();
            } catch (java.io.IOException e) {
                // 标记失效（解码器读过头了）→ 重开一次连接直接解码
                try { c.disconnect(); } catch (Throwable ignored) { }
                c = openImage(url);
                return BitmapFactory.decodeStream(c.getInputStream(), null, o);
            }
            return BitmapFactory.decodeStream(in, null, o);
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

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
        /** 每次 bind 自增：用来判断回来的结果是不是已经过期。 */
        int gen = 0;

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
            img.setContentDescription("图集图片");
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
            String u = items.get(position);
            if (!u.equals(url)) {
                // 这一格换图了：旧图没人等了 → 后台那个任务可以放弃
                releaseUrl(url);
                url = u;
                acquireUrl(u);
            }
            gen++;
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
            request(url, this, gen);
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
