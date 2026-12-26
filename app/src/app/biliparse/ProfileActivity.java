package app.biliparse;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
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
import android.widget.HorizontalScrollView;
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
 * 个人主页作品列表页：支持快手主页分享链与 B 站个人主页（b23.tv / space.bilibili.com）。
 *
 * 顶部展示作者头像、昵称、简介与统计；网格展示作品，点开：
 * - B 站：走完整解析链路拿 DASH/清晰度，回到主界面展示结果卡
 * - 快手：用 photoId 重解析单作品页，进统一预览页
 */
public class ProfileActivity extends Activity {

    public static final String EXTRA_LINK = "profile_link";
    public static final String EXTRA_PLATFORM = "profile_platform";
    /** 从视频结果卡「进入主页」跳过来时，直接给作者 ID（无需先解析分享短链）。 */
    public static final String EXTRA_MID = "profile_mid";

    /** 主页链接已在 MainActivity 解析好，静态传递避免重复请求；进程被回收时为空，走 link 重解析。 */
    static KuaishouApi.ProfileResult pending;
    static BiliSpaceApi.SpaceResult pendingBili;

    private Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Parsed> works = new ArrayList<>();
    private String link = "";
    private boolean isBili = false;
    private String biliMid = "";
    private int biliPage = 1;

    private GridView grid;
    private Adapter adapter;
    private TextView loading;
    private TextView titleView;
    private ImageView avatar;
    private TextView nameView;
    private TextView bioView;
    private TextView countView;
    private LinearLayout statsRow;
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
        String mid = it == null ? "" : nz(it.getStringExtra(EXTRA_MID));
        String plat = it == null ? "" : nz(it.getStringExtra(EXTRA_PLATFORM));
        isBili = Platforms.BILI.equals(plat);
        if (link.isEmpty() && mid.isEmpty()) {
            Toast.makeText(this, "没有主页链接", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        // 从视频结果卡带 mid 跳进来：B站按 mid 直接拉，快手拼 /fw/user/<eid>
        if (link.isEmpty() && !mid.isEmpty()) {
            link = isBili ? "https://space.bilibili.com/" + mid
                    : "https://c.kuaishou.com/fw/user/" + mid;
        }
        final KuaishouApi.ProfileResult handedKs = pending;
        final BiliSpaceApi.SpaceResult handedBili = pendingBili;
        pending = null;
        pendingBili = null;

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
        if (isBili) {
            if (handedBili != null && !handedBili.works.isEmpty()) showBili(handedBili, false);
            else loadProfile();
        } else {
            if (handedKs != null && !handedKs.works.isEmpty()) showKuaishou(handedKs);
            else loadProfile();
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
        titleView = ui.titleMedium(isBili ? "B 站主页" : "快手主页");
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        column.addView(bar);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 作者资料卡：柔和底色 + 圆形头像 + 昵称/简介 + 统计胶囊行
        LinearLayout head = ui.filledCard();
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = ui.dp(14);
        hlp.rightMargin = ui.dp(14);
        hlp.topMargin = ui.dp(4);
        body.addView(head, hlp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        avatar = new ImageView(this);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ui.clipRounded(avatar, 30, ui.surface2);
        avatar.setColorFilter(ui.accent);
        avatar.setImageResource(isBili ? R.drawable.ic_p_bili : R.drawable.ic_p_kuaishou);
        top.addView(avatar, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(ui.dp(12), 0, 0, 0);
        nameView = ui.titleMedium(isBili ? "B 站主页" : "快手主页");
        nameView.setSingleLine(true);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(nameView);
        bioView = ui.bodyMedium("");
        bioView.setTextColor(ui.ink2);
        bioView.setSingleLine(true);
        bioView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bioView.setPadding(0, ui.dp(3), 0, 0);
        info.addView(bioView);
        countView = ui.labelMedium("正在解析…");
        countView.setTextColor(ui.muted);
        countView.setPadding(0, ui.dp(3), 0, 0);
        info.addView(countView);
        top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(top);

        // 统计胶囊行（横向可滚动）
        statsRow = new LinearLayout(this);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView shsv = new HorizontalScrollView(this);
        shsv.setHorizontalScrollBarEnabled(false);
        shsv.addView(statsRow);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = ui.dp(10);
        head.addView(shsv, sp);

        loading = ui.labelMedium("正在解析主页作品…");
        loading.setTextColor(ui.accent);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(ui.dp(16), ui.dp(36), ui.dp(16), ui.dp(36));
        body.addView(loading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(ui.dp(6));
        grid.setVerticalSpacing(ui.dp(6));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setClipToPadding(false);
        grid.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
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
        ui.styleOutlined(moreBtn);
        moreBtn.setVisibility(View.GONE);
        moreBtn.setOnClickListener(v -> loadMore());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = ui.dp(6);
        mlp.leftMargin = ui.dp(14);
        mlp.rightMargin = ui.dp(14);
        body.addView(moreBtn, mlp);

        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(frame);
    }

    /** 统计胶囊：label + 数字，统一风格。 */
    private void addStatChip(String label, long value) {
        if (value <= 0) return;
        TextView chip = ui.labelMedium(label + "  " + fmtCount(value));
        chip.setTextColor(ui.onAccentContainer);
        chip.setBackgroundColor(ui.accentContainer);
        chip.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = ui.dp(6);
        statsRow.addView(chip, lp);
    }

    private void setHeader(String name, String bio, String cover) {
        nameView.setText(name.isEmpty() ? "个人主页" : name);
        bioView.setText(bio.isEmpty() ? "这个人很神秘，什么都没写" : bio);
        loading.setVisibility(View.GONE);
        grid.setVisibility(View.VISIBLE);
        if (!cover.isEmpty()) loadAvatar(cover);
    }

    private void loadProfile() {
        parsePool.execute(() -> {
            try {
                if (isBili) {
                    final BiliSpaceApi.SpaceResult r = BiliSpaceApi.parseSpace(link);
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        showBili(r, false);
                    });
                } else {
                    final KuaishouApi.ProfileResult r = KuaishouApi.parseProfile(link);
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        showKuaishou(r);
                    });
                }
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

    private void showKuaishou(KuaishouApi.ProfileResult r) {
        works.clear();
        works.addAll(r.works);
        setHeader(r.author, r.bio, r.cover);
        statsRow.removeAllViews();
        addStatChip("粉丝", r.fans);
        addStatChip("获赞", r.totalLikes);
        addStatChip("关注", r.following);
        String cnt = "主页公开 " + works.size() + " 个作品";
        if (r.workCount > 0) cnt += " · 共 " + fmtCount(r.workCount) + " 个";
        countView.setText(cnt);
        moreBtn.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void showBili(BiliSpaceApi.SpaceResult r, boolean append) {
        biliMid = r.mid;
        biliPage = r.page;
        if (!append) works.clear();
        works.addAll(r.works);
        setHeader(r.author, r.bio, r.cover);
        statsRow.removeAllViews();
        addStatChip("粉丝", r.fans);
        addStatChip("关注", r.following);
        addStatChip("投稿", r.totalWorks);
        countView.setText("已加载 " + works.size() + " 个视频"
                + (r.totalWorks > works.size() ? " · 共 " + fmtCount(r.totalWorks) + " 个" : ""));
        moreBtn.setVisibility(r.hasMore ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void loadAvatar(String url) {
        thumbPool.execute(() -> {
            final Bitmap bm = ImgLoader.decode(url, ui.dp(60) * 2, 160);
            main.post(() -> {
                if (isFinishing() || isDestroyed() || bm == null) return;
                avatar.setImageBitmap(bm);
                avatar.setColorFilter(null);
            });
        });
    }

    private void loadMore() {
        if (!isBili) {
            Toast.makeText(this, "快手主页只公开最近的作品，更多需登录验证；可在浏览器打开主页查看",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final int next = biliPage + 1;
        moreBtn.setEnabled(false);
        moreBtn.setText("加载中…");
        parsePool.execute(() -> {
            try {
                final BiliSpaceApi.SpaceResult r = BiliSpaceApi.parseMore(biliMid, next);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    moreBtn.setEnabled(true);
                    moreBtn.setText("加载更多");
                    showBili(r, true);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    moreBtn.setEnabled(true);
                    moreBtn.setText("加载更多");
                    Toast.makeText(ProfileActivity.this,
                            e.getMessage() == null ? "加载失败" : e.getMessage(), Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    /** 点开作品：B站走完整解析回主界面；快手重解析单作品进预览页。 */
    private void openWork(int position) {
        if (position < 0 || position >= works.size()) return;
        final Parsed feedWork = works.get(position);
        if (isBili) {
            final String bvid = nz(feedWork.bvid);
            if (bvid.isEmpty()) return;
            final String videoUrl = BiliSpaceApi.workUrl(bvid);
            Toast.makeText(this, "正在解析 " + bvid + "…", Toast.LENGTH_SHORT).show();
            parsePool.execute(() -> {
                try {
                    final Parsed full = Engine.parseAuto(videoUrl, new Prefs(this));
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        MainActivity.pendingParsed = full;
                        Intent it = new Intent(this, MainActivity.class);
                        it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        startActivity(it);
                        finish();
                    });
                } catch (Exception e) {
                    main.post(() -> Toast.makeText(this,
                            e.getMessage() == null ? "打开作品失败" : e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            });
            return;
        }

        final String pid = nz(feedWork.photoId);
        final String workUrl = KuaishouApi.workUrl(pid);
        if (workUrl.isEmpty()) {
            previewDirect(feedWork);
            return;
        }
        Toast.makeText(this, "正在打开作品…", Toast.LENGTH_SHORT).show();
        parsePool.execute(() -> {
            try {
                final Parsed fresh = KuaishouApi.parse(workUrl);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    feedWork.kind = fresh.kind;
                    feedWork.photoType = fresh.photoType;
                    feedWork.fileUrl = fresh.fileUrl;
                    feedWork.images = fresh.images;
                    if (fresh.photoId.isEmpty()) fresh.photoId = pid;
                    adapter.notifyDataSetChanged();
                    previewDirect(fresh);
                });
            } catch (Exception e) {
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
        return (w - ui.dp(14) * 2 - ui.dp(6) * 2) / 3;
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

    /** 网格格子：封面 + 类型角标 + 底部统计条，异步缩略图 + 复用防错位。 */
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
            badge.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2));
            badge.setVisibility(View.GONE);
            addView(badge, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END));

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
            boolean isVideo = "video".equals(p.kind)
                    || p.photoType.toUpperCase(Locale.ROOT).contains("VIDEO")
                    || (isBili && !nz(p.bvid).isEmpty());
            badge.setVisibility(View.VISIBLE);
            badge.setText(isVideo ? TAG_VIDEO
                    : (TAG_ALBUM + (p.images != null && p.images.size() > 1
                            ? " " + p.images.size() : "")));
            StringBuilder sb = new StringBuilder();
            if (p.viewCount > 0) sb.append("▶ ").append(fmtCount(p.viewCount));
            if (p.likeCount > 0) {
                if (sb.length() > 0) sb.append("  ");
                sb.append("♥ ").append(fmtCount(p.likeCount));
            }
            if (sb.length() == 0 && p.commentCount > 0) sb.append("💬 ").append(fmtCount(p.commentCount));
            statsOverlay.setText(sb.toString());
            statsOverlay.setVisibility(sb.length() > 0 ? View.VISIBLE : View.GONE);
            skel.setVisibility(View.VISIBLE);

            if (!u.equals(url)) url = u;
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
