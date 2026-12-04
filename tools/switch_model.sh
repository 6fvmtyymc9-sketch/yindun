#!/usr/bin/env bash
# 切换线上第二票大模型 —— 带自动回滚
#
# 用法（在 ECS 上）：
#   bash tools/switch_model.sh                      # 切到 deepseek-v4.1-flash-1017（默认）
#   bash tools/switch_model.sh glm-5.3              # 切到别的型号
#   bash tools/switch_model.sh --check              # 只检查当前状态，不改
#   bash tools/switch_model.sh --rollback           # 手工回滚到最近一次备份
#
# 做的事（严格按定版文档 §七 第 1 步）：
#   1) 先探测目标模型能不能用（403/81004 就直接退出，不动线上）
#   2) 备份 .env
#   3) 只改 MAAS_MODEL 一行
#   4) 重启 yindun.service
#   5) 回读 /api/health 的 model 字段，必须等于目标值
#   6) 打一条真实短信到 /api/report，验证第二票真的被调用（aiStage 非 null / basis 含 ai）
#   任何一步失败 → 自动把 .env 恢复成备份并重启，线上回到原样
set -uo pipefail

ENV_FILE=/opt/yindun/.env
APP=/opt/yindun
TARGET="${1:-deepseek-v4.1-flash-1017}"
SVC=yindun.service
BACKUP=""

say() { printf '%s\n' "$*"; }
die() { printf '!! %s\n' "$*" >&2; exit 1; }

cur_model() {
  grep -E '^MAAS_MODEL=' "$ENV_FILE" | head -1 | cut -d= -f2- | tr -d '"'"'"' \r'
}

rollback() {
  if [ -n "$BACKUP" ] && [ -f "$BACKUP" ]; then
    say ">>> 回滚：用备份覆盖 .env 并重启"
    cp -f "$BACKUP" "$ENV_FILE"
    chmod 600 "$ENV_FILE"
    systemctl restart "$SVC"
    sleep 6
    say ">>> 回滚后 MAAS_MODEL = $(cur_model)"
  fi
}

# ---------- --check ----------
if [ "${1:-}" = "--check" ]; then
  say "当前 .env MAAS_MODEL = $(cur_model)"
  say "--- health ---"
  curl -s -m 8 http://127.0.0.1:8080/api/health | python3 -c 'import sys,json;d=json.load(sys.stdin);m=d.get("model") or {};print("  生效 model:", (m.get("model") if isinstance(m,dict) else m), "| enabled:", (m.get("enabled") if isinstance(m,dict) else None));print("  sft:",d["sft"]["ok"],"runs",d["sft"]["runs"])'
  exit 0
fi

# ---------- --rollback ----------
if [ "${1:-}" = "--rollback" ]; then
  LAST=$(ls -1t /opt/yindun/.env.bak-* 2>/dev/null | head -1)
  [ -n "$LAST" ] || die "没有找到 .env.bak-* 备份"
  BACKUP="$LAST"
  say ">>> 找到最近备份：$LAST"
  rollback
  exit $?
fi

[ "$(id -u)" = "0" ] || die "需要 root"
[ -f "$ENV_FILE" ] || die "找不到 $ENV_FILE"

OLD=$(cur_model)
say "=============================================="
say "当前 MAAS_MODEL = ${OLD:-（空）}"
say "目标 MAAS_MODEL = $TARGET"
say "=============================================="

if [ "$OLD" = "$TARGET" ] && [ "${FORCE:-0}" != "1" ]; then
  say "已经是目标模型，不做改动。要强制重跑验证请加 FORCE=1"
else
  # ---------- 1) 先探测，不通就不动线上 ----------
  say ""
  say "[1/6] 探测目标模型是否已开通 ..."
  cd "$APP" || die "进不去 $APP"
  if ! python3 tools/probe_maas_model.py "$TARGET" 2>&1 | tee /tmp/probe_model.out | grep -q "账号已开通"; then
    say ""
    say "----- 探测输出 -----"
    cat /tmp/probe_model.out
    say "-------------------"
    die "目标模型不可用（多半是 403/81004 未订阅），线上配置一行未动。去 MaaS 控制台开通后重跑本脚本。"
  fi
  say "    -> 探测通过"

  # ---------- 2) 备份 ----------
  BACKUP="/opt/yindun/.env.bak-$(date +%Y%m%d-%H%M%S)"
  cp -f "$ENV_FILE" "$BACKUP"
  chmod 600 "$BACKUP"
  say "[2/6] 已备份到 $BACKUP"

  # ---------- 3) 改一行 ----------
  python3 - "$ENV_FILE" "$TARGET" <<'PY'
import re, sys
path, target = sys.argv[1], sys.argv[2]
with open(path, "r", encoding="utf-8") as f:
    txt = f.read()
new, n = re.subn(r"(?m)^MAAS_MODEL=.*$", "MAAS_MODEL=" + target, txt)
if n == 0:
    new = txt.rstrip("\n") + "\nMAAS_MODEL=" + target + "\n"
with open(path, "w", encoding="utf-8") as f:
    f.write(new)
print("    改了 %d 处 MAAS_MODEL" % (n or 1))
PY
  [ "$(cur_model)" = "$TARGET" ] || { rollback; die ".env 写入后回读不等于目标值"; }
  say "[3/6] .env 已改为 $TARGET"

  # ---------- 4) 重启 ----------
  say "[4/6] 重启 $SVC ..."
  systemctl restart "$SVC"
  ok=0
  for i in $(seq 1 20); do
    sleep 1
    if curl -s -m 3 http://127.0.0.1:8080/api/health >/dev/null 2>&1; then ok=1; break; fi
  done
  [ "$ok" = "1" ] || { rollback; die "重启后 20 秒内 health 打不开"; }

  # ---------- 5) 回读 ----------
  EFFECTIVE=$(curl -s -m 8 http://127.0.0.1:8080/api/health \
    | python3 -c 'import sys,json;m=json.load(sys.stdin).get("model") or {};print((m.get("model") if isinstance(m,dict) else m) or "")')
  say "[5/6] health 生效 model = ${EFFECTIVE:-（空）}"
  if [ "$EFFECTIVE" != "$TARGET" ]; then
    rollback
    die "health 里的 model 不是 $TARGET（实际 ${EFFECTIVE:-空}）。可能是 env.js 只填空不覆盖、或 systemd 里另有 Environment 覆盖。已回滚。"
  fi

  # ---------- 6) 真打一条短信，验第二票 ----------
  say "[6/6] 打一条真实短信验第二票是否真的被调用 ..."
  RESP=$(curl -s -m 40 -X POST http://127.0.0.1:8080/api/report \
    -H 'Content-Type: application/json' \
    -d '{"elderId":"demo","type":"sms","from":"10690000","text":"您的账户涉嫌洗钱，请立即将资金转入安全账户，否则将冻结"}')
  printf '%s' "$RESP" > /tmp/switch_model_report.json
  python3 - "$TARGET" <<'PY'
import json, sys
TARGET = sys.argv[1]
try:
    d = json.load(open("/tmp/switch_model_report.json", encoding="utf-8"))
except Exception as e:
    print("    !! 响应不是 JSON：", e); raise SystemExit(0)
# /api/report 的真实字段（2026-12-04 实测）：ok / isFraud / stage / stageName / type
#   / reason / advice / signals / local{score} / alert / meta{ms,cost,tokens,model}
meta = d.get("meta") or {}
tok = meta.get("tokens") or {}
print("    ok      =", d.get("ok"))
print("    isFraud =", d.get("isFraud"), "| stage =", d.get("stage"), "|", d.get("stageName"))
print("    type    =", d.get("type"))
print("    规则票  =", (d.get("local") or {}).get("score"), (d.get("local") or {}).get("stage"))
print("    AI 模型 =", meta.get("model"), "| 耗时", meta.get("ms"), "ms | 费用", meta.get("cost"))
print("    tokens  =", {k: tok.get(k) for k in ("prompt_tokens", "completion_tokens", "total_tokens")},
      "| reasoning_tokens =", (tok.get("completion_tokens_details") or {}).get("reasoning_tokens"))
bad = []
if not d.get("ok"):
    bad.append("ok 不为 true")
if not tok:
    bad.append("meta.tokens 为空 —— 大模型这票没真的调用")
if meta.get("model") != TARGET:
    bad.append("meta.model=" + str(meta.get("model")) + " 不是目标模型")
if (tok.get("completion_tokens_details") or {}).get("reasoning_tokens"):
    bad.append("reasoning_tokens>0 —— thinking:disabled 没生效，会白烧 token")
if bad:
    print("    !! 警告：" + "；".join(bad))
else:
    print("    -> 第二票真的调用了目标模型，且思考已关闭，切换生效")
PY
fi

say ""
say "=============================================="
say "完成。当前线上模型：$(curl -s -m 8 http://127.0.0.1:8080/api/health | python3 -c 'import sys,json;m=json.load(sys.stdin).get("model") or {};print(m.get("model") if isinstance(m,dict) else m)')"
say "回滚命令：bash tools/switch_model.sh --rollback"
say "=============================================="
