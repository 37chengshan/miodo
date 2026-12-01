#!/usr/bin/env bash
# activate-stage-b.sh — Miodo-Prod-1130 E2E 测试轨阶段 B 激活与清理脚本
#
# 功能：
#   阶段 A 将依赖 M1..M6 新契约的离线 E2E 测试以 `.kt.pending` 保存在
#   `loop/e2e-prod-1130/stage-b-tests/` 下，避免提前进 Gradle 编译阻塞。
#   阶段 B 通过本脚本按里程碑或全量将 `.kt.pending` 释放（去除 `.pending` 后缀）
#   至各模块 `src/test/{kotlin,java}/.../e2e/*.kt`；并支持 `--clean` 安全回滚。
#
# 用法：
#   activate-stage-b.sh --status [--milestone M1|...|M6 | --upto M1|...|M6]
#   activate-stage-b.sh --all [--dry-run]
#   activate-stage-b.sh --milestone M1[,M2...] [--dry-run]
#   activate-stage-b.sh --upto M1|...|M6 [--dry-run]
#   activate-stage-b.sh --clean [--milestone M1[,M2...] | --upto M1|...|M6] [--dry-run]
#   activate-stage-b.sh --help

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
STAGE_B_DIR="$SCRIPT_DIR/stage-b-tests"

ACTION=""
DRY_RUN=0
SELECTED_MILESTONES=""

# 规范模板清单（严格对齐 PROJECT.md 实施泳道 M1..M6：M1=Lane B2, M2=Lane D1, M3=Lane B1, M4=Lane V1, M5=Lane F1, M6=Lane F2；
# 采用单标签 + 最高前置里程碑原则，每份模板仅归属唯一一个精确 M[1-6]；
# 用于 --status 在部分文件尚未落盘时的基线展示、无 header 时回退及缺失 .kt.pending 时的孤儿清理）
CANONICAL_TEMPLATES="
m0c-core/dev/pocketagent/core/e2e/M1CoreSecurityE2eTest.kt.pending|M1
agent/dev/pocketagent/agent/e2e/M1SendLedgerAndIdentityE2eTest.kt.pending|M1
agent/dev/pocketagent/agent/e2e/M1WeChatAndSmsE2eTest.kt.pending|M1
m0c-lib/dev/pocketagent/m0c/e2e/M2DeviceAndCapsuleE2eTest.kt.pending|M2
agent/dev/pocketagent/agent/e2e/M2PortScannerE2eTest.kt.pending|M2
agent/dev/pocketagent/agent/e2e/M3NetworkStallAndTimingE2eTest.kt.pending|M3
agent/dev/pocketagent/agent/e2e/M3MikaWiringAndGroundingE2eTest.kt.pending|M3
voice/dev/pocketagent/voice/e2e/M4VoiceAcousticsAndAsrE2eTest.kt.pending|M4
appui/dev/pocketagent/appui/e2e/M5M6UiAndSettingsE2eTest.kt.pending|M6
"

usage() {
  cat <<'EOF'
Usage: activate-stage-b.sh [OPTIONS]

Actions (choose one):
  --status                 查看所有 stage-b-tests/*.kt.pending 与目标 src/test/ 激活状态（可配合 --milestone / --upto）
  --all                    激活全部 stage-b-tests/*.kt.pending 至对应模块 src/test/.../e2e/*.kt
  --milestone <M1..M6>     严格仅激活指定里程碑的模板（可重复传入或用逗号分隔，如 --milestone M1,M2）
  --upto <M1..M6>          累计展开至指定里程碑（如 --upto M3 展开为 M1 M2 M3；支持激活 / --status / --clean）
  --clean                  仅清理本脚本释放到 src/test/.../e2e/ 下的对应 .kt 文件（可配合 --milestone / --upto）
  -h, --help               显示本帮助信息

Modifiers:
  --dry-run                仅打印将执行的复制/清理映射，不修改文件系统

Module Target Mapping:
  m0c-core/<pkg>/<File>.kt.pending       -> m0c-core/src/test/kotlin/<pkg>/<File>.kt
  mika-loop-core/<pkg>/<File>.kt.pending -> mika-loop-core/src/test/kotlin/<pkg>/<File>.kt
  m0c-lib/<pkg>/<File>.kt.pending        -> m0c-lib/src/test/java/<pkg>/<File>.kt
  agent/<pkg>/<File>.kt.pending          -> agent/src/test/java/<pkg>/<File>.kt
  voice/<pkg>/<File>.kt.pending          -> voice/src/test/java/<pkg>/<File>.kt
  appui/<pkg>/<File>.kt.pending          -> appui/src/test/java/<pkg>/<File>.kt
EOF
}

die() {
  echo "[ERROR] $*" >&2
  exit 2
}

add_milestones() {
  local raw="$1"
  local normalized
  local item
  normalized="$(printf '%s' "$raw" | tr '[:lower:]' '[:upper:]' | tr ',' ' ')"
  for item in $normalized; do
    case "$item" in
      M1|M2|M3|M4|M5|M6)
        case " $SELECTED_MILESTONES " in
          *" $item "*) ;;
          *) SELECTED_MILESTONES="${SELECTED_MILESTONES:+$SELECTED_MILESTONES }$item" ;;
        esac
        ;;
      *)
        die "非法里程碑参数: '$item'（仅支持 M1|M2|M3|M4|M5|M6）"
        ;;
    esac
  done
}

expand_upto_milestones() {
  local raw
  raw="$(printf '%s' "$1" | tr '[:lower:]' '[:upper:]')"
  case "$raw" in
    M1) add_milestones "M1" ;;
    M2) add_milestones "M1,M2" ;;
    M3) add_milestones "M1,M2,M3" ;;
    M4) add_milestones "M1,M2,M3,M4" ;;
    M5) add_milestones "M1,M2,M3,M4,M5" ;;
    M6) add_milestones "M1,M2,M3,M4,M5,M6" ;;
    *)
      die "非法 --upto 里程碑参数: '$1'（仅支持单个 M1|M2|M3|M4|M5|M6）"
      ;;
  esac
}

# 将 stage-b-tests 相对路径映射为模块内目标 .kt 绝对路径
resolve_target_path() {
  local rel_pending="$1"
  local module="${rel_pending%%/*}"
  local rest="${rel_pending#*/}"
  local rel_kt="${rest%.pending}"

  if [ -z "$module" ] || [ -z "$rest" ] || [ "$module" = "$rel_pending" ]; then
    die "无法解析模块路径: $rel_pending"
  fi
  if [ "$rel_kt" = "$rest" ]; then
    die "模板文件缺少 .pending 后缀: $rel_pending"
  fi

  case "$module" in
    m0c-core|mika-loop-core)
      printf '%s/%s/src/test/kotlin/%s\n' "$REPO_ROOT" "$module" "$rel_kt"
      ;;
    m0c-lib|agent|voice|appui)
      printf '%s/%s/src/test/java/%s\n' "$REPO_ROOT" "$module" "$rel_kt"
      ;;
    *)
      die "不支持的模块名 '$module'（来自 $rel_pending）"
      ;;
  esac
}

# 优先读取模板头部 DEPENDS_ON_MILESTONE: 元数据（截断首个 '(' 或 '#' 之前的内容再匹配 M[1-6]）；
# 无 header 或未匹配到 M[1-6] 时仅回退 CANONICAL_TEMPLATES（移除易误判的 basename 正则回退）
extract_milestones() {
  local pending_file="$1"
  local rel_pending="$2"
  local header_line=""
  local raw_part=""
  local tok=""
  local tokens=""
  local m=""

  if [ -f "$pending_file" ]; then
    header_line="$(head -n 60 "$pending_file" | grep -E 'DEPENDS_ON_MILESTONE:' | head -n 1 || true)"
    if [ -n "$header_line" ]; then
      # 仅解析 DEPENDS_ON_MILESTONE: 之后至首个 '(' / '#' / '//' / '/*' / '*/' 之前的独立 token
      raw_part="$(printf '%s' "$header_line" \
        | sed -E 's/.*DEPENDS_ON_MILESTONE:[[:space:]]*//' \
        | sed -E 's/\(.*$//; s/#.*$//; s|\*/.*$||; s|//.*$||; s|/\*.*$||' \
        | tr '[:lower:]' '[:upper:]' \
        | tr ',;/|' '    ')"
      for tok in $raw_part; do
        case "$tok" in
          M1|M2|M3|M4|M5|M6)
            tokens="${tokens:+$tokens }$tok"
            ;;
        esac
      done
      if [ -n "$tokens" ]; then
        tokens="$(printf '%s\n' $tokens | sort -u | tr '\n' ' ' | sed -E 's/[[:space:]]+$//')"
        printf '%s\n' "$tokens"
        return 0
      fi
    fi
  fi

  # 无 header 时从规范清单精确查找
  while IFS='|' read -r canon_rel canon_ms; do
    [ -n "$canon_rel" ] || continue
    if [ "$canon_rel" = "$rel_pending" ]; then
      m="$(printf '%s' "$canon_ms" | tr ',' ' ')"
      printf '%s\n' "$m"
      return 0
    fi
  done <<EOF
$CANONICAL_TEMPLATES
EOF

  printf 'UNSPECIFIED\n'
}

milestone_matches() {
  local file_milestones="$1"
  local wanted
  local fm

  if [ -z "$SELECTED_MILESTONES" ]; then
    return 0
  fi
  for wanted in $SELECTED_MILESTONES; do
    for fm in $file_milestones; do
      if [ "$wanted" = "$fm" ]; then
        return 0
      fi
    done
  done
  return 1
}

# 列出 stage-b-tests 下全部 .kt.pending 相对路径（已排序）
discover_pending_rel_paths() {
  if [ ! -d "$STAGE_B_DIR" ]; then
    return 0
  fi
  (
    cd "$STAGE_B_DIR"
    find . -type f -name '*.kt.pending' | sed 's|^\./||' | sort
  )
}

# 验证目标路径严格位于 src/test/{java,kotlin}/.../e2e/*.kt，防止误删其他测试
is_safe_e2e_target() {
  local path="$1"
  case "$path" in
    "$REPO_ROOT"/*/src/test/java/*/e2e/*.kt|"$REPO_ROOT"/*/src/test/kotlin/*/e2e/*.kt)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

# 统一候选枚举逻辑（供 run_status / run_activate / run_clean 共用）：
# - 存在磁盘 .kt.pending 时唯一以磁盘文件 + extract_milestones 为准；
# - 仅当磁盘不存在对应 .kt.pending 时，才回退 CANONICAL_TEMPLATES 枚举缺失/孤儿 .kt。
# 输出格式：<KIND>|<rel_pending>|<milestones>|<src_path>|<dst_path>
resolve_milestone_targets() {
  local rel_paths
  local rel=""
  local src=""
  local dst=""
  local ms=""
  local seen_list=""
  local canon_rel=""
  local canon_ms=""

  rel_paths="$(discover_pending_rel_paths)"
  if [ -n "$rel_paths" ]; then
    while IFS= read -r rel; do
      [ -n "$rel" ] || continue
      seen_list="${seen_list}${rel}
"
      src="$STAGE_B_DIR/$rel"
      ms="$(extract_milestones "$src" "$rel")"
      if ! milestone_matches "$ms"; then
        continue
      fi
      dst="$(resolve_target_path "$rel")"
      printf 'DISK|%s|%s|%s|%s\n' "$rel" "$ms" "$src" "$dst"
    done <<EOF
$rel_paths
EOF
  fi

  while IFS='|' read -r canon_rel canon_ms; do
    [ -n "$canon_rel" ] || continue
    case "
$seen_list" in
      *"
$canon_rel
"*) continue ;;
    esac
    ms="$(printf '%s' "$canon_ms" | tr ',' ' ')"
    if ! milestone_matches "$ms"; then
      continue
    fi
    src="$STAGE_B_DIR/$canon_rel"
    dst="$(resolve_target_path "$canon_rel")"
    printf 'ORPHAN|%s|%s|%s|%s\n' "$canon_rel" "$ms" "$src" "$dst"
  done <<EOF
$CANONICAL_TEMPLATES
EOF
}

run_status() {
  local targets
  local kind=""
  local rel=""
  local ms=""
  local src=""
  local dst=""
  local state=""
  local total=0
  local activated=0
  local isolated=0
  local missing=0

  echo "=== Miodo-Prod-1130 Stage B 激活状态 ==="
  echo "Repo Root   : $REPO_ROOT"
  echo "Pending Dir : $STAGE_B_DIR"
  if [ -n "$SELECTED_MILESTONES" ]; then
    echo "Filter      : $SELECTED_MILESTONES"
  fi
  echo ""

  targets="$(resolve_milestone_targets)"
  if [ -n "$targets" ]; then
    while IFS='|' read -r kind rel ms src dst; do
      [ -n "$kind" ] || continue
      if [ "$kind" = "DISK" ]; then
        total=$((total + 1))
        if [ -f "$dst" ]; then
          if cmp -s "$src" "$dst"; then
            state="ACTIVATED (in-sync)"
          else
            state="ACTIVATED (modified)"
          fi
          activated=$((activated + 1))
        else
          state="PENDING (isolated)"
          isolated=$((isolated + 1))
        fi
      else
        missing=$((missing + 1))
        if [ -f "$dst" ]; then
          state="ORPHAN_ACTIVATED"
        else
          state="NOT_CREATED_YET"
        fi
      fi
      printf '[%-20s] [%-7s] %s\n' "$state" "$ms" "$rel"
      printf '                         -> %s\n' "${dst#$REPO_ROOT/}"
    done <<EOF
$targets
EOF
  fi

  echo ""
  echo "Summary: pending_found=$total, activated=$activated, isolated=$isolated, not_created_yet=$missing"
  if [ "$SELECTED_MILESTONES" = "M5" ] && [ "$total" -eq 0 ] && [ "$missing" -eq 0 ]; then
    echo "[INFO] M5（前端视觉/排版）已与 M6 合并在 M5M6UiAndSettingsE2eTest.kt.pending（标签 M6）统一激活；当前无仅限 M5 的独立模板（如需激活请运行 --milestone M6 或 --upto M6）。"
  fi
}

run_activate() {
  local rel_paths
  local targets
  local kind=""
  local rel=""
  local ms=""
  local src=""
  local dst=""
  local dst_dir=""
  local matched=0
  local copied=0

  rel_paths="$(discover_pending_rel_paths)"
  if [ -z "$rel_paths" ]; then
    if [ "$DRY_RUN" = "1" ]; then
      echo "[DRY-RUN] 未在 $STAGE_B_DIR 发现 *.kt.pending 文件（阶段 A 模板尚未落盘时属正常状态）。"
      return 0
    fi
    echo "[ERROR] 未在 $STAGE_B_DIR 发现任何 *.kt.pending 文件。" >&2
    return 1
  fi

  targets="$(resolve_milestone_targets)"
  if [ -n "$targets" ]; then
    while IFS='|' read -r kind rel ms src dst; do
      [ "$kind" = "DISK" ] || continue
      is_safe_e2e_target "$dst" || die "目标路径不在安全的 e2e 测试包下: $dst"
      matched=$((matched + 1))
      if [ "$DRY_RUN" = "1" ]; then
        echo "[DRY-RUN] COPY [$ms] ${src#$REPO_ROOT/} -> ${dst#$REPO_ROOT/}"
      else
        dst_dir="$(dirname "$dst")"
        mkdir -p "$dst_dir"
        cp "$src" "$dst"
        echo "[ACTIVATED] [$ms] ${dst#$REPO_ROOT/}"
        copied=$((copied + 1))
      fi
    done <<EOF
$targets
EOF
  fi

  if [ "$matched" -eq 0 ]; then
    if [ "$SELECTED_MILESTONES" = "M5" ]; then
      echo "[INFO] M5（前端视觉/排版）已与 M6 合并在 M5M6UiAndSettingsE2eTest.kt.pending（标签 M6）统一激活；当前无仅限 M5 的独立模板（如需激活请运行 --milestone M6 或 --upto M6）。"
      return 0
    fi
    if [ "$DRY_RUN" = "1" ]; then
      echo "[DRY-RUN] 没有匹配里程碑 [$SELECTED_MILESTONES] 的 .kt.pending 文件。"
      return 0
    fi
    echo "[ERROR] 没有匹配里程碑 [$SELECTED_MILESTONES] 的 .kt.pending 文件。" >&2
    return 1
  fi

  if [ "$DRY_RUN" = "1" ]; then
    echo "[DRY-RUN] 预计激活文件数: $matched"
  else
    echo "[DONE] 已激活 $copied 个 E2E 测试文件到各模块 src/test/.../e2e/。"
  fi
}

run_clean() {
  local targets
  local kind=""
  local rel=""
  local ms=""
  local src=""
  local dst=""
  local candidates=""
  local removed=0
  local skipped=0

  targets="$(resolve_milestone_targets)"
  if [ -n "$targets" ]; then
    while IFS='|' read -r kind rel ms src dst; do
      [ -n "$dst" ] || continue
      case "
$candidates" in
        *"
$dst
"*) ;;
        *)
          candidates="${candidates}${dst}
"
          ;;
      esac
    done <<EOF
$targets
EOF
  fi

  if [ -z "$candidates" ] && [ "$SELECTED_MILESTONES" = "M5" ]; then
    echo "[INFO] M5（前端视觉/排版）已与 M6 合并在 M5M6UiAndSettingsE2eTest.kt.pending（标签 M6）统一激活；当前无仅限 M5 的独立模板（如需激活请运行 --milestone M6 或 --upto M6）。"
    return 0
  fi

  while IFS= read -r dst; do
    [ -n "$dst" ] || continue
    is_safe_e2e_target "$dst" || die "拒绝清理非 e2e 目标路径: $dst"
    if [ -f "$dst" ]; then
      if [ "$DRY_RUN" = "1" ]; then
        echo "[DRY-RUN] REMOVE ${dst#$REPO_ROOT/}"
      else
        rm -f "$dst"
        echo "[CLEANED] ${dst#$REPO_ROOT/}"
      fi
      removed=$((removed + 1))
    else
      skipped=$((skipped + 1))
    fi
  done <<EOF
$candidates
EOF

  if [ "$DRY_RUN" = "1" ]; then
    echo "[DRY-RUN] 预计清理文件数: $removed (未存在跳过: $skipped)"
  else
    echo "[DONE] 已清理 $removed 个阶段 B 释放的 E2E 测试文件 (未存在跳过: $skipped)。"
  fi
}

# 参数解析
if [ $# -eq 0 ]; then
  usage >&2
  exit 2
fi

while [ $# -gt 0 ]; do
  case "$1" in
    --all)
      [ -z "$ACTION" ] || [ "$ACTION" = "all" ] || die "不能同时指定多个主操作 (--all vs --$ACTION)"
      ACTION="all"
      shift
      ;;
    --milestone)
      [ -n "${2:-}" ] || die "--milestone 需要参数 (M1..M6)"
      add_milestones "$2"
      if [ -z "$ACTION" ]; then
        ACTION="milestone"
      elif [ "$ACTION" = "all" ]; then
        die "不能同时指定 --all 与 --milestone"
      fi
      shift 2
      ;;
    --upto)
      [ -n "${2:-}" ] || die "--upto 需要参数 (M1..M6)"
      expand_upto_milestones "$2"
      if [ -z "$ACTION" ]; then
        ACTION="milestone"
      elif [ "$ACTION" = "all" ]; then
        die "不能同时指定 --all 与 --upto"
      fi
      shift 2
      ;;
    --clean)
      if [ "$ACTION" = "all" ] || [ "$ACTION" = "status" ]; then
        die "不能同时指定 --clean 与 --$ACTION"
      fi
      ACTION="clean"
      shift
      ;;
    --status)
      if [ -n "$ACTION" ] && [ "$ACTION" != "status" ] && [ "$ACTION" != "milestone" ]; then
        die "不能同时指定 --status 与 --$ACTION"
      fi
      ACTION="status"
      shift
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      die "未知参数: $1（使用 --help 查看用法）"
      ;;
  esac
done

case "$ACTION" in
  status)
    run_status
    ;;
  all)
    SELECTED_MILESTONES=""
    run_activate
    ;;
  milestone)
    [ -n "$SELECTED_MILESTONES" ] || die "请通过 --milestone 或 --upto 指定至少一个里程碑"
    run_activate
    ;;
  clean)
    run_clean
    ;;
  *)
    usage >&2
    exit 2
    ;;
esac
