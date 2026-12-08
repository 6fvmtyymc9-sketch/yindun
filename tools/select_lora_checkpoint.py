#!/usr/bin/env python3
"""Choose one R5 checkpoint using only comparable development-set results."""

import argparse
import json
from pathlib import Path

from eval_windows import write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports", nargs="+", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    reports = [json.loads(path.read_text()) for path in args.reports]
    reference = reports[0]
    if any(r["devMd5"] != reference["devMd5"] or r["selected"] != reference["selected"]
           or r["referenceFalsePositives"] != reference["referenceFalsePositives"] for r in reports) or len({r["checkpoint"] for r in reports}) != len(reports):
        parser.error("开发集/聚合配置不一致，或检查点重复")
    eligible = [r for r in reports if r["loraEligible"] and r["nullConfidenceRate"] <= 0.01]
    if not eligible:
        parser.error("没有满足 null 率 ≤1% 的检查点")
    eligible = [r for r in eligible if
                r["fixedMethodMetrics"]["falsePositives"] <= reference["referenceFalsePositives"]]
    if not eligible:
        parser.error("检查点的开发集误报均高于任务 A 的同配置结果")
    best = min(eligible, key=lambda r: (-r["fixedMethodMetrics"]["recall"],
                                       r["fixedMethodMetrics"]["falsePositives"],
                                       r["fixedMethodMetrics"]["unknown"], r["checkpoint"]))
    write_json(args.out, {**best, "checkpointSelected": True})
    print(best["checkpoint"])


if __name__ == "__main__":
    main()
