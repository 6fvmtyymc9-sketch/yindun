#!/usr/bin/env bash
# Inspect one health response and deliver a notification only on a transition.
set -euo pipefail

: "${SFT_WATCH_PUSH_URL:?请配置接收告警的 /api/alert URL}"
: "${SFT_WATCH_ELDER_ID:?请配置运维测试家庭的编号}"

exec python3 - <<'PY'
from datetime import datetime, timedelta, timezone
import fcntl
import json
import os
from pathlib import Path
import subprocess
from tempfile import NamedTemporaryFile

health_url = os.environ.get("SFT_WATCH_HEALTH_URL", "http://127.0.0.1:8080/api/health")
push_url = os.environ["SFT_WATCH_PUSH_URL"]
elder_id = os.environ["SFT_WATCH_ELDER_ID"]
state_file = Path(os.environ.get("SFT_WATCH_STATE_FILE", "/tmp/yindun_sft_state"))

def curl(url, *options, body=None):
    return subprocess.run(
        ["curl", "-fsS", "--max-time", "10", *options, "--", url],
        input=body, capture_output=True, check=True,
    ).stdout

def health():
    try:
        result = json.loads(curl(health_url))
        return "up" if result["sft"]["ok"] is True else "down"
    except (subprocess.CalledProcessError, ValueError, TypeError, KeyError):
        return "down"

def write_state(current):
    with NamedTemporaryFile(dir=state_file.parent, prefix=".sft-state-", delete=False) as output:
        staged = Path(output.name)
        try:
            output.write((current + "\n").encode())
            output.close()
            os.replace(staged, state_file)
        finally:
            staged.unlink(missing_ok=True)

def notify(current):
    event = "第三票已恢复" if current == "up" else "第三票已掉线"
    timestamp = datetime.now(timezone(timedelta(hours=8))).strftime("%Y-%m-%d %H:%M:%S")
    body = json.dumps({
        "elderId": elder_id,
        "level": "watch" if current == "up" else "warn",
        "title": event,
        "body": f"北京时间 {timestamp}。线上健康检查 {'恢复为就绪' if current == 'up' else '未就绪'}。",
    }, ensure_ascii=False).encode()
    try:
        response = json.loads(curl(push_url, "--proto", "=http,https", "-H",
                                   "Content-Type: application/json", "--data-binary", "@-", body=body))
        if response.get("ok") is not True or response.get("pushed") is not True:
            raise ValueError("告警接口未确认")
    except (subprocess.CalledProcessError, ValueError, TypeError, AttributeError):
        raise SystemExit("告警发送失败，保留旧状态供下次重试")
    print(event)

lock_file = state_file.with_name(state_file.name + ".lock")
with os.fdopen(os.open(lock_file, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600), "r+") as lock:
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise SystemExit(0)
    try:
        previous = state_file.read_text(encoding="ascii").strip()
    except FileNotFoundError:
        previous = None
    if previous not in (None, "up", "down"):
        raise SystemExit("状态文件内容异常")
    current = health()
    if current != previous:
        if previous is not None:
            notify(current)
        write_state(current)
PY
