public class TestFmt {
  static int pass=0,fail=0;
  static void eq(String l,String got,String want){ if(got.equals(want)){pass++;System.out.println("ok   "+l);}else{fail++;System.out.println("FAIL "+l+" got="+got+" want="+want);} }
  public static void main(String[] a){
    eq("0.5", FmtSpeed.fmtSpeed(0.5f), "0.5x");
    eq("0.75", FmtSpeed.fmtSpeed(0.75f), "0.75x");
    eq("1.0", FmtSpeed.fmtSpeed(1f), "1x");
    eq("1.25", FmtSpeed.fmtSpeed(1.25f), "1.25x");
    eq("1.5", FmtSpeed.fmtSpeed(1.5f), "1.5x");
    eq("2.0", FmtSpeed.fmtSpeed(2f), "2x");
    System.out.println("pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
  }
}
