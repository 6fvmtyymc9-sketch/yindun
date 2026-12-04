#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""MaaS 模型可用性只读探测：不改任何配置、不写库、不发业务请求。

用法（在 ECS 上）：
    python3 tools/probe_maas_model.py deepseek-v4.1-flash-1017

做三件事：
  1. 列出 /v1/models 里所有模型，标出目标模型在不在、以及有没有别的新候选
  2. 用目标模型发一次最小对话请求（max_tokens=16），看返回 200 还是 403/404
  3. 打印 .env 里当前 MAAS_MODEL（只显示值，KEY 不打印）

判定：
  200 + 有 content        → 可用，可以改 .env
  403 ModelArts.81004      → 模型在、账号未订阅，必须去控制台开通
  404 ModelArts.81009      → 模型名不存在，换名或改区
"""
import json
import os
import sys
import urllib.error
import urllib.request

ENV_PATH = "/opt/yindun/.env"


def load_env(path):
    conf = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            conf[k.strip()] = v.strip().strip('"').strip("'")
    return conf


def http(url, payload=None, headers=None, timeout=30):
    data = None
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, "%s: %s" % (type(e).__name__, e)


def main():
    target = sys.argv[1] if len(sys.argv) > 1 else None
    conf = load_env(ENV_PATH)
    raw_url = (conf.get("MAAS_URL") or "").rstrip("/")
    key = conf.get("MAAS_KEY") or ""
    cur = conf.get("MAAS_MODEL") or ""

    # MAAS_URL 在 .env 里存的是完整端点 .../v2/chat/completions，
    # 探测列表和重发对话都要从它反推 base（.../v2）。
    chat_url = raw_url
    base = raw_url[: -len("/chat/completions")] if raw_url.endswith("/chat/completions") else raw_url

    print("=" * 64)
    print("当前 .env 配置：")
    print("  MAAS_URL   =", chat_url)
    print("  推导 base  =", base)
    print("  MAAS_MODEL =", cur or "(空)")
    print("  MAAS_KEY   = (已隐藏，长度 %d)" % len(key))
    print("=" * 64)

    if not base or not key:
        print("!! MAAS_URL 或 MAAS_KEY 为空，无法探测")
        return 2

    # 1) 列模型
    list_url = base + "/models"
    st, body = http(list_url, headers={"Authorization": "Bearer " + key})
    print("\n[1] GET %s -> %s" % (list_url, st))
    names = []
    if st == 200:
        try:
            js = json.loads(body)
            names = [m.get("id") for m in js.get("data", [])]
            print("    模型共 %d 个：" % len(names))
            for n in names:
                mark = "  <== 目标" if n == target else ""
                print("      -", n, mark)
        except Exception as e:  # noqa: BLE001
            print("    解析失败：", e, body[:300])
    else:
        print("    响应：", body[:500])

    if target:
        print("\n[1b] 目标模型 %s 在列表中：%s" % (target, "是" if target in names else "否"))

    # 2) 最小对话
    if target:
        payload = {
            "model": target,
            "messages": [{"role": "user", "content": "只回复两个字：可用"}],
            "max_tokens": 16,
            "temperature": 0,
        }
        st2, body2 = http(chat_url, payload=payload,
                          headers={"Authorization": "Bearer " + key}, timeout=60)
        print("\n[2] POST %s model=%s -> %s" % (chat_url, target, st2))
        if st2 == 200:
            try:
                js = json.loads(body2)
                ch = js.get("choices") or []
                txt = ch[0]["message"].get("content") if ch else None
                txt = (txt or "").replace("\n", " ").strip()
                print("    >>> 可用。模型回复：%r" % (txt[:60] or "(空)"))
                print("    >>> 结论：账号已开通，可以改 .env 的 MAAS_MODEL")
            except Exception as e:  # noqa: BLE001
                print("    200 但解析失败：", e, body2[:300])
        else:
            print("    响应：", body2[:500])
            low = body2.lower()
            if "81004" in body2:
                print("    >>> 结论：模型名在服务端存在，但本账号未订阅（403/81004）")
                print("    >>> 处理：去 MaaS 控制台「模型广场/服务开通」订阅该模型，再跑一次本脚本")
            elif "81009" in body2:
                print("    >>> 结论：模型名不存在（404/81009）")
                print("    >>> 处理：核对模型名后缀（-1017/-1018）与区域 cn-north-4")
            else:
                print("    >>> 结论：其他错误，需要看完整响应")
    return 0


if __name__ == "__main__":
    sys.exit(main())
