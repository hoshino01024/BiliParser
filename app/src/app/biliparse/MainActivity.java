package app.biliparse;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import app.biliparse.model.Parsed;
import app.biliparse.model.ProviderInfo;
import app.biliparse.model.Quality;
import app.biliparse.model.Stream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    /** 记录页点某条解析记录时带的链接：直接开始解析。 */
    public static final String EXTRA_PARSE_LINK = "parse_link";

    /** 封面解码要跑网络，别和解析/取流抢同一个队列 —— 否则用户点「播放」会被上一条封面堵住。 */
    private final ExecutorService netPool = Executors.newFixedThreadPool(3);
    /**
     * 解析专用线程池。用可伸缩的而不是单线程：HTTP 读超时是不可中断的，
     * 单线程池里卡住一条解析会连带把下一次解析堵在队列里 —— 用户点了「取消」
     * 也只能等它自己超时。用可伸缩池则取消后新解析可以立刻另起一条。
     */
    private final ExecutorService pool = Executors.newCachedThreadPool();
    /** 更新检查单独一个线程，别和解析/下载抢排队。 */
    private final ExecutorService updatePool = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private Ui ui;

    private EditText input;
    /**
     * 封面位图缓存。必须重写 sizeOf 按字节计，否则 LruCache 默认每项算 1，
     * 4MB 的上限会变成「419 万条」，竖封面 8MB/张也永远不淘汰，直接把堆撑爆。
     */
    private final android.util.LruCache<String, Bitmap> coverCache =
            new android.util.LruCache<String, Bitmap>(coverCacheKb()) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return Math.max(1, value.getByteCount() / 1024);
                }
            };

    /** 缓存上限取可用堆的 1/16：既够放几张封面，又不会在低配机上抢内存。 */
    private static int coverCacheKb() {
        int kb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 16);
        return Math.max(2048, Math.min(kb, 32 * 1024));
    }
    private String lastLink = "";
    /** 从主页列表点进某个作品时，已解析好的结果经此静态字段带回主界面（取走即清）。 */
    static Parsed pendingParsed;
    private TextView hint;
    private LinearLayout resultBox;
    private LinearLayout homeBox;
    private FrameLayout coverWrap;
    private ImageView cover;
    /** 封面加载代次：解析出下一条时 +1，晚到的旧图直接丢弃。 */
    private int coverGen;
    private TextView videoTitle;
    private LinearLayout authorRow;
    private TextView authorName;
    private final List<android.animation.ObjectAnimator> skAnims = new ArrayList<>();
    private TextView viaText;
    private FrameLayout badgeHolder;
    private LinearLayout skeletonBox;
    private TextView videoMeta;
    private LinearLayout statsRow;
    private LinearLayout chipRow;
    private LinearLayout qualityBox;

    private Button playBtn;
    private Button downloadBtn;
    /** 混合媒体（视频+图片）才显示的第三个按钮：查看图集。 */
    private Button galleryBtn;
    private Button authorHomeBtn;
    private Button parseBtn;
    /** 骨架屏上的「取消解析」按钮；解析中才显示。 */
    private Button cancelParseBtn;
    /** 当前解析任务；取消时靠它打断。 */
    private java.util.concurrent.Future<?> parseFuture;
    /** 解析代次：取消或重开后自增，晚到的旧结果直接丢弃。 */
    private int parseGen;

    /**
     * 后台下载时，软件内进度轮询（读 DownloadService 的任务表）。
     *
     * 关键：startForegroundService 是异步的 —— onStartCommand 要等下一个消息循环才跑，
     * 而这里 post 的时机是「立刻」。第一次轮询时任务表大概率还是空的，
     * 如果此时就判定「没在跑」并停止轮询，进度条会闪一下就消失（用户反馈的问题）。
     *
     * 所以轮询**不能因为暂时看不到任务就退出**：
     * - 宽限期内 → 继续等（每 250ms）
     * - 宽限期过了还没看到任务 → 改成慢速轮询（每 1s）继续等，而不是彻底停掉
     * - 曾经看到过任务、现在又没了 → 真的下完了
     */
    private final Runnable pollDownload = new Runnable() {
        @Override public void run() {
            if (DownloadService.isRunning()) {
                sawTask = true;
                showProgress(DownloadService.aggregatedPct(),
                        DownloadService.aggregatedStage(),
                        DownloadService.aggregatedDetail());
                main.postDelayed(this, 250);
            } else if (sawTask) {
                // 真的下完了：把完成信息留在界面上，不要立刻清空
                finishDownloadUi();
            } else if (DownloadService.roundHasResult()) {
                // 任务在第一次轮询之前就结束了（秒失败，比如「没有可下载的内容」）：
                // 轮询一次都没赶上看到它在跑，但结果已经记下来了 → 直接显示结果
                sawTask = true;
                finishDownloadUi();
            } else if (bootWaitMs > 0) {
                // 还在等 Service 起来：继续等，但别一直等下去
                bootWaitMs -= 250;
                showProgress(0, "正在启动下载…", "");
                main.postDelayed(this, 250);
            } else {
                // 宽限期过了还没见到任务：降速继续轮询，但必须有绝对超时 ——
                // 否则 Service 启动失败/进程被杀/intent 丢失时，
                // 这个 1 秒自循环会永久运行，界面永远卡在「正在启动下载…」。
                if (System.currentTimeMillis() - pollStartAt > POLL_MAX_MS) {
                    // 超时：明确告诉用户，停掉轮询，别留个假进度
                    downloadPolling = false;
                    main.removeCallbacks(pollDownload);
                    hideProgress();
                    say("下载未能启动，请重试");
                    return;
                }
                showProgress(0, "正在启动下载…", "");
                main.postDelayed(this, 1000);
            }
        }
    };
    /** 下载轮询的绝对超时（毫秒）：超过就判定启动失败，避免永久自循环。 */
    private static final long POLL_MAX_MS = 60_000L;
    /** 本轮轮询开始时间。 */
    private long pollStartAt;
    /** 本轮是否见到过正在跑的任务（用来区分「还没启动」和「已经下完」）。 */
    private boolean sawTask = false;
    /** 等待 Service 启动的宽限时长（毫秒）。 */
    private int bootWaitMs = 0;
    private String currentPic = "";
    private Parsed current;
    private LinearLayout progressPanel;
    /** 进度面板的外层容器：独立于结果区，点「清空」也不会把下载进度藏掉。 */
    private LinearLayout progressHolder;
    private TextView progressStage;
    private TextView progressPct;
    private TextView progressDetail;
    private ProgressStrip progressStrip;

    private String currentTitle = "";
    private int qn = 0;
    private int selectedChip = -1;
    private List<Quality> qualities = new ArrayList<>();
    private boolean busy = false;
    private View updateDot;
    /** 首页的「检查更新」按钮（有新版时文案变红）。 */
    private Button updateBtnField;
    private boolean updateDialogShown;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        Engine.attach(this);
        applyChrome();
        buildUi();
        qn = Prefs.get(this).qn();
        handleIntent(getIntent());
        // 通知权限提前申请：不要在首次点下载时才异步申请，
        // 那次前台服务的通知还没权限、不进通知栏（用户以为没进度）。
        ensureNotificationPermission();
        checkUpdateOnLaunch();
    }

    /**
 * 处理桌面快捷方式的 intent：
 * - biliparse://records → 打开记录页
 * - biliparse://parse?platform=douyin → 打开对应平台的页面去复制链接
 */
    private void handleShortcut(Uri data) {
        String host = data.getHost() == null ? "" : data.getHost();
        if ("records".equals(host)) {
            try {
                startActivity(new android.content.Intent(this, RecordsActivity.class));
            } catch (Throwable ignored) {
            }
            return;
        }
        if ("parse".equals(host)) {
            String platform = data.getQueryParameter("platform");
            if (platform == null || platform.isEmpty()) {
                platform = Platforms.BILI;
            }
            jumpToPlatform(platform, Platforms.label(platform));
        }
    }

    /**
     * 跳到对应平台 App（没装则开网页版），方便用户复制链接。
     * 复制后用「分享 → 视频解析」或直接在本 App 粘贴即可一键解析。
     */
    private void jumpToPlatform(String platform, String name) {
        String pkg = Platforms.appPackage(platform);
        boolean opened = false;
        if (!pkg.isEmpty()) {
            try {
                Intent it = new Intent(Intent.ACTION_MAIN);
                it.setPackage(pkg);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
                opened = true;
            } catch (Throwable ignored) {
                opened = false;
            }
        }
        if (!opened) {
            String web = Platforms.appWeb(platform);
            if (web.isEmpty()) {
                say("暂时不支持跳转：" + name);
                return;
            }
            try {
                Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(web));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
                opened = true;
            } catch (Throwable ignored) {
                opened = false;
            }
        }
        if (opened) {
            say("已打开" + name + "，复制链接后回到这里点「解析」");
        } else {
            say("打不开" + name + "，请手动复制链接");
        }
    }

    /**
     * 处理外部进来的 Intent：分享（SEND / SEND_MULTIPLE）、点链接（VIEW）、
     * 选中文字（PROCESS_TEXT）。onCreate 和 onNewIntent 共用。
     */
    private void handleIntent(Intent intent) {
        if (intent == null) {
            readClipboard();
            return;
        }
        // 从主页列表点开某个 B 站作品：直接展示已经解析好的结果卡
        Parsed carried = pendingParsed;
        if (carried != null) {
            pendingParsed = null;
            lastLink = BiliSpaceApi.workUrl(carried.bvid);
            input.setText(lastLink);
            recordHistory(lastLink, carried.title, carried.platform, carried.cover);
            applyParsed(carried);
            return;
        }
        // 记录页点「重新解析」：直接开始解析这个链接
        String pre = intent.getStringExtra(EXTRA_PARSE_LINK);
        if (pre != null && !pre.trim().isEmpty()) {
            intent.removeExtra(EXTRA_PARSE_LINK);
            input.setText(pre);
            startParse(pre);
            return;
        }
        String action = intent.getAction();
        // 桌面长按图标的快捷方式：biliparse://parse?platform=douyin / biliparse://records
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null
                && "biliparse".equals(intent.getData().getScheme())) {
            handleShortcut(intent.getData());
            return;
        }
        if (Intent.ACTION_VIEW.equals(action)) {
            Uri data = intent.getData();
            if (data != null) {
                String url = data.toString();
                input.setText(url);
                startParse(url);
            } else {
                readClipboard();
            }
            return;
        }
        if (Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence sel = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            if (sel != null && !sel.toString().trim().isEmpty()) {
                String link = extractLink(sel.toString());
                String text = link != null ? link : sel.toString().trim();
                input.setText(text);
                startParse(text);
            }
            return;
        }
        if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            String shared = extractSharedText(intent);
            if (shared != null && !shared.trim().isEmpty()) {
                String link = extractLink(shared);
                String text = link != null ? link : shared.trim();
                input.setText(text);
                startParse(text);
            }
            return;
        }
        readClipboard();
    }

    /** 从分享 Intent 里把文本捞出来：兼容 EXTRA_TEXT 与 EXTRA_TEXT_ARRAY。 */
    private String extractSharedText(Intent intent) {
        String s = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (s != null && !s.trim().isEmpty()) return s;
        StringBuilder sb = new StringBuilder();
        ArrayList<String> arr = intent.getStringArrayListExtra(Intent.EXTRA_TEXT);
        if (arr != null) {
            for (String x : arr) {
                if (x == null || x.trim().isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(x);
            }
        }
        // 部分 App 分享时传的是 ArrayList<CharSequence> 而不是 ArrayList<String>，
        // getStringArrayListExtra 会返回 null → 上面捞不到，这里补一次。
        if (sb.length() == 0) {
            ArrayList<CharSequence> cs = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT);
            if (cs != null) {
                for (CharSequence x : cs) {
                    if (x == null || x.toString().trim().isEmpty()) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(x);
                }
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui fresh = new Ui(this);
        if (fresh.dark != ui.dark) {
            ui = fresh;
            applyChrome();
            String keep = input == null ? "" : input.getText().toString();
            buildUi();
            if (!keep.isEmpty()) {
                input.setText(keep);
                input.setSelection(keep.length());
            }
            // buildUi 重建了整棵 View 树，解析结果会消失。
            // 从设置页改主题返回时要把已有的结果重放回去，
            // 否则用户看到的是「解析结果凭空没了」。
            if (current != null && !busy) {
                applyParsed(current);
            } else if (busy) {
                // 解析中切主题：骨架屏要重新亮起来，否则按钮能点但 startParse 被 busy 吞掉
                showSkeleton(true);
                setButtonsEnabled(false);
            }
        }
        refreshUpdateDot();
        // Activity 被系统回收重建后，onDestroy 清掉了轮询回调；
        // 这时若还有下载在跑，要重新开始轮询，否则进度停在原地不动。
        resumeDownloadPolling();
    }

    /** 如果后台还有下载任务，恢复软件内进度轮询。 */
    private void resumeDownloadPolling() {
        if (downloadPolling) return;
        if (!DownloadService.isRunning()) return;
        sawTask = true;
        bootWaitMs = 0;
        downloadPolling = true;
        main.post(pollDownload);
    }

    /** 从其他 App 点链接跳进来时，singleTask 复用本 Activity 走这里。 */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        // 清掉所有已排队的 main.post 回调：它们捕获了 Activity，销毁后执行会触发窗口泄漏 / BadTokenException
        main.removeCallbacksAndMessages(null);
        // 轮询也被一起清掉了，重建后要能重新开始（onResume 会检查并恢复）
        downloadPolling = false;
        sawTask = false;
        bootWaitMs = 0;
        for (android.animation.ObjectAnimator a : skAnims) a.cancel();
        skAnims.clear();
        pool.shutdownNow();
        netPool.shutdownNow();
        updatePool.shutdownNow();
        super.onDestroy();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(ui.bg);
        w.setNavigationBarColor(ui.bg);
        if (Build.VERSION.SDK_INT >= 23) {
            int flags = 0;
            if (!ui.dark) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }
    }

    // ---------------- UI ----------------

    private void buildUi() {
        // 主题切换会重入：先取消旧骨架屏动画，避免旧动画持有已废弃的 View / 无界累积
        for (android.animation.ObjectAnimator a : skAnims) a.cancel();
        skAnims.clear();
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.bg);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(ui.dp(18), ui.dp(22), ui.dp(18), ui.dp(36));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶栏：记录（左） + 设置（右）
        // 「检查更新」不再挤在顶栏里 —— 单独做成首页卡片里的一个按钮，
        // 顶栏位置留给「记录」（下载记录 + 解析记录）。
        LinearLayout bar = ui.topBar("视频解析");
        bar.addView(ui.iconButton(R.drawable.ic_records, "记录（下载 / 解析）",
                        () -> startActivity(new android.content.Intent(this, RecordsActivity.class))),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        bar.addView(ui.iconButton(R.drawable.ic_settings, "设置",
                () -> startActivity(new android.content.Intent(this, SettingsActivity.class))));
        root.addView(bar);

        // 输入卡片
        LinearLayout composer = ui.card();
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = ui.dp(16);
        root.addView(composer, clp);

        input = new EditText(this);
        input.setHint("粘贴视频链接或个人主页，或 BV 号");
        input.setHintTextColor(ui.faint);
        input.setTextSize(14.5f);
        input.setTextColor(ui.ink);
        input.setBackground(null);
        input.setPadding(0, ui.dp(8), 0, ui.dp(8));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(2);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setIncludeFontPadding(false);
        composer.addView(input);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, ui.dp(10), 0, 0);

        Button pasteBtn = new Button(this);
        pasteBtn.setText("粘贴");
        ui.styleAccentSoft(pasteBtn);
        LinearLayout.LayoutParams pastelp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38));
        pastelp.rightMargin = ui.dp(6);
        actions.addView(pasteBtn, pastelp);
        pasteBtn.setOnClickListener(v -> pasteFromClipboard());

        Button clearBtn = new Button(this);
        clearBtn.setText("清空");
        ui.styleGhost(clearBtn);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38));
        cl.rightMargin = ui.dp(6);
        actions.addView(clearBtn, cl);

        hint = ui.text("", 12, ui.muted, false);
        hint.setMaxLines(2);
        actions.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        clearBtn.setOnClickListener(v -> {
            input.setText("");
            hint.setText("");
            currentPic = "";
            current = null;
            if (!busy) hideProgress();
            showSkeleton(false);
            resultBox.setVisibility(View.GONE);
            playBtn.setVisibility(View.VISIBLE);
            playBtn.setText("播放");
            downloadBtn.setText("下载");
            refreshHome();
            input.requestFocus();
        });

        parseBtn = new Button(this);
        parseBtn.setText("解析");
        ui.styleButton(parseBtn, true);
        parseBtn.setOnClickListener(v -> startParse(input.getText().toString()));
        actions.addView(parseBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38)));

        composer.addView(actions);

        // 首页空状态引导：平台图标墙 + 最近解析（有结果时自动隐藏）
        homeBox = buildHomeBox();
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = ui.dp(14);
        root.addView(homeBox, hlp);

        // 结果卡片
        resultBox = ui.card();
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = ui.dp(14);
        root.addView(resultBox, rlp);
        resultBox.setVisibility(View.GONE);

        // 解析中的骨架屏：和结果卡同位置同结构，出结果原地替换，避免布局跳动
        // 只构建一次（buildUi 只在 onCreate/主题切换时调用），不要放进任何点击监听里
        skeletonBox = ui.card();
        LinearLayout.LayoutParams sklp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sklp.topMargin = ui.dp(14);
        root.addView(skeletonBox, sklp);
        View skCover = new View(this);
        skCover.setBackground(ui.round(ui.surfaceContainerHigh, 10));
        skeletonBox.addView(skCover, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(178)));
        skeletonBox.addView(skelRow(0.78f, 16));
        skeletonBox.addView(skelRow(0.45f, 12));

        // 骨架屏底部放一个「取消解析」：接口全部超时最坏能等一分多钟，
        // 没有取消键用户只能干看着。
        cancelParseBtn = new Button(this);
        cancelParseBtn.setText("取消解析");
        ui.styleButton(cancelParseBtn, false);
        cancelParseBtn.setOnClickListener(v -> cancelParse());
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38));
        cblp.topMargin = ui.dp(14);
        skeletonBox.addView(cancelParseBtn, cblp);

        skeletonBox.setVisibility(View.GONE);

        // 沉浸式头图：封面 + 底部渐变遮罩 + 叠在封面上的标题/作者/平台徽章
        coverWrap = new FrameLayout(this);
        ui.clipRounded(coverWrap, 12, ui.surface2);
        cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverWrap.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 底部渐变：从上透明到下黑，保证叠字可读
        View scrim = new View(this);
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xCC000000, 0x66000000, 0x00000000});
        scrim.setBackground(gd);
        coverWrap.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(110), Gravity.BOTTOM));

        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        olp.setMargins(ui.dp(14), 0, ui.dp(14), ui.dp(12));
        coverWrap.addView(overlay, olp);

        videoTitle = ui.text("", 17, 0xFFFFFFFF, true);
        videoTitle.setMaxLines(3);
        videoTitle.setLineSpacing(ui.dp(2), 1f);
        videoTitle.setShadowLayer(ui.dp(2), 0, ui.dp(1), 0x80000000);
        overlay.addView(videoTitle);

        // 作者 + 平台徽章（叠在封面底部）
        authorRow = new LinearLayout(this);
        authorRow.setOrientation(LinearLayout.HORIZONTAL);
        authorRow.setGravity(Gravity.CENTER_VERTICAL);
        authorRow.setPadding(0, ui.dp(6), 0, 0);
        authorName = ui.text("", 12.5f, 0xFFE8E8EF, true);
        authorName.setSingleLine(true);
        authorName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        authorRow.addView(authorName, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        badgeHolder = new FrameLayout(this);
        authorRow.addView(badgeHolder);
        overlay.addView(authorRow);

        resultBox.addView(coverWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(208)));

        // 参数行（小号灰字，只放时长/分辨率/张数这类）
        videoMeta = ui.text("", 11.5f, ui.muted, false);
        videoMeta.setPadding(0, ui.dp(10), 0, 0);
        resultBox.addView(videoMeta);

        // 统计数据胶囊行：播放/点赞/收藏/评论/分享等，各平台有啥显示啥
        LinearLayout statStrip = new LinearLayout(this);
        statStrip.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView statHsv = new HorizontalScrollView(this);
        statHsv.setHorizontalScrollBarEnabled(false);
        statsRow = new LinearLayout(this);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        statHsv.addView(statsRow);
        statStrip.addView(statHsv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = ui.dp(8);
        resultBox.addView(statStrip, slp);

        // 清晰度
        qualityBox = new LinearLayout(this);
        qualityBox.setOrientation(LinearLayout.VERTICAL);
        resultBox.addView(qualityBox);

        View d2 = ui.divider();
        LinearLayout.LayoutParams d2lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(1)));
        d2lp.topMargin = ui.dp(14);
        qualityBox.addView(d2, d2lp);

        TextView qLabel = ui.label("清晰度");
        qLabel.setPadding(0, ui.dp(12), 0, ui.dp(8));
        qualityBox.addView(qLabel);

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        hsv.addView(chipRow);
        qualityBox.addView(hsv);

        // 操作
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, ui.dp(14), 0, 0);

        playBtn = new Button(this);
        playBtn.setText("播放");
        ui.styleButton(playBtn, true);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ui.dp(44), 1f);
        lp1.rightMargin = ui.dp(8);
        btnRow.addView(playBtn, lp1);

        galleryBtn = new Button(this);
        galleryBtn.setText("图集");
        ui.styleButton(galleryBtn, false);
        LinearLayout.LayoutParams lpG = new LinearLayout.LayoutParams(0, ui.dp(44), 1f);
        lpG.rightMargin = ui.dp(8);
        galleryBtn.setVisibility(View.GONE);
        btnRow.addView(galleryBtn, lpG);

        downloadBtn = new Button(this);
        downloadBtn.setText("下载");
        ui.styleButton(downloadBtn, false);
        btnRow.addView(downloadBtn, new LinearLayout.LayoutParams(0, ui.dp(44), 1f));
        resultBox.addView(btnRow);

        // 作者主页入口：解析出视频后，下面单独一行「进入 UP 主主页」
        authorHomeBtn = new Button(this);
        authorHomeBtn.setText("进入 UP 主主页");
        ui.styleOutlined(authorHomeBtn);
        authorHomeBtn.setVisibility(View.GONE);
        authorHomeBtn.setOnClickListener(v -> openAuthorHome());
        LinearLayout.LayoutParams ahp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(42));
        ahp.topMargin = ui.dp(8);
        resultBox.addView(authorHomeBtn, ahp);

        // 次级操作入口：长按封面弹出（复制视频链接 / 下载封面 / 复制封面链接）
        // 长按提示放在参数行下方，避免用户不知道有这个手势
        viaText = ui.text("", 11, ui.faint, false);
        viaText.setSingleLine(true);
        viaText.setPadding(0, ui.dp(6), 0, 0);
        resultBox.addView(viaText);
        coverWrap.setOnLongClickListener(v -> {
            showCoverActions();
            return true;
        });

        progressPanel = ui.panel();
        LinearLayout.LayoutParams pplp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pplp.topMargin = ui.dp(12);
        // 放在 resultBox 外面（root 里的独立一层）：下载是后台任务，
        // 用户可能点「清空」把结果区收起来 —— 进度面板跟着藏掉就等于没有软件内进度了。
        progressPanel.setVisibility(View.GONE);
        progressHolder = new LinearLayout(this);
        progressHolder.setOrientation(LinearLayout.VERTICAL);
        // 插在 resultBox 正下方，这样它就在结果区附近、用户视线内
        root.addView(progressHolder, root.indexOfChild(resultBox) + 1, pplp);

        LinearLayout phead = new LinearLayout(this);
        phead.setOrientation(LinearLayout.HORIZONTAL);
        phead.setGravity(Gravity.CENTER_VERTICAL);

        progressStage = ui.text("准备中…", 13, ui.ink, true);
        phead.addView(progressStage, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        progressPct = ui.text("0%", 20, ui.accent, true);
        phead.addView(progressPct);
        progressPanel.addView(phead);

        progressStrip = new ProgressStrip(this, Ui.withAlpha(ui.line, 0xFF), ui.accent);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(8));
        stlp.topMargin = ui.dp(10);
        progressPanel.addView(progressStrip, stlp);

        progressDetail = ui.text("", 11.5f, ui.muted, false);
        progressDetail.setPadding(0, ui.dp(8), 0, 0);
        progressDetail.setMaxLines(2);
        progressPanel.addView(progressDetail);

        // progressPanel 装进 holder，holder 才是 root 上的独立一层
        progressHolder.addView(progressPanel,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        playBtn.setOnClickListener(v -> startPlay());
        galleryBtn.setOnClickListener(v -> openGallery());
        downloadBtn.setOnClickListener(v -> startDownload());

        setContentView(scroll);
        // 界面建好后同步一次「有新版」状态（红点 + 按钮文案）
        refreshUpdateDot();
    }

    /** 首页空状态：支持平台图标墙 + 最近解析列表。有结果时隐藏，清空后恢复。 */
    private LinearLayout buildHomeBox() {
        LinearLayout box = ui.filledCard();
        box.addView(ui.sectionTitle("支持平台"));
        TextView subTitle = ui.text("视频 / 图集 / 个人主页，粘贴链接即可解析", 11.5f, ui.muted, false);
        subTitle.setPadding(0, ui.dp(2), 0, 0);
        box.addView(subTitle);

        // 平台图标墙：点击 → 跳到对应平台 App 去复制链接（复制后回到本 App 一键解析）
        //             长按 → 只改输入框提示，不跳转
        final String[][] platforms = {
                {"bili", "B站"}, {"douyin", "抖音"}, {"kuaishou", "快手"},
                {"xhs", "小红书"}, {"weibo", "微博"}, {"twitter", "X"}, {"tiktok", "TikTok"}
        };
        LinearLayout iconRow = new LinearLayout(this);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        for (String[] p : platforms) {
            TextView chip = ui.assistChip(p[1]);
            chip.setCompoundDrawablesWithIntrinsicBounds(0, ui.platformIcon(p[0]), 0, 0);
            chip.setCompoundDrawablePadding(ui.dp(4));
            final String hintText = "粘贴" + p[1] + "分享链接，或作品 ID";
            final String key = p[0];
            final String name = p[1];
            chip.setOnClickListener(v -> jumpToPlatform(key, name));
            chip.setOnLongClickListener(v -> {
                input.setHint(hintText);
                input.requestFocus();
                say("已切换为" + name + "，粘贴链接后点「解析」");
                return true;
            });
            iconRow.addView(chip, chipLp());
        }
        android.widget.HorizontalScrollView phsv = new android.widget.HorizontalScrollView(this);
        phsv.setHorizontalScrollBarEnabled(false);
        phsv.addView(iconRow);
        LinearLayout.LayoutParams phlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        phlp.topMargin = ui.dp(8);
        box.addView(phsv, phlp);

        // 最近解析
        final List<History.Item> history = History.read(new Prefs(this).historyJson());
        box.addView(ui.divider());
        TextView hTitle = ui.sectionTitle("最近解析");
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        htlp.topMargin = ui.dp(12);
        box.addView(hTitle, htlp);

        if (history.isEmpty()) {
            TextView empty = ui.text("解析过的视频会显示在这里，点一下即可重新解析", 12.5f, ui.muted, false);
            empty.setPadding(0, ui.dp(8), 0, ui.dp(4));
            box.addView(empty);
        } else {
            int n = Math.min(5, history.size());
            for (int i = 0; i < n; i++) {
                final History.Item it = history.get(i);
                box.addView(historyRow(it));
            }
        }

        // 记录入口：下载记录 + 解析记录都在里面
        box.addView(ui.divider());
        TextView rTitle = ui.sectionTitle("记录");
        LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rtlp.topMargin = ui.dp(12);
        box.addView(rTitle, rtlp);

        LinearLayout recordRow = new LinearLayout(this);
        recordRow.setOrientation(LinearLayout.HORIZONTAL);
        recordRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrlp.topMargin = ui.dp(6);
        box.addView(recordRow, rrlp);

        // 下载记录入口：带数量角标
        int dlCount = DownloadLog.totalCount(new Prefs(this).downloadsJson());
        Button dlBtn = new Button(this);
        dlBtn.setText(dlCount > 0 ? "下载记录 · " + dlCount : "下载记录");
        ui.styleOutlined(dlBtn);
        dlBtn.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, RecordsActivity.class)));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, ui.dp(42), 1f);
        dlp.rightMargin = ui.dp(8);
        recordRow.addView(dlBtn, dlp);

        Button parseBtn2 = new Button(this);
        parseBtn2.setText("解析记录");
        ui.styleOutlined(parseBtn2);
        parseBtn2.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, RecordsActivity.class)));
        recordRow.addView(parseBtn2, new LinearLayout.LayoutParams(0, ui.dp(42), 1f));

        // 「检查更新」独立按钮：顶栏放不下了，单独一个出来更显眼
        FrameLayout updateWrap = new FrameLayout(this);
        Button updateBtn = new Button(this);
        updateBtn.setText("检查更新");
        ui.styleGhost(updateBtn);
        updateBtn.setOnClickListener(v -> openUpdate());
        updateWrap.addView(updateBtn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(42)));
        // 有新版时按钮上挂红点（红点跟着「检查更新」，不跟着别的图标）
        updateDot = new View(this);
        updateDot.setBackground(ui.round(ui.danger, 4));
        FrameLayout.LayoutParams udlp = new FrameLayout.LayoutParams(
                ui.dp(9), ui.dp(9), Gravity.END | Gravity.TOP);
        udlp.topMargin = ui.dp(4);
        udlp.rightMargin = ui.dp(6);
        updateDot.setVisibility(View.GONE);
        updateWrap.addView(updateDot, udlp);
        LinearLayout.LayoutParams uplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(42));
        uplp.topMargin = ui.dp(10);
        box.addView(updateWrap, uplp);
        updateBtnField = updateBtn;

        TextView verText = ui.text("当前版本 v" + Updater.installedName(this),
                11f, ui.faint, false);
        verText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = ui.dp(4);
        box.addView(verText, vlp);

        return box;
    }

    /** 刷新首页引导（历史变化后调用），保持在原位置。 */
    private void refreshHome() {
        if (homeBox == null || homeBox.getParent() == null) return;
        ViewGroup parent = (ViewGroup) homeBox.getParent();
        int idx = parent.indexOfChild(homeBox);
        parent.removeViewAt(idx);
        homeBox = buildHomeBox();
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = ui.dp(14);
        parent.addView(homeBox, idx, hlp);
        // 重建后红点/按钮文案要重新同步（新的 updateDot / updateBtnField 是新的对象）
        refreshUpdateDot();
    }

    /** 一条历史记录：标题 + 平台 + 相对时间；点按重解析，长按删除。 */
    private View historyRow(final History.Item it) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = ui.dp(8);
        row.setPadding(0, pad, 0, pad);
        row.setBackground(ui.rippleBg(8));

        TextView badge = ui.text(Engine.platformLabel(it.platform), 10.5f, ui.accent, true);
        badge.setBackground(ui.round(ui.accentContainer, 6));
        badge.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
        row.addView(badge);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(10);
        TextView title = ui.text(it.title == null || it.title.isEmpty() ? it.url : it.title, 13, ui.ink, false);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(title);
        TextView sub = ui.text(relTime(it.at), 11, ui.faint, false);
        texts.addView(sub);
        row.addView(texts, tlp);

        row.setOnClickListener(v -> {
            input.setText(it.url);
            input.setSelection(it.url.length());
            startParse(it.url);
        });
        row.setOnLongClickListener(v -> {
            Prefs p = new Prefs(this);
            p.setHistoryJson(History.remove(p.historyJson(), it.url));
            refreshHome();
            say("已删除这条记录");
            return true;
        });
        return row;
    }

    /** 从封面采样主色：缩小后取高饱和像素求平均，再提亮保证在深色底上可读。 */
    private static int extractAccent(Bitmap bmp) {
        try {
            Bitmap small = Bitmap.createScaledBitmap(bmp, 24, 24, false);
            long r = 0, g = 0, b = 0, n = 0;
            for (int y = 0; y < small.getHeight(); y++) {
                for (int x = 0; x < small.getWidth(); x++) {
                    int c = small.getPixel(x, y);
                    int cr = android.graphics.Color.red(c);
                    int cg = android.graphics.Color.green(c);
                    int cb = android.graphics.Color.blue(c);
                    int max = Math.max(cr, Math.max(cg, cb));
                    int min = Math.min(cr, Math.min(cg, cb));
                    int sat = max == 0 ? 0 : (max - min) * 255 / max;
                    if (sat < 45 || max < 60 || max > 245) continue; // 跳过灰/黑/白
                    r += cr; g += cg; b += cb; n++;
                }
            }
            if (n == 0) return 0;
            int ar = (int) (r / n), ag = (int) (g / n), ab = (int) (b / n);
            // 提亮到与深色背景有足够对比（向 0xFF 靠拢 35%）
            ar = ar + (255 - ar) * 35 / 100;
            ag = ag + (255 - ag) * 35 / 100;
            ab = ab + (255 - ab) * 35 / 100;
            return android.graphics.Color.rgb(ar, ag, ab);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String relTime(long at) {
        long d = System.currentTimeMillis() - at;
        if (d < 60_000) return "刚刚";
        if (d < 3_600_000) return (d / 60_000) + " 分钟前";
        if (d < 86_400_000) return (d / 3_600_000) + " 小时前";
        if (d < 7 * 86_400_000) return (d / 86_400_000) + " 天前";
        return new java.text.SimpleDateFormat("MM-dd", java.util.Locale.US).format(new java.util.Date(at));
    }

    private void say(String text) {
        hint.setText(text == null ? "" : text);
        boolean err = text != null && (text.startsWith("失败") || text.contains("失败") || text.contains("错误"));
        hint.setTextColor(err ? ui.danger : ui.muted);
    }

    private String clipText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                return cs == null ? "" : cs.toString().trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static final java.util.regex.Pattern LINK_TOKEN =
            java.util.regex.Pattern.compile("(https?://\\S+)|(BV[0-9A-Za-z]{10})");

    /** 从一整段剪贴板文本里挑出链接；找不到返回 null。 */
    private static String extractLink(String s) {
        String link = Engine.firstLink(s);
        if (link != null) return link;
        java.util.regex.Matcher m = LINK_TOKEN.matcher(s == null ? "" : s);
        return m.find() ? m.group() : null;
    }

    /** 启动时：剪贴板里已经有 B 站链接就直接解析。 */
    private void readClipboard() {
        // 只填进输入框，不自动解析（要手动点「解析」）
        String link = extractLink(clipText());
        if (link != null) input.setText(link);
    }

    /**
     * 有没有可用网络。manifest 里已经声明了 ACCESS_NETWORK_STATE，
     * 但之前全项目没用过 —— 这里补上：离线时直接告诉用户，
     * 省得干等一串接口超时。
     */
    private boolean online() {
        try {
            android.content.Context ctx = getApplicationContext();
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true; // 拿不到状态就别拦用户
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) return false;
            android.net.NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            if (cap == null) return false;
            return cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable t) {
            return true;
        }
    }

    private void pasteFromClipboard() {
        String s = clipText();
        if (s.isEmpty()) {
            say("剪贴板是空的");
            input.requestFocus();
            return;
        }
        String link = extractLink(s);
        input.setText(link != null ? link : s);
        input.setSelection(input.getText().length());
        if (link == null) {
            say("没识别到链接，已原样粘贴");
        } else {
            say("已粘贴，点「解析」开始");
        }
        input.requestFocus();
    }

    // ---------------- 进度 ----------------

    private void showProgress(int pct, String stage, String detail) {
        boolean wasGone = progressHolder.getVisibility() != View.VISIBLE;
        progressHolder.setVisibility(View.VISIBLE);
        progressPanel.setVisibility(View.VISIBLE);
        if (wasGone) animateIn(progressHolder);
        progressStage.setText(stage);
        progressPct.setText(pct + "%");
        boolean hasDetail = detail != null && !detail.isEmpty();
        progressDetail.setText(hasDetail ? detail : "");
        progressDetail.setVisibility(hasDetail ? View.VISIBLE : View.GONE);
        progressStrip.setProgress(pct);
    }
    private void hideProgress() {
        progressPanel.setVisibility(View.GONE);
        progressHolder.setVisibility(View.GONE);
        progressStrip.reset();
    }

    /**
     * 下载全部完成后的界面状态。
     *
     * 关键：不要把进度面板藏掉 —— 用户要能一直看到「已保存 N 个」。
     * 进度条画满，文案改成完成态，下面列出下载记录。
     */
    private void finishDownloadUi() {
        downloadPolling = false;
        sawTask = false;
        bootWaitMs = 0;
        // 停掉可能还在排队的轮询回调：finish 只应在真正结束时调用一次
        main.removeCallbacks(pollDownload);
        int saved = DownloadService.totalSaved();
        String err = DownloadService.roundError();
        if (saved <= 0 && err.isEmpty()) {
            hideProgress();
            return;
        }
        progressHolder.setVisibility(View.VISIBLE);
        progressPanel.setVisibility(View.VISIBLE);
        progressStrip.setProgress(saved > 0 ? 100 : 0);
        if (saved > 0 && !err.isEmpty()) {
            // 部分成功：有文件存下来了，但也有失败的，不能只说「下载完成」
            progressStage.setText("部分完成 · 已保存 " + saved + " 个");
            progressPct.setText("100%");
            progressDetail.setText(err);
            progressDetail.setVisibility(View.VISIBLE);
            say(err);
        } else if (saved > 0) {
            progressStage.setText("下载完成 · 已保存 " + saved + " 个");
            progressPct.setText("100%");
            progressDetail.setText("保存在「" + Downloader.destLabel(this) + "」");
            progressDetail.setVisibility(View.VISIBLE);
            say("下载完成，共保存 " + saved + " 个文件");
        } else {
            // 失败要明确说出来，不能显示成「下载完成」——
            // 之前这里用的是进程级累计数，上一轮成功的数量会让这一轮的失败显示成成功。
            progressStage.setText("下载失败");
            progressPct.setText("—");
            progressDetail.setText(err);
            progressDetail.setVisibility(View.VISIBLE);
            say("下载失败：" + err);
        }
    }

    /** 内容出现时淡入 + 上移，避免硬切。 */
    private void animateIn(View v) {
        v.setAlpha(0f);
        v.setTranslationY(ui.dp(10));
        v.animate().alpha(1f).translationY(0f).setDuration(240).start();
    }

    /** 解析期间锁住解析按钮和历史 chips（带淡入淡出）。 */
    private void lockUi(boolean locked) {
        if (parseBtn != null) {
            parseBtn.animate().alpha(locked ? 0.45f : 1f).setDuration(180).start();
            parseBtn.setEnabled(!locked);
        }
    }

    // ---------------- 解析 ----------------

    private void startParse(String text) {
        if (busy) return;
        lastLink = text == null ? "" : text.trim();
        if (text == null || text.trim().isEmpty()) {
            say("请先粘贴链接");
            return;
        }
        if (!online()) {
            say("没有网络连接");
            return;
        }
        hideProgress();
        busy = true;
        lockUi(true);
        say("");
        showSkeleton(true);
        if (homeBox != null) homeBox.setVisibility(View.GONE);
        final Prefs prefs = new Prefs(this);
        final String url = lastLink;
        final int gen = ++parseGen;
        parseFuture = pool.submit(() -> {
            try {
                // 主页分支统一在这里探测，并且**所有成功分支都走同一个 recordHistory**，
                // 从结构上避免「解析成功但忘了写历史」的问题。
                if (Platforms.KUAISHOU.equals(Platforms.detect(text))) {
                    try {
                        final KuaishouApi.ProfileResult profile = KuaishouApi.parseProfile(text);
                        recordHistory(url, profile.title, Platforms.KUAISHOU, profile.cover);
                        main.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (gen != parseGen) return;
                            openProfile(text, profile);
                        });
                        return;
                    } catch (Exception notProfile) {
                        // 单作品链接：parseProfile 会抛「没有作品列表」，落回正常解析
                    }
                }
                if (Platforms.BILI.equals(Platforms.detect(text))
                        && BiliSpaceApi.looksLikeSpace(text)) {
                    try {
                        final BiliSpaceApi.SpaceResult space = BiliSpaceApi.parseSpace(text);
                        recordHistory(url, space.title, Platforms.BILI, space.cover);
                        main.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (gen != parseGen) return;
                            openBiliSpace(text, space);
                        });
                        return;
                    } catch (Exception notSpace) {
                        // b23.tv 视频短链或主页暂时不可用：落回单视频解析
                    }
                }
                final Parsed r = Engine.parseAuto(text, prefs);
                recordHistory(url, r.title, r.platform, r.cover);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    if (gen != parseGen) return; // 已被取消，别再改界面
                    applyParsed(r);
                });
            } catch (Exception e) {
                final String msg = Net.describe(e);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    if (gen != parseGen) return;
                    showSkeleton(false);
                    if (homeBox != null) homeBox.setVisibility(View.VISIBLE);
                    say(msg);
                    busy = false;
                    setButtonsEnabled(true);
                    lockUi(false);
                });
            }
        });
    }

    /**
     * 唯一的历史写入口：startParse 的每条成功分支都会调它。
     * 放在后台线程（SharedPreferences 线程安全），即使后续界面跳转/主题切换也不影响记录。
     */
    private void recordHistory(String url, String title, String platform, String cover) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            History.Item it = new History.Item();
            it.url = url.trim();
            it.title = title == null ? "" : title;
            it.platform = platform == null ? "" : platform;
            it.cover = cover == null ? "" : cover;
            it.at = System.currentTimeMillis();
            Prefs.get(getApplicationContext()).setHistoryJson(
                    History.add(Prefs.get(getApplicationContext()).historyJson(), it, 12));
        } catch (Throwable ignored) {
        }
    }

    /** 用户主动取消：打断正在跑的任务，晚到的结果按代次丢弃。 */
    private void cancelParse() {
        parseGen++;
        java.util.concurrent.Future<?> f = parseFuture;
        parseFuture = null;
        if (f != null) {
            try {
                f.cancel(true);
            } catch (Throwable ignored) {
            }
        }
        busy = false;
        showSkeleton(false);
        if (homeBox != null) homeBox.setVisibility(View.VISIBLE);
        setButtonsEnabled(true);
        lockUi(false);
        say("已取消解析");
    }

    /** 用「·」连接若干片段，空列表返回空串。 */
    private static String joinDot(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) continue;
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(p);
        }
        return sb.toString();
    }

    /** 一行骨架：左边按比例呼吸的灰条，右边留白。 */
    private View skelRow(float ratio, float heightDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = ui.dp(10);
        row.setLayoutParams(rlp);

        View bar = new View(this);
        bar.setBackground(ui.round(ui.surfaceContainerHigh, 6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ui.dp(heightDp));
        blp.weight = Math.max(0.01f, ratio);
        row.addView(bar, blp);

        View filler = new View(this);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, 1);
        flp.weight = Math.max(0.01f, 1f - ratio);
        row.addView(filler, flp);

        android.animation.ObjectAnimator a =
                android.animation.ObjectAnimator.ofFloat(bar, "alpha", 1f, 0.4f);
        a.setDuration(760);
        a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        a.start();
        skAnims.add(a);
        return row;
    }

    private void showSkeleton(boolean show) {
        if (skeletonBox == null) return;
        skeletonBox.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            resultBox.setVisibility(View.GONE);
        } else {
            for (android.animation.ObjectAnimator a : skAnims) a.cancel();
        }
    }

    private void applyParsed(Parsed r) {
        // 之前这里的封面要等新图下载完才换，用户会先看到上一条的封面 —— 先清掉再重载
        cover.setImageDrawable(null);
        loadCover(r.cover);
        current = r;
        // 历史由 startParse 的 recordHistory 统一写入（不再在这里重复写）
        currentTitle = r.title;
        currentPic = r.cover;
        qualities = r.qualities;
        boolean pureGallery = "images".equals(r.kind) && r.images != null && !r.images.isEmpty();
        boolean mixed = r.mixed;

        String platformLabel = Engine.platformLabel(r.platform);
        videoTitle.setText(r.title.isEmpty() ? platformLabel + "作品" : r.title);

        // 主行：作者 + 平台徽章（官方图标 + 平台软色）
        authorName.setText(r.author.isEmpty() ? platformLabel : r.author);
        badgeHolder.removeAllViews();
        badgeHolder.addView(ui.platformBadge(r.platform, platformLabel));

        // 参数行：只放用户关心的数字，接口/内核挪到次级操作行
        List<String> facts = new ArrayList<>();
        if (pureGallery) {
            facts.add("图文 " + r.images.size() + " 张");
            if (r.audioUrl != null && !r.audioUrl.isEmpty()) facts.add("含背景音乐");
        } else if (mixed) {
            facts.add("视频 + " + r.images.size() + " 张图");
            if (r.durationMs > 0) facts.add(fmtDur(r.durationMs / 1000));
        } else {
            if (r.durationMs > 0) facts.add(fmtDur(r.durationMs / 1000));
            if (r.width > 0 && r.height > 0) facts.add(r.width + "×" + r.height);
        }
        if (r.isDash()) facts.add(r.bvid);
        videoMeta.setText(joinDot(facts));
        fillStatsChips(r);

        if (r.isDash()) {
            qualityBox.setVisibility(View.VISIBLE);
            fillQualities(r.qualities);
        } else {
            qualityBox.setVisibility(View.GONE);
            fillQualities(new ArrayList<>());
        }

        ProviderInfo used = Engine.providerById(r.providerId);
        StringBuilder via = new StringBuilder();
        if (used != null) via.append(used.name);
        if (r.coreVersion > 0) {
            if (via.length() > 0) via.append(" · ");
            via.append("内核 v").append(r.coreVersion);
        }
        if (via.length() > 0) via.append(" · ");
        via.append("长按封面更多操作");
        viaText.setText(via.toString());

        // 图集和混合媒体都进统一预览页（左右滑动看完所有内容），所以不需要单独的「查看图集」按钮
        galleryBtn.setVisibility(View.GONE);

        if (pureGallery) {
            playBtn.setText("预览 " + r.images.size() + " 张图");
            downloadBtn.setText("保存 " + r.images.size() + " 张图");
        } else if (mixed) {
            playBtn.setText("预览全部");
            downloadBtn.setText("保存全部");
        } else {
            playBtn.setText("播放");
            downloadBtn.setText("下载");
        }

        // 拿到作者主页 ID 或 URL 就显示「进入主页」按钮
        boolean hasHome = (r.authorMid != null && !r.authorMid.isEmpty())
                || (r.authorHomeUrl != null && !r.authorHomeUrl.isEmpty());
        authorHomeBtn.setVisibility(hasHome ? View.VISIBLE : View.GONE);
        if (hasHome) {
            authorHomeBtn.setText(Platforms.BILI.equals(r.platform)
                    ? "进入 UP 主主页" : "进入作者主页");
        }

        showSkeleton(false);
        if (homeBox != null) homeBox.setVisibility(View.GONE);
        resultBox.setVisibility(View.VISIBLE);
        animateIn(resultBox);
        busy = false;
        setButtonsEnabled(true);
        lockUi(false);
        if (pureGallery) say("解析完成（图文，可保存原图）");
        else if (mixed) say("解析完成（视频 + " + r.images.size() + " 张图）");
        else say(r.isDash() ? "解析完成" : "解析完成（单文件）");
    }

    /** 统计胶囊行：各平台有的数字就渲染成独立胶囊，没有就整行隐藏。 */
    private void fillStatsChips(Parsed r) {
        statsRow.removeAllViews();
        Object[][] items = {
                {"播放", r.viewCount, "▶"},
                {"点赞", r.likeCount, "♥"},
                {"收藏", r.favoriteCount, "☆"},
                {"评论", r.commentCount, "💬"},
                {"分享", r.forwardCount, "↗"},
                {"投币", r.coinCount, "◉"},
                {"弹幕", r.danmakuCount, "弹"},
        };
        for (Object[] item : items) {
            long v = (Long) item[1];
            if (v <= 0) continue;
            TextView chip = ui.labelMedium((String) item[2] + " " + (String) item[0] + " " + fmtCount(v));
            chip.setTextColor(ui.onAccentContainer);
            chip.setBackgroundColor(ui.accentContainer);
            chip.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = ui.dp(6);
            statsRow.addView(chip, lp);
        }
        statsRow.setVisibility(statsRow.getChildCount() > 0 ? View.VISIBLE : View.GONE);
    }

    private void fillQualities(List<Quality> qs) {
        chipRow.removeAllViews();
        selectedChip = -1;
        if (qs.isEmpty()) return;
        for (int i = 0; i < qs.size(); i++) {
            Quality q = qs.get(i);
            String label = q.label + (q.frameRate != null && q.frameRate.contains("60") ? " 60" : "");
            TextView chip = ui.filterChip(label, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = ui.dp(6);
            final int index = i;
            chip.setOnClickListener(v -> selectChip(index));
            chipRow.addView(chip, lp);
        }
        selectChip(0);
    }

    private void selectChip(int index) {
        if (index < 0 || index >= qualities.size()) return;
        selectedChip = index;
        qn = qualities.get(index).qn;
        Prefs.get(this).setQn(qn);
        for (int i = 0; i < chipRow.getChildCount(); i++) {
            TextView c = (TextView) chipRow.getChildAt(i);
            boolean on = i == index;
            c.setBackground(on ? ui.round(ui.secondaryContainer, 8)
                    : ui.outline(android.graphics.Color.TRANSPARENT, 8, ui.line));
            c.setTextColor(on ? ui.onSecondaryContainer : ui.ink2);
        }
    }

    private void setButtonsEnabled(boolean on) {
        playBtn.setEnabled(on);
        downloadBtn.setEnabled(on);
        galleryBtn.setEnabled(on);
        playBtn.setAlpha(on ? 1f : 0.45f);
        downloadBtn.setAlpha(on ? 1f : 0.45f);
        galleryBtn.setAlpha(on ? 1f : 0.45f);
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = ui.dp(6);
        return lp;
    }

    private TextView moreChip(String label, Runnable action) {
        TextView chip = ui.assistChip(label);
        chip.setOnClickListener(v -> action.run());
        return chip;
    }

    /** 长按封面弹出的操作面板（替代原来拥挤的滚动 chip 行）。 */
    private void showCoverActions() {
        if (current == null) {
            say("先解析一条视频");
            return;
        }
        final android.app.Dialog sheet = new android.app.Dialog(this);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.round(ui.surfaceContainer, 20));
        panel.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));

        TextView title = ui.text("封面与链接", 14, ui.ink, true);
        title.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(10));
        panel.addView(title);

        String[][] actions = {
                {"复制视频链接", "复制解析出的播放直链"},
                {"下载封面", "保存封面到下载目录"},
                {"复制封面链接", "复制封面原图地址"}
        };
        final Runnable[] runs = {
                this::copyVideoLink, this::downloadCover, this::copyCoverLink
        };
        for (int i = 0; i < actions.length; i++) {
            final Runnable run = runs[i];
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
            row.setBackground(ui.rippleBg(10));
            row.addView(ui.text(actions[i][0], 14, ui.ink, true));
            row.addView(ui.text(actions[i][1], 11.5f, ui.muted, false));
            row.setOnClickListener(v -> {
                sheet.dismiss();
                run.run();
            });
            panel.addView(row);
            if (i < actions.length - 1) panel.addView(ui.divider());
        }

        sheet.setContentView(panel);
        android.view.Window w = sheet.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
        }
        if (isFinishing() || isDestroyed()) return;
        sheet.show();
    }

    private void copyText(String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("链接", s));
    }

    /** 复制当前视频直链（DASH 下是纯画面轨）。 */
    private void copyVideoLink() {
        if (busy || current == null) {
            say("先解析一条视频");
            return;
        }
        if ("images".equals(current.kind) && current.images != null && !current.images.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (String u : current.images) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(u);
            }
            copyText(sb.toString());
            say("已复制 " + current.images.size() + " 张原图链接");
            return;
        }
        if (!current.isDash()) {
            copyText(current.fileUrl);
            say("已复制视频直链（几小时后过期）");
            return;
        }
        busy = true;
        setButtonsEnabled(false);
        say("获取视频直链…");
        final String bv = current.bvid;
        final long fcid = current.cid;
        final int fqn = qn;
        netPool.execute(() -> {
            try {
                JSONObject data = Engine.getPlayUrl(bv, fcid, fqn);
                String url = null;
                JSONObject dash = data.optJSONObject("dash");
                if (dash != null) {
                    url = Engine.pickStream(dash, fqn).videoUrl;
                } else {
                    JSONArray durl = data.optJSONArray("durl");
                    if (durl != null && durl.length() > 0) url = durl.optJSONObject(0).optString("url", "");
                }
                if (url == null || url.isEmpty()) throw new Exception("没有可复制的视频地址");
                final String fUrl = url;
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    copyText(fUrl);
                    busy = false;
                    setButtonsEnabled(true);
                    say("已复制视频直链（纯画面，约 2 小时后过期）");
                });
            } catch (Exception e) {
                String msg = Net.describe(e);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    setButtonsEnabled(true);
                    say("复制失败：" + msg);
                });
            }
        });
    }

    private void downloadCover() {
        if (busy || currentPic.isEmpty()) return;
        busy = true;
        setButtonsEnabled(false);
        say("下载封面…");
        final String url = currentPic;
        final String name = (currentTitle.isEmpty() ? "bilibili" : currentTitle) + "_封面";
        netPool.execute(() -> {
            try {
                Downloader.saveImage(this, url, name);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    setButtonsEnabled(true);
                    say("封面已保存到「下载/BiliParser」");
                });
            } catch (Exception e) {
                String msg = Net.describe(e);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    setButtonsEnabled(true);
                    say("封面保存失败：" + msg);
                });
            }
        });
    }

    private void copyCoverLink() {
        if (currentPic.isEmpty()) {
            say("还没有封面地址");
            return;
        }
        copyText(currentPic);
        say("已复制封面原图链接");
    }

    private void loadCover(String url) {
        if (url == null || url.isEmpty()) return;
        Bitmap hit = coverCache.get(url);
        if (hit != null) {
            cover.setAlpha(1f);
            cover.setImageBitmap(hit);
            return;
        }
        final int gen = ++coverGen;
        netPool.execute(() -> {
            Bitmap bmp = fetchBitmap(url);
            if (bmp != null) {
                Bitmap fb = bmp;
                final int accent = new Prefs(this).dynamicColor() ? extractAccent(fb) : 0;
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    if (gen != coverGen) return;
                    // LruCache 非线程安全：put 必须和 get 一样回到主线程做
                    coverCache.put(url, fb);
                    cover.setImageBitmap(fb);
                    cover.setAlpha(0f);
                    cover.animate().alpha(1f).setDuration(320).start();
                    if (accent != 0 && progressStrip != null) {
                        progressStrip.setFillColor(accent);
                        progressPct.setTextColor(accent);
                    }
                });
            }
        });
    }


    private Bitmap fetchBitmap(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestProperty("User-Agent", Engine.uaFor(url));
            String ref = Engine.refererFor(url);
            if (ref != null) c.setRequestProperty("Referer", ref);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setInstanceFollowRedirects(true);
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 12 * 1024 * 1024) break;
                bos.write(buf, 0, n);
            }
            in.close();
            c.disconnect();
            byte[] data = bos.toByteArray();

            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (o.outWidth / (sample * 2) >= 720 && o.outHeight / (sample * 2) >= 360) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 更新 ----------------

    private void openUpdate() {
        startActivity(new Intent(this, UpdateActivity.class));
    }

    private void refreshUpdateDot() {
        Updater.Info info = Updater.cached(this);
        boolean show = info != null && info.newerThan(Updater.installedCode(this))
                && Prefs.get(this).skippedVersion() != info.versionCode;
        if (updateDot != null) updateDot.setVisibility(show ? View.VISIBLE : View.GONE);
        // 按钮文案也跟着变：光靠一个小红点不够明显
        if (updateBtnField != null) {
            updateBtnField.setText(show ? "发现新版本，点此更新" : "检查更新");
            updateBtnField.setTextColor(show ? ui.danger : ui.accent);
        }
    }

    /** 启动先看缓存清单（能秒弹），再后台静默刷新一次。 */
    private void checkUpdateOnLaunch() {
        refreshUpdateDot();
        Updater.Info cachedInfo = Updater.cached(this);
        if (cachedInfo != null) maybeShowUpdateDialog(cachedInfo);
        updatePool.execute(() -> {
            // 解析内核：有新版就下载、校验、立即启用，全程不用安装
            try {
                final int appliedCore = Updater.checkAndApplyCore(this);
                if (appliedCore > 0) {
                    main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                        say("解析内核已更新到 v" + appliedCore + "（免安装，已生效）");
                        refreshUpdateDot();
                    });
                }
            } catch (Exception ignored) {
                // 内核检查失败不打扰用户
            }
            long lastCheck = Prefs.get(this).updateCheckAt();
            boolean due = lastCheck == 0
                    || System.currentTimeMillis() - lastCheck > 24L * 3600 * 1000;
            if (!due) {
                // 一天内已查过：只用缓存，不重复打 raw
                if (Updater.cached(this) != null) main.post(this::refreshUpdateDot);
                return;
            }
            try {
                final Updater.Info info = Updater.fetchVerified(this, Updater.source(this));
                Updater.cache(this, info);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    refreshUpdateDot();
                    maybeShowUpdateDialog(info);
                });
            } catch (Exception ignored) {
                // 静默失败：没网 / 源没配好时都不打扰用户
            }
        });
    }

    private void maybeShowUpdateDialog(final Updater.Info info) {
        if (info == null || updateDialogShown) return;
        if (!info.newerThan(Updater.installedCode(this))) return;
        if (Prefs.get(this).skippedVersion() == info.versionCode) return;
        updateDialogShown = true;
        StringBuilder msg = new StringBuilder();
        msg.append("当前 v").append(Updater.installedName(this));
        msg.append("  →  新版 v").append(info.versionName)
                .append("（").append(info.versionCode).append("）");
        if (!info.sizeLabel().isEmpty()) msg.append("  ·  ").append(info.sizeLabel());
        if (!info.changelog.isEmpty()) msg.append("\n\n").append(info.changelog);
        ui.dialog("发现新版本", msg.toString(), "去更新", this::openUpdate, "稍后");
    }

    // ---------------- 播放 ----------------

    private void startPlay() {
        if (busy || current == null) return;
        // 有图有视频（混合媒体）或纯图集 → 进统一预览页：左右滑动看完所有内容。
        // 以前是二选一（看图集 就播不了视频），现在图片和视频在同一个列表里。
        if (current.mixed || ("images".equals(current.kind) && current.images != null && !current.images.isEmpty())) {
            openPreview();
            return;
        }
        if (!current.isDash()) {
            Stream simple = new Stream();
            simple.videoUrl = current.fileUrl;
            simple.audioUrl = null;
            playStream(simple);
            return;
        }
        busy = true;
        setButtonsEnabled(false);
        say("获取播放地址…");
        final String bv = current.bvid;
        final long fcid = current.cid;
        final int fqn = qn;
        netPool.execute(() -> {
            try {
                JSONObject data = Engine.getPlayUrl(bv, fcid, fqn);
                Stream stream = resolveStream(data);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    setButtonsEnabled(true);
                    playStream(stream);
                });
            } catch (Exception e) {
                String msg = Net.describe(e);
                main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    setButtonsEnabled(true);
                    say("播放失败：" + msg);
                });
            }
        });
    }

    private void openGallery() {
        if (current == null || current.images == null || current.images.isEmpty()) return;
        Intent it = new Intent(this, GalleryActivity.class);
        it.putStringArrayListExtra(GalleryActivity.EXTRA_IMAGES, new ArrayList<>(current.images));
        it.putExtra(GalleryActivity.EXTRA_TITLE, currentTitle);
        it.putExtra(GalleryActivity.EXTRA_AUDIO, current.audioUrl == null ? "" : current.audioUrl);
        try {
            startActivity(it);
        } catch (Exception e) {
            say("打不开图集：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /**
     * 从结果卡「进入主页」：
     * - B站/快手有 authorMid → 进 App 内主页作品列表（可翻页/点开）
     * - 其他平台或没有 mid 但有 URL → 用系统打开作者主页（装了对应 App 会直接接管，否则浏览器）
     */
    private void openAuthorHome() {
        if (current == null) return;
        boolean internal = current.authorMid != null && !current.authorMid.isEmpty()
                && (Platforms.BILI.equals(current.platform) || Platforms.KUAISHOU.equals(current.platform));
        if (internal) {
            Intent it = new Intent(this, ProfileActivity.class);
            it.putExtra(ProfileActivity.EXTRA_PLATFORM, current.platform);
            it.putExtra(ProfileActivity.EXTRA_MID, current.authorMid);
            startActivityProfile(it);
            return;
        }
        String url = current.authorHomeUrl;
        if (url == null || url.isEmpty()) {
            say("这个接口没返回作者主页信息");
            return;
        }
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable ignored) {
            say("打不开作者主页：" + url);
        }
    }

    /** 打开快手主页作品列表页；已解析结果走静态传递，避免重复请求。 */
    private void openProfile(String link, KuaishouApi.ProfileResult result) {
        ProfileActivity.pending = result;
        Intent it = new Intent(this, ProfileActivity.class);
        it.putExtra(ProfileActivity.EXTRA_LINK, link);
        it.putExtra(ProfileActivity.EXTRA_PLATFORM, Platforms.KUAISHOU);
        startActivityProfile(it);
    }

    /** 打开 B 站个人主页作品列表页。 */
    private void openBiliSpace(String link, BiliSpaceApi.SpaceResult space) {
        ProfileActivity.pendingBili = space;
        Intent it = new Intent(this, ProfileActivity.class);
        it.putExtra(ProfileActivity.EXTRA_LINK, link);
        it.putExtra(ProfileActivity.EXTRA_PLATFORM, Platforms.BILI);
        startActivityProfile(it);
    }

    private void startActivityProfile(Intent it) {
        try {
            startActivity(it);
        } finally {
            busy = false;
            showSkeleton(false);
            if (homeBox != null) homeBox.setVisibility(View.VISIBLE);
            setButtonsEnabled(true);
            lockUi(false);
        }
    }

    /**
 * 打开统一预览页：图片和视频在同一个列表里，左右滑动看完。
 *
 * 视频直链可能是 DASH（B 站），要现取一次播放地址才能播；
 * 取不到也不影响预览 —— 视频页会显示封面，占位不空着。
 */
    private void openPreview() {
        if (current == null) return;
        final Parsed r = current;
        List<String> imgs = new ArrayList<>();
        if (r.images != null) {
            for (String s : r.images) {
                if (s != null && !s.isEmpty()) imgs.add(s);
            }
        }
        final PreviewMedia.Video video = buildPreviewVideo(r);
        if (video == null && imgs.isEmpty()) {
            say("没有可预览的内容");
            return;
        }
        try {
            // srcUrl：下载时要靠它重新解析拿新直链（抖音/微博/X 的直链几小时就过期）
            String json = new PreviewMedia(video, imgs, currentTitle, lastLink).toJson().toString();
            Intent it = new Intent(this, MediaPreviewActivity.class);
            it.putExtra(MediaPreviewActivity.EXTRA_MEDIA, json);
            it.putExtra(MediaPreviewActivity.EXTRA_TITLE, currentTitle);
            startActivity(it);
        } catch (Exception e) {
            say("打不开预览：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /** 组装预览页里的视频项；B 站 DASH 只传 bvid/cid，直链由预览页在播放时现取。 */
    private PreviewMedia.Video buildPreviewVideo(final Parsed r) {
        if (r.fileUrl != null && !r.fileUrl.isEmpty()) {
            // 单文件视频：直链已经在手
            return new PreviewMedia.Video(r.fileUrl, r.cover, "", currentTitle,
                    "gif".equals(r.kind), "", 0, 0);
        }
        if (r.isDash()) {
            // B 站 DASH：预览页点「播放」时现取地址（直链几小时就过期，现取现用）
            return new PreviewMedia.Video("", r.cover, "", currentTitle, false,
                    r.bvid, r.cid, qn);
        }
        return null;
    }

    private void playStream(Stream s) {
        Intent it = new Intent(this, PlayerActivity.class);
        it.putExtra(PlayerActivity.EXTRA_VIDEO, s.videoUrl);
        it.putExtra(PlayerActivity.EXTRA_AUDIO, s.audioUrl);
        it.putExtra(PlayerActivity.EXTRA_TITLE, currentTitle);
        // X / 推特的「动图」是无声 mp4，按 gif 处理：自动循环，不出「播放结束」
        it.putExtra(PlayerActivity.EXTRA_LOOP, current != null && "gif".equals(current.kind));
        try {
            startActivity(it);
        } catch (Exception e) {
            say("打不开播放器：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    // ---------------- 下载 ----------------

    private void enqueueDownload(Parsed r, int qn, String name) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("title", name);
            o.put("kind", r.kind);
            o.put("fileUrl", r.fileUrl == null ? "" : r.fileUrl);
            o.put("bvid", r.bvid == null ? "" : r.bvid);
            o.put("cid", r.cid);
            o.put("qn", qn);
            // 带上原始分享链接：抖音/微博的直链几小时就过期，
            // 下载前拿它重新解析一次才能拿到有效地址。
            o.put("srcUrl", lastLink == null ? "" : lastLink);
            o.put("platform", r.platform == null ? "" : r.platform);
            org.json.JSONArray imgs = new org.json.JSONArray();
            if (r.images != null) {
                for (String u : r.images) imgs.put(u);
            }
            o.put("images", imgs);
            Intent it = new Intent(this, DownloadService.class);
            it.putExtra(DownloadService.EXTRA_JSON, o.toString());
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(it);
            else startService(it);
            // Service 是异步启动的：给轮询一段宽限期等它起来，
            // 不然第一次轮询就看到「没任务」→ 进度条闪一下就消失。
            bootWaitMs = 5000;
            sawTask = false;
            pollStartAt = System.currentTimeMillis();
            if (!downloadPolling) {
                downloadPolling = true;
                main.post(pollDownload);
            }
        } catch (Exception e) {
            say("起后台下载失败：" + Net.describe(e));
        }
    }

    /** 是否已有轮询循环在跑（避免多次 enqueue 叠加出多个循环）。 */
    private boolean downloadPolling = false;

    /** Android 13+ 通知权限需运行时申请，否则前台服务无可见通知、容易被系统杀掉。 */
    private void ensureNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        try {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1001);
        } catch (Throwable ignored) {
        }
    }

    private void startDownload() {
        if (busy || current == null) return;
        ensureNotificationPermission();
        busy = true;
        setButtonsEnabled(false);
        showProgress(0, "准备中…", "");
        final Parsed r = current;
        final int fqn = qn;
        final String name = currentTitle.isEmpty() ? "video" : currentTitle;

        // 开新一轮：本次下载的计数从头算。
        // 混合媒体（视频 + 图片）是同一批，要算进同一轮 —— 所以在起任务前只开一次。
        DownloadService.startRound();

        // 混合媒体：视频 + 图片各起一个后台下载任务，用户点「保存全部」= 两边都保存
        if (r.mixed && r.fileUrl != null && !r.fileUrl.isEmpty()
                && r.images != null && !r.images.isEmpty()) {
            enqueueDownload(r, qn, name);
            // 把同一条解析结果"伪装"成纯图文，走 images 分支再起一个任务
            Parsed imgOnly = new Parsed();
            imgOnly.kind = "images";
            imgOnly.images = r.images;
            imgOnly.title = r.title;
            imgOnly.platform = r.platform;
            enqueueDownload(imgOnly, qn, name);
        } else {
            enqueueDownload(r, qn, name);
        }
        busy = false;
        setButtonsEnabled(true);
        // 下载任务已经接管了进度条（轮询 DownloadService.pct），这里不 hide
        say("下载已加入后台队列；进度显示在本页下方，完成会弹通知。");
    }

    /** 老视频只给 durl，没有 dash；两种都兜住，避免 pickStream 空指针。 */
    private Stream resolveStream(JSONObject play) throws Exception {
        if (play == null) throw new Exception("接口没有返回播放数据");
        JSONObject dash = play.optJSONObject("dash");
        if (dash != null) return Engine.pickStream(dash, qn);
        JSONArray durl = play.optJSONArray("durl");
        if (durl != null && durl.length() > 0) {
            JSONObject first = durl.optJSONObject(0);
            String url = first == null ? "" : first.optString("url", "");
            if (url.isEmpty()) throw new Exception("没有可播放的地址");
            Stream s = new Stream();
            s.videoUrl = url;
            s.audioUrl = null;
            return s;
        }
        throw new Exception("没有拿到播放流（可能是付费/地区限制）");
    }

    private static String fmtDur(long sec) {
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.US, "%d:%02d", m, s);
    }

    /** 数字缩写：314033 → 31.4万，<1万原样。 */
    private static String fmtCount(long n) {
        if (n < 10000) return String.valueOf(n);
        if (n < 100000000) {
            double w = n / 10000.0;
            return (w >= 100 ? String.valueOf((int) w) : String.format(Locale.US, "%.1f", w)) + "万";
        }
        return String.format(Locale.US, "%.1f", n / 100000000.0) + "亿";
    }
}
