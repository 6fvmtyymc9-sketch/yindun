#!/usr/bin/env python3
"""Grade the five frozen launch criteria without tuning on the test data."""

import argparse
from collections import Counter
import json
from pathlib import Path

from build_dev200 import load_jsonl, manifest_id


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--taf200", type=Path, required=True, help="SFT 直连 TAF-200 统计")
    parser.add_argument("--real30", type=Path, required=True, help="SFT 直连真人录音统计")
    parser.add_argument("--product", type=Path, required=True, help="--frozen 产品链路运行记录")
    args = parser.parse_args()

    taf = json.loads(args.taf200.read_text())
    real = json.loads(args.real30.read_text())
    if (taf["phase"] != "taf200" or real["phase"] != "real30"
            or taf["config"] != real["config"] or taf.get("checkpoint") != real.get("checkpoint")):
        parser.error("需要来自同一配置的 TAF-200 和真人冻结测试报告")
    rows = load_jsonl(args.product)
    config = taf["config"]
    if (manifest_id(rows) != taf["manifestId"]
            or Counter(row["label"] for row in rows) != {"fraud": 100, "normal": 100}
            or len({row["file"] for row in rows}) != 200 or any(
                type(row.get("ms")) is not int or type(row.get("stage")) is not int
                or type(row.get("sftWaitTimedOut")) is not bool
                or row.get("model") != "deepseek-v4.1-flash-1017"
                or (row.get("sftP") is not None and config["windows"] > 1 and
                    (row.get("agg") != config["agg"] or row.get("hop") != config["hop"]
                     or row.get("noisyorScale") != config["scale"] or row.get("windowsUsed") not in
                     range(1, config["windows"] + 1)))
                for row in rows
            )):
        parser.error("产品链路缺项，或第二票/分窗配置与验收口径不符")

    pushed = Counter(row["label"] for row in rows if row["stage"] >= 2)
    missing = sum(row.get("sftP") is None and not row["sftWaitTimedOut"] for row in rows)
    timeouts = sum(row["sftWaitTimedOut"] for row in rows)
    p90 = sorted(row["ms"] for row in rows)[179]
    taf_ok = ((taf["recall"] >= 94 and taf["falsePositives"] < 12)
              or (taf["recall"] > 94 and taf["falsePositives"] <= 12))
    checks = {
        "productRecall": {"value": pushed["fraud"], "pass": pushed["fraud"] >= 96},
        "productFalsePositives": {"value": pushed["normal"], "pass": pushed["normal"] == 0},
        "sftTaf200": {"value": [taf["recall"], taf["falsePositives"]], "pass": taf_ok},
        "sftReal30": {"value": [real["recall"], real["falsePositives"]],
                      "pass": real["recall"] == 15 and real["falsePositives"] == 0},
        "productLatency": {"value": {"timeouts": timeouts, "p90Ms": p90},
                           "pass": timeouts <= 2 and p90 <= 60_000},
    }
    passed = missing == 0 and all(check["pass"] for check in checks.values())
    print(json.dumps({"checks": checks, "unexpectedMissingSft": missing, "pass": passed},
                     ensure_ascii=False, indent=2))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
