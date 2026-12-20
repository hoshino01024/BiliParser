import app.biliparse.History;
import java.util.List;
public class TestHistory {
  static int pass=0,fail=0;
  static void ck(String l, boolean ok){ if(ok){pass++;System.out.println("ok   "+l);}else{fail++;System.out.println("FAIL "+l);} }
  static History.Item item(String u,String t,String p){
    History.Item i=new History.Item(); i.url=u;i.title=t;i.platform=p;i.at=1000; return i;
  }
  public static void main(String[] a){
    String j="[]";
    j=History.add(j, item("u1","标题1","bili"), 12);
    ck("add 1", History.read(j).size()==1);
    j=History.add(j, item("u2","标题2","douyin"), 12);
    ck("add 2", History.read(j).size()==2);
    j=History.add(j, item("u1","标题1新","bili"), 12);
    List<History.Item> l=History.read(j);
    ck("dedup keeps 2", l.size()==2);
    ck("dedup moves to front", "u1".equals(l.get(0).url));
    ck("dedup updates title", "标题1新".equals(l.get(0).title));
    j=History.remove(j,"u1");
    ck("remove", History.read(j).size()==1 && "u2".equals(History.read(j).get(0).url));
    ck("bad json safe", History.read("not json{").isEmpty());
    String cap="[]";
    for(int i=0;i<20;i++) cap=History.add(cap, item("u"+i,"t"+i,"bili"), 12);
    ck("cap 12", History.read(cap).size()==12);
    System.out.println("pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
  }
}
