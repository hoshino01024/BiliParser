import app.biliparse.Net;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Net.s 的 null 安全取值。
 *
 * 背景：Android（AOSP org.json）的 optString 在字段是 JSON null 时返回字符串 "null"，
 * 而不是默认值 —— 会出现「标题显示成 null」「拿 null 当直链去请求」这类坑。
 * Net.s 必须把下面几种情况全部挡掉：
 *   字段缺失 / JSON null / 字面量 "null" / 值是 JSONObject / 值是 JSONArray
 * 同时正常字符串要原样返回，数字、布尔要能转成字符串。
 */
public class TestNetS {
  static int pass = 0, fail = 0;

  static void eq(String label, Object got, Object want) {
    if (want == null ? got == null : want.equals(got)) {
      pass++;
      System.out.println("ok   " + label);
    } else {
      fail++;
      System.out.println("FAIL " + label + " got=" + got + " want=" + want);
    }
  }

  public static void main(String[] a) throws Exception {
    JSONObject o = new JSONObject("{\"s\":\"hello\",\"n\":123,\"d\":12.5,\"b\":true,"
            + "\"nul\":null,\"lit\":\"null\",\"obj\":{\"x\":1},\"arr\":[1,2],\"empty\":\"\"}");

    // ---- 五种要当默认值的 ----
    eq("字段缺失", Net.s(o, "missing", "D"), "D");
    eq("字段缺失(无默认)", Net.s(o, "missing"), "");
    eq("JSON null", Net.s(o, "nul", "D"), "D");
    eq("JSON null(无默认)", Net.s(o, "nul"), "");
    eq("字面量 null", Net.s(o, "lit", "D"), "D");
    eq("字面量 null(无默认)", Net.s(o, "lit"), "");
    eq("值是 JSONObject", Net.s(o, "obj", "D"), "D");
    eq("值是 JSONObject(无默认)", Net.s(o, "obj"), "");
    eq("值是 JSONArray", Net.s(o, "arr", "D"), "D");
    eq("值是 JSONArray(无默认)", Net.s(o, "arr"), "");

    // ---- 正常值 ----
    eq("正常字符串原样返回", Net.s(o, "s", "D"), "hello");
    eq("正常字符串原样返回(无默认)", Net.s(o, "s"), "hello");
    eq("数字转字符串", Net.s(o, "n", "D"), "123");
    eq("小数转字符串", Net.s(o, "d", "D"), "12.5");
    eq("布尔转字符串", Net.s(o, "b", "D"), "true");
    eq("空串当默认值", Net.s(o, "empty", "D"), "D");

    // ---- 整个对象是 null ----
    eq("对象为 null", Net.s((JSONObject) null, "s", "D"), "D");
    eq("对象为 null(无默认)", Net.s((JSONObject) null, "s"), "");

    // ---- 数组元素 ----
    JSONArray arr = new JSONArray("[\"x\",\"null\",null,{\"y\":1},[2],7]");
    eq("数组元素正常", Net.s(arr, 0, "D"), "x");
    eq("数组元素是字面量 null", Net.s(arr, 1, "D"), "D");
    eq("数组元素是 JSON null", Net.s(arr, 2, "D"), "D");
    eq("数组元素是对象", Net.s(arr, 3, "D"), "D");
    eq("数组元素是数组", Net.s(arr, 4, "D"), "D");
    eq("数组元素是数字", Net.s(arr, 5, "D"), "7");
    eq("数组下标越界", Net.s(arr, 9, "D"), "D");
    eq("数组为 null", Net.s((JSONArray) null, 0, "D"), "D");
    eq("数组元素无默认", Net.s(arr, 1), "");

    // ---- 真实场景：B 站 wbi 密钥被 null 污染过一次 ----
    JSONObject nav = new JSONObject("{\"data\":{\"wbi_img\":{\"img_url\":null,\"sub_url\":\"https://i0.hdslb.com/bfs/wbi/sub.png\"}}}");
    JSONObject img = nav.getJSONObject("data").getJSONObject("wbi_img");
    eq("wbi img_url 为 null 时取空（不能是字符串 null）", Net.s(img, "img_url"), "");
    eq("wbi img_url 为 null 时不返回字面量 null", "null".equals(Net.s(img, "img_url")), false);

    System.out.println("pass=" + pass + " fail=" + fail);
    if (fail > 0) System.exit(1);
  }
}
