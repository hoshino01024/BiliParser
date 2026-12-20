#!/usr/bin/env python3
"""把 Provider.markFailed 从源码里抠出来，套一层壳供离线单测调用。

用法：python3 gen-markfailed.py [Provider.java 路径]
输出：同目录下的 MarkFailed.java（可重复执行，每次都跟着源码走）
"""
import os
import re
import sys

SRC = sys.argv[1] if len(sys.argv) > 1 else \
    "/root/workspace/bili-android/app/src/app/biliparse/Provider.java"

s = open(SRC, encoding="utf-8").read()

# 方法体：从 "static void markFailed"（丢掉 private）到行首 4 空格的收尾大括号
m = re.search(r"(static void markFailed\(ParseConfig cfg, Provider p\) \{.*?\n    \})", s, re.S)
if not m:
    sys.exit("Provider.java 里找不到 markFailed，源码结构变了？")
# 惩罚常量也从源码取，不写死（源码里是 15_000L 这种带下划线的写法）
c = re.search(r"FAIL_PENALTY_MS\s*=\s*([0-9_]+)L", s)
if not c:
    sys.exit("Provider.java 里找不到 FAIL_PENALTY_MS")
penalty = c.group(1).replace("_", "")

shim = '''// 由 gen-markfailed.py 从 Provider.java 自动生成，请勿手改。
// 抠出的是仓库里真实的那份 markFailed 实现，只套了一层壳方便离线单测调用。
public class MarkFailed {
  static final long FAIL_PENALTY_MS = %sL;

  interface ParseConfig {
    long speed(String id);

    void recordSpeed(String id, long ms);
  }

  static class Provider {
    final String id;

    Provider(String id) {
      this.id = id;
    }
  }

  %s
}
''' % (penalty, m.group(1))

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "MarkFailed.java")
open(out, "w", encoding="utf-8").write(shim)
print("wrote", out)
