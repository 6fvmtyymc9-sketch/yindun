#!/usr/bin/env python3
"""Collect scores once per audio and select aggregation on development data."""

import argparse
import base64
from collections import Counter
import hashlib
import json
from pathlib import Path
import statistics
import time
from urllib.parse import urlsplit
from urllib.request import urlopen

from build_dev200 import load_jsonl, manifest_id, read_labeled
from eval_audio_index import post
from sft_windows import DEFAULT_HOP, METHODS, THRESHOLD, aggregate


def validate_endpoint(url):
    if urlsplit(url).hostname not in ("localhost", "127.0.0.1", "::1"):
        raise ValueError("评测只允许连接 GPU 容器的回环地址")
    with urlopen(url.rstrip("/") + "/health", timeout=5) as response:
        health = json.load(response)
    if health.get("ok") is not True:
        raise ValueError("SFT /health 尚未就绪")
    if health.get("maxNew") != 768:
        raise ValueError("评测要求 SFT_MAX_NEW=768")
    return health


def write_json(path, data):
    with path.open("x", encoding="utf-8") as out:
        json.dump(data, out, ensure_ascii=False, indent=2)
        out.write("\n")


def collect(args, config):
    rows = read_labeled(args.index, 15 if args.phase == "real30" else 100)
    if args.phase == "dev" and (not args.dev_md5 or
            hashlib.md5(args.index.read_bytes()).hexdigest() != args.dev_md5):
        raise ValueError("开发集清单 MD5 与登记值不符")
    if args.phase != "dev" and hashlib.sha256(args.index.read_bytes()).hexdigest() != args.index_sha256:
        raise ValueError("冻结清单 SHA256 与登记值不符")
    audio_paths = [args.audio_dir / row["file"] for row in rows]
    if any(not path.is_file() or not 0 < path.stat().st_size <= 12 * 1024**2 for path in audio_paths):
        raise ValueError("音频缺失、为空或超过 /judge 大小限制")
    validate_endpoint(args.url)
    with args.out.open("x", encoding="utf-8") as fp:
        for row, path in zip(rows, audio_paths):
            payload = {"audio_b64": base64.b64encode(path.read_bytes()).decode(),
                       "windows": config["windows"], "hop": config["hop"], "agg": config["agg"],
                       "noisyor_scale": config["scale"], "collect_windows": args.phase == "dev" or config["windows"] == 1}
            started = time.monotonic()
            try:
                result = post(args.url, payload)
                if not result.get("ok") or "perWindow" not in result:
                    raise ValueError("SFT 未返回分窗字段")
                record = {k: result.get(k) for k in ("p", "durSec", "perWindow", "inference",
                                                      "confidence", "skipped")}
            except Exception as error:
                record = {"err": type(error).__name__}
            record.update(file=row["file"], label=row["label"],
                          ms=round((time.monotonic() - started) * 1000))
            fp.write(json.dumps(record, ensure_ascii=False) + "\n")
            fp.flush()
    return load_jsonl(args.out)


def metrics(rows, config=None):
    scores = []
    for row in rows:
        p = row.get("p")
        if config:
            windows = [w for w in row["perWindow"] if w["t0"] < config["windows"] * config["hop"]]
            p = aggregate(windows, config["agg"], config["hop"], config["scale"])
        scores.append((row["label"], p))
    counts = Counter(label for label, p in scores if p is not None and p >= THRESHOLD)
    return {"recall": counts["fraud"], "falsePositives": counts["normal"],
            "unknown": sum(p is None for _, p in scores),
            "meanCollectionMs": round(statistics.mean(row["ms"] for row in rows), 2)}


def dev_report(rows, duration_rows, dev_md5):
    if Counter(row["label"] for row in duration_rows) != {"fraud": 100, "normal": 100} or any(
        type(row.get("durSec")) not in (float, int) or row["durSec"] <= 0 for row in duration_rows
    ) or len({row["file"] for row in duration_rows}) != 200:
        raise ValueError("TAF-200 历史结果缺有效时长")
    configs = [{"agg": "first", "windows": 1, "hop": DEFAULT_HOP, "scale": 1.0}]
    for windows in (2, 3, 4):
        for method in METHODS[1:]:
            for scale in ((0.85, 0.9, 0.95, 1.0) if method == "noisyor" else (1.0,)):
                configs.append({"agg": method, "windows": windows, "hop": DEFAULT_HOP, "scale": scale})
    trials = [{**c, **metrics(rows, c)} for c in configs]
    baseline = trials[0]["falsePositives"]
    best = min((t for t in trials if t["falsePositives"] <= baseline),
               key=lambda t: (-t["recall"], t["falsePositives"], t["windows"], t["unknown"]))
    return {"devMd5": dev_md5, "selected": {k: best[k] for k in configs[0]}, "trials": trials,
            "nullConfidenceRate": null_rate(rows),
            "tafDurationCounts": {f"gt{n}": sum(r["durSec"] > n for r in duration_rows)
                                  for n in (30, 60, 90)}}


def null_rate(rows):
    windows = [window for row in rows for window in row["perWindow"]]
    return (sum(window["confidence"] is None for window in windows) / len(windows)
            if windows else 1.0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", choices=("dev", "taf200", "real30"), required=True)
    parser.add_argument("--url", default="http://127.0.0.1:8000")
    parser.add_argument("--index", type=Path, required=True)
    parser.add_argument("--audio-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="私有逐条结果")
    parser.add_argument("--report", type=Path, required=True, help="仅含统计及配置")
    parser.add_argument("--dev-md5", help="开发集登记的 MD5")
    parser.add_argument("--durations", type=Path, help="TAF-200 已有基线逐条结果，仅统计 durSec")
    parser.add_argument("--index-sha256", help="冻结集清单的事先登记 SHA256")
    parser.add_argument("--selection", type=Path, help="开发集报告")
    parser.add_argument("--score-file", type=Path, help="只离线给同一份开发集结果打分")
    parser.add_argument("--lora-checkpoint", action="store_true", help="按 1%% null 率门槛验收")
    parser.add_argument("--checkpoint-name", help="开发集评测时使用的检查点编号")
    args = parser.parse_args()
    if args.report.exists():
        parser.error("统计报告需使用新路径")
    if args.phase == "dev":
        if args.lora_checkpoint and (not args.selection or not args.checkpoint_name):
            parser.error("LoRA 开发集需要 A 的选择报告和 --checkpoint-name")
        if not args.durations or not args.dev_md5:
            parser.error("开发集需要 --durations 和 --dev-md5")
        durations = load_jsonl(args.durations)
        config = {"windows": 4, "hop": DEFAULT_HOP, "agg": "max", "scale": 1.0}
        if args.score_file:
            index = read_labeled(args.index, 100)
            rows = load_jsonl(args.score_file)
            if ([(r["file"], r["label"]) for r in index] != [(r["file"], r["label"]) for r in rows]
                    or hashlib.md5(args.index.read_bytes()).hexdigest() != args.dev_md5):
                parser.error("离线结果和登记的开发集不匹配")
        else:
            rows = collect(args, config)
    else:
        if not args.selection or not args.index_sha256 or args.score_file:
            parser.error("冻结集需要开发集所选配置和事先登记的 SHA256")
        chosen = json.loads(args.selection.read_text())
        if args.lora_checkpoint and (not chosen.get("loraEligible") or not chosen.get("checkpointSelected")):
            parser.error("LoRA 须先通过开发集 null 门槛并经检查点选择")
        config = chosen["selected"]
        if args.lora_checkpoint:
            lora = validate_endpoint(args.url).get("lora")
            if not lora or Path(lora).name != chosen["checkpoint"]:
                parser.error("服务加载的检查点不是开发集选中的检查点")
        rows = collect(args, config)
    if any(row.get("err") for row in rows):
        parser.error("存在请求错误，记录已保留，本批不能出验收统计")
    if args.phase == "dev":
        report = dev_report(rows, durations, args.dev_md5)
        if args.lora_checkpoint:
            original = json.loads(args.selection.read_text())
            if original["devMd5"] != args.dev_md5:
                parser.error("必须与任务 A 使用同一开发集")
            report["selected"] = original["selected"]
            report["fixedMethodMetrics"] = metrics(rows, original["selected"])
            report["referenceFalsePositives"] = next(
                trial["falsePositives"] for trial in original["trials"]
                if all(trial[key] == value for key, value in original["selected"].items())
            )
            report["checkpoint"] = args.checkpoint_name
            report["loraEligible"] = report["nullConfidenceRate"] <= 0.01
    else:
        report = {"phase": args.phase, "config": config, "manifestId": manifest_id(rows),
                  **metrics(rows),
                  "nullConfidenceRate": null_rate(rows),
                  "checkpoint": chosen.get("checkpoint")}
    write_json(args.report, report)
    print(json.dumps(report.get("selected", report.get("config")), ensure_ascii=False))


if __name__ == "__main__":
    main()
