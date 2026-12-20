public class TestPlatforms {
  static int pass=0, fail=0;
  static void eq(String label, Object got, Object want){
    if(want==null?got==null:want.equals(got)){pass++;System.out.println("ok   "+label);}
    else{fail++;System.out.println("FAIL "+label+" got="+got+" want="+want);}
  }
  public static void main(String[] a){
    eq("weibo t.cn", Platforms.detect("https://t.cn/A12345"), Platforms.WEIBO);
    eq("not.cn not weibo", Platforms.detect("https://not.cn/abc"), Platforms.UNKNOWN);
    eq("x.com not douyin(19digit)", Platforms.detect("https://x.com/user/status/1234567890123456789"), Platforms.TWITTER);
    eq("bare 19 digit = douyin", Platforms.detect("1234567890123456789"), Platforms.DOUYIN);
    eq("lowercase bv firstLink", Platforms.firstLink("看这个 bv1x4y1z7h2b"), "https://www.bilibili.com/video/BV1x4y1z7h2b");
    eq("uppercase bv firstLink", Platforms.firstLink("https://b23.tv/abc"), "https://b23.tv/abc");
    eq("image excluded", Platforms.firstLink("https://x.com/a.jpg 看这个"), null);
    System.out.println("pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
  }
}
