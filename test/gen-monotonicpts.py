#!/usr/bin/env python3
"""把 Downloader.monotonicPts 从源码里抠出来，套一层壳供离线单测调用。

用法：python3 gen-monotonicpts.py [Downloader.java 路径]
输出：同目录下的 MonotonicPts.java（可重复执行，每次都跟着源码走）
"""
import re
import sys

SRC = sys.argv[1] if len(sys.argv) > 1 else \
    "/root/workspace/bili-android/app/src/app/biliparse/Downloader.java"

s = open(SRC, encoding="utf-8").read()

m = re.search(r"(static long\[\] monotonicPts\(long\[\] decodeOrderPts\) \{.*?\n    \})", s, re.S)
if not m:
    sys.exit("Downloader.java 里找不到 monotonicPts，源码结构变了？")

shim = '''// 由 gen-monotonicpts.py 从 Downloader.java 自动生成，请勿手改。
// 抠出的是仓库里真实的那份实现，只套了一层壳方便离线单测调用。
import java.util.Arrays;

public class MonotonicPts {
  %s

  public static long[] run(long[] p) {
    return monotonicPts(p);
  }
}
''' % m.group(1)

open("MonotonicPts.java", "w", encoding="utf-8").write(shim)
print("wrote MonotonicPts.java")
