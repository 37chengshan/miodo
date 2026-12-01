#!/usr/bin/env bash
# vivo-e2e-suite.sh — Miodo-Prod-1130 多场景真机自动化回归主控脚本（包装 loop/tools/vivo-auto-record.sh）。
#
# 安全与合规红线：
# - 零数据清除、零 UiAutomation 抢占（不调用 uia-dump / pd-snapshot）、零真实联系人发消息/拨打电话；
# - 严禁读取或打印 seed-model / local 配置或任何 API Key；
# - 严格按两参 `--tap-send "$X" "$Y"` 调用 vivo-auto-record.sh，每场景 duration <= 180；
# - 场景间仅通过 KEYCODE_HOME + am start --ez skipWelcome true 无损回首页，首场景支持 --install，其余场景强传 --rebind-a11y。
#
# Usage:
#   vivo-e2e-suite.sh [options]
#
# Options:
#   --serial <id>           ADB 设备序列号（默认 10AF3N0RRS003MT）
#   --apk <path>            待测 APK 路径（仅首场景传 --install <apk>，其余场景传 --rebind-a11y）
#   --scenes <S1,S2,...>    仅运行指定场景（支持短 ID 如 S1,S3 或全 ID）
#   --out-root <dir>        证据输出根目录（默认 loop/evidence/e2e-prod-1130/<stamp>）
#   --dry-run               仅执行安全护栏、静态检查、坐标缩放与命令预演，不连真机执行
#   --skip-static           跳过前置 motion-audit.sh 与仓库静态合规扫描
#   --check-only <run_dir>  跳过采集，直接对已有证据目录运行全部 checkers 与 e2e-report.py
#   --pkg <package>         目标应用包名（默认 dev.pocketagent.appui.proto）
#   --pairing-code <code>   透传测试配对码给 chk_logcat.py 做防泄露检查（可多次传入）
#   -h, --help              显示帮助
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
AUTO_RECORD="$REPO_ROOT/loop/tools/vivo-auto-record.sh"
SCENARIOS_JSON="$SCRIPT_DIR/scenarios.json"
REPORT_PY="$SCRIPT_DIR/e2e-report.py"
MOTION_AUDIT="$REPO_ROOT/loop/tools/motion-audit.sh"

SERIAL="10AF3N0RRS003MT"
APK_PATH=""
SCENES_ARG=""
OUT_ROOT=""
DRY_RUN=0
SKIP_STATIC=0
CHECK_ONLY_DIR=""
PKG="dev.pocketagent.appui.proto"
ACT="dev.pocketagent.appui.MainActivity"
PAIRING_CODES=()

usage() {
  sed -n '10,27p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="${2:-}"; shift 2 ;;
    --apk) APK_PATH="${2:-}"; shift 2 ;;
    --scenes) SCENES_ARG="${2:-}"; shift 2 ;;
    --out-root) OUT_ROOT="${2:-}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --skip-static) SKIP_STATIC=1; shift ;;
    --check-only) CHECK_ONLY_DIR="${2:-}"; shift 2 ;;
    --pkg) PKG="${2:-}"; shift 2 ;;
    --pairing-code) PAIRING_CODES+=("${2:-}"); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "[vivo-e2e-suite] 未知参数: $1" >&2; usage >&2; exit 2 ;;
  esac
done

[ -f "$SCENARIOS_JSON" ] || { echo "[vivo-e2e-suite] 缺少 scenarios.json: $SCENARIOS_JSON" >&2; exit 2; }
[ -f "$REPORT_PY" ] || { echo "[vivo-e2e-suite] 缺少 e2e-report.py: $REPORT_PY" >&2; exit 2; }

# 1. 硬编码前置安全护栏：动态拼接禁用命令字符串，确保自身/配置/检查器与被包装脚本绝不含危险操作
guardrail_self_check() {
  local p_clear p_uia p_pd forbidden_re f
  p_clear="pm[[:space:]]+""clear"
  p_uia="uiautomator[[:space:]]+""dump"
  p_pd="phonedriver[[:space:]]+""snapshot"
  forbidden_re="${p_clear}|${p_uia}|${p_pd}"

  local scan_files=("${BASH_SOURCE[0]}" "$SCENARIOS_JSON" "$REPORT_PY")
  [ -f "$AUTO_RECORD" ] && scan_files+=("$AUTO_RECORD")
  for f in "$SCRIPT_DIR"/checkers/*.py; do
    [ -f "$f" ] && scan_files+=("$f")
  done

  for f in "${scan_files[@]}"; do
    if [[ "$f" == *.sh ]]; then
      # 仅剥离以 # 开头的纯注释行（防止 vivo-auto-record.sh 说明注释误报，同时拦截一切非注释行注入）
      if grep -vE '^[[:space:]]*#' "$f" | grep -Eq "$forbidden_re"; then
        echo "[BLOCKED] 前置安全护栏触发：脚本 $f 有效代码行命中禁止操作关键字！" >&2
        return 1
      fi
    else
      if grep -Eq "$forbidden_re" "$f"; then
        echo "[BLOCKED] 前置安全护栏触发：文件 $f 命中禁止操作关键字！" >&2
        return 1
      fi
      if [[ "$f" == *.json ]]; then
        if ! python3 -B - "$f" <<'PY'
import json, re, sys

rx = re.compile(r"(?:pm\s+clear|uiautomator\s+dump|phonedriver\s+snapshot)")
with open(sys.argv[1], "r", encoding="utf-8") as fh:
    data = json.load(fh)

def walk(node):
    if isinstance(node, str):
        if rx.search(node):
            return node
    elif isinstance(node, dict):
        for k, v in node.items():
            hit = walk(k) or walk(v)
            if hit is not None:
                return hit
    elif isinstance(node, list):
        for item in node:
            hit = walk(item)
            if hit is not None:
                return hit
    return None

if walk(data) is not None:
    sys.exit(1)
PY
        then
          echo "[BLOCKED] 前置安全护栏触发：JSON 解码字段 $f 命中禁止操作关键字（含转义空白）！" >&2
          return 1
        fi
      fi
    fi
  done
  echo "[guardrail] 安全红线自检通过（0 命中危险命令）"
}

write_blocked_and_exit() {
  local target_dir="$1"
  local reason="$2"
  echo "[BLOCKED] $reason" >&2
  if [ -n "$target_dir" ]; then
    mkdir -p "$target_dir"
    python3 - "$target_dir/run-blocked.json" "$reason" "$SERIAL" "$PKG" <<'PY'
import datetime, json, sys
path, reason, serial, pkg = sys.argv[1:5]
doc = {
    "blocked": True,
    "reason": reason,
    "serial": serial,
    "package": pkg,
    "utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
}
with open(path, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
PY
    python3 "$REPORT_PY" --scenarios "$SCENARIOS_JSON" --run-dir "$target_dir" \
      ${SCENES_ARG:+--scenes "$SCENES_ARG"} >/dev/null 2>&1 || true
  fi
  exit 3
}

# 2. 仓库静态安全红线与 motion-audit.sh 前置检查
run_static_gate() {
  local static_fail=0
  local forbidden_swift
  forbidden_swift="$(find "$REPO_ROOT" -maxdepth 6 -name "ThreadsDrawer.swift" 2>/dev/null || true)"
  if [ -n "$forbidden_swift" ]; then
    echo "[static] 发现禁止文件 ThreadsDrawer.swift: $forbidden_swift" >&2
    static_fail=1
  fi

  local poki_assets
  poki_assets="$(find "$REPO_ROOT/appui/src/main" -iname "*poki*" 2>/dev/null || true)"
  if [ -n "$poki_assets" ]; then
    echo "[static] 发现禁止 Poki 品牌素材: $poki_assets" >&2
    static_fail=1
  fi

  local p_seed p_local
  p_seed="seed-model""\\.properties"
  p_local="local""\\.properties"
  if git -C "$REPO_ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    local tracked_secrets
    tracked_secrets="$(git -C "$REPO_ROOT" ls-files | grep -E "(^|/)(${p_seed}|${p_local}|env\\.md)$|^(m0/out|exam)/" || true)"
    if [ -n "$tracked_secrets" ]; then
      echo "[static] Git 索引包含禁止追踪的配置文件/目录: $tracked_secrets" >&2
      static_fail=1
    fi
  fi

  # 扫描源码非注释行是否出现禁用配置文件引用（覆盖全部 6 个模块 src/main）
  local mod_dirs=() mod
  for mod in m0c-core m0c-lib mika-loop-core agent voice appui; do
    [ -d "$REPO_ROOT/$mod/src/main" ] && mod_dirs+=("$REPO_ROOT/$mod/src/main")
  done
  local code_secret_hits=""
  if [ "${#mod_dirs[@]}" -gt 0 ]; then
    code_secret_hits="$(grep -rnE "(${p_seed}|${p_local}|env\\.md)" "${mod_dirs[@]}" 2>/dev/null \
      | grep -vE '^[^:]+:[0-9]+:\s*(//|\*|/\*)' || true)"
  fi
  if [ -n "$code_secret_hits" ]; then
    echo "[static] 源码非注释行命中禁止配置文件引用: $code_secret_hits" >&2
    static_fail=1
  fi

  if [ "$static_fail" -ne 0 ]; then
    return 3
  fi

  if [ -x "$MOTION_AUDIT" ]; then
    if ! bash "$MOTION_AUDIT" "$REPO_ROOT/appui/src/main/java"; then
      if [ "$DRY_RUN" = "1" ]; then
        echo "[static] WARN: motion-audit.sh 未通过（阶段 A 基线在 M5/M6 合入前属预期，--dry-run 继续输出执行计划）" >&2
      else
        echo "[static] motion-audit.sh 门禁未通过（可用 --skip-static 显式跳过）" >&2
        return 3
      fi
    fi
  else
    echo "[static] WARN: 未找到可执行 $MOTION_AUDIT，跳过动效审计" >&2
  fi
  echo "[static] 静态安全红线检查完成"
  return 0
}

# 始终先执行自检护栏
if ! guardrail_self_check; then
  exit 3
fi

# 3. --check-only 模式：仅重跑 checkers + e2e-report.py
if [ -n "$CHECK_ONLY_DIR" ]; then
  [ -d "$CHECK_ONLY_DIR" ] || { echo "[vivo-e2e-suite] --check-only 目录不存在: $CHECK_ONLY_DIR" >&2; exit 2; }
  REPORT_ARGS=(--scenarios "$SCENARIOS_JSON" --run-dir "$CHECK_ONLY_DIR")
  [ -n "$SCENES_ARG" ] && REPORT_ARGS+=(--scenes "$SCENES_ARG")
  for pc in "${PAIRING_CODES[@]+"${PAIRING_CODES[@]}"}"; do
    [ -n "$pc" ] && REPORT_ARGS+=(--pairing-code "$pc")
  done
  python3 "$REPORT_PY" "${REPORT_ARGS[@]}"
  exit $?
fi

STAMP="$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)"
DEFAULT_OUT_ROOT="$REPO_ROOT/loop/evidence/e2e-prod-1130/$STAMP"
EFFECTIVE_OUT_ROOT="${OUT_ROOT:-$DEFAULT_OUT_ROOT}"

if [ -n "$APK_PATH" ] && [ ! -f "$APK_PATH" ]; then
  if [ "$DRY_RUN" = "1" ]; then
    echo "[dry-run] WARN: 指定的 APK 不存在（仅预览命令）: $APK_PATH" >&2
  else
    write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "APK 文件不存在: $APK_PATH"
  fi
fi

if [ "$SKIP_STATIC" = "0" ]; then
  if ! run_static_gate; then
    write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "前置静态安全红线或 motion-audit.sh 未通过"
  fi
else
  echo "[static] 已通过 --skip-static 跳过前置静态检查"
fi

# 4. 读取设备分辨率（仅在真机模式下通过只读 wm size 获取）
DEV_W=1260
DEV_H=2800

if [ "$DRY_RUN" = "0" ]; then
  [ -x "$AUTO_RECORD" ] || write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "缺少可执行脚本: $AUTO_RECORD"
  ADB="adb -s $SERIAL"
  STATE="$($ADB get-state 2>/dev/null | tr -d '\r' || true)"
  [ "$STATE" = "device" ] || write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "设备 $SERIAL 不在线或未授权 (get-state=$STATE)"

  WAKE="$($ADB shell dumpsys power 2>/dev/null | grep -E 'mWakefulness=' | head -1 | tr -d '\r' || true)"
  KEYGUARD="$($ADB shell dumpsys window 2>/dev/null | grep -E 'mDreamingLockscreen=' | head -1 | tr -d '\r' || true)"
  if echo "$KEYGUARD" | grep -q 'mDreamingLockscreen=true'; then
    write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "设备 $SERIAL 处于锁屏状态 ($KEYGUARD)"
  fi
  if [ -z "$APK_PATH" ]; then
    PKG_PATH="$($ADB shell pm path "$PKG" 2>/dev/null | tr -d '\r' | head -1 || true)"
    [ -n "$PKG_PATH" ] || write_blocked_and_exit "$EFFECTIVE_OUT_ROOT" "设备未安装 $PKG 且未提供 --apk"
  fi

  WM_OUT="$($ADB shell wm size 2>/dev/null | tr -d '\r' || true)"
  PARSED_RES="$(printf '%s\n' "$WM_OUT" | awk '/Override size:/{ov=$3} /Physical size:/{ph=$3} END{print (ov!=""?ov:ph)}')"
  if [[ "$PARSED_RES" =~ ^([0-9]+)x([0-9]+)$ ]]; then
    DEV_W="${BASH_REMATCH[1]}"
    DEV_H="${BASH_REMATCH[2]}"
  fi
  echo "[preflight] 设备=$SERIAL state=$STATE $WAKE $KEYGUARD 分辨率=${DEV_W}x${DEV_H}"
else
  echo "[dry-run] 跳过真机 ADB 连接检查，使用基准分辨率 ${DEV_W}x${DEV_H}"
fi

# 5. 解析待执行场景列表并按分辨率缩放坐标（JSON 逐行 TSV/JSONL 传递给 bash）
PLAN_LINES=()
while IFS= read -r line; do
  [ -n "$line" ] && PLAN_LINES+=("$line")
done < <(python3 - "$SCENARIOS_JSON" "$SCENES_ARG" "$DEV_W" "$DEV_H" <<'PY'
import json, sys

cfg_path, scenes_arg, dev_w_s, dev_h_s = sys.argv[1:5]
dev_w, dev_h = int(dev_w_s), int(dev_h_s)
cfg = json.load(open(cfg_path, encoding="utf-8"))
base_w = int((cfg.get("baseResolution") or {}).get("width") or 1260)
base_h = int((cfg.get("baseResolution") or {}).get("height") or 2800)
max_dur = int(cfg.get("maxDurationSec") or 180)
all_scenes = cfg.get("scenarios") or []

def sx(v): return int(round(v * dev_w / base_w))
def sy(v): return int(round(v * dev_h / base_h))

if scenes_arg:
    wanted = [x.strip() for x in scenes_arg.split(",") if x.strip()]
    selected = []
    for w in wanted:
        matched = [s for s in all_scenes if w in (s["id"], s.get("shortId"))]
        if not matched:
            print(f"UNKNOWN_SCENE\t{w}", file=sys.stderr)
            sys.exit(2)
        for m in matched:
            if m not in selected:
                selected.append(m)
else:
    selected = all_scenes

for s in selected:
    dur = min(int(s.get("duration") or 20), max_dur, 180)
    tap_send = s.get("tapSend")
    scaled_tap_send = [sx(tap_send[0]), sy(tap_send[1])] if tap_send else None
    scaled_taps = [f"{sx(t[0])},{sy(t[1])}" for t in (s.get("taps") or [])]
    scaled_swipes = [f"{sx(sw[0])},{sy(sw[1])},{sx(sw[2])},{sy(sw[3])},{int(sw[4])}" for sw in (s.get("swipes") or [])]
    item = {
        "id": s["id"],
        "mode": s.get("mode", "page"),
        "page": s.get("page") or "",
        "prompt": s.get("prompt") or "",
        "duration": dur,
        "waitEnd": bool(s.get("waitEnd", False)),
        "supportsInstall": bool(s.get("supportsInstall", False)),
        "tapSend": scaled_tap_send,
        "taps": scaled_taps,
        "swipes": scaled_swipes,
    }
    print(json.dumps(item, ensure_ascii=False))
PY
)

[ "${#PLAN_LINES[@]}" -gt 0 ] || { echo "[vivo-e2e-suite] 未选中任何场景" >&2; exit 2; }

if [ "$DRY_RUN" = "0" ] || [ -n "$OUT_ROOT" ]; then
  mkdir -p "$EFFECTIVE_OUT_ROOT"
  python3 - "$EFFECTIVE_OUT_ROOT/run-meta.json" "$SERIAL" "$PKG" "$DEV_W" "$DEV_H" "$APK_PATH" "$DRY_RUN" "${PLAN_LINES[@]}" <<'PY'
import datetime, json, sys
out_path, serial, pkg, dw, dh, apk, dry = sys.argv[1:8]
scenes = [json.loads(x)["id"] for x in sys.argv[8:]]
doc = {
    "serial": serial,
    "package": pkg,
    "resolution": f"{dw}x{dh}",
    "apkPath": apk or None,
    "dryRun": dry == "1",
    "selectedScenes": scenes,
    "startedAtUtc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
PY
fi

# 6. 逐场景调用 vivo-auto-record.sh，并在场景间无损回到首页
lossless_home_reset() {
  local adb_cmd="adb -s $SERIAL"
  $adb_cmd shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
  sleep 1
  $adb_cmd shell am start -n "$PKG/$ACT" --ez skipWelcome true >/dev/null 2>&1 || true
  sleep 2
}

IDX=0
TOTAL_SCENES="${#PLAN_LINES[@]}"
ABORTED_BY_BLOCK=0

for item_json in "${PLAN_LINES[@]}"; do
  eval_fields="$(python3 - "$item_json" <<'PY'
import json, shlex, sys
d = json.loads(sys.argv[1])
print(f"SCENE_ID={shlex.quote(d['id'])}")
print(f"SCENE_MODE={shlex.quote(d['mode'])}")
print(f"SCENE_PAGE={shlex.quote(d['page'])}")
print(f"SCENE_PROMPT={shlex.quote(d['prompt'])}")
print(f"SCENE_DUR={int(d['duration'])}")
print(f"SCENE_WAIT_END={'1' if d['waitEnd'] else '0'}")
print(f"SCENE_SUPP_INST={'1' if d['supportsInstall'] else '0'}")
if d["tapSend"]:
    print(f"TAP_SEND_X={int(d['tapSend'][0])}")
    print(f"TAP_SEND_Y={int(d['tapSend'][1])}")
else:
    print("TAP_SEND_X=''")
    print("TAP_SEND_Y=''")
print("SCENE_TAPS=(" + " ".join(shlex.quote(x) for x in d["taps"]) + ")")
print("SCENE_SWIPES=(" + " ".join(shlex.quote(x) for x in d["swipes"]) + ")")
PY
)"
  eval "$eval_fields"

  SCENE_OUT="$EFFECTIVE_OUT_ROOT/$SCENE_ID"
  CMD=("$AUTO_RECORD" --serial "$SERIAL" --case "$SCENE_ID" --out "$SCENE_OUT" --pkg "$PKG" --duration "$SCENE_DUR")

  USED_INSTALL=0
  if [ "$IDX" -eq 0 ] && [ -n "$APK_PATH" ] && [ "$SCENE_SUPP_INST" = "1" ]; then
    CMD+=(--install "$APK_PATH")
    USED_INSTALL=1
  elif [ "$IDX" -eq 0 ] && [ -n "$APK_PATH" ]; then
    # 即便首个选中场景不是 S1，仍支持按首场景传入 --install
    CMD+=(--install "$APK_PATH")
    USED_INSTALL=1
  else
    CMD+=(--rebind-a11y)
  fi

  if [ "$SCENE_MODE" = "prompt" ] && [ -n "$SCENE_PROMPT" ]; then
    CMD+=(--prompt "$SCENE_PROMPT")
    if [ -n "$TAP_SEND_X" ] && [ -n "$TAP_SEND_Y" ]; then
      # 严格两参传递 --tap-send "$X" "$Y"
      CMD+=(--tap-send "$TAP_SEND_X" "$TAP_SEND_Y")
    fi
  elif [ -n "$SCENE_PAGE" ]; then
    CMD+=(--page "$SCENE_PAGE")
  fi

  [ "$SCENE_WAIT_END" = "1" ] && CMD+=(--wait-end)

  for tp in "${SCENE_TAPS[@]+"${SCENE_TAPS[@]}"}"; do
    [ -n "$tp" ] && CMD+=(--tap "$tp")
  done
  for sw in "${SCENE_SWIPES[@]+"${SCENE_SWIPES[@]}"}"; do
    [ -n "$sw" ] && CMD+=(--swipe "$sw")
  done

  if [ "$DRY_RUN" = "1" ]; then
    printf '[dry-run] [%d/%d] %s:' "$((IDX + 1))" "$TOTAL_SCENES" "$SCENE_ID"
    printf ' %q' "${CMD[@]}"
    printf '\n'
    if [ "$IDX" -lt $((TOTAL_SCENES - 1)) ]; then
      echo "[dry-run] 场景间无损重置: KEYCODE_HOME -> am start -n $PKG/$ACT --ez skipWelcome true"
    fi
  else
    echo "[suite] [$((IDX + 1))/$TOTAL_SCENES] 开始场景 $SCENE_ID (duration<=${SCENE_DUR}s) ..."
    mkdir -p "$SCENE_OUT"
    RUNNER_EXIT=0
    "${CMD[@]}" || RUNNER_EXIT=$?

    python3 - "$SCENE_OUT/runner-meta.json" "$SCENE_ID" "$RUNNER_EXIT" "$USED_INSTALL" "${CMD[@]}" <<'PY'
import datetime, json, sys
out_path, sid, exit_s, inst_s = sys.argv[1:5]
cmd_list = sys.argv[5:]
code = int(exit_s)
blocked = code in (3, 4)
reason = None
if code == 3:
    reason = "ADB 设备不可达或离线"
elif code == 4:
    reason = "设备处于锁屏状态 (mDreamingLockscreen=true)"
doc = {
    "sceneId": sid,
    "runnerExit": code,
    "apkInstalled": inst_s == "1",
    "blocked": blocked,
    "blockedReason": reason,
    "command": cmd_list,
    "recordedAtUtc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
PY

    if [ "$RUNNER_EXIT" -eq 3 ] || [ "$RUNNER_EXIT" -eq 4 ]; then
      echo "[suite] 场景 $SCENE_ID 被阻断 (exit=$RUNNER_EXIT)，终止后续真机场景" >&2
      ABORTED_BY_BLOCK=1
      break
    fi

    if [ "$IDX" -lt $((TOTAL_SCENES - 1)) ]; then
      lossless_home_reset
    fi
  fi

  IDX=$((IDX + 1))
done

if [ "$DRY_RUN" = "1" ]; then
  echo "[dry-run] 共预演 $TOTAL_SCENES 个场景，全部参数与安全红线校验通过"
  exit 0
fi

# 7. 聚合生成 summary.json 与 summary.md
REPORT_ARGS=(--scenarios "$SCENARIOS_JSON" --run-dir "$EFFECTIVE_OUT_ROOT")
[ -n "$SCENES_ARG" ] && REPORT_ARGS+=(--scenes "$SCENES_ARG")
for pc in "${PAIRING_CODES[@]+"${PAIRING_CODES[@]}"}"; do
  [ -n "$pc" ] && REPORT_ARGS+=(--pairing-code "$pc")
done

python3 "$REPORT_PY" "${REPORT_ARGS[@]}"
SUITE_EXIT=$?
echo "[suite] 报告已输出至 $EFFECTIVE_OUT_ROOT/summary.json 与 $EFFECTIVE_OUT_ROOT/summary.md (exit=$SUITE_EXIT)"
exit "$SUITE_EXIT"
