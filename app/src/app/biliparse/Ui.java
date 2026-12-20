package app.biliparse;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Material 3 风格设计系统（手写，不引 Material Components / AndroidX 依赖）。
 *
 * v2.6 重做：补齐 M3 tonal 色板（surfaceContainer 五级）、字体阶梯（title/body/label）、
 * 组件尺寸按 M3 规范（按钮 40dp/圆角 20、chip 32dp/圆角 8、卡片 12dp、对话框 28dp），
 * 并加了状态层（state layer）涟漪、统一对话框和更新页要用的控件样式。
 */
public class Ui {

    /** 中文字体对象复用：Typeface.create 在多个控件里反复调用，缓存避免重复查找字体族。 */
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    public final Context ctx;
    public final boolean dark;

    /** 基础层 */
    public final int bg;                 // surface
    public final int surface;            // surfaceContainerLow（卡片底）
    public final int surface2;           // surfaceContainerHigh（次级填充）
    public final int surfaceContainer;   // surfaceContainer
    public final int surfaceContainerHigh;
    public final int surfaceLowest;

    /** 文字 */
    public final int ink;          // onSurface
    public final int ink2;         // onSurfaceVariant
    public final int muted;        // onSurfaceVariant 弱化
    public final int faint;        // outline
    public final int line;         // outlineVariant
    public final int lineStrong;   // outline

    /** 主色 / 容器（accent 系列可被主题色预设覆盖，故非 final） */
    public int accent;             // primary
    public int onAccent;           // onPrimary
    public int accentContainer;    // primaryContainer
    public int onAccentContainer;  // onPrimaryContainer
    public final int secondaryContainer;
    public final int onSecondaryContainer;
    public final int tertiaryContainer;
    public final int onTertiaryContainer;

    /** 语义色 */
    public final int danger;             // error
    public final int onDanger;
    public final int dangerContainer;
    public final int onDangerContainer;
    public final int success;

    public Ui(Context c) {
        this.ctx = c;
        String theme = "system";
        try {
            theme = Prefs.get(c).theme();
        } catch (Exception ignored) {
        }
        int mode = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = "dark".equals(theme) || ("system".equals(theme) && mode == Configuration.UI_MODE_NIGHT_YES);

        if (dark) {
            bg = parse("#111318");
            surfaceLowest = parse("#0C0E12");
            surface = parse("#191C20");
            surface2 = parse("#24272B");
            surfaceContainer = parse("#1D2024");
            surfaceContainerHigh = parse("#282A2F");
            ink = parse("#E2E2E9");
            ink2 = parse("#C4C6D0");
            muted = parse("#A9ACB5");
            faint = parse("#8E9099");
            line = parse("#43474E");
            lineStrong = parse("#8E9099");
            accent = parse("#AAC7FF");
            onAccent = parse("#0A305F");
            accentContainer = parse("#284777");
            onAccentContainer = parse("#D6E3FF");
            secondaryContainer = parse("#3E4759");
            onSecondaryContainer = parse("#DAE2F9");
            tertiaryContainer = parse("#573E5C");
            onTertiaryContainer = parse("#FACEFF");
            danger = parse("#FFB4AB");
            onDanger = parse("#690005");
            dangerContainer = parse("#93000A");
            onDangerContainer = parse("#FFDAD6");
            success = parse("#8BD5A4");
        } else {
            bg = parse("#F9F9FF");
            surfaceLowest = parse("#FFFFFF");
            surface = parse("#F3F3FA");
            surface2 = parse("#E8E8EF");
            surfaceContainer = parse("#EEEEF5");
            surfaceContainerHigh = parse("#E2E2E9");
            ink = parse("#1A1C1E");
            ink2 = parse("#43474E");
            muted = parse("#5C5F66");
            faint = parse("#74777F");
            line = parse("#C4C6D0");
            lineStrong = parse("#74777F");
            accent = parse("#415F91");
            onAccent = parse("#FFFFFF");
            accentContainer = parse("#D6E3FF");
            onAccentContainer = parse("#001B3E");
            secondaryContainer = parse("#DAE2F9");
            onSecondaryContainer = parse("#131C2B");
            tertiaryContainer = parse("#FACEFF");
            onTertiaryContainer = parse("#28132E");
            danger = parse("#BA1A1A");
            onDanger = parse("#FFFFFF");
            dangerContainer = parse("#FFDAD6");
            onDangerContainer = parse("#410002");
            success = parse("#146C2E");
        }

        // 主题色预设：覆盖 accent 四件套，其余色板不动（保持 M3 中性灰阶）
        applyAccentPreset();
    }

    /** 按 Prefs 里的强调色预设覆盖主色；default 保持上面 M3 默认蓝不变。 */
    private void applyAccentPreset() {
        String preset = "default";
        try {
            preset = Prefs.get(ctx).accent();
        } catch (Throwable ignored) {
        }
        if (preset == null || preset.isEmpty() || "default".equals(preset)) return;
        String[] p;
        switch (preset) {
            case "teal":     // 黛青
                p = dark ? new String[]{"#86D6D0", "#003733", "#075E59", "#B8F2ED"}
                         : new String[]{"#00695C", "#FFFFFF", "#B2DFDB", "#003D35"};
                break;
            case "vermilion": // 朱砂
                p = dark ? new String[]{"#FFB4A8", "#690005", "#8C2F25", "#FFD9D3"}
                         : new String[]{"#B3261E", "#FFFFFF", "#F9DED9", "#410000"};
                break;
            case "indigo":   // 靛蓝
                p = dark ? new String[]{"#C0C5FF", "#22237A", "#3A3FA0", "#DDE0FF"}
                         : new String[]{"#3F51B5", "#FFFFFF", "#C5CAE9", "#1A237E"};
                break;
            case "green":    // 墨绿
                p = dark ? new String[]{"#A6D8B0", "#0A3D1E", "#2E6B42", "#C8ECCD"}
                         : new String[]{"#2E7D32", "#FFFFFF", "#C8E6C9", "#0A3616"};
                break;
            default:
                return;
        }
        accent = parse(p[0]);
        onAccent = parse(p[1]);
        accentContainer = parse(p[2]);
        onAccentContainer = parse(p[3]);
    }

    private static int parse(String hex) {
        return Color.parseColor(hex);
    }

    public int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    public int sp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                ctx.getResources().getDisplayMetrics());
    }

    // ---------- 形状 ----------

    public GradientDrawable round(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    public GradientDrawable outline(int fill, float radiusDp, int strokeColor) {
        return outline(fill, radiusDp, strokeColor, 1);
    }

    public GradientDrawable outline(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable d = round(fill, radiusDp);
        d.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return d;
    }

    /** M3 状态层：悬停/按下时叠一层主色。 */
    private RippleDrawable stateLayer(Drawable content, int color, int alpha) {
        return new RippleDrawable(ColorStateList.valueOf(withAlpha(color, alpha)), content, null);
    }

    public Drawable rippleBg(float radiusDp) {
        return stateLayer(round(Color.TRANSPARENT, radiusDp), ink2, 0x1F);
    }

    /** 小圆点 Drawable，用于强调色 chip 的色块标识。 */
    public android.graphics.drawable.Drawable dotDrawable(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        d.setSize(dp(12), dp(12));
        return d;
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    // ---------- 字体阶梯（M3 type scale） ----------

    public TextView text(String s, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(MEDIUM);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 22sp / 顶栏标题 */
    public TextView titleLarge(String s) {
        TextView t = text(s, 22, ink, true);
        t.setLetterSpacing(-0.01f);
        return t;
    }

    /** 16sp / 卡片标题、条目主文案 */
    public TextView titleMedium(String s) {
        return text(s, 16, ink, true);
    }

    /** 16sp / 正文强调 */
    public TextView bodyLarge(String s) {
        TextView t = text(s, 16, ink, false);
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    /** 14sp / 正文、说明 */
    public TextView bodyMedium(String s) {
        TextView t = text(s, 14, ink, false);
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    /** 14sp / 按钮、chip */
    public TextView labelLarge(String s) {
        TextView t = text(s, 14, ink, true);
        t.setLetterSpacing(0.01f);
        return t;
    }

    /** 12sp / 支持文案 */
    public TextView labelMedium(String s) {
        return text(s, 12, muted, false);
    }

    /** 11sp / 小标签（全大写） */
    public TextView labelSmall(String s) {
        TextView t = text(s, 11, muted, true);
        t.setLetterSpacing(0.08f);
        t.setAllCaps(true);
        return t;
    }

    public TextView label(String s) {
        return labelSmall(s);
    }

    public TextView sectionTitle(String s) {
        TextView t = text(s, 12, accent, true);
        t.setLetterSpacing(0.04f);
        t.setAllCaps(true);
        t.setPadding(dp(4), dp(20), dp(4), dp(10));
        return t;
    }

    public TextView headline(String s) {
        return titleLarge(s);
    }

    public TextView body(String s) {
        return bodyMedium(s);
    }

    // ---------- 平台徽章 ----------

    /** 平台主色（官方品牌色，稍微压暗一点保证白底可读）。 */
    public static int platformColor(String platform) {
        if (platform == null) return 0xFF6B7280;
        switch (platform) {
            case "bili": return 0xFF00A1D6;
            case "kuaishou": return 0xFFFF4906;
            case "douyin": return 0xFF161823;
            case "xhs": return 0xFFFF2442;
            case "weibo": return 0xFFE6162D;
            case "youtube": return 0xFFFF0000;
            case "tiktok": return 0xFF161823;
            case "twitter": return 0xFF111111;
            case "instagram": return 0xFFC13584;
            default: return 0xFF6B7280;
        }
    }

    /** 平台图标资源；没有对应图标返回 0。 */
    public static int platformIcon(String platform) {
        if (platform == null) return 0;
        switch (platform) {
            case "bili": return R.drawable.ic_p_bili;
            case "kuaishou": return R.drawable.ic_p_kuaishou;
            case "douyin": return R.drawable.ic_p_douyin;
            case "xhs": return R.drawable.ic_p_xhs;
            case "weibo": return R.drawable.ic_p_weibo;
            case "youtube": return R.drawable.ic_p_youtube;
            case "tiktok": return R.drawable.ic_p_douyin;
            case "twitter": return R.drawable.ic_p_x;
            case "instagram": return R.drawable.ic_p_instagram;
            default: return 0;
        }
    }

    /**
     * 平台徽章：官方图标 + 平台名，底色是平台色 12% 的软色。
     * 一眼能看出是哪个平台，又不抢标题。
     */
    public LinearLayout platformBadge(String platform, String label) {
        int color = platformColor(platform);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(8), dp(3), dp(10), dp(3));
        box.setBackground(round(withAlpha(color, 0x1F), 20));

        int icon = platformIcon(platform);
        if (icon != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setImageResource(icon);
            iv.setColorFilter(color);
            box.addView(iv, new LinearLayout.LayoutParams(dp(13), dp(13)));
        }
        TextView t = text(label, 11.5f, color, true);
        if (icon != 0) t.setPadding(dp(5), 0, 0, 0);
        box.addView(t);
        return box;
    }

    // ---------- 容器 ----------

    /** 主卡片：surfaceContainerLow + 1dp outlineVariant 描边（M3 outlined card）。 */
    public LinearLayout card() {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(outline(surface, 16, line));
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        c.setClipToOutline(true);
        return c;
    }

    /** 分组容器：surfaceContainer 填充，条目自带内边距。 */
    public LinearLayout filledCard() {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(surfaceContainer, 16));
        c.setPadding(dp(4), dp(4), dp(4), dp(4));
        c.setClipToOutline(true);
        return c;
    }

    public LinearLayout panel() {
        LinearLayout p = new LinearLayout(ctx);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackground(round(surfaceContainerHigh, 16));
        p.setPadding(dp(16), dp(14), dp(16), dp(14));
        return p;
    }

    public View divider() {
        View v = new View(ctx);
        v.setBackgroundColor(line);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    /** 带左右留白的分隔线（条目之间用）。 */
    public View insetDivider() {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(16), 0, dp(16), 0);
        View v = new View(ctx);
        v.setBackgroundColor(line);
        wrap.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return wrap;
    }

    public void clipRounded(View v, float radiusDp, int fallbackColor) {
        v.setBackground(round(fallbackColor, radiusDp));
        v.setClipToOutline(true);
    }

    // ---------- 顶栏与图标 ----------

    /** 只有标题的顶栏（右侧留给你自己 append 图标按钮）。 */
    public LinearLayout topBar(String title) {
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(64));
        TextView t = titleLarge(title);
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return bar;
    }

    public LinearLayout topBar(String title, int iconRes, Runnable action) {
        LinearLayout bar = topBar(title);
        bar.addView(iconButton(iconRes, action));
        return bar;
    }

    public ImageView iconButton(int iconRes, Runnable action) {
        return iconButton(iconRes, null, action);
    }

    /**
     * 纯图标按钮。必须给 contentDescription —— 否则读屏软件只会念「未标记」，
     * 用户根本不知道这个图标是干什么的。desc 传 null 时按「操作」兜底。
     */
    public ImageView iconButton(int iconRes, String desc, Runnable action) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(iconRes);
        iv.setColorFilter(ink2);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(12);
        iv.setPadding(pad, pad, pad, pad);
        iv.setBackground(stateLayer(round(Color.TRANSPARENT, 20), ink2, 0x1F));
        iv.setContentDescription(desc == null ? "操作" : desc);
        iv.setOnClickListener(v -> action.run());
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return iv;
    }

    /** 图标按钮外壳（48dp 点击区，40dp 视觉圆），返回容器方便叠加小红点。 */
    public LinearLayout iconButtonWrap(int iconRes, Runnable action) {
        return iconButtonWrap(iconRes, null, action);
    }

    public LinearLayout iconButtonWrap(int iconRes, String desc, Runnable action) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER);
        wrap.addView(iconButton(iconRes, desc, action));
        wrap.setOnClickListener(v -> action.run());
        wrap.setContentDescription(desc == null ? "操作" : desc);
        return wrap;
    }

    // ---------- 按钮 ----------

    private void base(Button b, float sizeSp) {
        b.setAllCaps(false);
        b.setTypeface(MEDIUM);
        b.setTextSize(sizeSp);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(18), 0, dp(18), 0);
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setLetterSpacing(0.01f);
        b.setStateListAnimator(null);
        b.setElevation(0);
    }

    /** filled=true：主按钮（primary）；false：tonal（secondaryContainer）。 */
    public void styleButton(Button b, boolean filled) {
        base(b, 14);
        int fill = filled ? accent : secondaryContainer;
        int press = filled ? blend(accent, ink, 0.12f) : blend(secondaryContainer, ink, 0.12f);
        b.setTextColor(filled ? onAccent : onSecondaryContainer);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, stateLayer(round(press, 20), fill, 0x1F));
        sld.addState(new int[]{android.R.attr.state_enabled}, stateLayer(round(fill, 20), fill, 0x1F));
        sld.addState(new int[]{}, round(filled ? withAlpha(accent, 0x3D) : withAlpha(secondaryContainer, 0x3D), 20));
        b.setBackground(sld);
    }

    public void styleAccentSoft(Button b) {
        styleButton(b, false);
    }

    public void styleGhost(Button b) {
        base(b, 14);
        b.setTextColor(accent);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, stateLayer(round(Color.TRANSPARENT, 20), accent, 0x1F));
        sld.addState(new int[]{}, round(Color.TRANSPARENT, 20));
        b.setBackground(sld);
    }

    public void styleOutlined(Button b) {
        base(b, 14);
        b.setTextColor(accent);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                stateLayer(outline(Color.TRANSPARENT, 20, lineStrong), accent, 0x1F));
        sld.addState(new int[]{android.R.attr.state_enabled}, outline(Color.TRANSPARENT, 20, lineStrong));
        sld.addState(new int[]{}, outline(Color.TRANSPARENT, 20, line));
        b.setBackground(sld);
    }

    /** 文字按钮（对话框右侧）。 */
    public void styleText(Button b) {
        base(b, 14);
        b.setTextColor(accent);
        b.setPadding(dp(16), 0, dp(16), 0);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, stateLayer(round(Color.TRANSPARENT, 20), accent, 0x1F));
        sld.addState(new int[]{}, round(Color.TRANSPARENT, 20));
        b.setBackground(sld);
    }

    // ---------- Chip ----------

    /** M3 filter chip：未选=描边，已选=secondaryContainer 填充。 */
    public TextView filterChip(String label, boolean selected) {
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(selected ? onSecondaryContainer : ink2);
        t.setTypeface(MEDIUM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(7), dp(14), dp(7));
        t.setBackground(selected
                ? round(secondaryContainer, 8)
                : outline(Color.TRANSPARENT, 8, line));
        t.setClickable(true);
        return t;
    }

    /** M3 assist chip：描边胶囊以外观，用于次要操作。 */
    public TextView assistChip(String label) {
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextSize(12.5f);
        t.setTextColor(ink2);
        t.setTypeface(MEDIUM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(6), dp(12), dp(6));
        t.setBackground(outline(Color.TRANSPARENT, 8, line));
        t.setClickable(true);
        return t;
    }

    // ---------- SeekBar / 进度 ----------

    public void tintSeekBar(SeekBar sb) {
        sb.setProgressTintList(ColorStateList.valueOf(accent));
        sb.setThumbTintList(ColorStateList.valueOf(accent));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(line));
    }

    // ---------- 对话框 ----------

    /**
     * M3 基本对话框：28dp 圆角、surfaceContainerHigh 面板、标题 + 正文 + 两个文字按钮。
     * 返回已 show() 的 Dialog；按钮回调里记得 dismiss。
     */
    public Dialog dialog(String title, String message, String positive, Runnable onPositive, String negative) {
        Dialog d = new Dialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(round(surfaceContainerHigh, 28));
        panel.setPadding(dp(24), dp(24), dp(24), dp(16));

        TextView t = titleLarge(title == null ? "" : title);
        panel.addView(t);

        if (message != null && !message.isEmpty()) {
            TextView m = bodyMedium(message);
            m.setTextColor(ink2);
            m.setMaxLines(14);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = dp(14);
            panel.addView(m, mlp);
        }

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setPadding(0, dp(18), 0, 0);

        if (negative != null) {
            Button nb = new Button(ctx);
            nb.setText(negative);
            styleText(nb);
            nb.setOnClickListener(v -> d.dismiss());
            row.addView(nb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        }
        if (positive != null) {
            Button pb = new Button(ctx);
            pb.setText(positive);
            styleText(pb);
            pb.setOnClickListener(v -> {
                d.dismiss();
                if (onPositive != null) onPositive.run();
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
            plp.leftMargin = dp(8);
            row.addView(pb, plp);
        }
        panel.addView(row);

        d.setContentView(panel);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.9f);
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
        }
        // 销毁中的 Activity 上 show 会抛 BadTokenException / 窗口泄漏；直接跳过展示
        if (ctx instanceof Activity) {
            Activity a = (Activity) ctx;
            if (a.isFinishing() || a.isDestroyed()) return d;
        }
        d.show();
        return d;
    }

    /** 简单混色，用来算 M3 的 pressed 状态色。 */
    public static int blend(int a, int b, float ratio) {
        float inv = 1f - ratio;
        int r = (int) (((a >> 16) & 0xFF) * inv + ((b >> 16) & 0xFF) * ratio);
        int g = (int) (((a >> 8) & 0xFF) * inv + ((b >> 8) & 0xFF) * ratio);
        int bl = (int) ((a & 0xFF) * inv + ((b & 0xFF) * ratio));
        return Color.rgb(r, g, bl);
    }
}
