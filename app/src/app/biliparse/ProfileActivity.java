package app.biliparse;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import app.biliparse.model.Parsed;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;

/**
 * 快手主页批量：把主页分享链（v.kuaishou.com/xxx → /fw/user/）里嵌的作品列表
 * 解析出来，顶部展示作者资料，网格展示作品，点开重新解析单作品进统一预览页。
 *
 * 纯本地解析（KuaishouApi.parseProfile），不依赖第三方接口。
 * 点开作品时用 photoId 重新解析单作品页 —— 主页 feed 字段不全，视频/图集判断以单作品页为准。
 */
public class ProfileActivity extends Activity {

    public static final String EXTRA_LINK = "profile_link";

    /** 主页链接已在 MainActivity 解析好，静态传递避免重复请求；进程被回收时为空，走 link 重解析。 */
    static KuaishouApi.ProfileResult pending;

    private Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Parsed> works = new ArrayList<>();
    private String link = "";

    private KuaishouApi.ProfileResult result;
    private GridView grid;
    private Adapter adapter;
    private TextView loading;
    private TextView titleView;
    private ImageView avatar;
    private TextView nameView;
    private TextView bioView;
    private TextView countView;
    private TextView statsView;
    private Button moreBtn;
    private ExecutorService parsePool;
    private ThreadPoolExecutor thumbPool;
    private android.util.LruCache<String, Bitmap> cache;

    private static final String TAG_VIDEO = "视频";
    private static final String TAG_ALBUM = "图集";

    @Override
    protected void onCreate(Bundle b) {
        ui = new Ui(this);
        super.onCreate(b);
        Intent it = getIntent();
        link = it == null ? "" : nz(it.getStringExtra(EXTRA_LINK));
        if (link.isEmpty()) {
            Toast.makeText(this, "没有主页链接", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        final KuaishouApi.ProfileResult handed = pending;
        pending = null;

        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        cache = new android.util.LruCache<String, Bitmap>(maxKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        parsePool = Executors.newSingleThreadExecutor();
        thumbPool = newGridPool();

        applyChrome();
        build();
        if (handed != null && !handed.works.isEmpty()) {
            showWorks(handed);
        } else {
            loadProfile();
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (parsePool != null) parsePool.shutdownNow();
        if (thumbPool != null) thumbPool.shutdownNow();
        super.onDestroy();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 数字缩写：314033 → 31.4万，<1万原样。 */
    private static String fmtCount(long n) {
        if (n < 10000) return String.valueOf(n);
        if (n < 100000000) {
            double w = n / 10000.0;
            return (w >= 100 ? String.valueOf((int) w) : String.format(Locale.ROOT, "%.1f", w)) + "万";
        }
        double y = n / 100000000.0;
        return String.format(Locale.ROOT, "%.1f", y) + "亿";
    }

    private void applyChrome() {
        android.view.Window w = getWindow();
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

    private void build() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(ui.bg);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        frame.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶栏
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(ui.dp(56));
        bar.setPadding(ui.dp(4), 0, ui.dp(8), 0);
        bar.addView(ui.iconButton(R.drawable.ic_arrow_back, "返回", this::finish));
        titleView = ui.titleMedium("快手主页");
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        column.addView(bar);

        // 可滚动主体：作者信息 + 网格 + 加载更多
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 作者资料头部
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12));
        avatar = new ImageView(this);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ui.clipRounded(avatar, 28, ui.surface2);
        avatar.setColorFilter(ui.accent);
        avatar.setImageResource(R.drawable.ic_p_kuaishou);
        head.addView(avatar, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(ui.dp(12), 0, 0, 0);
        titleView.setVisibility(View.GONE); // 昵称放到头部显示，顶栏留空

        // 昵称（大字号）
        nameView = ui.titleMedium("快手主页");
        info.addView(nameView);
        // 简介
        bioView = ui.bodyMedium("");
        bioView.setTextColor(ui.ink2);
        bioView.setSingleLine(true);
        bioView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bioView.setPadding(0, ui.dp(2), 0, 0);
        info.addView(bioView);
        // 统计行：粉丝 / 获赞 / 关注
        statsView = ui.labelMedium("");
        statsView.setTextColor(ui.accent);
        statsView.setPadding(0, ui.dp(6), 0, 0);
        info.addView(statsView);
        // 作品数 + 解析来源
        countView = ui.labelMedium("正在解析…");
        countView.setTextColor(ui.muted);
        countView.setPadding(0, ui.dp(3), 0, 0);
        info.addView(countView);
        head.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(head);

        loading = ui.labelMedium("正在解析主页作品…");
        loading.setTextColor(ui.accent);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(ui.dp(16), ui.dp(40), ui.dp(16), ui.dp(40));
        body.addView(loading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(ui.dp(4));
        grid.setVerticalSpacing(ui.dp(4));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(new ColorDrawable(Color.TRANSPARENT));
        grid.setVerticalScrollBarEnabled(false);
        grid.setBackgroundColor(ui.bg);
        adapter = new Adapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, v, position, id) -> openWork(position));
        grid.setVisibility(View.GONE);
        body.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        moreBtn = new Button(this);
        moreBtn.setText("加载更多");
        moreBtn.setBackgroundColor(ui.accentContainer);
        moreBtn.setTextColor(ui.onAccentContainer);
        moreBtn.setVisibility(View.GONE);
        moreBtn.setOnClickListener(v -> loadMore());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = ui.dp(10);
        mlp.leftMargin = ui.dp(16);
        mlp.rightMargin = ui.dp(16);
        body.addView(moreBtn, mlp);

        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(frame);
    }

    private void loadProfile() {
        parsePool.execute(() -> {
            try {
                final KuaishouApi.ProfileResult r = KuaishouApi.parseProfile(link);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    showWorks(r);
                });
            } catch (Exception e) {
                final String msg = e.getMessage() == null ? "解析失败" : e.getMessage();
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    loading.setVisibility(View.GONE);
                    Toast.makeText(ProfileActivity.this, msg, Toast.LENGTH_LONG).show();
                    countView.setText("解析失败");
                });
            }
        });
    }

    private void showWorks(KuaishouApi.ProfileResult r) {
        this.result = r;
        works.clear();
        works.addAll(r.works);
        // 头部资料
        nameView.setText(r.author.isEmpty() ? "快手主页" : r.author);
        bioView.setText(r.bio.isEmpty() ? "这个人很神秘，什么都没写" : r.bio);
        // 统计行：粉丝 / 获赞 / 关注
        StringBuilder st = new StringBuilder();
        if (r.fans > 0) st.append("粉丝 ").append(fmtCount(r.fans));
        if (r.totalLikes > 0) {
            if (st.length() > 0) st.append("   ");
            st.append("获赞 ").append(fmtCount(r.totalLikes));
        }
        if (r.following > 0) {
            if (st.length() > 0) st.append("   ");
            st.append("关注 ").append(fmtCount(r.following));
        }
        statsView.setText(st.length() > 0 ? st.toString() : "");
        statsView.setVisibility(st.length() > 0 ? View.VISIBLE : View.GONE);
        String cnt = "主页公开 " + works.size() + " 个作品";
        if (r.workCount > 0) cnt += " · 共 " + fmtCount(r.workCount) + " 个";
        countView.setText(cnt);
        loading.setVisibility(View.GONE);
        grid.setVisibility(View.VISIBLE);
        if (!r.cover.isEmpty()) loadAvatar(r.cover);
        moreBtn.setVisibility(r.hasMore ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void loadAvatar(String url) {
        thumbPool.execute(() -> {
            final Bitmap bm = ImgLoader.decode(url, ui.dp(56) * 2, 160);
            main.post(() -> {
                if (isFinishing() || isDestroyed() || bm == null) return;
                avatar.setImageBitmap(bm);
                avatar.setColorFilter(null);
            });
        });
    }

    /** 加载更多：快手 graphql 分页要 captcha，本地拉不到；给用户明确说明并引导去浏览器。 */
    private void loadMore() {
        Toast.makeText(this, "快手主页只公开最近的作品，更多需登录验证；可在浏览器打开主页查看",
                Toast.LENGTH_LONG).show();
    }

    /**
     * 点开作品：用 photoId 重新解析单作品页（主页 feed 字段不全，视频会被误判成图集），
     * 拿到准确的 Parsed 后进统一预览页。重新解析期间用主页 feed 的封面做占位提示。
     */
    private void openWork(int position) {
        if (position < 0 || position >= works.size()) return;
        final Parsed feedWork = works.get(position);
        final String pid = nz(feedWork.photoId);
        final String workUrl = KuaishouApi.workUrl(pid);
        if (workUrl.isEmpty()) {
            // 没有 photoId：退回用主页 feed 的数据直接预览
            previewDirect(feedWork);
            return;
        }
        Toast.makeText(this, "正在打开作品…", Toast.LENGTH_SHORT).show();
        parsePool.execute(() -> {
            try {
                final Parsed fresh = KuaishouApi.parse(workUrl);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    // 用重解析的真实类型回填角标（photoType 粗判可能错，这是最终矫正）
                    feedWork.kind = fresh.kind;
                    feedWork.photoType = fresh.photoType;
                    feedWork.fileUrl = fresh.fileUrl;
                    feedWork.images = fresh.images;
                    if (fresh.photoId.isEmpty()) fresh.photoId = pid; // 保留 photoId 供下载刷新
                    adapter.notifyDataSetChanged();
                    previewDirect(fresh);
                });
            } catch (Exception e) {
                // 重新解析失败：用主页 feed 的数据兜底预览（至少图集能看）
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    previewDirect(feedWork);
                });
            }
        });
    }

    private void previewDirect(Parsed p) {
        try {
            String json = PreviewMedia.fromParsed(p, nz(p.title), KuaishouApi.workUrl(nz(p.photoId))).toJson().toString();
            Intent it = new Intent(this, MediaPreviewActivity.class);
            it.putExtra(MediaPreviewActivity.EXTRA_MEDIA, json);
            it.putExtra(MediaPreviewActivity.EXTRA_TITLE, nz(p.title));
            startActivity(it);
        } catch (Exception e) {
            Toast.makeText(this, "打不开预览：" + nz(e.getMessage()), Toast.LENGTH_SHORT).show();
        }
    }

    private ThreadPoolExecutor newGridPool() {
        return new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "profile-thumb");
                t.setDaemon(true);
                return t;
            }
        }, new ThreadPoolExecutor.DiscardPolicy());
    }

    private int cellPx() {
        int w = getResources().getDisplayMetrics().widthPixels;
        return (w - ui.dp(6) * 2 - ui.dp(4) * 2) / 3;
    }

    private class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return works.size();
        }

        @Override
        public Object getItem(int position) {
            return works.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Cell cell = (convertView instanceof Cell) ? (Cell) convertView : new Cell();
            cell.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cellPx()));
            cell.bind(position);
            return cell;
        }
    }

    /** 网格格子：封面 + 视频/图集角标，异步缩略图 + 复用防错位。 */
    private class Cell extends FrameLayout {
        final ImageView img;
        final TextView badge;
        final TextView statsOverlay;
        final View skel;
        String url = "";
        int gen = 0;

        Cell() {
            super(ProfileActivity.this);
            setBackgroundColor(ui.surface2);
            ui.clipRounded(this, 10, ui.surface2);

            skel = new View(ProfileActivity.this);
            skel.setBackground(ui.round(ui.surfaceContainerHigh, 10));
            addView(skel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            img = new ImageView(ProfileActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setVisibility(View.INVISIBLE);
            addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            badge = ui.labelMedium("");
            badge.setTextColor(ui.onAccent);
            badge.setBackgroundColor(ui.accent);
            badge.setGravity(Gravity.CENTER);
            badge.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
            badge.setVisibility(View.GONE);
            addView(badge, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END));

            // 底部统计条：播放 / 点赞（半透明黑底）
            statsOverlay = new TextView(ProfileActivity.this);
            statsOverlay.setTextColor(Color.WHITE);
            statsOverlay.setTextSize(10f);
            statsOverlay.setBackgroundColor(0x99000000);
            statsOverlay.setPadding(ui.dp(5), ui.dp(2), ui.dp(5), ui.dp(2));
            statsOverlay.setGravity(Gravity.CENTER_VERTICAL);
            statsOverlay.setVisibility(View.GONE);
            addView(statsOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM));
        }

        void bind(int position) {
            Parsed p = works.get(position);
            String u = nz(p.cover);
            gen++;
            img.setVisibility(View.INVISIBLE);
            img.setImageDrawable(null);
            // 角标用 photoType 判别（主页 feed 里视频的 mainMvUrls 常为空，只有 photoType 可靠）
            boolean isVideo = "video".equals(p.kind)
                    || p.photoType.toUpperCase(Locale.ROOT).contains("VIDEO");
            badge.setVisibility(View.VISIBLE);
            badge.setText(isVideo ? TAG_VIDEO
                    : (TAG_ALBUM + (p.images != null && p.images.size() > 1
                            ? " " + p.images.size() : "")));
            // 底部统计：播放 / 点赞
            StringBuilder sb = new StringBuilder();
            if (p.viewCount > 0) sb.append("▶ ").append(fmtCount(p.viewCount));
            if (p.likeCount > 0) {
                if (sb.length() > 0) sb.append("  ");
                sb.append("♥ ").append(fmtCount(p.likeCount));
            }
            statsOverlay.setText(sb.toString());
            statsOverlay.setVisibility(sb.length() > 0 ? View.VISIBLE : View.GONE);
            skel.setVisibility(View.VISIBLE);

            if (!u.equals(url)) {
                url = u;
            }
            final int myGen = gen;
            Bitmap hit = cache.get(u);
            if (hit != null) {
                img.setImageBitmap(hit);
                img.setVisibility(View.VISIBLE);
                skel.setVisibility(View.GONE);
                return;
            }
            if (u.isEmpty()) {
                skel.setVisibility(View.GONE);
                return;
            }
            thumbPool.execute(() -> {
                final Bitmap bm = ImgLoader.decode(u, cellPx(), 320);
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || myGen != gen || !u.equals(url)) return;
                    if (bm != null) {
                        cache.put(u, bm);
                        img.setImageBitmap(bm);
                        img.setVisibility(View.VISIBLE);
                    }
                    skel.setVisibility(View.GONE);
                });
            });
        }
    }
}
