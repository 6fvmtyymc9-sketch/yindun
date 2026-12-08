#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""TeleAntiFraud audio.zip 的录音 → 文字（faster-whisper large-v3，GPU）。

保留 index.jsonl 的原有 label 字段。训练使用时按文件名前缀取真值。

输出每行：
    {"file", "label", "group", "text", "durSec", "nSeg", "ms"}
可断点续跑：已出现在 out 里的 file 会跳过。
"""
import argparse
import json
import os
import sys
import time


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default="/home/zkpk/taf/taf_audio")
    ap.add_argument("--index", default="")
    ap.add_argument("--out", default="/home/zkpk/taf/transcripts.jsonl")
    ap.add_argument("--cache", default="/home/zkpk/models/asr")
    ap.add_argument("--model", default="large-v3")
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--segments", action="store_true", help="另存每段原始录音时间戳，须用新输出文件")
    ap.add_argument("--limit", type=int, default=0)
    a = ap.parse_args()

    index = a.index or os.path.join(a.dir, "index.jsonl")
    with open(index, encoding="utf-8") as source:
        rows = [json.loads(line) for line in source if line.strip()]
    if a.limit:
        rows = rows[: a.limit]

    done = set()
    if os.path.exists(a.out):
        with open(a.out, encoding="utf-8") as previous:
            for line in previous:
                if not line.strip():
                    continue
                try:
                    row = json.loads(line)
                except json.JSONDecodeError as error:
                    raise SystemExit("输出中已有不完整记录，请修复后再续跑") from error
                if a.segments and "segments" not in row and "err" not in row:
                    raise SystemExit("--segments 需要新的输出文件，旧文件只有全文")
                if "err" not in row:
                    done.add(row["file"])
    todo = [r for r in rows if r["file"] not in done]
    print(f"总计 {len(rows)}，已完成 {len(done)}，本轮 {len(todo)}", flush=True)

    if not todo:
        return

    from faster_whisper import BatchedInferencePipeline, WhisperModel

    model = WhisperModel(a.model, device="cuda", compute_type="float16", download_root=a.cache)
    pipe = BatchedInferencePipeline(model=model)

    t0 = time.time()
    fo = open(a.out, "a", encoding="utf-8")
    with fo:
        for i, r in enumerate(todo, 1):
            p = os.path.join(a.dir, r["file"])
            st = time.time()
            try:
                segs, info = pipe.transcribe(p, language="zh", batch_size=a.batch,
                                             vad_filter=True, beam_size=5)
                segs = list(segs)
                text = "".join(s.text for s in segs).strip()
                text = "".join(text.split())
                rec = {"file": r["file"], "label": r.get("label"), "group": r.get("group", ""),
                       "text": text, "durSec": round(info.duration, 1),
                       "voicedSec": round(sum(s.end - s.start for s in segs), 1),
                       "nSeg": len(segs), "ms": int((time.time() - st) * 1000)}
                if a.segments:
                    rec["segments"] = [
                        {"start": seg.start, "end": seg.end, "text": seg.text.strip()}
                        for seg in segs
                    ]
            except Exception as e:
                rec = {"file": r["file"], "label": r.get("label"), "group": r.get("group", ""),
                       "text": "", "err": str(e)[:200], "ms": int((time.time() - st) * 1000)}
            fo.write(json.dumps(rec, ensure_ascii=False) + "\n")
            fo.flush()
            if i % 20 == 0 or i == len(todo):
                el = time.time() - t0
                eta = el / i * (len(todo) - i) / 60
                print(f"[{i}/{len(todo)}] 已写 {sp} 条  {el/60:.1f} min  ETA {eta:.0f} min", flush=True)


if __name__ == "__main__":
    main()
