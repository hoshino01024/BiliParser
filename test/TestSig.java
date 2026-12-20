import java.nio.file.*;
import java.util.*;

public class TestSig {
    static int pass = 0, fail = 0;

    static void eq(String name, Object a, Object b) {
        if (Objects.equals(a, b)) {
            System.out.println("ok   " + name);
            pass++;
        } else {
            System.out.println("FAIL " + name + "  期望=" + b + "  实际=" + a);
            fail++;
        }
    }

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : ".";

        // 1) 切除逻辑：sig 在末尾 / 在中间 / 前后有空白
        String a = "{\n  \"x\": 1,\n  \"sig\": \"AAA\"\n}";
        eq("末尾 sig 切除", app.biliparse.ManifestSig.strip(a).replaceAll("\\s", ""), "{\"x\":1}");

        String b = "{\n  \"sig\": \"AAA\",\n  \"x\": 1\n}";
        eq("开头 sig 切除", app.biliparse.ManifestSig.strip(b).replaceAll("\\s", ""), "{\"x\":1}");

        String c = "{\n  \"a\": 1,\n  \"sig\": \"AAA\",\n  \"b\": 2\n}";
        eq("中间 sig 切除", app.biliparse.ManifestSig.strip(c).replaceAll("\\s", ""), "{\"a\":1,\"b\":2}");

        // 没有 sig 时原样返回
        String d = "{\n  \"a\": 1\n}";
        eq("无 sig 原样返回", app.biliparse.ManifestSig.strip(d), d);

        // 2) 取 sig 字段
        eq("取 sig", app.biliparse.ManifestSig.extract(a), "AAA");
        eq("无 sig 取空", app.biliparse.ManifestSig.extract(d), "");

        // 3) 验签：拿发布脚本真签出来的清单验
        String signed = new String(Files.readAllBytes(Paths.get(dir, "signed.json")), "UTF-8");
        eq("真签名清单验签通过", app.biliparse.ManifestSig.verify(signed), true);

        // 4) 篡改一个字节 → 必须验不过
        String tampered = signed.replaceFirst("\"versionCode\": \\d+", "\"versionCode\": 99");
        if (tampered.equals(signed)) tampered = signed.replace("\"versionCode\"", "\"versionCodex\"");
        eq("篡改后验签失败", app.biliparse.ManifestSig.verify(tampered), false);

        // 5) 签名被替换成别的 → 验不过
        String swapped = signed.replaceAll("\"sig\": \"[^\"]+\"", "\"sig\": \"AAAA\"");
        eq("替换签名后失败", app.biliparse.ManifestSig.verify(swapped), false);

        // 6) 没有 sig 字段 → 验不过（不能当成「通过」）
        String nosig = signed.replaceAll(",?\\s*\"sig\": \"[^\"]+\"", "");
        eq("无 sig 字段失败", app.biliparse.ManifestSig.verify(nosig), false);

        // 7) 空输入
        eq("空串失败", app.biliparse.ManifestSig.verify(""), false);
        eq("null 失败", app.biliparse.ManifestSig.verify(null), false);

        // 8) 正文被换掉但签名留着 → 失败
        String[] lines = signed.split("\n");
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (l.contains("\"changelog\"")) continue;   // 删一行内容
            sb.append(l).append("\n");
        }
        eq("正文被改失败", app.biliparse.ManifestSig.verify(sb.toString()), false);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
