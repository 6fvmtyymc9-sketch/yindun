#!/usr/bin/env python3
"""Build the private TeleAntiFraud development manifest and print its MD5."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import random

from build_sft_data_r4 import GramIndex, grams, norm


def load_jsonl(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8-sig").splitlines()
            if line.strip()]


def manifest_id(rows):
    items = sorted((Path(row["file"]).name, row["label"]) for row in rows)
    return hashlib.sha256(json.dumps(items, ensure_ascii=False).encode()).hexdigest()


def read_labeled(path, per_label):
    rows = load_jsonl(path)
    if (Counter(row["label"] for row in rows) != {"fraud": per_label, "normal": per_label}
            or len({Path(row["file"]).name for row in rows}) != len(rows)):
        raise ValueError("清单正负分布错误或文件名重复")
    return rows


def covered_transcripts(index, paths, allow_extra=False):
    expected = {Path(row["file"]).name for row in index}
    texts = {}
    for path in paths:
        for row in load_jsonl(path):
            if row.get("err"):
                continue
            name = Path(row["file"]).name
            content = row.get("text", "")
            if name not in expected:
                if allow_extra:
                    continue
                raise ValueError("冻结转写包含清单外文件")
            if name in texts or not norm(content):
                raise ValueError("转写重复或缺少有效文本")
            texts[name] = content
    if texts.keys() != expected:
        raise ValueError("冻结清单和转写未一一对应")
    return texts


def taf_label(name):
    if name.startswith("NEG-"):
        return "fraud"
    if name.startswith("POS-"):
        return "normal"
    raise ValueError("录音缺少 NEG-/POS- 文件名前缀")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pool", type=Path, nargs="+", required=True)
    parser.add_argument("--audio-dir", type=Path, required=True)
    parser.add_argument("--taf-index", type=Path, required=True)
    parser.add_argument("--taf-transcripts", type=Path, nargs="+", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()

    frozen = covered_transcripts(read_labeled(args.taf_index, 100), args.taf_transcripts)
    index = GramIndex(frozen.values())
    candidates = sorted((row for path in args.pool for row in load_jsonl(path)),
                        key=lambda row: row["file"])
    rng = random.Random(20261207)
    rng.shuffle(candidates)
    selected = []
    counts = Counter()
    filenames = set(frozen)
    fingerprints = {frozenset(grams(text)) for text in frozen.values()}
    for row in candidates:
        name = Path(row["file"]).name
        label = taf_label(name)
        text = row.get("text", "")
        fingerprint = frozenset(grams(text))
        if (counts[label] >= 100 or name in filenames or not fingerprint
                or fingerprint in fingerprints or index.max_overlap(text)[0] > 0.5
                or not (args.audio_dir / name).is_file()):
            continue
        filenames.add(name)
        fingerprints.add(fingerprint)
        counts[label] += 1
        selected.append({"file": name, "label": label})
    if counts != {"fraud": 100, "normal": 100}:
        parser.error(f"去重后未凑齐 100+100：{dict(counts)}")
    with args.out.open("x", encoding="utf-8") as out:
        for row in selected:
            out.write(json.dumps(row, ensure_ascii=False) + "\n")
    print(json.dumps({"count": len(selected), "md5": hashlib.md5(args.out.read_bytes()).hexdigest()}))


if __name__ == "__main__":
    main()
