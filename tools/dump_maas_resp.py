#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""打印 MaaS 一次对话的完整响应结构，用来判断模型是"直答"还是"先思考"。

判断依据：
  choices[0].message.content 非空          -> 直答型，现有代码可直接用
  choices[0].message.reasoning_content 非空 -> 思考型，content 可能为空或只有答案尾巴
  finish_reason == 'length'                -> token 给少了，答案被截断
"""
import json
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


def main():
    model = sys.argv[1] if len(sys.argv) > 1 else "deepseek-v4.1-flash-1017"
    prompt = sys.argv[2] if len(sys.argv) > 2 else "只回复两个字：可用"
    maxtok = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3].isdigit() else 256
    no_think = "--no-think" in sys.argv

    conf = load_env(ENV_PATH)
    url = conf["MAAS_URL"]
    key = conf["MAAS_KEY"]

    payload = {
        "model": model,
        "messages": [{"role": "user", "content": prompt}],
        "max_tokens": maxtok,
        "temperature": 0,
    }
    if no_think:
        # 与 cloud/src/Pangu.js 里 deepseek 分支发的参数完全一致
        payload["thinking"] = {"type": "disabled"}
    if no_think:
        # 与 cloud/src/Pangu.js 里 deepseek 分支发的参数完全一致
        payload["thinking"] = {"type": "disabled"}
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + key},
    )
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            body = r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        print("HTTP", e.code)
        print(e.read().decode("utf-8", "replace")[:800])
        return 1
    except Exception as e:  # noqa: BLE001
        print("ERR", type(e).__name__, e)
        return 1

    print("no_think 参数 :", "已发送 thinking={type:disabled}" if no_think else "未发送")
    print("no_think 参数 :", "已发送 thinking={type:disabled}" if no_think else "未发送")
    print("---- 原始响应（截断 2000 字）----")
    print(body[:2000])
    print("---- 结构分析 ----")
    try:
        js = json.loads(body)
    except Exception as e:  # noqa: BLE001
        print("不是 JSON:", e)
        return 1

    ch = (js.get("choices") or [{}])[0]
    msg = ch.get("message") or {}
    print("message 顶层字段 :", list(msg.keys()))
    for k in ("content", "reasoning_content", "reasoning", "tool_calls"):
        if k in msg:
            v = msg[k]
            if isinstance(v, str):
                print("  %-18s len=%-5d repr[:120]=%r" % (k, len(v), v[:120]))
            else:
                print("  %-18s = %r" % (k, v))
    print("finish_reason    :", ch.get("finish_reason"))
    print("usage            :", js.get("usage"))

    c = (msg.get("content") or "").strip()
    rc = (msg.get("reasoning_content") or "").strip()
    print("---- 结论 ----")
    if c and not rc:
        print("直答型：content 有内容、无 reasoning_content -> 现有代码可直接用")
    elif rc and not c:
        print("!! 思考型：内容全在 reasoning_content，content 为空 -> 现有代码会拿到空串，必须改剥离/取值逻辑")
    elif c and rc:
        print("思考型（两者都有）：content 有最终答案，reasoning_content 是思考过程")
    elif ch.get("finish_reason") == "length":
        print("token 不够，被截断：加大 max_tokens 再试")
    else:
        print("两者都空，需要看原始响应")
    return 0


if __name__ == "__main__":
    sys.exit(main())
