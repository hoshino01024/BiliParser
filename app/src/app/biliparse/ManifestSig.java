package app.biliparse;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/**
 * 发布清单的签名验证。
 *
 * <p>为什么光有 sha256 不够：sha256 和被校验的文件来自同一个服务器，
 * 攻破更新源就能同时换掉「文件」和「它的 sha256」，校验形同虚设。
 * 真正能证明「这份清单是我发的」的是数字签名 ——
 * 私钥只在发布机上，App 里只放公钥，攻破服务器也造不出合法签名。
 *
 * <p>清单里多一个 {@code sig} 字段：对**去掉 sig 字段后的正文**做 SHA256withRSA 签名，
 * Base64 编码。App 侧流程：
 * <pre>
 *   1. 取出 sig 字段并从正文里删掉 → 得到要验签的正文
 *   2. 用内置公钥验签（SHA256withRSA）
 *   3. 验不过就拒绝，不下载任何东西
 * </pre>
 */
public final class ManifestSig {

    /**
     * 内置的发布公钥（X.509 SubjectPublicKeyInfo，Base64 单行）。
     * 私钥在 /root/android/release-signing.key，不进仓库、不进 APK。
     * 换密钥时：重新生成后把新的公钥整段替换到这里，并重发所有清单。
     */
    private static final String PUBKEY_B64 =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAsLtw1Rurr0GW8jVuAOg5"
            + "x6PW0wsELVKCg7+ULivZq7J72O1LsWF2DU9gmCY/4LGD2UUGSWA8/jsGmKk2XR/M"
            + "+hK3l8htoggUO5mwVrRmt/8zhGNvg4mwpvLaac+Y6B57RSsT4pROWiUovsBO1+YZ"
            + "fTopomheqiAaTY1+gQbX8aVtQBQDgyTurVpgS99ifrU9gbtY1mPuqEeMmbOKUb/l"
            + "G0Hm26Y0KRldP1EfbCWFvfoMa5taqhzOYklLi2TO4ru4vCcuTQaAb51IFZM2Nw31"
            + "AcaY4TARRD3bbJKSv9oIUWmZyZtHwx0MxPQ8Nq1iFvU7oULCwW+9nZSLC5rd1bvw"
            + "UwIDAQAB";

    private ManifestSig() {
    }

    /**
     * 验签一份清单。
     *
     * @param json 清单原文（必须含 sig 字段）
     * @return true = 签名有效；false = 无签名或签名不对（都视为不可信）
     */
    public static boolean verify(String json) {
        if (json == null || json.isEmpty()) return false;
        String sig = extract(json);
        if (sig.isEmpty()) return false;
        String body = strip(json);
        try {
            byte[] keyBytes = b64Decode(PUBKEY_B64);
            if (keyBytes == null) return false;
            PublicKey pk = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(keyBytes));
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(pk);
            s.update(body.getBytes("UTF-8"));
            byte[] sigBytes = b64Decode(sig);
            if (sigBytes == null) return false;
            return s.verify(sigBytes);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Base64 解码。
     *
     * <p>不用 android.util.Base64 是因为这段代码要能脱离 Android 运行时做离线单测
     * （见 /root/android/test/TestSig.java）。实现很小，自己写一份反而更可控。
     */
    static byte[] b64Decode(String s) {
        if (s == null) return null;
        String t = s.trim();
        // 去掉换行（有些工具会把长 Base64 折行）
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\n' || c == '\r' || c == ' ' || c == '\t') continue;
            sb.append(c);
        }
        t = sb.toString();
        int n = t.length();
        if (n == 0 || (n % 4) != 0) return null;
        int pad = 0;
        if (t.charAt(n - 1) == '=') pad++;
        if (n >= 2 && t.charAt(n - 2) == '=') pad++;
        byte[] out = new byte[n / 4 * 3 - pad];
        int oi = 0;
        for (int i = 0; i < n; i += 4) {
            int v = 0;
            int bits = 0;
            for (int k = 0; k < 4; k++) {
                char c = t.charAt(i + k);
                int d;
                if (c >= 'A' && c <= 'Z') d = c - 'A';
                else if (c >= 'a' && c <= 'z') d = c - 'a' + 26;
                else if (c >= '0' && c <= '9') d = c - '0' + 52;
                else if (c == '+') d = 62;
                else if (c == '/') d = 63;
                else if (c == '=') d = 0;
                else return null;
                v = (v << 6) | d;
                bits += 6;
            }
            if (oi < out.length) out[oi++] = (byte) ((v >> 16) & 0xFF);
            if (oi < out.length) out[oi++] = (byte) ((v >> 8) & 0xFF);
            if (oi < out.length) out[oi++] = (byte) (v & 0xFF);
        }
        return out;
    }

    /** 取清单里的 sig 字段（没有就空串）。 */
    public static String extract(String json) {
        if (json == null || json.isEmpty()) return "";
        // 不用 org.json 解析：这里只需要找一个字符串字段，
        // 直接按文本定位更省，也避免依赖具体 JSON 实现的行为差异。
        int i = json.indexOf("\"sig\"");
        if (i < 0) return "";
        int colon = json.indexOf(':', i);
        if (colon < 0) return "";
        int q = json.indexOf('"', colon);
        if (q < 0) return "";
        int p = q + 1;
        StringBuilder sb = new StringBuilder();
        while (p < json.length()) {
            char ch = json.charAt(p);
            if (ch == '\\' && p + 1 < json.length()) {
                sb.append(json.charAt(p + 1));
                p += 2;
                continue;
            }
            if (ch == '"') break;
            sb.append(ch);
            p++;
        }
        String s = sb.toString().trim();
        return s.isEmpty() || "null".equals(s) ? "" : s;
    }

    /**
     * 去掉 sig 字段，得到验签正文。
     *
     * <p>不能简单地把 JSON 重新序列化后再验 —— 键顺序、空格都会变，
     * 签名就对不上了。这里用「按原文定位 sig 字段并整段切除」的做法，
     * 保证剩下的字节和发布时签的完全一致。
     *
     * <p>逗号只能删一个：
     * - sig 后面还有字段 → 删 sig **后面**那个逗号（前面那个是前一个字段的分隔符，删了就语法错）
     * - sig 是最后一个字段 → 删 sig **前面**那个逗号
     */
    public static String strip(String json) {
        int i = json.indexOf("\"sig\"");
        if (i < 0) return json;
        int colon = json.indexOf(':', i);
        if (colon < 0) return json;
        int q = json.indexOf('"', colon);
        if (q < 0) return json;
        // 找 sig 值的结束位置（跳过字符串内容里的转义引号）
        int p = q + 1;
        while (p < json.length()) {
            char ch = json.charAt(p);
            if (ch == '\\') {
                p += 2;
                continue;
            }
            if (ch == '"') break;
            p++;
        }
        if (p >= json.length()) return json;
        int valueEnd = p + 1;   // sig 值的右引号之后

        // 后面还有逗号吗？
        int after = valueEnd;
        while (after < json.length() && Character.isWhitespace(json.charAt(after))) after++;
        if (after < json.length() && json.charAt(after) == ',') {
            // sig 不是最后一个字段：连同后面的逗号一起删，前面的逗号留着当分隔符
            return json.substring(0, i) + json.substring(after + 1);
        }
        // sig 是最后一个字段：删掉前面那个逗号
        int start = i;
        while (start > 0 && Character.isWhitespace(json.charAt(start - 1))) start--;
        if (start > 0 && json.charAt(start - 1) == ',') {
            start--;
            while (start > 0 && Character.isWhitespace(json.charAt(start - 1))) start--;
        }
        return json.substring(0, start) + json.substring(valueEnd);
    }
}
