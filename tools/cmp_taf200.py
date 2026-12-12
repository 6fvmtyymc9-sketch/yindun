#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""比对两轮 TAF-200 结果（按文件名对齐）。

用法：
    python3 cmp_taf200.py 基线.jsonl 新一轮.jsonl [更多轮...]

输出：指标、逐条一致率、阶段翻转明细、组级漏检/误报。
口径：推送 = stage >= 2（只数 level=block 会漏掉 S2/S3）。
"""
import json
import sys
import collections

PUSH_STAGE = 2
LABEL = {'fraud': '诈骗', 'normal': '正常'}


def load(path):
    d = {}
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            r = json.loads(line)
            d[r['file']] = r
    return d


def metrics(D):
    out = {}
    for lab in ('fraud', 'normal'):
        sub = [r for r in D.values() if r.get('label') == lab]
        push = [r for r in sub if r.get('stage', 0) >= PUSH_STAGE]
        out[lab] = {'n': len(sub), 'push': len(push)}
    return out


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 1
    runs = [(p, load(p)) for p in argv[1:]]
    base_name, base = runs[0]

    print('=' * 78)
    for name, D in runs:
        m = metrics(D)
        f, n = m['fraud'], m['normal']
        rate = f['push'] / max(1, f['n'])
        print(f'{name}: 诈骗推送 {f["push"]}/{f["n"]} ({rate:.1%})  正常误报 {n["push"]}/{n["n"]}  共 {len(D)} 条')

    for name, D in runs[1:]:
        common = set(base) & set(D)
        diff_stage = [f for f in common if base[f]['stage'] != D[f]['stage']]
        diff_is = [f for f in common if bool(base[f]['isFraud']) != bool(D[f]['isFraud'])]
        flip = [f for f in common
                if (base[f]['stage'] >= PUSH_STAGE) != (D[f]['stage'] >= PUSH_STAGE)]
        print('-' * 78)
        print(f'对比 {base_name} → {name}（对齐 {len(common)} 条）')
        print(f'  stage 相同 {len(common)-len(diff_stage)}/{len(common)} '
              f'({1-len(diff_stage)/max(1,len(common)):.1%})')
        print(f'  isFraud 相同 {len(common)-len(diff_is)}/{len(common)}')
        print(f'  推送口径翻转 {len(flip)} 条')
        for f in flip:
            a, b = base[f], D[f]
            print(f'    {f}  {LABEL.get(a["label"], a["label"])}  '
                  f'{a["stage"]}/{a["level"]} → {b["stage"]}/{b["level"]}  '
                  f'sftP {a["sftP"]} → {b["sftP"]}')
        if diff_stage:
            print(f'  阶段变化 {len(diff_stage)} 条：')
            for f in diff_stage:
                a, b = base[f], D[f]
                print(f'    {f[:58]:58} {a["stage"]}({a["stageName"]}) → '
                      f'{b["stage"]}({b["stageName"]})  basis {a["basis"]} → {b["basis"]}')

    # 组级按最后一轮
    name, D = runs[-1]
    g = collections.defaultdict(lambda: {'fraud': [0, 0], 'normal': [0, 0]})
    for r in D.values():
        lab = r.get('label')
        if lab not in g[r['group']]:
            continue
        cell = g[r['group']][lab]
        cell[0] += 1
        if r.get('stage', 0) >= PUSH_STAGE:
            cell[1] += 1
    print('-' * 78)
    print(f'组级（按 {name}）：诈骗 推送/总数 ｜ 正常 误报/总数')
    for k in sorted(g):
        f, n = g[k]['fraud'], g[k]['normal']
        print(f'  {k:22} 推送 {f[1]}/{f[0]}   误报 {n[1]}/{n[0]}')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
