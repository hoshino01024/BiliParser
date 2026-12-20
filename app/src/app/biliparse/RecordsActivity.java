package app.biliparse;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 记录页：下载记录 + 解析记录。
 *
 * 需求来源：主界面的下载图标要改成「记录入口」，
 * 而且要能同时看到「下载了什么」和「解析过什么」，
 * 下载那部分还要能看出一共存了几个文件。
 *
 * 两个 Tab：
 * - 下载：按作品分组，显示每个作品存了几个文件、什么时间；底部给累计总数
 * - 解析：解析历史（链接 + 标题 + 时间），点一下重新解析
 */
public class RecordsActivity extends Activity {

    private static final int TAB_DOWNLOADS = 0;
    private static final int TAB_PARSES = 1;

    private Ui ui;
    private Prefs prefs;
    private int tab = TAB_DOWNLOADS;

    private LinearLayout tabRow;
    private LinearLayout listBox;
    private TextView summaryText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ui = new Ui(this);
        super.onCreate(savedInstanceState);
        applyChrome();
        prefs = Prefs.get(this);
        build();
        show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从别的入口回来时记录可能变了，刷新一下
        if (listBox != null) show();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(ui.bg);
        w.setNavigationBarColor(ui.bg);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            w.getDecorView().setSystemUiVisibility(0);
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
        }
    }

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.bg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(ui.dp(18), ui.dp(22), ui.dp(18), ui.dp(36));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶栏：返回 + 标题
        LinearLayout bar = ui.topBar("记录");
        bar.addView(ui.iconButton(R.drawable.ic_arrow_back, "返回", this::finish),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        root.addView(bar);

        // 两个 Tab
        tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trlp.topMargin = ui.dp(12);
        root.addView(tabRow, trlp);

        summaryText = ui.text("", 12.5f, ui.muted, false);
        summaryText.setPadding(0, ui.dp(10), 0, ui.dp(4));
        root.addView(summaryText);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);

        setContentView(scroll);
    }

    private void show() {
        if (tabRow == null) return;
        tabRow.removeAllViews();
        addTab("下载记录", TAB_DOWNLOADS);
        addTab("解析记录", TAB_PARSES);
        listBox.removeAllViews();
        if (tab == TAB_DOWNLOADS) showDownloads();
        else showParses();
    }

    private void addTab(String label, int id) {
        TextView chip = ui.filterChip(label, tab == id);
        chip.setOnClickListener(v -> {
            if (tab == id) return;
            tab = id;
            show();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = ui.dp(8);
        tabRow.addView(chip, lp);
    }

    // ---------------- 下载记录 ----------------

    private void showDownloads() {
        String json = prefs.downloadsJson();
        List<DownloadLog.Item> items = DownloadLog.parse(json);
        int total = DownloadLog.totalCount(json);
        summaryText.setText(total > 0
                ? "共保存 " + total + " 个文件 · " + items.size() + " 个作品"
                : "还没有下载记录");
        if (items.isEmpty()) {
            listBox.addView(emptyCard("下载记录是空的。解析成功后点「下载」，这里会记下每个作品存了几个文件。"));
            return;
        }
        for (DownloadLog.Item it : items) {
            listBox.addView(downloadRow(it));
        }
        // 打开系统下载目录
        Button openDir = new Button(this);
        openDir.setText("打开下载目录");
        ui.styleOutlined(openDir);
        openDir.setOnClickListener(v -> openDownloads());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44));
        lp.topMargin = ui.dp(12);
        listBox.addView(openDir, lp);
    }

    private View downloadRow(DownloadLog.Item it) {
        LinearLayout card = ui.card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);

        String name = it.title.isEmpty() ? "未命名作品" : it.title;
        TextView title = ui.text(name, 14, ui.ink, true);
        title.setMaxLines(2);
        row.addView(title);

        String meta = "保存 " + it.count + " 个文件 · " + fmtTime(it.at);
        TextView sub = ui.text(meta, 11.5f, ui.muted, false);
        sub.setPadding(0, ui.dp(4), 0, 0);
        row.addView(sub);

        card.addView(row);
        return card;
    }

    private void openDownloads() {
        try {
            // Android 10+ 用 MediaStore 的下载集合；更低版本直接开文件管理器
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setData(Uri.parse("content://media/external/downloads/media"));
                it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(it);
            } else {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setData(Uri.parse("content://com.android.externalstorage.documents/root/下载"));
                startActivity(it);
            }
        } catch (Throwable ignored) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setData(Uri.parse("content://com.android.externalstorage.documents/root/下载"));
                startActivity(it);
            } catch (Throwable ignored2) {
                ui.dialog("打不开", "系统没有可用的文件管理器", "好", null, null);
            }
        }
    }

    // ---------------- 解析记录 ----------------

    private void showParses() {
        List<History.Item> items = History.read(prefs.historyJson());
        summaryText.setText(items.isEmpty() ? "还没有解析记录" : "共 " + items.size() + " 条");
        if (items.isEmpty()) {
            listBox.addView(emptyCard("解析记录是空的。解析过的作品会出现在这里，点一下就能重新解析。"));
            return;
        }
        for (History.Item it : items) {
            listBox.addView(parseRow(it));
        }
    }

    private View parseRow(History.Item it) {
        LinearLayout card = ui.card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        String name = it.title.isEmpty() ? it.url : it.title;
        TextView title = ui.text(name, 14, ui.ink, true);
        title.setMaxLines(2);
        row.addView(title);

        StringBuilder meta = new StringBuilder();
        if (!it.platform.isEmpty()) meta.append(Platforms.label(it.platform));
        if (it.at > 0) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(fmtTime(it.at));
        }
        if (meta.length() > 0) {
            TextView sub = ui.text(meta.toString(), 11.5f, ui.muted, false);
            sub.setPadding(0, ui.dp(4), 0, 0);
            row.addView(sub);
        }
        card.addView(row);

        // 点一下回到首页重新解析这个链接
        card.setOnClickListener(v -> {
            try {
                Intent it2 = new Intent(this, MainActivity.class);
                it2.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                it2.putExtra(MainActivity.EXTRA_PARSE_LINK, it.url);
                startActivity(it2);
                finish();
            } catch (Throwable ignored) {
            }
        });
        card.setClickable(true);
        return card;
    }

    private View emptyCard(String text) {
        LinearLayout card = ui.filledCard();
        TextView t = ui.text(text, 12.5f, ui.muted, false);
        t.setPadding(0, ui.dp(4), 0, ui.dp(4));
        card.addView(t);
        return card;
    }

    private String fmtTime(long at) {
        if (at <= 0) return "";
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US);
        return f.format(new java.util.Date(at));
    }
}
