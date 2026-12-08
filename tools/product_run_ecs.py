#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""TAF-200 产品链路跑批（ECS 本地版）。

与容器上的 ~/taf200/product_run.py 逻辑完全一致，只做三件事不同：
  1. 路径改成相对脚本自身定位，不再依赖 ~/taf 与 ~/taf200
  2. 默认打 127.0.0.1:8080（本机回环），不再绕公网
  3. 跑批前后自动核对 SFT 票是否活着（runs 增量），防止"第三票没参与却出数"
  4. --frozen 使用 TAF_SELECTION 指定开发集配置，输出必须是一份新的记录

用法（在 ECS 上）：
    python3 /opt/yindun/taf200/product_run_ecs.py               # 跑
    python3 /opt/yindun/taf200/product_run_ecs.py --check       # 只自检，不发请求
    python3 /opt/yindun/taf200/product_run_ecs.py --force       # sft.ok 不为 true 也跑

关键字段：
  sft.seconded=true  → 规则/大模型没到告警，SFT 把它们抬到 S2（真正救回）
  sft.hint=true      → 只有 SFT 说可疑，大模型不认，只留痕不推送
断点续跑：已在 out 文件里的 file 跳过。
"""
import base64
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

BASE = os.path.dirname(os.path.abspath(__file__))
IDX = os.environ.get("TAF_INDEX", os.path.join(BASE, "index.jsonl"))
AUD = os.environ.get("TAF_AUDIO_DIR", os.path.join(BASE, "audio"))
OUT = os.environ.get("TAF_OUT", os.path.join(BASE, "product_taf200.jsonl"))

API = os.environ.get("YINDUN_API", "http://127.0.0.1:8080/api/callaudio")
HEALTH = os.environ.get("YINDUN_HEALTH", "http://127.0.0.1:8080/api/health")

ARGS = sys.argv[1:]
ONLY_CHECK = "--check" in ARGS
FORCE = "--force" in ARGS
FROZEN = "--frozen" in ARGS
if FROZEN and FORCE:
    sys.exit("--frozen 不允许第三票缺席时强制开始")


def read_health():
    """读 /api/health 的 sft 块；返回 (ok, runs, model, lora) —— 读不到返回 None。"""
    try:
        d = json.loads(urllib.request.urlopen(HEALTH, timeout=15).read())
    except Exception as e:
        print("  [自检] 读 health 失败：%s %s" % (type(e).__name__, e), flush=True)
        return None
    s = d.get("sft") or {}
    return {
        "ok": s.get("ok"),
        "runs": s.get("runs"),
        "model": s.get("model"),
        "usingLora": s.get("usingLora"),
        "windows": s.get("windows"),
        "windowConfig": s.get("windowConfig"),
        "maxNew": s.get("maxNew"),
        "secondVote": (d.get("model") or {}).get("model"),
    }


def show_health(tag):
    h = read_health()
    if h is None:
        return None
    print("  [自检-%s] sft.ok=%s  runs=%s  model=%s  usingLora=%s"
          % (tag, h["ok"], h["runs"], h["model"], h["usingLora"]), flush=True)
    return h



def matches_selection(health, decision):
    if not health or health.get("ok") is not True:
        return False
    config = decision["selected"]
    server = health.get("windowConfig") or {}
    if (health.get("maxNew") != 768 or health.get("secondVote") != "deepseek-v4.1-flash-1017"
            or health.get("windows") != config["windows"]
            or health.get("usingLora") != bool(decision.get("checkpointSelected"))):
        return False
    return config["windows"] == 1 or (
        server.get("agg") == config["agg"] and server.get("hop") == config["hop"]
        and server.get("scale") == config["scale"] and server.get("maxWindows", 0) >= config["windows"]
    )


# ---------------- 跑批前自检 ----------------
print("=== 跑批前自检 ===", flush=True)
print("  接口 %s" % API, flush=True)
print("  清单 %s" % IDX, flush=True)
print("  音频 %s" % AUD, flush=True)
print("  输出 %s" % OUT, flush=True)

h0 = show_health("前")
if h0 is None:
    if not FORCE:
        print("中止：读不到 health，无法确认第三票状态。确需继续请加 --force。", flush=True)
        sys.exit(2)
elif h0.get("ok") is not True:
    if not FORCE:
        print("中止：sft.ok 不为 true，此时跑出来的必然缺第三票（等同废数）。"
              "确需继续请加 --force。", flush=True)
        sys.exit(2)

if FROZEN:
    selection_file = os.environ.get("TAF_SELECTION")
    if not selection_file:
        sys.exit("--frozen 需要 TAF_SELECTION 指向开发集选择报告")
    selection = json.loads(Path(selection_file).read_text(encoding="utf-8"))
    if not matches_selection(h0, selection):
        sys.exit("线上模型或分窗配置与冻结评测计划不一致")

if ONLY_CHECK:
    rows = [json.loads(l) for l in open(IDX, encoding="utf-8") if l.strip()]
    miss = [r["file"] for r in rows if not os.path.exists(os.path.join(AUD, r["file"]))]
    print("  [自检] 清单 %d 条，音频缺 %d 条" % (len(rows), len(miss)), flush=True)
    if miss:
        print("  缺失示例：%s" % miss[:5], flush=True)
    print("自检结束，未发任何请求。", flush=True)
    sys.exit(0 if not miss else 3)

# ---------------- 主体：与原脚本一致 ----------------
rows = [json.loads(l) for l in open(IDX, encoding="utf-8")]
if FROZEN and (len(rows) != 200 or len({r["file"] for r in rows}) != 200):
    sys.exit("--frozen 要求 200 条互异录音")
if FROZEN and any(not os.path.isfile(os.path.join(AUD, r["file"])) for r in rows):
    sys.exit("--frozen 清单存在缺失的录音")
done = set()
if FROZEN and os.path.exists(OUT):
    sys.exit("--frozen 要求新的输出路径，禁止覆盖或续跑")
if os.path.exists(OUT):
    for l in open(OUT, encoding="utf-8"):
        if l.strip():
            try:
                done.add(json.loads(l)["file"])
            except Exception:
                pass

todo = [r for r in rows if r["file"] not in done]
print("总 %d 条，已完成 %d，待跑 %d" % (len(rows), len(done), len(todo)), flush=True)

f = open(OUT, "x" if FROZEN else "a", encoding="utf-8")
n_ok = n_fail = 0
t_start = time.time()

for i, r in enumerate(todo, 1):
    p = os.path.join(AUD, r["file"])
    if not os.path.exists(p):
        print("[%d/%d] 缺文件 %s" % (i, len(todo), r["file"]), flush=True)
        continue
    b64 = base64.b64encode(open(p, "rb").read()).decode()
    body = json.dumps({
        "audio": b64, "name": r["file"],
        "number": "13800000000", "durSec": 55, "dryRun": True,
    }).encode()

    d = None
    attempts = 1 if FROZEN else 3
    headers = {"Content-Type": "application/json"}
    if os.environ.get("YD_TOKEN"):
        headers["X-Yd-Token"] = os.environ["YD_TOKEN"]
    for attempt in range(attempts):
        try:
            req = urllib.request.Request(API, data=body,
                                         headers=headers)
            d = json.loads(urllib.request.urlopen(req, timeout=300).read())
            break
        except Exception as e:
            if attempt == attempts - 1:
                print("[%d/%d] %s 失败 %s" % (i, len(todo), r["file"][:34], type(e).__name__),
                      flush=True)
            else:
                time.sleep(3)

    if d is None:
        n_fail += 1
        time.sleep(1)
        continue

    s = d.get("sft") or {}
    if FROZEN and (not d.get("ok") or not isinstance(d.get("sftWaitTimedOut"), bool)
                   or not isinstance((d.get("meta") or {}).get("ms"), int)):
        n_fail += 1
        continue
    rec = {
        "file": r["file"], "label": r["label"], "group": r.get("group", ""),
        "stage": d.get("stage"), "stageName": d.get("stageName"),
        "level": d.get("level"), "isFraud": d.get("isFraud"),
        "basis": d.get("basis"), "sftState": d.get("sftState"),
        "sftP": s.get("p"), "seconded": s.get("seconded", False), "hint": s.get("hint", False),
        "sftWaitTimedOut": d.get("sftWaitTimedOut"),
        "ms": (d.get("meta") or {}).get("ms"),
        "model": (d.get("meta") or {}).get("model"),
        "windowsUsed": s.get("windowsUsed"), "agg": s.get("agg"),
        "hop": s.get("hop"), "noisyorScale": s.get("noisyorScale"),
        "sftVerdict": s.get("verdict", ""), "sftIsFraud": s.get("isFraud"),
        "type": d.get("type", ""), "reason": (d.get("reason") or "")[:120],
    }
    f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    f.flush()
    n_ok += 1

    if i % 10 == 0 or i == len(todo):
        el = time.time() - t_start
        eta = el / i * (len(todo) - i) / 60
        print("[%d/%d] ok=%d fail=%d 已用 %.0fmin 预计剩 %.0fmin"
              % (i, len(todo), n_ok, n_fail, el / 60, eta), flush=True)
    time.sleep(0.5)

f.close()

# ---------------- 跑批后核对第三票 ----------------
print("=== 跑批后核对 ===", flush=True)
print("结束：成功 %d，失败 %d" % (n_ok, n_fail), flush=True)
h1 = show_health("后")
if h0 and h1 and isinstance(h0.get("runs"), int) and isinstance(h1.get("runs"), int):
    delta = h1["runs"] - h0["runs"]
    print("  SFT runs 增量 %d（本次成功 %d 条）" % (delta, n_ok), flush=True)
    if n_ok > 0 and delta < n_ok * 0.8:
        print("  !! 警告：runs 增量明显小于成功条数，第三票可能未参与，"
              "这批数据不要当三票结果用。", flush=True)

if FROZEN and (n_ok != len(rows) or not matches_selection(h1, selection)):
    sys.exit("冻结跑批结果缺项或第三票掉线，不能据此验收")
