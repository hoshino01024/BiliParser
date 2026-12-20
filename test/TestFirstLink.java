/**
 * 分享文案里的链接提取（Platforms.firstLink）。
 *
 * 关注点：链接末尾的标点必须裁掉（中文分享文案里 URL 后面常跟着「。」「！」，
 * 半角句点也不能带进请求），但 URL 中间 legitimately 含这些字符时不能被误伤。
 */
public class TestFirstLink {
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

  public static void main(String[] a) {
    // ---- 尾部中文标点要裁掉 ----
    eq("尾句号", Platforms.firstLink("https://www.bilibili.com/video/BV1xx。 复制打开"),
            "https://www.bilibili.com/video/BV1xx");
    eq("尾感叹号(全角)", Platforms.firstLink("https://www.douyin.com/video/123！"),
            "https://www.douyin.com/video/123");
    eq("尾问号(全角)", Platforms.firstLink("看看这个 https://x.com/a/status/1？"),
            "https://x.com/a/status/1");
    eq("尾逗号(全角)", Platforms.firstLink("https://x.com/a/status/1，"),
            "https://x.com/a/status/1");
    eq("尾顿号(全角)", Platforms.firstLink("https://x.com/a/status/1、"),
            "https://x.com/a/status/1");
    eq("尾分号(全角)", Platforms.firstLink("https://x.com/a/status/1；"),
            "https://x.com/a/status/1");
    eq("尾冒号(全角)", Platforms.firstLink("https://x.com/a/status/1："),
            "https://x.com/a/status/1");
    eq("尾右括号(全角)", Platforms.firstLink("（https://x.com/a/status/1）"),
            "https://x.com/a/status/1");
    eq("尾右引号(直角)", Platforms.firstLink("「https://x.com/a/status/1」"),
            "https://x.com/a/status/1");
    eq("尾书名号", Platforms.firstLink("《https://x.com/a/status/1》"),
            "https://x.com/a/status/1");

    // ---- 尾部半角标点要裁掉 ----
    eq("尾半角感叹号", Platforms.firstLink("https://x.com/a!"), "https://x.com/a");
    eq("尾半角问号", Platforms.firstLink("https://x.com/a?"), "https://x.com/a");
    eq("尾半角句点", Platforms.firstLink("https://x.com/a."), "https://x.com/a");
    eq("尾半角逗号", Platforms.firstLink("https://x.com/a,"), "https://x.com/a");
    eq("尾半角分号", Platforms.firstLink("https://x.com/a;"), "https://x.com/a");
    eq("尾半角冒号", Platforms.firstLink("https://x.com/a:"), "https://x.com/a");
    eq("尾半角右括号", Platforms.firstLink("(https://x.com/a)"), "https://x.com/a");

    // ---- 连续多个尾部标点要一起裁掉 ----
    eq("连续标点", Platforms.firstLink("https://x.com/a!。,;"), "https://x.com/a");

    // ---- URL 中间 legitimately 含这些字符时不能被误伤 ----
    eq("中间半角感叹号保留", Platforms.firstLink("https://x.com/a!b"), "https://x.com/a!b");
    eq("中间半角句点保留", Platforms.firstLink("https://x.com/a.b"), "https://x.com/a.b");
    eq("查询串保留", Platforms.firstLink("https://www.bilibili.com/video/BV1xx?p=2&t=3"),
            "https://www.bilibili.com/video/BV1xx?p=2&t=3");
    eq("尾斜杠保留", Platforms.firstLink("https://v.douyin.com/abc/"), "https://v.douyin.com/abc/");
    eq("尾斜杠+句号", Platforms.firstLink("https://v.douyin.com/abc/。"), "https://v.douyin.com/abc/");
    eq("含 xsec_token 的完整链接保留",
            Platforms.firstLink("https://www.xiaohongshu.com/explore/6a840ef9?xsec_token=ABcd&xsec_source=pc_feed"),
            "https://www.xiaohongshu.com/explore/6a840ef9?xsec_token=ABcd&xsec_source=pc_feed");

    // ---- 其它既有行为不能被裁剪逻辑带坏 ----
    eq("无链接返回 null", Platforms.firstLink("今天天气不错"), null);
    eq("BV 兜底", Platforms.firstLink("看这个 bv1x4y1z7h2b"),
            "https://www.bilibili.com/video/BV1x4y1z7h2b");
    eq("图片链接跳过", Platforms.firstLink("https://x.com/a.jpg 看这个"), null);
    eq("图片链接带句号也跳过", Platforms.firstLink("https://x.com/a.jpg。"), null);
    eq("取第一个链接", Platforms.firstLink("先看这个 https://x.com/a 再看 https://y.com/b"),
            "https://x.com/a");
    eq("整段文案里的 B 站链接", Platforms.firstLink("【xxx】https://www.bilibili.com/video/BV1bqy5zJE3W 复制打开"),
            "https://www.bilibili.com/video/BV1bqy5zJE3W");

    System.out.println("pass=" + pass + " fail=" + fail);
    if (fail > 0) System.exit(1);
  }
}
