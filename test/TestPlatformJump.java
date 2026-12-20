/**
 * 平台跳转映射的回归测试。
 *
 * 背景：用户要求「在其他软件选中可解析的对应平台链接，可直接快捷跳转到该软件一键解析」。
 * 首页的平台图标墙点一下应该跳到对应平台 App（没装则开网页版），
 * 复制完链接回到本 App 就能一键解析。
 */
public class TestPlatformJump {
    static int pass = 0, fail = 0;

    static void ok(String label, boolean cond) {
        if (cond) { pass++; System.out.println("ok   " + label); }
        else { fail++; System.out.println("FAIL " + label); }
    }

    static void eq(String label, Object got, Object want) {
        boolean same = want == null ? got == null : want.equals(got);
        if (same) { pass++; System.out.println("ok   " + label); }
        else { fail++; System.out.println("FAIL " + label + " got=" + got + " want=" + want); }
    }

    public static void main(String[] args) {
        // 每个支持平台都要有 App 包名（否则点了图标没反应）
        for (String p : Platforms.ALL) {
            String pkg = Platforms.appPackage(p);
            ok(p + " 有 App 包名", pkg != null && !pkg.isEmpty());
            String web = Platforms.appWeb(p);
            ok(p + " 有网页兜底", web != null && web.startsWith("https://"));
        }

        // 具体映射抽查
        eq("B站包名", Platforms.appPackage(Platforms.BILI), "tv.danmaku.bili");
        eq("抖音包名", Platforms.appPackage(Platforms.DOUYIN), "com.ss.android.ugc.aweme");
        eq("X 包名", Platforms.appPackage(Platforms.TWITTER), "com.twitter.android");
        eq("小红书包名", Platforms.appPackage(Platforms.XHS), "com.xingin.xhs");
        eq("微博包名", Platforms.appPackage(Platforms.WEIBO), "com.sina.weibo");

        // 未知平台不该给出乱七八糟的值
        eq("未知平台无包名", Platforms.appPackage("nope"), "");
        eq("null 无包名", Platforms.appPackage(null), "");
        eq("未知平台无网页", Platforms.appWeb("nope"), "");

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
