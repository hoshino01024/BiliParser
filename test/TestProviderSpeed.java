/**
 * 失败接口退速（Provider.markFailed）。
 *
 * 语义：某次解析失败后要写回测速缓存，惩罚值 = max(旧值, FAIL_PENALTY_MS)，
 * 这样一个已经坏掉的接口不会再永远排在第一个（每次解析都先白等它一轮超时）。
 *
 * Provider.markFailed 是 private static，跑测试的办法是从源码里把这段方法抠出来，
 * 套一层壳（见 README 里的生成步骤）；这样测的仍然是仓库里那份真实实现。
 */
public class TestProviderSpeed {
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

  /** 一个记着 speed 的假 ParseConfig。 */
  static class Cfg implements MarkFailed.ParseConfig {
    final java.util.Map<String, Long> m = new java.util.HashMap<String, Long>();

    public long speed(String id) {
      Long v = m.get(id);
      return v == null ? 0L : v;
    }

    public void recordSpeed(String id, long ms) {
      m.put(id, ms);
    }
  }

  public static void main(String[] a) {
    // 惩罚常量就是源码里那个 15 秒
    eq("惩罚常量 = 15000ms", MarkFailed.FAIL_PENALTY_MS, 15000L);

    // 没测过的接口（speed=0）失败后 → 15 秒
    Cfg c1 = new Cfg();
    MarkFailed.markFailed(c1, new MarkFailed.Provider("p_new"));
    eq("没测过的接口失败后记 15 秒", c1.speed("p_new"), 15000L);

    // 曾经很快（3 秒）但现在失败 → 抬到 15 秒
    Cfg c2 = new Cfg();
    c2.recordSpeed("p_fast", 3000L);
    MarkFailed.markFailed(c2, new MarkFailed.Provider("p_fast"));
    eq("曾很快的接口失败后抬到 15 秒", c2.speed("p_fast"), 15000L);

    // 本来就慢（30 秒）→ 保持 30 秒，不要被改小
    Cfg c3 = new Cfg();
    c3.recordSpeed("p_slow", 30000L);
    MarkFailed.markFailed(c3, new MarkFailed.Provider("p_slow"));
    eq("本来就慢的接口保持原值", c3.speed("p_slow"), 30000L);

    // 正好等于惩罚值 → 不变
    Cfg c4 = new Cfg();
    c4.recordSpeed("p_eq", 15000L);
    MarkFailed.markFailed(c4, new MarkFailed.Provider("p_eq"));
    eq("正好等于惩罚值不变", c4.speed("p_eq"), 15000L);

    // 只影响这一个接口，别串味
    Cfg c5 = new Cfg();
    c5.recordSpeed("p_ok", 800L);
    c5.recordSpeed("p_bad", 1000L);
    MarkFailed.markFailed(c5, new MarkFailed.Provider("p_bad"));
    eq("别的接口不受影响", c5.speed("p_ok"), 800L);
    eq("坏接口被抬到 15 秒", c5.speed("p_bad"), 15000L);

    System.out.println("pass=" + pass + " fail=" + fail);
    if (fail > 0) System.exit(1);
  }
}
