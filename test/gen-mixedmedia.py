#!/usr/bin/env python3
"""从 Provider.java 抠出 parseFxMedia / pickVideo，套壳成可离线单测的 MixedMedia.java。

为什么要抠而不是直接编译 Provider.java：
Provider 依赖大量 Android 类（Context、DownloadManager 等），本机 JVM 跑不动。
这里只抠出纯逻辑的两个静态方法 + 它们用到的小助手，行为与仓库里那份完全一致。

改了 app/src/app/biliparse/Provider.java 的这两个方法后，要重新跑本脚本。
"""
import re
import os

SRC = "/root/workspace/bili-android/app/src/app/biliparse/Provider.java"
OUT = "/root/workspace/bili-android/test/MixedMedia.java"

s = open(SRC, encoding="utf-8").read()


def grab(sig):
    """抓一个方法的完整源码（含大括号配平）。"""
    i = s.index(sig)
    j = s.index("{", i)
    depth = 0
    k = j
    while k < len(s):
        if s[k] == "{":
            depth += 1
        elif s[k] == "}":
            depth -= 1
            if depth == 0:
                return s[i:k + 1]
        k += 1
    raise SystemExit("大括号没配平: " + sig)


pick = grab("static String pickVideo(")
parse = grab("static void parseFxMedia(")

# 还需要 str / num / https / firstNonEmpty 这几个小助手
helpers = []
for sig in ("static String str(", "static long num(", "static String https(", "static String firstNonEmpty("):
    helpers.append(grab(sig))

body = "\n\n".join(helpers + [pick, parse])

# 包一层：org.json 的 JSONObject/JSONArray + java.util.List
out = f"""import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import app.biliparse.model.Parsed;

/**
 * 生成物 —— 由 gen-mixedmedia.py 从 Provider.java 抠出，不要手改，也不要提交。
 * 改 Provider.java 的 parseFxMedia / pickVideo 后重新跑 gen-mixedmedia.py。
 */
public class MixedMedia {{

{body}
}}
"""

open(OUT, "w", encoding="utf-8").write(out)
print("wrote", OUT, len(out), "bytes")
