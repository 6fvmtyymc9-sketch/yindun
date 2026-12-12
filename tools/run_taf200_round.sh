#!/usr/bin/env bash
# 在 ECS 上启动一轮 TAF-200 评测（单进程保护），约 35 分钟。
#
# 用法：
#   bash tools/run_taf200_round.sh            # 用当天日期命名输出
#   bash tools/run_taf200_round.sh 4th        # 自定义后缀
#
# 背景：product_run_ecs.py 会按输出文件已有行数断点续跑，
# 同时起两个进程写同一个 jsonl 会互相污染（日志出现 [20/182]），
# 所以这里先确认没有在跑的实例，再启动，启动后再确认一次。
set -euo pipefail

HOST="${HOST:-root@123.249.25.139}"
DIR=/opt/yindun/taf200
TAG="${1:-$(date +%Y%m%d)}"
OUT="$DIR/rerun_${TAG}.jsonl"
LOG="$DIR/run_${TAG}.log"

count_running() {
  ssh -o ConnectTimeout=15 "$HOST" \
    "ps -eo cmd | grep -c '[p]ython3 -u product_run_ecs' || true" 2>/dev/null | head -1 | tr -d '[:space:]'
}

n=$(count_running | tr -d '[:space:]')
if [ "$n" != "0" ]; then
  echo "已有 $n 个跑批进程在跑，先别启动第二个。查：ssh $HOST 'ps -eo pid,etime,cmd | grep \"[p]roduct_run_ecs\"'"
  exit 1
fi

if ssh "$HOST" "test -s $OUT"; then
  echo "输出文件已存在且有内容：$OUT"
  echo "要继续往这个文件里追加（断点续跑）就删掉上面这行改成继续；要新开一轮请换 TAG。"
  exit 1
fi

echo "启动：$OUT"
ssh -o ConnectTimeout=15 "$HOST" \
  "cd $DIR && setsid env TAF_OUT=$OUT python3 -u product_run_ecs.py > $LOG 2>&1 < /dev/null & echo started"

sleep 15
n=$(count_running | tr -d '[:space:]')
echo "正在跑的进程数：$n（应当是 1）"
ssh "$HOST" "tail -3 $LOG; echo '--- 已完成：'; wc -l < $OUT 2>/dev/null || echo 0"

cat <<EOF

已启动，预计 35 分钟。查看进度：
  ssh $HOST 'tail -2 $LOG; wc -l < $OUT'

跑完拉到本机并比对：
  cd "D:/华为ict/taf200_work/retest_20261211" && \\
  MSYS_NO_PATHCONV=1 scp $HOST:$OUT ./ && \\
  cd "D:/华为ict/交付_银盾_GitHub" && \\
  PYTHONPATH= /d/python/python.exe tools/cmp_taf200.py \\
    "D:/华为ict/taf200_work/retest_20261211/product_taf200.jsonl" \\
    "D:/华为ict/taf200_work/retest_20261211/rerun_20261211.jsonl" \\
    "D:/华为ict/taf200_work/retest_20261211/rerun_20261212.jsonl" \\
    "D:/华为ict/taf200_work/retest_20261211/rerun_${TAG}.jsonl"
EOF
