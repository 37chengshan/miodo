#!/bin/bash
# heavy.sh <who> <command...>   一次只跑一件「重活」：四模块 --rerun-tasks 全量测试、压测/负载脚本（spin.py 等）。
# 11-21：几个 worker 同时全量跑 + spin.py 9 进程，负载 30+，5554/5556/5560 先后掉线、5560 被 Rescue Party 重启。
# 拿不到锁就等（每 10 s 看一次），命令结束（含失败、Ctrl-C）自动释放。单个模块的增量测试不用拿锁。
set -u
who=$1; shift
LOCK=/tmp/pocket-agent-heavy
while ! mkdir "$LOCK" 2>/dev/null; do
  holder=$(cat "$LOCK/owner" 2>/dev/null)
  pid=${holder##* }
  # A holder whose process is gone left the lock behind: take it over.
  if [ -n "$pid" ] && ! kill -0 "$pid" 2>/dev/null; then rm -rf "$LOCK"; continue; fi
  echo "waiting for heavy lock: $holder" >&2; sleep 10
done
echo "$who $(date +%H:%M) $$" > "$LOCK/owner"
trap 'rm -rf "$LOCK"' EXIT INT TERM
"$@"
