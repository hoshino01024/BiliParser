#!/usr/bin/env python3
"""把 Downloader.safeName 从源码里抠出来，套一层壳供离线单测调用。

用法：python3 gen-safename.py [Downloader.java 路径]
输出：同目录下的 SafeName.java（可重复执行，每次都跟着源码走）
"""
import re
import sys

SRC = sys.argv[1] if len(sys.argv) > 1 else \
    "/root/workspace/bili-android/app/src/app/biliparse/Downloader.java"

s = open(SRC, encoding="utf-8").read()

# 方法体：从 "static String safeName"（丢掉 private）到行首 4 空格的收尾大括号
m = re.search(r"(static String safeName\(String s\) \{.*?\n    \})", s, re.S)
if not m:
    sys.exit("Downloader.java 里找不到 safeName，源码结构变了？")

shim = '''// 由 gen-safename.py 从 Downloader.java 自动生成，请勿手改。
// 抠出的是仓库里真实的那份 safeName 实现，只套了一层壳方便离线单测调用。
public class SafeName {
  %s

  public static String run(String s) {
    return safeName(s);
  }
}
''' % m.group(1).replace("static String safeName", "static String safeName", 1)

open("SafeName.java", "w", encoding="utf-8").write(shim)
print("wrote SafeName.java")
