import java.nio.file.*;

/** 验证 App 端能验过真实产出的 update.json / core.json。 */
public class TestRealManifest {
    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : ".";
        int fail = 0;

        for (String name : new String[]{"update.json", "core.json"}) {
            java.io.File f = new java.io.File(dir, name);
            if (!f.exists()) {
                System.out.println("skip " + name + "（不存在）");
                continue;
            }
            String json = new String(Files.readAllBytes(f.toPath()), "UTF-8");
            boolean ok = app.biliparse.ManifestSig.verify(json);
            System.out.println((ok ? "ok   " : "FAIL ") + name + " 验签"
                    + (ok ? "" : "  ← 清单签名没通过，App 会拒绝加载"));
            if (!ok) fail++;

            // 篡改一字节必须验不过
            String t = json.replaceFirst("\"size\": \\d+", "\"size\": 1");
            if (t.equals(json)) t = json.replaceFirst("\"coreVersion\": \\d+", "\"coreVersion\": 1");
            boolean bad = app.biliparse.ManifestSig.verify(t);
            System.out.println((!bad ? "ok   " : "FAIL ") + name + " 篡改后被拒");
            if (bad) fail++;
        }
        System.out.println(fail == 0 ? "ALL PASS" : "FAILURES=" + fail);
        if (fail > 0) System.exit(1);
    }
}
