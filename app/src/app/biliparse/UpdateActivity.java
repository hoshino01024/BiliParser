package app.biliparse;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 更新页：进入即检查 → 显示新版本和更新说明 → 两种更新方式：
 * 「应用内更新」= 应用内下载后直接调起安装器（覆盖安装，数据保留）；
 * 「下载安装包」= 另存到 下载/BiliParser，留着自己装。
 */
public class UpdateActivity extends Activity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private Ui ui;
    private EditText sourceInput;
    private Button checkBtn;
    private TextView statusText;
    private LinearLayout resultPanel;
    private TextView latestText;
    private TextView sizeText;
    private TextView changelogText;
    private TextView coreStatusText;
    private TextView hotMsgText;
    private boolean coreBusy;
    private ProgressBar bar;
    private TextView pctText;

    private Updater.Info latest;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        Engine.attach(this);
        applyChrome();
        build();
        checkNow();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        super.onDestroy();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(ui.bg);
        w.setNavigationBarColor(ui.bg);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            int flags = 0;
            if (!ui.dark) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (android.os.Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }
    }

    // ---------------- UI ----------------

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.bg);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(40));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(ui.topBar("软件更新", R.drawable.ic_arrow_back, this::finish));

        // 当前版本
        LinearLayout versionCard = ui.card();
        TextView cur = ui.titleMedium("当前版本 v" + Updater.installedName(this)
                + "  ·  " + Updater.installedCode(this));
        versionCard.addView(cur);
        TextView hint = ui.bodyMedium("进入本页会自动检查更新。");
        hint.setTextColor(ui.ink2);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = ui.dp(6);
        versionCard.addView(hint, hlp);

        coreStatusText = ui.labelMedium("");
        coreStatusText.setTextColor(ui.ink2);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cslp.topMargin = ui.dp(6);
        versionCard.addView(coreStatusText, cslp);
        LinearLayout.LayoutParams vclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vclp.topMargin = ui.dp(10);
        root.addView(versionCard, vclp);

        // 更新源
        root.addView(ui.sectionTitle("更新源"));
        LinearLayout srcCard = ui.filledCard();
        LinearLayout srcInner = new LinearLayout(this);
        srcInner.setOrientation(LinearLayout.VERTICAL);
        srcInner.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));

        sourceInput = new EditText(this);
        sourceInput.setTextSize(12.5f);
        sourceInput.setTextColor(ui.ink);
        sourceInput.setHintTextColor(ui.faint);
        sourceInput.setHint(Updater.DEFAULT_SOURCE);
        sourceInput.setSingleLine(false);
        sourceInput.setMaxLines(3);
        sourceInput.setPadding(0, ui.dp(6), 0, ui.dp(6));
        String saved = Prefs.get(this).updateSource();
        sourceInput.setText(saved == null ? "" : saved);
        srcInner.addView(sourceInput);

        TextView srcNote = ui.labelMedium("留空 = 用默认源；也可以填自己的服务器 / 图床直链");
        srcNote.setPadding(0, ui.dp(4), 0, ui.dp(10));
        srcInner.addView(srcNote);

        LinearLayout srcBtns = new LinearLayout(this);
        srcBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button saveSrc = new Button(this);
        saveSrc.setText("保存");
        ui.styleOutlined(saveSrc);
        saveSrc.setOnClickListener(v -> {
            Prefs.get(this).setUpdateSource(sourceInput.getText().toString().trim());
            Prefs.get(this).setSkippedVersion(0);
            checkNow();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ui.dp(40), 1f);
        slp.rightMargin = ui.dp(8);
        srcBtns.addView(saveSrc, slp);

        Button resetSrc = new Button(this);
        resetSrc.setText("恢复默认");
        ui.styleGhost(resetSrc);
        resetSrc.setOnClickListener(v -> {
            Prefs.get(this).setUpdateSource("");
            sourceInput.setText("");
            sourceInput.setHint(Updater.DEFAULT_SOURCE);
            Prefs.get(this).setSkippedVersion(0);
            checkNow();
        });
        srcBtns.addView(resetSrc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40)));

        srcInner.addView(srcBtns);
        srcCard.addView(srcInner);
        root.addView(srcCard);

        // 检查
        root.addView(ui.sectionTitle("检查"));
        checkBtn = new Button(this);
        checkBtn.setText("立即检查更新");
        ui.styleButton(checkBtn, true);
        checkBtn.setOnClickListener(v -> checkNow());
        root.addView(checkBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44)));

        statusText = ui.bodyMedium("");
        statusText.setTextColor(ui.ink2);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = ui.dp(10);
        root.addView(statusText, stlp);

        // 下载进度
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(ui.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(ui.line));
        bar.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(6));
        blp.topMargin = ui.dp(12);
        root.addView(bar, blp);

        pctText = ui.labelMedium("");
        pctText.setVisibility(View.GONE);
        pctText.setPadding(0, ui.dp(4), 0, 0);
        root.addView(pctText);

        // 检查结果
        resultPanel = ui.card();
        resultPanel.setVisibility(View.GONE);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = ui.dp(16);
        root.addView(resultPanel, rlp);

        latestText = ui.titleMedium("");
        resultPanel.addView(latestText);

        sizeText = ui.labelMedium("");
        sizeText.setPadding(0, ui.dp(4), 0, 0);
        resultPanel.addView(sizeText);

        changelogText = ui.bodyMedium("");
        changelogText.setTextColor(ui.ink2);
        changelogText.setMaxLines(3);
        changelogText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams cllp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cllp.topMargin = ui.dp(10);
        resultPanel.addView(changelogText, cllp);
        changelogText.setOnClickListener(v -> {
            changelogText.setMaxLines(changelogText.getMaxLines() == 3 ? 200 : 3);
        });

        // ① 热更新：只下解析内核，装都不用装
        Button hotBtn = new Button(this);
        hotBtn.setText("热更新（解析内核，不用安装）");
        ui.styleButton(hotBtn, true);
        hotBtn.setOnClickListener(v -> hotUpdate());
        LinearLayout.LayoutParams hblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(46));
        hblp.topMargin = ui.dp(16);
        resultPanel.addView(hotBtn, hblp);

        // ② 应用内下载安装：界面/播放器改动必须走这条
        Button pkgBtn = new Button(this);
        pkgBtn.setText("应用内下载安装");
        ui.styleOutlined(pkgBtn);
        pkgBtn.setOnClickListener(v -> downloadAndInstall(false));
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(46));
        pblp.topMargin = ui.dp(8);
        resultPanel.addView(pkgBtn, pblp);

        hotMsgText = ui.labelMedium("");
        hotMsgText.setTextColor(ui.ink2);
        LinearLayout.LayoutParams hmlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hmlp.topMargin = ui.dp(12);
        resultPanel.addView(hotMsgText, hmlp);

        Button skip = new Button(this);
        skip.setText("跳过这个版本");
        ui.styleGhost(skip);
        skip.setOnClickListener(v -> {
            if (latest == null) return;
            Prefs.get(this).setSkippedVersion(latest.versionCode);
            resultPanel.setVisibility(View.GONE);
            statusText.setText("已跳过 v" + latest.versionName + "，下次有新版本还会提醒。");
        });
        LinearLayout.LayoutParams sklp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40));
        sklp.topMargin = ui.dp(4);
        resultPanel.addView(skip, sklp);

        setContentView(scroll);
        renderCoreStatus();
    }

    private void renderCoreStatus() {
        if (coreStatusText == null) return;
        coreStatusText.setText("解析内核 " + Engine.coreVersionLabel()
                + (Engine.hotActive() ? " · 热更已启用" : " · 内置"));
    }

    /** 热更新：只下载解析内核，校验后立即生效，不弹安装器。 */
    private void hotUpdate() {
        if (coreBusy) return;
        coreBusy = true;
        if (hotMsgText != null) {
            hotMsgText.setTextColor(ui.ink2);
            hotMsgText.setText("正在检查解析内核…");
        }
        pool.execute(() -> {
            String text;
            boolean ok = true;
            try {
                int applied = Updater.checkAndApplyCore(this);
                if (applied > 0) {
                    text = "解析内核已更新到 v" + applied + "，已生效，不用安装。";
                } else {
                    text = "解析内核已是最新（" + Engine.coreVersionLabel()
                            + "）。这次的改动在界面/播放器层，得用「应用内下载安装」。";
                }
            } catch (Exception e) {
                ok = false;
                text = "热更新失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final String f = text;
            final boolean fok = ok;
            main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                coreBusy = false;
                if (hotMsgText != null) {
                    hotMsgText.setText(f);
                    hotMsgText.setTextColor(fok ? ui.accent : ui.danger);
                }
                renderCoreStatus();
            });
        });
    }

    // ---------------- 检查 ----------------

    private void checkNow() {
        if (busy) return;
        busy = true;
        checkBtn.setEnabled(false);
        checkBtn.setAlpha(0.5f);
        statusText.setText("检查中…");
        resultPanel.setVisibility(View.GONE);
        final String source = Updater.source(this);
        pool.execute(() -> {
            try {
                Updater.Info info = Updater.fetchVerified(this, source);
                Updater.cache(this, info);
                main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    checkBtn.setEnabled(true);
                    checkBtn.setAlpha(1f);
                    render(info);
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    checkBtn.setEnabled(true);
                    checkBtn.setAlpha(1f);
                    statusText.setText("检查失败：" + msg
                            + "\n（更新源没配好时，可以在上面填自己的清单地址）");
                });
            }
        });
    }

    private void render(Updater.Info info) {
        latest = info;
        int installed = Updater.installedCode(this);
        if (!info.newerThan(installed)) {
            statusText.setText("已是最新版本（v" + info.versionName + " · " + info.versionCode + "）");
            resultPanel.setVisibility(View.GONE);
            return;
        }
        int skipped = Prefs.get(this).skippedVersion();
        statusText.setText(skipped == info.versionCode
                ? "新版本 v" + info.versionName + " 已跳过，可在下面直接更新"
                : "发现新版本 v" + info.versionName + "（" + info.versionCode + "）");
        latestText.setText("新版本 v" + info.versionName);
        StringBuilder sb = new StringBuilder();
        if (!info.sizeLabel().isEmpty()) sb.append("安装包约 ").append(info.sizeLabel());
        if (!sb.toString().isEmpty()) sb.append("  ·  ");
        sb.append("当前 v").append(Updater.installedName(this));
        // 清单签名状态：自定义源可能没有签名（用户自己填的地址不由我们的公钥担保）
        if (!info.signed) {
            sb.append("  ·  清单未签名");
        }
        sizeText.setText(sb.toString());
        changelogText.setText(info.changelog.isEmpty() ? "（清单里没有填更新内容）" : info.changelog);
        resultPanel.setVisibility(View.VISIBLE);
    }

    // ---------------- 下载 / 安装 ----------------

    private void downloadAndInstall(boolean savePackage) {
        if (busy || latest == null) return;
        if (!Updater.canInstall(this)) {
            ui.dialog("需要安装权限",
                    "Android 8 以上要允许「安装未知应用」才能装更新包。点「去授权」打开系统设置，找到「视频解析」允许即可。",
                    "去授权", () -> Updater.openInstallPermission(this), "取消");
            return;
        }
        final Updater.Info info = latest;
        final File dest = Updater.apkFile(this, info.versionCode);

        // 已经完整下过才复用：size 和 sha256 都要对得上，避免同版本不同内容 / 人为替换的包被装上
        if (dest.exists() && info.size > 0 && dest.length() == info.size) {
            try {
                if (Updater.sha256(dest).equalsIgnoreCase(info.sha256)) {
                    afterDownload(dest, info, savePackage, true);
                    return;
                }
            } catch (Exception ignored) {
                // 算 sha 失败就当没缓存，走正常下载
            }
        }

        busy = true;
        checkBtn.setEnabled(false);
        checkBtn.setAlpha(0.5f);
        bar.setVisibility(View.VISIBLE);
        bar.setProgress(0);
        pctText.setVisibility(View.VISIBLE);
        pctText.setText("准备下载…");
        statusText.setText("正在下载 v" + info.versionName + "…");

        pool.execute(() -> {
            try {
                Updater.download(this, info, dest, (pct, done, total) -> main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                    bar.setProgress(pct);
                    pctText.setText(pct + "%  ·  "
                            + (done / 1024) + " / " + (total / 1024) + " KB");
                }));
                main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    checkBtn.setEnabled(true);
                    checkBtn.setAlpha(1f);
                    bar.setVisibility(View.GONE);
                    pctText.setVisibility(View.GONE);
                    afterDownload(dest, info, savePackage, false);
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                    busy = false;
                    checkBtn.setEnabled(true);
                    checkBtn.setAlpha(1f);
                    bar.setVisibility(View.GONE);
                    pctText.setVisibility(View.GONE);
                    statusText.setText("下载失败：" + msg);
                });
            }
        });
    }

    private void afterDownload(final File apk, final Updater.Info info, boolean savePackage, boolean reused) {
        if (savePackage) {
            try {
                String where = Updater.saveToDownloads(this, apk,
                        "BiliParser-" + info.versionName + ".apk");
                statusText.setText("安装包已保存到「" + where + "」，点开文件即可安装。");
                ui.dialog("已保存安装包",
                        "已保存到「" + where + "」。\n也可以现在直接安装。",
                        "立即安装", () -> {
                            try {
                                Updater.install(this, apk);
                            } catch (Exception e) {
                                statusText.setText("调不起安装器：" + e.getMessage());
                            }
                        }, "稍后");
            } catch (Exception e) {
                statusText.setText("另存失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            return;
        }
        try {
            Updater.install(this, apk);
            statusText.setText(reused
                    ? "安装包已就绪，已调起安装器（覆盖安装即完成更新）。"
                    : "下载完成，已调起安装器（覆盖安装即完成更新）。");
        } catch (Exception e) {
            statusText.setText("调不起安装器：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }
}
