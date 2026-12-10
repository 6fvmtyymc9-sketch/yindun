#!/usr/bin/env python3
"""Reproduce the three TAF-200 comparisons from the recorded product run."""

from collections import Counter
from hashlib import md5
import json
from pathlib import Path


def main():
    source = Path(__file__).with_name("product_taf200_1017.jsonl")
    rows = [json.loads(line) for line in source.read_text(encoding="utf-8").splitlines() if line.strip()]
    if Counter(r["label"] for r in rows) != {"fraud": 100, "normal": 100}:
        raise SystemExit("需要冻结样本各 100 条")
    if len({r["file"] for r in rows}) != 200:
        raise SystemExit("冻结样本文件名重复")
    configs = {
        "只用 SFT（p≥0.85）": lambda r: r["sftIsFraud"] is True
        and r["sftP"] is not None and r["sftP"] >= .85,
        "规则 + 第二票": lambda r: r["stage"] >= 2 and not r["seconded"],
        "三票融合（产品）": lambda r: r["stage"] >= 2,
    }
    print(f"数据 MD5 {md5(source.read_bytes()).hexdigest()}")
    print("| 配置 | 诈骗检出 /100 | 正常误报 /100 |\n| --- | ---: | ---: |")
    for name, hits in configs.items():
        totals = Counter(r["label"] for r in rows if hits(r))
        print(f"| {name} | {totals['fraud']} | {totals['normal']} |")
    print(f"S4 {sum(r['stage'] == 4 for r in rows)} 条；"
          f"seconded {sum(r['seconded'] for r in rows)} 条；"
          f"hint {sum(r['hint'] for r in rows)} 条，"
          f"其中正常 {sum(r['hint'] and r['label'] == 'normal' for r in rows)} 条。")


if __name__ == "__main__":
    main()
