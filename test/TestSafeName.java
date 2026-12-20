/** safeName 文件名清洗的回归测试（实现由 gen-safename.py 从 Downloader.java 抠出）。 */
public class TestSafeName {
    static int pass = 0, fail = 0;

    static void eq(String name, String actual, String expect) {
        if (expect.equals(actual)) { System.out.println("ok   " + name); pass++; }
        else { System.out.println("FAIL " + name + "  期望=[" + expect + "] 实际=[" + actual + "]"); fail++; }
    }

    static void ok(String name, boolean cond) {
        if (cond) { System.out.println("ok   " + name); pass++; }
        else { System.out.println("FAIL " + name); fail++; }
    }

    public static void main(String[] args) {
        // 普通标题原样保留
        eq("普通标题", SafeName.run("【官方】某视频 2026"), "【官方】某视频 2026");

        // 路径分隔符与非法字符全部替换
        eq("斜杠", SafeName.run("a/b\\c"), "a_b_c");
        eq("非法字符", SafeName.run("a:b*c?d\"e<f>g|h"), "a_b_c_d_e_f_g_h");
        eq("换行", SafeName.run("a\r\nb"), "a__b");

        // 前导点：不能生成隐藏文件，"." / ".." 不能原样出去
        eq("单点", SafeName.run("."), "bilibili");
        eq("双点", SafeName.run(".."), "bilibili");
        eq("前导点+标题", SafeName.run("..2026 视频"), "2026 视频");
        eq("中间点保留", SafeName.run("a.b.c"), "a.b.c");

        // 空值与纯空白
        eq("null", SafeName.run(null), "bilibili");
        eq("空串", SafeName.run(""), "bilibili");
        eq("纯空格", SafeName.run("   "), "bilibili");
        eq("全是非法字符", SafeName.run("///"), "___");
        eq("非法字符+点", SafeName.run("../"), "_");

        // 超长截断到 80
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) sb.append('x');
        eq("超长截断到 80", SafeName.run(sb.toString()), sb.substring(0, 80));

        // 截断后不能残留尾部空白（先截断再 trim）
        StringBuilder sb2 = new StringBuilder();
        for (int i = 0; i < 79; i++) sb2.append('x');
        sb2.append("   y");   // 第 80 位落在空格上
        String r2 = SafeName.run(sb2.toString());
        ok("截断后不以空白结尾", !Character.isWhitespace(r2.charAt(r2.length() - 1)));
        // 79 个 x + 空格在第 80 位被截掉，y（第 83 位）本来就不该出现
        eq("截断点后的字符不残留", r2, sb2.substring(0, 79));

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
