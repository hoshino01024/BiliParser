package app.biliparse;

import app.biliparse.model.ProviderInfo;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 设置：解析策略、接口测速、下载目录、主题。 */
public class SettingsActivity extends Activity {

    private static final int REQ_TREE = 1001;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Handler main = new Handler(Looper.getMainLooper());

    private Ui ui;
    private Prefs prefs;
    private LinearLayout root;
    private final Map<String, TextView> statusViews = new HashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        Engine.attach(this);
        applyChrome();
        build();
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

    private void build() {
        statusViews.clear();
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.bg);
        scroll.setFillViewport(true);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(40));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(ui.topBar("设置", R.drawable.ic_arrow_back, this::finish));

        // ---- 更新 ----
        Button checkUpd = new Button(this);
        checkUpd.setText("检查更新（当前 v" + versionName() + "）");
        ui.styleOutlined(checkUpd);
        LinearLayout.LayoutParams cu = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(42));
        cu.topMargin = ui.dp(2);
        root.addView(checkUpd, cu);
        checkUpd.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, UpdateActivity.class)));

        // ---- 解析策略 ----
        root.addView(ui.sectionTitle("解析策略"));
        LinearLayout strategyCard = ui.filledCard();
        strategyCard.addView(radioRow("自动选择", "解析前按测速结果挑最快的接口，失败自动换下一个",
                "auto".equals(prefs.strategy()), () -> setStrategy("auto")));
        strategyCard.addView(ui.divider());
        strategyCard.addView(radioRow("手动指定", "优先用你选的接口；它失败时仍会自动切到其他接口",
                "manual".equals(prefs.strategy()), () -> setStrategy("manual")));
        root.addView(strategyCard);

        // ---- 指定接口（默认收起，点标题展开） ----
        LinearLayout pickerBox = new LinearLayout(this);
        pickerBox.setOrientation(LinearLayout.VERTICAL);
        for (String pk : Engine.platforms()) {
            if (Engine.providersFor(pk).isEmpty()) continue;
            pickerBox.addView(platformPicker(pk, Engine.platformLabel(pk)));
        }
        root.addView(collapsible("指定接口", "按平台挑接口；快手默认走本地解析", pickerBox));

        // ---- 接口测速（默认收起） ----
        LinearLayout speedBox = new LinearLayout(this);
        speedBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout speedCard = ui.filledCard();
        for (ProviderInfo p : Engine.providers()) {
            speedCard.addView(providerRow(p));
            speedCard.addView(ui.divider());
        }
        Button testAll = new Button(this);
        testAll.setText("一键测速");
        ui.styleButton(testAll, true);
        speedCard.addView(testAll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44)));
        testAll.setOnClickListener(v -> testAll());
        speedBox.addView(speedCard);

        Button clearSpeed = new Button(this);
        clearSpeed.setText("清除测速记录");
        ui.styleGhost(clearSpeed);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40));
        cslp.topMargin = ui.dp(4);
        speedBox.addView(clearSpeed, cslp);
        clearSpeed.setOnClickListener(v -> {
            prefs.clearSpeeds();
            for (TextView t : statusViews.values()) t.setText("未测速");
        });
        root.addView(collapsible("接口测速", "测一遍各接口的耗时，自动选择会参考", speedBox));

        // ---- 下载目录 ----
        root.addView(ui.sectionTitle("下载目录"));
        LinearLayout dlCard = ui.card();
        TextView path = ui.text(downloadLabel(), 13, ui.ink, false);
        path.setMaxLines(2);
        dlCard.addView(path);
        TextView dlHint = ui.text("选择的文件夹会长期记住；不选则存到「下载/BiliParser」", 12, ui.muted, false);
        dlHint.setPadding(0, ui.dp(6), 0, ui.dp(12));
        dlCard.addView(dlHint);
        LinearLayout dlRow = new LinearLayout(this);
        dlRow.setOrientation(LinearLayout.HORIZONTAL);
        Button pick = new Button(this);
        pick.setText("选择文件夹");
        ui.styleButton(pick, false);
        dlRow.addView(pick, new LinearLayout.LayoutParams(0, ui.dp(44), 1f));
        Button reset = new Button(this);
        reset.setText("恢复默认");
        ui.styleGhost(reset);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(44));
        rlp.leftMargin = ui.dp(8);
        dlRow.addView(reset, rlp);
        dlCard.addView(dlRow);
        root.addView(dlCard);
        pick.setOnClickListener(v -> pickTree());
        reset.setOnClickListener(v -> {
            prefs.setDownloadTree("");
            path.setText(downloadLabel());
        });

        // ---- 下载模式 ----
        root.addView(ui.sectionTitle("下载模式（B站视频）"));
        LinearLayout modeCard = ui.filledCard();
        modeCard.addView(radioRow("稳定优先（推荐）",
                "用渐进式 MP4，不重封装，播放最流畅；清晰度通常不超过 720P",
                prefs.downloadMode() == 0, () -> setDownloadMode(0)));
        modeCard.addView(ui.divider());
        modeCard.addView(radioRow("高清优先",
                "DASH 取流后重编码去掉 B 帧，1080P 也不卡；下载更慢、更耗电",
                prefs.downloadMode() == 1, () -> setDownloadMode(1)));
        root.addView(modeCard);

        // ---- 外观 ----
        root.addView(ui.sectionTitle("外观"));
        LinearLayout themeCard = ui.filledCard();
        themeCard.addView(radioRow("跟随系统", "系统深色时自动变深",
                "system".equals(prefs.theme()), () -> setTheme("system")));
        themeCard.addView(ui.divider());
        themeCard.addView(radioRow("浅色", "", "light".equals(prefs.theme()), () -> setTheme("light")));
        themeCard.addView(ui.divider());
        themeCard.addView(radioRow("深色", "", "dark".equals(prefs.theme()), () -> setTheme("dark")));
        root.addView(themeCard);

        // 强调色预设
        root.addView(ui.sectionTitle("强调色"));
        LinearLayout accentCard = ui.filledCard();
        accentCard.addView(accentChipRow());
        accentCard.addView(ui.divider());
        accentCard.addView(radioRow("封面取色", "用封面主色作为进度条强调色",
                prefs.dynamicColor(), () -> {
                    prefs.setDynamicColor(!prefs.dynamicColor());
                    build();
                }));
        root.addView(accentCard);

        // ---- 关于 ----
        root.addView(ui.sectionTitle("关于"));
        LinearLayout about = ui.card();
        about.addView(ui.text("视频解析 " + versionName(), 14, ui.ink, true));
        about.addView(ui.text("B 站走官方接口时可下最高画质；抖音与备用接口来自第三方，链接会发送到对应服务。",
                12.5f, ui.muted, false));
        root.addView(about);

        setContentView(scroll);
    }

    private String versionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private String downloadLabel() {
        String tree = prefs.downloadTree();
        if (tree.isEmpty()) return "下载/BiliParser";
        try {
            String id = android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(tree));
            int colon = id.indexOf(':');
            String path = colon >= 0 ? id.substring(colon + 1) : id;
            return path.isEmpty() ? "已选择文件夹" : path;
        } catch (Exception e) {
            return "已选择文件夹";
        }
    }

    // ---------- 行组件 ----------

    private View radioRow(String title, String desc, boolean selected, Runnable onPick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        row.setBackground(ui.rippleBg(14));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView dot = new ImageView(this);
        dot.setImageDrawable(radioDot(selected));
        row.addView(dot, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(14);
        texts.addView(ui.text(title, 15, ui.ink, selected));
        if (desc != null && !desc.isEmpty()) {
            TextView d = ui.text(desc, 12, ui.muted, false);
            d.setPadding(0, ui.dp(3), 0, 0);
            texts.addView(d);
        }
        row.addView(texts, tlp);
        row.setOnClickListener(v -> onPick.run());
        return row;
    }

    private Drawable radioDot(boolean checked) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(ui.dp(2), checked ? ui.accent : ui.faint);
        ring.setColor(Color.TRANSPARENT);
        if (!checked) return ring;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(ui.accent);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{ring, dot});
        int inset = ui.dp(5);
        ld.setLayerInset(1, inset, inset, inset, inset);
        return ld;
    }

    private View platformPicker(String platform, String label) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, ui.dp(4));

        // 平台标题带官方图标，和首页徽章一致
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(4), ui.dp(8), 0, ui.dp(6));
        int icon = Ui.platformIcon(platform);
        if (icon != 0) {
            ImageView iv = new ImageView(this);
            iv.setImageResource(icon);
            iv.setColorFilter(Ui.platformColor(platform));
            head.addView(iv, new LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)));
        }
        TextView title = ui.text(label, 13, ui.muted, true);
        if (icon != 0) title.setPadding(ui.dp(6), 0, 0, 0);
        head.addView(title);
        box.addView(head);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        List<ProviderInfo> list = Engine.providersFor(platform);
        String chosen = prefs.provider(platform);

        TextView auto = ui.text("自动", 13, chosen.isEmpty() ? ui.onAccentContainer : ui.ink2, chosen.isEmpty());
        auto.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9));
        auto.setBackground(chosen.isEmpty() ? ui.round(ui.accentContainer, 20)
                : ui.outline(ui.surface, 20, ui.lineStrong));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.rightMargin = ui.dp(8);
        chips.addView(auto, alp);
        auto.setOnClickListener(v -> {
            prefs.setProvider(platform, "");
            build();
        });

        for (ProviderInfo p : list) {
            boolean on = p.id.equals(chosen);
            TextView chip = ui.text(p.name, 13, on ? ui.onAccentContainer : ui.ink2, on);
            chip.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9));
            chip.setBackground(on ? ui.round(ui.accentContainer, 20)
                    : ui.outline(ui.surface, 20, ui.lineStrong));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = ui.dp(8);
            chips.addView(chip, lp);
            chip.setOnClickListener(v -> {
                prefs.setProvider(platform, p.id);
                prefs.setStrategy("manual");
                build();
            });
        }
        box.addView(chips);
        return box;
    }

    /** 可折叠分组：默认收起，点标题行展开/收起（设置页里接口、测速两块用）。 */
    private View collapsible(String title, String summary, View content) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackground(ui.rippleBg(14));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = ui.sectionTitle(title);
        t.setPadding(0, ui.dp(12), 0, ui.dp(8));
        texts.addView(t);
        if (summary != null && !summary.isEmpty()) {
            TextView sub = ui.labelSmall(summary);
            sub.setTextColor(ui.muted);
            sub.setPadding(ui.dp(1), 0, 0, ui.dp(10));
            texts.addView(sub);
        }
        head.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = ui.text("\u25B8", 15, ui.muted, false);
        chev.setPadding(ui.dp(10), ui.dp(6), ui.dp(6), ui.dp(6));
        head.addView(chev);

        content.setVisibility(View.GONE);
        box.addView(head);
        box.addView(content);

        head.setOnClickListener(v -> {
            boolean expand = content.getVisibility() != View.VISIBLE;
            content.setVisibility(expand ? View.VISIBLE : View.GONE);
            chev.setText(expand ? "\u25BE" : "\u25B8");
        });
        return box;
    }

    private View providerRow(ProviderInfo p) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(12), ui.dp(10), ui.dp(8), ui.dp(10));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(ui.text(p.name, 14.5f, ui.ink, true));
        String designated = "";
        for (String pk : p.platforms) {
            if ("*".equals(pk)) continue;
            if (p.id.equals(prefs.provider(pk))) {
                designated = " · 已指定";
                break;
            }
        }
        TextView sub = ui.text(p.platformsLabel + designated,
                11.5f, ui.muted, false);
        sub.setPadding(0, ui.dp(2), 0, 0);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        long speed = prefs.speed(p.id);
        TextView status = ui.text(speed > 0 ? speed + " ms" : "未测速", 12.5f,
                speed > 0 ? ui.accent : ui.faint, false);
        row.addView(status);
        statusViews.put(p.id, status);

        Button one = new Button(this);
        one.setText("测速");
        ui.styleGhost(one);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38));
        olp.leftMargin = ui.dp(4);
        row.addView(one, olp);
        one.setOnClickListener(v -> testOne(p));
        return row;
    }

    // ---------- 测速 ----------

    private void testOne(ProviderInfo p) {
        TextView status = statusViews.get(p.id);
        if (status != null) status.setText("测速中…");
        pool.execute(() -> {
            String text;
            long ms = -1;
            try {
                ms = Engine.testProvider(p.id);
                prefs.setSpeed(p.id, ms);
                text = ms + " ms";
            } catch (Exception e) {
                text = "失败";
            }
            final String f = text;
            final long fm = ms;
            main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
                TextView tv = statusViews.get(p.id);
                if (tv != null) {
                    tv.setText(f);
                    tv.setTextColor(fm > 0 ? ui.accent : ui.danger);
                }
            });
        });
    }

    private void testAll() {
        for (ProviderInfo p : Engine.providers()) testOne(p);
    }

    // ---------- 设置项 ----------

    private void setStrategy(String v) {
        prefs.setStrategy(v);
        build();
    }

    private void setDownloadMode(int v) {
        prefs.setDownloadMode(v);
        build();
    }

    private void setTheme(String v) {
        prefs.setTheme(v);
        ui = new Ui(this);
        applyChrome();
        build();
    }

    /** 强调色选择：点击即生效并重建设置页与主题（返回主页也会用新 Ui）。 */
    private android.view.View accentChipRow() {
        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final String[][] items = {
                {"default", "默认蓝"}, {"teal", "黛青"}, {"vermilion", "朱砂"},
                {"indigo", "靛蓝"}, {"green", "墨绿"}
        };
        final int[] swatch = {
                0xFF415F91, 0xFF00695C, 0xFFB3261E, 0xFF3F51B5, 0xFF2E7D32
        };
        String cur = prefs.accent();
        for (int i = 0; i < items.length; i++) {
            final String key = items[i][0];
            TextView chip = ui.assistChip(items[i][1]);
            boolean on = key.equals(cur);
            chip.setBackground(on ? ui.round(ui.accentContainer, 8)
                                  : ui.outline(android.graphics.Color.TRANSPARENT, 8, ui.line));
            chip.setTextColor(on ? ui.onAccentContainer : ui.ink2);
            final int color = swatch[i];
            chip.setCompoundDrawablesWithIntrinsicBounds(ui.dotDrawable(color), null, null, null);
            chip.setCompoundDrawablePadding(ui.dp(6));
            chip.setOnClickListener(v -> {
                if (key.equals(prefs.accent())) return;
                prefs.setAccent(key);
                ui = new Ui(this);
                applyChrome();
                build();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = ui.dp(6);
            row.addView(chip, lp);
        }
        hsv.addView(row);
        return hsv;
    }

    private void pickTree() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            prefs.setDownloadTree("");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_TREE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            prefs.setDownloadTree(uri.toString());
            build();
        }
    }
}
