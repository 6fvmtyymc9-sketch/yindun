#!/usr/bin/env python3
"""Build private, timestamp-aligned audio-only data for round-five LoRA."""

import argparse
from collections import Counter
import json
import math
from pathlib import Path
import random
import re
import sys

from build_dev200 import covered_transcripts, load_jsonl, read_labeled, taf_label
from build_sft_data_r4 import (
    FRAUD_WORDS, SENS_ACTS_ORDER, SENS_NEG_TEXT, SERVICE_TOPICS, GramIndex, detect_clues,
    detect_topic, fraud_conf, hit_acts, make_audio_sample, norm, normal_conf, snippet,
)
from sft_server import MIN_VOICED_SEC, NATIVE_Q1, NATIVE_Q2, _decode_audio, _voiced_sec
from sft_windows import DEFAULT_HOP, SAMPLE_RATE, voiced_windows

HARD = {
    "家人要钱": r"(妈妈|爸爸|妈|爸|儿子|女儿|哥哥|姐姐|家人).{0,25}(生活费|学费|零花钱|借钱|转账|转钱|汇款)",
    "银行真通知": r"银行.{0,28}(动账|账单|到期|提醒|通知|核实|柜台)",
    "反诈宣传": r"反诈|防诈骗|谨防诈骗|警惕诈骗|切勿转账|防骗",
}


def window_text(segments, start, end):
    # A Whisper segment has no word timestamps. Exclude boundary-straddling
    # segments so cited evidence cannot have come from outside this window.
    return "".join(seg["text"] for seg in segments if
                   start / SAMPLE_RATE <= seg["start"] < seg["end"] <= end / SAMPLE_RATE)


def reasons(rng, text, topic, words, clues, padding, hard):
    # Quote only text actually present. For prevention messages, pick a neutral excerpt.
    quote = snippet(text, prefer_words=words, avoid=FRAUD_WORDS, rng=rng)
    quote = quote if quote and quote in text and not any(w in quote for w in FRAUD_WORDS) else ""
    if clues:
        evidence = [hit for _, hit in clues[:3]]
        focus = evidence[0]
        at = text.index(focus)
        context = text[max(0, at - 9):at + len(focus) + 12]
        joined = "、".join(f"「{hit}」" for hit in evidence)
        return (f"片段出现「{context}」，通话涉及{topic}",
                f"本段的「{context}」含有{joined}等风险线索，结合对话判断为可疑活动",
                [context, *evidence])
    title = hard if hard and hard != "反诈宣传" else "安全提醒" if hard else topic
    detail = f"本段谈到{title}，提及「{quote}」" if quote else f"本段内容与{title}有关"
    if padding:
        return detail, f"{detail}。这一段是寒暄或铺垫，尚未出现可定位的风险动作", [quote] if quote else []
    assessment = {
        "家人要钱": "语境是家人商量日常开销",
        "银行真通知": "语境是业务信息通知",
        "反诈宣传": "语境是提醒听者避免风险操作",
    }.get(hard, "本段所见内容是该事项的日常沟通")
    acts = hit_acts(text)
    absent = [SENS_NEG_TEXT[act] for act in SENS_ACTS_ORDER if act not in acts]
    if absent and not hard:
        assessment += f"，{rng.choice(absent)}"
    return detail, f"{detail}。{assessment}", [quote] if quote else []


def validated_segments(row):
    segments = row.get("segments")
    if not segments or any(
        type(seg.get("start")) not in (int, float) or type(seg.get("end")) not in (int, float)
        or not 0 <= seg["start"] < seg["end"] < math.inf or not isinstance(seg.get("text"), str)
        for seg in segments
    ):
        raise ValueError("训练录音缺有效带时间戳转写，请先运行 asr_transcribe.py --segments")
    return sorted(segments, key=lambda seg: seg["start"])


def pick_partition(rows, per_label, hard_min, service_min):
    mandatory = set()
    for kind in HARD:
        candidates = [i for i, row in enumerate(rows) if row["hard"] == kind]
        mandatory.update(candidates[:hard_min])
    already_service = sum(rows[i]["service"] for i in mandatory)
    service = [i for i, row in enumerate(rows) if row["service"] and i not in mandatory]
    mandatory.update(service[:max(0, service_min - already_service)])
    selected = [rows[i] for i in sorted(mandatory)]
    counts = Counter(row["label"] for row in selected)
    for i, row in enumerate(rows):
        if i in mandatory or counts[row["label"]] >= per_label:
            continue
        selected.append(row)
        counts[row["label"]] += 1
    return selected


def verify(train, val, leak, excluded):
    rows = train + val
    hard = Counter(row["hard"] for row in rows if row["hard"])
    labels = Counter(row["label"] for row in rows)
    reasons_seen = Counter(reason for row in rows for reason in row["reasons"])
    max_repeat = max(reasons_seen.values(), default=0)
    paths_missing = sum(not Path(row["audio"]).is_file() for row in rows)
    bad_quote = sum(quote not in row["text"] for row in rows for quote in row["quotes"])
    missing_quote = sum(row["label"] == "fraud" and not row["quotes"] for row in rows)
    leaks = sum(row["name"] in excluded or leak.max_overlap(row["full_text"])[0] > 0.5
                for row in rows)
    group_overlap = len({row["group"] for row in train} & {row["group"] for row in val})
    forbidden = sum(any(word in reason for reason in row["reasons"] for word in FRAUD_WORDS)
                    for row in rows if row["label"] == "normal")
    fraud_p = [row["p"] for row in rows if row["label"] == "fraud"]
    normal_p = [row["p"] for row in rows if row["label"] == "normal"]
    service = sum(row["service"] for row in rows)
    duration = Counter(f"{math.ceil(row['duration'] / 5) * 5}s及以下（每档5s）" for row in rows)
    checks = {}

    def check(name, passed, value, requirement):
        checks[name] = {"pass": passed, "value": value, "require": requirement}

    balanced = all(Counter(row["label"] for row in subset) == {"normal": n, "fraud": n}
                   for subset, n in ((train, 2375), (val, 125)))
    check("总数_正负", balanced, dict(labels), "训练 4750、验证 250，各自正负 1:1")
    check("音频样本", len(rows) >= 2400 and paths_missing == 0, len(rows), "≥2400，路径全存在")
    check("正常侧客服类音频", service >= 500, service, "≥500")
    check("leak_check", leaks == 0, leaks, "0")
    check("同源跨集合", group_overlap == 0, group_overlap, "0，全部样本为音频")
    check("理由多样性", len(reasons_seen) >= 2000 and max_repeat <= 20,
          [len(reasons_seen), max_repeat], "唯一 ≥2000，重复 ≤20")
    check("正常理由含诈骗类型名", forbidden == 0, forbidden, "0")
    check("诈骗_p区间", bool(fraud_p) and all(0.88 <= p <= 0.98 for p in fraud_p),
          [min(fraud_p, default=None), max(fraud_p, default=None)], "0.88～0.98")
    check("正常_p区间", bool(normal_p) and all(0.03 <= p <= 0.18 for p in normal_p),
          [min(normal_p, default=None), max(normal_p, default=None)], "0.03～0.18")
    check("引用来自同窗", bad_quote == missing_quote == 0, [bad_quote, missing_quote], "两项均为 0")
    check("窗口时长分布", bool(rows) and all(1 <= row["duration"] <= 30 for row in rows),
          dict(duration), "有声窗口最长 30 秒")
    check("难负例", all(hard[kind] >= 100 for kind in HARD), dict(hard), "每类 ≥100")
    return {"round": 5, "train": len(train), "val": len(val), "checks": checks,
            "synthetic": dict(Counter(row["hard"] for row in rows if row["synthetic"])),
            "hardNatural": dict(Counter(row["hard"] for row in rows
                                        if row["hard"] and not row["synthetic"]))}


def main():
    import soundfile as sf

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pool", type=Path, nargs="+", required=True)
    parser.add_argument("--audio-dir", type=Path, required=True)
    parser.add_argument("--synthetic", type=Path, nargs="*", default=[],
                        help="可选合成正常录音转写，须带 hardCase、segments，可标 recordingId")
    parser.add_argument("--taf-index", type=Path, required=True)
    parser.add_argument("--taf-transcripts", type=Path, nargs="+", required=True)
    parser.add_argument("--dev-index", type=Path, required=True)
    parser.add_argument("--dev-transcripts", type=Path, nargs="+", required=True)
    parser.add_argument("--real-index", type=Path, required=True)
    parser.add_argument("--real-transcripts", type=Path, nargs="+", required=True)
    parser.add_argument("--out", type=Path, required=True, help="仓库外的全新输出目录")
    args = parser.parse_args()

    sets = [(args.taf_index, args.taf_transcripts, 100), (args.dev_index, args.dev_transcripts, 100),
            (args.real_index, args.real_transcripts, 15)]
    excluded = {}
    for index, transcripts, size in sets:
        group = covered_transcripts(read_labeled(index, size), transcripts, allow_extra=True)
        if excluded.keys() & group.keys():
            parser.error("开发集与冻结集含同名录音")
        excluded.update(group)
    leak = GramIndex(excluded.values())
    rng = random.Random(20261207)
    groups = {}
    seen_files, seen_texts = set(), set()
    runs = [(p, False) for p in args.pool] + [(p, True) for p in args.synthetic]
    args.out.mkdir(mode=0o700)
    clips = args.out / "audio"
    clips.mkdir(mode=0o700)
    for path, synthetic in runs:
        for record in load_jsonl(path):
            name = Path(record["file"]).name
            text = record.get("text", "")
            if (record.get("err") or name in excluded or not norm(text) or name in seen_files
                    or norm(text) in seen_texts or leak.max_overlap(text)[0] > 0.5):
                continue
            label = "normal" if synthetic else taf_label(name)
            hard_hint = record.get("hardCase")
            if synthetic and hard_hint not in HARD:
                parser.error("每条合成录音须标注支持的 hardCase")
            segments = validated_segments(record)
            audio_path = Path(record["file"]) if synthetic else args.audio_dir / name
            if synthetic and not audio_path.is_absolute():
                audio_path = path.parent / audio_path
            audio, _, _ = _decode_audio(audio_path.read_bytes())
            group = str(record.get("recordingId") or name)
            seen_files.add(name)
            seen_texts.add(norm(text))
            for start, end, wave in voiced_windows(audio, DEFAULT_HOP, None, _voiced_sec, MIN_VOICED_SEC):
                content = window_text(segments, start, end)
                if not norm(content):
                    continue
                clues = detect_clues(content) if label == "fraud" else []
                positive = bool(clues)
                hard = (next((case for case, pattern in HARD.items() if re.search(pattern, content)), None)
                        if label == "normal" and not synthetic else hard_hint if synthetic else None)
                topic, scene, words = detect_topic(content)
                r1, r2, quotes = reasons(rng, content, topic, words, clues, label == "fraud", hard)
                conf = fraud_conf(rng, len(clues)) if positive else normal_conf(rng, content)
                dst = (clips / f"{len(seen_files):06d}-{start}.wav").resolve()
                item = make_audio_sample(str(dst), scene, r1, 0.7, r2, conf, positive, NATIVE_Q1, NATIVE_Q2)
                groups.setdefault(group, []).append({
                    "audio": str(dst), "group": group, "name": name, "full_text": text,
                    "source": audio_path, "start": start, "end": end,
                    "text": content, "quotes": quotes, "sample": item, "reasons": [r1, r2],
                    "synthetic": synthetic, "hard": hard, "label": "fraud" if positive else "normal",
                    "p": round(conf if positive else 1 - conf, 4),
                    "duration": len(wave) / SAMPLE_RATE,
                    "service": not positive and label == "normal" and topic in SERVICE_TOPICS,
                })

    groups = list(groups.values())
    rng.shuffle(groups)
    split = max(1, round(len(groups) * 0.08))
    val_pool = [row for group in groups[:split] for row in group]
    train_pool = [row for group in groups[split:] for row in group]
    rng.shuffle(train_pool)
    rng.shuffle(val_pool)
    val = pick_partition(val_pool, 125, 5, 25)
    val_hard = Counter(row["hard"] for row in val)
    train = pick_partition(train_pool, 2375, 100 - min(val_hard.get(kind, 0) for kind in HARD),
                           500 - sum(row["service"] for row in val))
    chosen_by_source = {}
    for row in train + val:
        chosen_by_source.setdefault(row["source"], []).append(row)
    for path, related in chosen_by_source.items():
        audio, _, _ = _decode_audio(path.read_bytes())
        for row in related:
            sf.write(row["audio"], audio[row["start"]:row["end"]], SAMPLE_RATE, subtype="PCM_16")
    summary = verify(train, val, leak, excluded)
    (args.out / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    if not all(check["pass"] for check in summary["checks"].values()):
        return 1
    with (args.out / "manifest.jsonl").open("x", encoding="utf-8") as manifest:
        for name, rows in (("train", train), ("val", val)):
            rng.shuffle(rows)
            with (args.out / f"{name}.jsonl").open("x", encoding="utf-8") as fp:
                for row in rows:
                    fp.write(json.dumps(row["sample"], ensure_ascii=False) + "\n")
                    desc = {k: row[k] for k in ("name", "group", "label", "synthetic", "hard")}
                    desc.update(split=name, audio=Path(row["audio"]).name,
                                t0=row["start"] / SAMPLE_RATE, t1=row["end"] / SAMPLE_RATE)
                    manifest.write(json.dumps(desc, ensure_ascii=False) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
