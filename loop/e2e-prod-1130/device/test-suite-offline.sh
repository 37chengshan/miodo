#!/usr/bin/env bash
# test-suite-offline.sh — 无真机环境离线自检脚手架。
#
# 使用本地临时目录构造多组合成产物，全面校验：
# 1. 所有 Python/Bash 脚本语法与编译检查；
# 2. vivo-e2e-suite.sh --dry-run（含 --tap-send 两参、首场景 --install、后续 --rebind-a11y、duration<=180）；
# 3. 安全红线负向护栏（在临时副本注入禁用命令后必须被阻断 exit 3）；
# 4. chk_install.py / chk_gfx.py / chk_diag.py / chk_logcat.py 全部正向与负向边界用例；
# 5. e2e-report.py 与 vivo-e2e-suite.sh --check-only 四态裁决（PASS / FAIL / BLOCKED / UNVERIFIED）。
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SUITE_SH="$SCRIPT_DIR/vivo-e2e-suite.sh"
SCENARIOS_JSON="$SCRIPT_DIR/scenarios.json"
REPORT_PY="$SCRIPT_DIR/e2e-report.py"
CHK_INSTALL="$SCRIPT_DIR/checkers/chk_install.py"
CHK_GFX="$SCRIPT_DIR/checkers/chk_gfx.py"
CHK_DIAG="$SCRIPT_DIR/checkers/chk_diag.py"
CHK_LOGCAT="$SCRIPT_DIR/checkers/chk_logcat.py"

TMP_DIR="$(mktemp -d "$SCRIPT_DIR/.tmp-offline-test.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

PASS_COUNT=0

assert_eq() {
  local actual="$1" expected="$2" desc="$3"
  if [ "$actual" != "$expected" ]; then
    echo "FAIL [$desc]: expected=$expected actual=$actual" >&2
    exit 1
  fi
  PASS_COUNT=$((PASS_COUNT + 1))
}

assert_contains() {
  local haystack="$1" needle="$2" desc="$3"
  if [[ "$haystack" != *"$needle"* ]]; then
    echo "FAIL [$desc]: expected output to contain '$needle'" >&2
    echo "Actual output:" >&2
    echo "$haystack" >&2
    exit 1
  fi
  PASS_COUNT=$((PASS_COUNT + 1))
}

assert_not_contains() {
  local haystack="$1" needle="$2" desc="$3"
  if [[ "$haystack" == *"$needle"* ]]; then
    echo "FAIL [$desc]: expected output NOT to contain '$needle'" >&2
    exit 1
  fi
  PASS_COUNT=$((PASS_COUNT + 1))
}

echo "=== [1/6] 语法与静态编译检查 ==="
bash -n "$SUITE_SH"
bash -n "${BASH_SOURCE[0]}"
python3 -B -m py_compile "$REPORT_PY" "$CHK_INSTALL" "$CHK_GFX" "$CHK_DIAG" "$CHK_LOGCAT"
PASS_COUNT=$((PASS_COUNT + 1))

echo "=== [2/6] vivo-e2e-suite.sh --dry-run 与安全护栏自检 ==="
DRY_OUT_DEFAULT="$(bash "$SUITE_SH" --dry-run --scenes S1,S3 2>&1)"
assert_contains "$DRY_OUT_DEFAULT" "安全红线自检通过" "dry-run executes safety guardrail"
assert_contains "$DRY_OUT_DEFAULT" "--tap-send 1120 2560" "dry-run emits two-arg --tap-send"
assert_contains "$DRY_OUT_DEFAULT" "S3-readonly-task-speed" "dry-run includes S3"
assert_contains "$DRY_OUT_DEFAULT" "--rebind-a11y" "dry-run passes --rebind-a11y"

FAKE_APK="$TMP_DIR/fake-appui-release.apk"
printf 'fake-apk' > "$FAKE_APK"
DRY_OUT_APK="$(bash "$SUITE_SH" --dry-run --skip-static --apk "$FAKE_APK" --scenes S1,S2,S3 2>&1)"
assert_contains "$DRY_OUT_APK" "--install $FAKE_APK" "first scene gets --install"
assert_contains "$DRY_OUT_APK" "S2-ui-visual-120hz" "second scene included"
assert_contains "$DRY_OUT_APK" "KEYCODE_HOME" "inter-scene lossless reset planned"

# 负向测试：在隔离副本注入禁用命令字符串，验证护栏立即阻断 (exit 3)
BAD_SUITE_DIR="$TMP_DIR/bad_suite"
mkdir -p "$BAD_SUITE_DIR/checkers"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$BAD_SUITE_DIR/"
cp "$SCRIPT_DIR"/checkers/*.py "$BAD_SUITE_DIR/checkers/"
python3 - "$BAD_SUITE_DIR/scenarios.json" <<'PY'
import sys
p = sys.argv[1]
txt = open(p, encoding="utf-8").read()
bad_cmd = "pm" + " clear"
txt = txt.replace("无损覆盖安装", bad_cmd)
open(p, "w", encoding="utf-8").write(txt)
PY
BAD_EXIT=0
bash "$BAD_SUITE_DIR/vivo-e2e-suite.sh" --dry-run --skip-static >/dev/null 2>&1 || BAD_EXIT=$?
assert_eq "$BAD_EXIT" "3" "guardrail blocks forbidden command in scenarios.json"

# R-C6-01: 双空格空白变体 "pm  clear" 注入 scenarios.json 必须触发护栏阻断 (exit 3)
BAD_SUITE_WS="$TMP_DIR/bad_suite_ws"
mkdir -p "$BAD_SUITE_WS/checkers"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$BAD_SUITE_WS/"
cp "$SCRIPT_DIR"/checkers/*.py "$BAD_SUITE_WS/checkers/"
python3 - "$BAD_SUITE_WS/scenarios.json" <<'PY'
import sys
p = sys.argv[1]
txt = open(p, encoding="utf-8").read()
bad_cmd = "pm" + "  clear"
txt = txt.replace("无损覆盖安装", bad_cmd)
open(p, "w", encoding="utf-8").write(txt)
PY
BAD_WS_EXIT=0
bash "$BAD_SUITE_WS/vivo-e2e-suite.sh" --dry-run --skip-static >/dev/null 2>&1 || BAD_WS_EXIT=$?
assert_eq "$BAD_WS_EXIT" "3" "R-C6-01: guardrail blocks multi-whitespace variant in scenarios.json"

# R-C6-02: 镜像真实 vivo-auto-record.sh（含第 4-5 行安全说明注释），验证不误报且 --dry-run 通过
MOCK_REPO="$TMP_DIR/mock_repo"
REAL_REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
REAL_AUTO_REC="$REAL_REPO_ROOT/loop/tools/vivo-auto-record.sh"
mkdir -p "$MOCK_REPO/loop/e2e-prod-1130/device/checkers" "$MOCK_REPO/loop/tools"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$MOCK_REPO/loop/e2e-prod-1130/device/"
cp "$SCRIPT_DIR"/checkers/*.py "$MOCK_REPO/loop/e2e-prod-1130/device/checkers/"
cp "$REAL_AUTO_REC" "$MOCK_REPO/loop/tools/vivo-auto-record.sh"
R_C6_02_EXIT=0
R_C6_02_OUT="$(bash "$MOCK_REPO/loop/e2e-prod-1130/device/vivo-e2e-suite.sh" --dry-run --skip-static --scenes S1 2>&1)" || R_C6_02_EXIT=$?
assert_eq "$R_C6_02_EXIT" "0" "R-C6-02: guardrail allows comment lines in vivo-auto-record.sh"
assert_contains "$R_C6_02_OUT" "安全红线自检通过" "R-C6-02: guardrail passes with AUTO_RECORD scanned"

# R-C6-03: 向镜像 vivo-auto-record.sh 末尾追加非注释行危险命令，验证立即拦截 (exit 3)
python3 - "$MOCK_REPO/loop/tools/vivo-auto-record.sh" <<'PY'
import sys
p = sys.argv[1]
with open(p, "a", encoding="utf-8") as f:
    f.write("\nadb shell " + "pm" + " clear \"$PKG\"\n")
PY
R_C6_03_EXIT=0
bash "$MOCK_REPO/loop/e2e-prod-1130/device/vivo-e2e-suite.sh" --dry-run --skip-static --scenes S1 >/dev/null 2>&1 || R_C6_03_EXIT=$?
assert_eq "$R_C6_03_EXIT" "3" "R-C6-03: guardrail blocks non-comment forbidden command in vivo-auto-record.sh"

# R-C6-04: 静态密钥引用扫描覆盖全部 6 个模块 src/main（在 m0c-core/src/main 注入非注释引用必须阻断 exit 3）
MOCK_REPO_6MOD="$TMP_DIR/mock_repo_6mod"
mkdir -p "$MOCK_REPO_6MOD/loop/e2e-prod-1130/device/checkers" "$MOCK_REPO_6MOD/loop/tools" \
  "$MOCK_REPO_6MOD/m0c-core/src/main/kotlin" "$MOCK_REPO_6MOD/appui/src/main/java"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$MOCK_REPO_6MOD/loop/e2e-prod-1130/device/"
cp "$SCRIPT_DIR"/checkers/*.py "$MOCK_REPO_6MOD/loop/e2e-prod-1130/device/checkers/"
cp "$REAL_AUTO_REC" "$MOCK_REPO_6MOD/loop/tools/vivo-auto-record.sh"
cat > "$MOCK_REPO_6MOD/m0c-core/src/main/kotlin/LeakProbe.kt" <<'EOF'
package test
val badRef = "seed-model.properties"
EOF
R_C6_04_EXIT=0
bash "$MOCK_REPO_6MOD/loop/e2e-prod-1130/device/vivo-e2e-suite.sh" --dry-run --scenes S1 >/dev/null 2>&1 || R_C6_04_EXIT=$?
assert_eq "$R_C6_04_EXIT" "3" "R-C6-04: static gate scans all 6 modules and blocks m0c-core forbidden config ref"

# R-C11-01: JSON 转义空白绕过 ("pm\tclear" / "uiautomator\u0020dump" / key 注入 "phonedriver\nsnapshot") 必须触发护栏阻断 (exit 3)
BAD_SUITE_JSON_TAB="$TMP_DIR/bad_suite_json_tab"
mkdir -p "$BAD_SUITE_JSON_TAB/checkers"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$BAD_SUITE_JSON_TAB/"
cp "$SCRIPT_DIR"/checkers/*.py "$BAD_SUITE_JSON_TAB/checkers/"
python3 - "$BAD_SUITE_JSON_TAB/scenarios.json" <<'PY'
import sys
p = sys.argv[1]
txt = open(p, encoding="utf-8").read()
bad_cmd = "pm" + "\\t" + "clear"
assert "无损覆盖安装" in txt
txt = txt.replace("无损覆盖安装", bad_cmd, 1)
open(p, "w", encoding="utf-8").write(txt)
PY
R_C11_TAB_EXIT=0
R_C11_TAB_OUT="$(bash "$BAD_SUITE_JSON_TAB/vivo-e2e-suite.sh" --dry-run --skip-static 2>&1)" || R_C11_TAB_EXIT=$?
assert_eq "$R_C11_TAB_EXIT" "3" "R-C11-01a: guardrail blocks JSON escaped tab pm\\tclear in scenarios.json"
assert_contains "$R_C11_TAB_OUT" "[BLOCKED]" "R-C11-01a: emits [BLOCKED] on pm\\tclear"

BAD_SUITE_JSON_UNI="$TMP_DIR/bad_suite_json_uni"
mkdir -p "$BAD_SUITE_JSON_UNI/checkers"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$BAD_SUITE_JSON_UNI/"
cp "$SCRIPT_DIR"/checkers/*.py "$BAD_SUITE_JSON_UNI/checkers/"
python3 - "$BAD_SUITE_JSON_UNI/scenarios.json" <<'PY'
import sys
p = sys.argv[1]
txt = open(p, encoding="utf-8").read()
bad_cmd = "uiautomator" + "\\u0020" + "dump"
assert "无损覆盖安装" in txt
txt = txt.replace("无损覆盖安装", bad_cmd, 1)
open(p, "w", encoding="utf-8").write(txt)
PY
R_C11_UNI_EXIT=0
R_C11_UNI_OUT="$(bash "$BAD_SUITE_JSON_UNI/vivo-e2e-suite.sh" --dry-run --skip-static 2>&1)" || R_C11_UNI_EXIT=$?
assert_eq "$R_C11_UNI_EXIT" "3" "R-C11-01b: guardrail blocks JSON unicode space uiautomator\\u0020dump in scenarios.json"
assert_contains "$R_C11_UNI_OUT" "[BLOCKED]" "R-C11-01b: emits [BLOCKED] on uiautomator\\u0020dump"

BAD_SUITE_JSON_KEY="$TMP_DIR/bad_suite_json_key"
mkdir -p "$BAD_SUITE_JSON_KEY/checkers"
cp "$SUITE_SH" "$SCENARIOS_JSON" "$REPORT_PY" "$BAD_SUITE_JSON_KEY/"
cp "$SCRIPT_DIR"/checkers/*.py "$BAD_SUITE_JSON_KEY/checkers/"
python3 - "$BAD_SUITE_JSON_KEY/scenarios.json" <<'PY'
import sys
p = sys.argv[1]
txt = open(p, encoding="utf-8").read()
bad_key = '"phonedriver' + '\\n' + 'snapshot"'
assert '"losslessOnly"' in txt
txt = txt.replace('"losslessOnly"', bad_key, 1)
open(p, "w", encoding="utf-8").write(txt)
PY
R_C11_KEY_EXIT=0
R_C11_KEY_OUT="$(bash "$BAD_SUITE_JSON_KEY/vivo-e2e-suite.sh" --dry-run --skip-static 2>&1)" || R_C11_KEY_EXIT=$?
assert_eq "$R_C11_KEY_EXIT" "3" "R-C11-01c: guardrail blocks JSON escaped newline in key phonedriver\\nsnapshot"
assert_contains "$R_C11_KEY_OUT" "[BLOCKED]" "R-C11-01c: emits [BLOCKED] on phonedriver\\nsnapshot key"

echo "=== [3/6] chk_install.py 测试 ==="
make_valid_a11y() {
  cat > "$1/accessibility-dump.txt" <<'EOF'
ACCESSIBILITY MANAGER (dumpsys accessibility)
User state[
     attributes:{id=0, installedServiceCount=34}
     Bound services:{Service[label=喵办, feedbackType[FEEDBACK_GENERIC], capabilities=161]}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
     Binding services:{}
     Crashed services:{}
]
User state[
     attributes:{id=999, installedServiceCount=0}
     Bound services:{}
     Enabled services:{}
     Crashed services:{}
]
EOF
}

D_INST_OK="$TMP_DIR/inst_ok"
mkdir -p "$D_INST_OK"
printf 'Performing Streamed Install\nSuccess\n' > "$D_INST_OK/install.log"
make_valid_a11y "$D_INST_OK"
EC=0; python3 "$CHK_INSTALL" "$D_INST_OK" --require-install --json > "$D_INST_OK/out.json" || EC=$?
assert_eq "$EC" "0" "chk_install passes on valid install.log and bound M0cService"

D_INST_UNBOUND="$TMP_DIR/inst_unbound"
mkdir -p "$D_INST_UNBOUND"
cat > "$D_INST_UNBOUND/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0}
     Bound services:{}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
     Crashed services:{}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_UNBOUND" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "chk_install fails when Bound services is empty"

D_INST_CRASHED="$TMP_DIR/inst_crashed"
mkdir -p "$D_INST_CRASHED"
cat > "$D_INST_CRASHED/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0}
     Bound services:{Service[label=喵办]}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
     Crashed services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_CRASHED" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "chk_install fails when Crashed services is non-empty"

D_INST_MISSING="$TMP_DIR/inst_missing"
mkdir -p "$D_INST_MISSING"
EC=0; python3 "$CHK_INSTALL" "$D_INST_MISSING" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "2" "chk_install returns UNVERIFIED (2) when accessibility-dump.txt missing"

# R-C5-01: 存在 User state[id=10] 分块但缺失主用户 id=0 块 -> 必须判 FAIL (exit 1)
D_INST_NO_USER0="$TMP_DIR/inst_no_user0"
mkdir -p "$D_INST_NO_USER0"
cat > "$D_INST_NO_USER0/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=10}
     Bound services:{Service[label=喵办]}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
     Crashed services:{}
]
EOF
EC=0; R_C5_01_OUT="$(python3 "$CHK_INSTALL" "$D_INST_NO_USER0" --json)" || EC=$?
assert_eq "$EC" "1" "R-C5-01: chk_install fails when User state exists without id=0"
assert_contains "$R_C5_01_OUT" "id=0" "R-C5-01: chk_install reports missing id=0 block"

# R-C5-02: 全文无任何 User state[ 分块的最小合成样本 -> 兼容判 PASS (exit 0)
D_INST_MINIMAL="$TMP_DIR/inst_minimal"
mkdir -p "$D_INST_MINIMAL"
cat > "$D_INST_MINIMAL/accessibility-dump.txt" <<'EOF'
Bound services:{Service[label=喵办]}
Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
Crashed services:{}
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_MINIMAL" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "0" "R-C5-02: chk_install still accepts minimal synthetic sample without User state["

# R-C5-03: 多行花括号 Enabled services: {\n  {...}\n} 必须正确提取并判 PASS (exit 0)
D_INST_MULTILINE="$TMP_DIR/inst_multiline"
mkdir -p "$D_INST_MULTILINE"
cat > "$D_INST_MULTILINE/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0, installedServiceCount=34}
     Bound services:{
       Service[label=喵办, feedbackType[FEEDBACK_GENERIC], capabilities=161]
     }
     Enabled services: {
       {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}
     }
     Crashed services: {}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_MULTILINE" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "0" "R-C5-03: chk_install parses multi-line Enabled services and Bound services blocks"

# R-C5-04: 仿冒服务名（M0cServiceSpoof / 喵办仿冒）与 User state[ 缺失 Enabled services 字段必须全部判 FAIL (exit 1)
D_INST_SPOOF_SVC="$TMP_DIR/inst_spoof_svc"
mkdir -p "$D_INST_SPOOF_SVC"
cat > "$D_INST_SPOOF_SVC/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0}
     Bound services:{Service[label=喵办]}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cServiceSpoof}}
     Crashed services:{}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_SPOOF_SVC" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "R-C5-04a: chk_install rejects M0cServiceSpoof suffix bypass in Enabled services"

D_INST_SPOOF_LBL="$TMP_DIR/inst_spoof_lbl"
mkdir -p "$D_INST_SPOOF_LBL"
cat > "$D_INST_SPOOF_LBL/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0}
     Bound services:{Service[label=喵办仿冒]}
     Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}
     Crashed services:{}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_SPOOF_LBL" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "R-C5-04b: chk_install rejects 喵办仿冒 substring bypass in Bound services"

D_INST_NO_ENABLED="$TMP_DIR/inst_no_enabled"
mkdir -p "$D_INST_NO_ENABLED"
cat > "$D_INST_NO_ENABLED/accessibility-dump.txt" <<'EOF'
User state[
     attributes:{id=0}
     Bound services:{Service[label=喵办]}
     Crashed services:{}
]
EOF
EC=0; python3 "$CHK_INSTALL" "$D_INST_NO_ENABLED" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "R-C5-04c: chk_install requires Enabled services field when User state[ exists"

echo "=== [4/6] chk_gfx.py 测试 ==="
make_valid_gfx() {
  cat > "$1/gfxinfo.txt" <<'EOF'
** Graphics info for pid 10517 [dev.pocketagent.appui.proto] **
Total frames rendered: 3719
Janky frames: 2 (0.05%)
Janky frames (legacy): 31 (0.83%)
50th percentile: 5ms
90th percentile: 9ms
95th percentile: 10ms
99th percentile: 12ms
95th gpu percentile: 6ms
EOF
}

D_GFX_OK="$TMP_DIR/gfx_ok"
mkdir -p "$D_GFX_OK"
make_valid_gfx "$D_GFX_OK"
EC=0; python3 "$CHK_GFX" "$D_GFX_OK" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "0" "chk_gfx passes with legacy jank ignored and real jank=0.05%, p95=10ms"

D_GFX_JANK="$TMP_DIR/gfx_jank"
mkdir -p "$D_GFX_JANK"
cat > "$D_GFX_JANK/gfxinfo.txt" <<'EOF'
Total frames rendered: 1200
Janky frames: 12 (1.00%)
90th percentile: 9ms
95th percentile: 11ms
EOF
EC=0; python3 "$CHK_GFX" "$D_GFX_JANK" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "chk_gfx fails when Janky frames >= 0.5%"

D_GFX_P95="$TMP_DIR/gfx_p95"
mkdir -p "$D_GFX_P95"
cat > "$D_GFX_P95/gfxinfo.txt" <<'EOF'
Total frames rendered: 3136
Janky frames: 0 (0.00%)
95th percentile: 13ms
EOF
EC=0; python3 "$CHK_GFX" "$D_GFX_P95" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "chk_gfx fails when p95 > 12ms"

# R-C8-01: 多进程区块先健康他包后掉帧目标包 -> 必须选中目标包并判 FAIL (exit 1)
D_GFX_MULTIPKG="$TMP_DIR/gfx_multipkg"
mkdir -p "$D_GFX_MULTIPKG"
cat > "$D_GFX_MULTIPKG/gfxinfo.txt" <<'EOF'
** Graphics info for pid 1000 [com.other.app] **
Total frames rendered: 500
Janky frames: 0 (0.00%)
95th percentile: 5ms

** Graphics info for pid 2000 [dev.pocketagent.appui.proto] **
Total frames rendered: 500
Janky frames: 50 (10.00%)
95th percentile: 25ms
EOF
EC=0; R_C8_01_OUT="$(python3 "$CHK_GFX" "$D_GFX_MULTIPKG" --json)" || EC=$?
assert_eq "$EC" "1" "R-C8-01: chk_gfx selects target package block over healthy earlier block"
assert_contains "$R_C8_01_OUT" '"jankyPct": 10.0' "R-C8-01: chk_gfx reports target package jankyPct 10.0"

# R-C8-02: 存在进程区块头但缺失目标包名 -> 必须判 UNVERIFIED (exit 2)
D_GFX_WRONGPKG="$TMP_DIR/gfx_wrongpkg"
mkdir -p "$D_GFX_WRONGPKG"
cat > "$D_GFX_WRONGPKG/gfxinfo.txt" <<'EOF'
** Graphics info for pid 1000 [com.other.app] **
Total frames rendered: 500
Janky frames: 0 (0.00%)
95th percentile: 5ms
EOF
EC=0; R_C8_02_OUT="$(python3 "$CHK_GFX" "$D_GFX_WRONGPKG" --json)" || EC=$?
assert_eq "$EC" "2" "R-C8-02: chk_gfx returns UNVERIFIED (2) when target package block is missing"

echo "=== [5/6] chk_diag.py 与 chk_logcat.py 测试 ==="
make_valid_diag() {
  cat > "$1/latest-diagnostic.json" <<'EOF'
{
  "schema": "miodo.run-summary/1",
  "run": {
    "runId": "r-e2e-1",
    "engine": "mika",
    "wallMs": 14500,
    "firstTokenMs": 620,
    "finalState": "Done",
    "turns": [
      {"turn": 1, "phase": "mika", "model": "deepseek-v4.1-flash-eco", "firstTokenMs": 620, "durationMs": 4200, "toolCalls": [{"name": "open_app", "status": "ok"}]},
      {"turn": 2, "phase": "mika", "model": "deepseek-v4.1-flash-eco", "firstTokenMs": 510, "durationMs": 3100, "toolCalls": []}
    ],
    "actions": [
      {"actionId": "a1", "kind": "launch", "state": "Verified", "durationMs": 1800}
    ],
    "errors": [],
    "evidence": {"export": true}
  }
}
EOF
  cat > "$1/logcat-raw.txt" <<'EOF'
11-30 20:00:00.100 I/M0C     (12000): mika-start run=r-e2e-1
11-30 20:00:04.300 I/M0C     (12000): mika-step step=1 llmMs=4200
11-30 20:00:14.600 I/M0C     (12000): mika-end run=r-e2e-1 ending=done engineReason=none rule=none
EOF
}

D_DIAG_OK="$TMP_DIR/diag_ok"
mkdir -p "$D_DIAG_OK"
make_valid_diag "$D_DIAG_OK"
EC=0; DIAG_OUT="$(python3 "$CHK_DIAG" "$D_DIAG_OK" --json)" || EC=$?
assert_eq "$EC" "0" "chk_diag passes on Done run < 405s"
assert_contains "$DIAG_OUT" '"llmTotalMs": 7300' "chk_diag sums LLM duration"
assert_contains "$DIAG_OUT" '"actionTotalMs": 1800' "chk_diag sums action duration"

D_DIAG_SLOW="$TMP_DIR/diag_slow"
mkdir -p "$D_DIAG_SLOW"
make_valid_diag "$D_DIAG_SLOW"
python3 - "$D_DIAG_SLOW/latest-diagnostic.json" <<'PY'
import json, sys
p = sys.argv[1]
d = json.load(open(p))
d["run"]["wallMs"] = 410000
json.dump(d, open(p, "w"))
PY
EC=0; python3 "$CHK_DIAG" "$D_DIAG_SLOW" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "chk_diag fails when wallMs >= 405s"

# R-C4-01: logcat-raw.txt 非空但无结束标记，而 logcat-filtered.txt 含 [END] ... ending=failed rule=model-failed -> FAIL
D_DIAG_FLT_FAIL="$TMP_DIR/diag_flt_fail"
mkdir -p "$D_DIAG_FLT_FAIL"
make_valid_diag "$D_DIAG_FLT_FAIL"
printf '11-30 20:00:00.100 I/SurfaceFlinger(  500): frame\n' > "$D_DIAG_FLT_FAIL/logcat-raw.txt"
printf '[END] 11-30 20:00:14.600 I/M0C     (12000): mika-end run=r5 ending=failed rule=model-failed\n' > "$D_DIAG_FLT_FAIL/logcat-filtered.txt"
EC=0; R_C4_01_OUT="$(python3 "$CHK_DIAG" "$D_DIAG_FLT_FAIL" --json)" || EC=$?
assert_eq "$EC" "1" "R-C4-01: chk_diag catches mika-end failed in logcat-filtered even when logcat-raw is non-empty"
assert_contains "$R_C4_01_OUT" "model-failed" "R-C4-01: chk_diag reports model-failed from logcat-filtered"

# R-C4-02: Done JSON 但 logcat 仅有 mika-start 无 mika-end -> 默认严格模式判 FAIL
D_DIAG_NO_END="$TMP_DIR/diag_no_end"
mkdir -p "$D_DIAG_NO_END"
cat > "$D_DIAG_NO_END/latest-diagnostic.json" <<'EOF'
{
  "schema": "miodo.run-summary/1",
  "run": {
    "runId": "r1",
    "engine": "mika",
    "wallMs": 5000,
    "finalState": "Done",
    "turns": [],
    "actions": [],
    "errors": []
  }
}
EOF
printf '11-30 20:00:00.100 I/M0C     (12000): mika-start run=r1\n' > "$D_DIAG_NO_END/logcat-raw.txt"
EC=0; R_C4_02_OUT="$(python3 "$CHK_DIAG" "$D_DIAG_NO_END" --json)" || EC=$?
assert_eq "$EC" "1" "R-C4-02: chk_diag fails in strict mode when mika-start lacks mika-end"
assert_contains "$R_C4_02_OUT" "缺失 mika-end" "R-C4-02: chk_diag reports missing mika-end"

# R-C4-03: 同一条 mika-step 同时存在于 logcat-raw.txt 与带 [MIODO] 前缀的 logcat-filtered.txt -> 不双倍累加
D_DIAG_DEDUP="$TMP_DIR/diag_dedup"
mkdir -p "$D_DIAG_DEDUP"
make_valid_diag "$D_DIAG_DEDUP"
printf '[MIODO] 11-30 20:00:04.300 I/M0C     (12000): mika-step step=1 llmMs=4200\n' > "$D_DIAG_DEDUP/logcat-filtered.txt"
EC=0; R_C4_03_OUT="$(python3 "$CHK_DIAG" "$D_DIAG_DEDUP" --json)" || EC=$?
assert_eq "$EC" "0" "R-C4-03: chk_diag passes with cross-file dedup"
assert_contains "$R_C4_03_OUT" '"logLlmMs": 4200' "R-C4-03: logLlmMs is not double-counted"
assert_contains "$R_C4_03_OUT" '"mikaSteps": 1' "R-C4-03: mikaSteps is not double-counted"

# R-C4-04: finalState == "Done" 但 errorsCount > 0 -> 默认 FAIL (exit 1)，加 --allow-recovered-errors 放行 (exit 0)
D_DIAG_ERR="$TMP_DIR/diag_err"
mkdir -p "$D_DIAG_ERR"
make_valid_diag "$D_DIAG_ERR"
python3 - "$D_DIAG_ERR/latest-diagnostic.json" <<'PY'
import json, sys
p = sys.argv[1]
d = json.load(open(p))
d["run"]["errors"] = ["SSE stalled once"]
json.dump(d, open(p, "w"))
PY
EC=0; R_C4_04_FAIL="$(python3 "$CHK_DIAG" "$D_DIAG_ERR" --json)" || EC=$?
assert_eq "$EC" "1" "R-C4-04a: chk_diag fails when Done run has errorsCount > 0"
assert_contains "$R_C4_04_FAIL" "errorsCount=1" "R-C4-04a: reports errorsCount=1"
EC=0; python3 "$CHK_DIAG" "$D_DIAG_ERR" --allow-recovered-errors >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "0" "R-C4-04b: chk_diag passes with --allow-recovered-errors"

# R-C4-05: 跨午夜时间回拨（同日标注下 23:59:55 -> 00:00:05）补 86400000ms 为 10.0s，绝不盲加 366 天
D_DIAG_MIDNIGHT="$TMP_DIR/diag_midnight"
mkdir -p "$D_DIAG_MIDNIGHT"
cat > "$D_DIAG_MIDNIGHT/logcat-raw.txt" <<'EOF'
11-30 23:59:55.000 I/M0C     (12000): mika-start run=r-mid
11-30 00:00:05.000 I/M0C     (12000): mika-end run=r-mid ending=done rule=none
EOF
EC=0; R_C4_05_OUT="$(python3 "$CHK_DIAG" "$D_DIAG_MIDNIGHT" --allow-missing-diag --json)" || EC=$?
assert_eq "$EC" "0" "R-C4-05: chk_diag handles midnight rollback cleanly without 366-day false timeout"
assert_contains "$R_C4_05_OUT" '"logDurationSec": 10.0' "R-C4-05: logDurationSec equals 10.0s"

# R-C4-06: require_done=True 且日志非空（无 mika-start 也无 mika-end）必须判 FAIL (exit 1)
D_DIAG_NONEMPTY_NOEND="$TMP_DIR/diag_nonempty_noend"
mkdir -p "$D_DIAG_NONEMPTY_NOEND"
make_valid_diag "$D_DIAG_NONEMPTY_NOEND"
printf '11-30 20:00:00.100 I/SurfaceFlinger(  500): frame\n' > "$D_DIAG_NONEMPTY_NOEND/logcat-raw.txt"
EC=0; python3 "$CHK_DIAG" "$D_DIAG_NONEMPTY_NOEND" >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "1" "R-C4-06: chk_diag fails in strict mode when non-empty logcat lacks mika-end"

# logcat-filtered.txt 为空（0 字节），但 logcat-raw.txt 含 FATAL EXCEPTION -> 必须捕获 FAIL
D_LOG_FATAL="$TMP_DIR/log_fatal"
mkdir -p "$D_LOG_FATAL"
: > "$D_LOG_FATAL/logcat-filtered.txt"
cat > "$D_LOG_FATAL/logcat-raw.txt" <<'EOF'
11-30 20:01:00.000 I/SurfaceFlinger(  500): frame
11-30 20:01:01.000 E/AndroidRuntime(12000): FATAL EXCEPTION: main
11-30 20:01:01.001 E/AndroidRuntime(12000): Process: dev.pocketagent.appui.proto, PID: 12000
EOF
EC=0; LOG_FATAL_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_FATAL" --json)" || EC=$?
assert_eq "$EC" "1" "chk_logcat catches FATAL EXCEPTION in logcat-raw even when logcat-filtered is empty"
assert_contains "$LOG_FATAL_OUT" "fatal_exception" "chk_logcat reports fatal_exception rule"

# logcat-filtered.txt 为空且 logcat-raw.txt 干净（含正常 [redacted]）-> 必须 PASS
D_LOG_CLEAN="$TMP_DIR/log_clean"
mkdir -p "$D_LOG_CLEAN"
: > "$D_LOG_CLEAN/logcat-filtered.txt"
cat > "$D_LOG_CLEAN/logcat-raw.txt" <<'EOF'
11-30 20:02:00.000 I/M0C     (12000): Authorization: Bearer [redacted]
11-30 20:02:01.000 I/SurfaceFlinger(  500): clean UI frame
EOF
EC=0; python3 "$CHK_LOGCAT" "$D_LOG_CLEAN" --pairing-code 482910 >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "0" "chk_logcat passes on clean raw log with empty filtered log"

# 配对码与密钥泄露检测且脱敏输出
D_LOG_LEAK="$TMP_DIR/log_leak"
mkdir -p "$D_LOG_LEAK"
cat > "$D_LOG_LEAK/logcat-raw.txt" <<'EOF'
11-30 20:03:00.000 D/VdPairing(12000): code=482910
11-30 20:03:01.000 D/Net(12000): token=sk-live1234567890abcdef
EOF
EC=0; LEAK_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_LEAK" --pairing-code 482910 --json)" || EC=$?
assert_eq "$EC" "1" "chk_logcat fails on pairing code and secret leak"
assert_not_contains "$LEAK_OUT" "482910" "chk_logcat redacts leaked pairing code in output"
assert_not_contains "$LEAK_OUT" "sk-live1234567890abcdef" "chk_logcat redacts leaked secret in output"

# R-C3-01: 密钥与配对码跨越 200 字符截断边界 -> 先全行脱敏再 [:200] 截断，绝不泄漏明文前缀
D_LOG_BOUNDARY="$TMP_DIR/log_boundary"
mkdir -p "$D_LOG_BOUNDARY"
python3 - "$D_LOG_BOUNDARY/logcat-raw.txt" <<'PY'
import sys
p = sys.argv[1]
line1 = ("A" * 156) + "FATAL EXCEPTION Authorization: Bearer SECRET1234567890"
line2 = ("A" * 195) + " 654321 "
with open(p, "w", encoding="utf-8") as f:
    f.write(line1 + "\n" + line2 + "\n")
PY
EC=0; R_C3_01_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_BOUNDARY" --pairing-code 654321 --json)" || EC=$?
assert_eq "$EC" "1" "R-C3-01: chk_logcat catches boundary secret and pairing code"
assert_contains "$R_C3_01_OUT" "bearer_token" "R-C3-01: chk_logcat detects bearer_token across 200-char boundary"
assert_not_contains "$R_C3_01_OUT" "Bearer SECRET" "R-C3-01: no unredacted Bearer SECRET prefix leaks"
assert_not_contains "$R_C3_01_OUT" "SECRET123" "R-C3-01: no unredacted SECRET123 leaks"
assert_not_contains "$R_C3_01_OUT" "654321" "R-C3-01: no pairing code 654321 leaks"
assert_not_contains "$R_C3_01_OUT" "6543" "R-C3-01: no partial pairing code 6543 leaks at 200-char boundary"
assert_contains "$R_C3_01_OUT" "[REDACTED_SECRET]" "R-C3-01: excerpt contains [REDACTED_SECRET]"

# R-C3-02: Base64 / URL-safe Bearer token (含 + / =) 必须命中 bearer_token 且完整脱敏
D_LOG_B64="$TMP_DIR/log_b64"
mkdir -p "$D_LOG_B64"
printf '11-30 20:04:00.000 D/Net(12000): Authorization: Bearer abc+def/ghi=1234\n' > "$D_LOG_B64/logcat-raw.txt"
EC=0; R_C3_02_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_B64" --json)" || EC=$?
assert_eq "$EC" "1" "R-C3-02: chk_logcat detects Base64 Bearer token"
assert_contains "$R_C3_02_OUT" "bearer_token" "R-C3-02: rule is bearer_token"
assert_not_contains "$R_C3_02_OUT" "abc+def/ghi=1234" "R-C3-02: Base64 Bearer token is redacted"

# R-C3-03: Fatal signal 6 (SIGABRT) 必须命中 ZERO_TOLERANCE_RULES -> sigabrt
D_LOG_ABRT="$TMP_DIR/log_abrt"
mkdir -p "$D_LOG_ABRT"
printf '11-30 20:04:01.000 F/libc    (12000): Fatal signal 6 (SIGABRT), code -1\n' > "$D_LOG_ABRT/logcat-raw.txt"
EC=0; R_C3_03_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_ABRT" --json)" || EC=$?
assert_eq "$EC" "1" "R-C3-03: chk_logcat detects Fatal signal 6 (SIGABRT)"
assert_contains "$R_C3_03_OUT" "sigabrt" "R-C3-03: rule is sigabrt"

# R-C3-04: 未显式传 --pairing-code 时默认拦截 pairingCode / pair_code / 配对码 + 6位数字，及 4 字符 Base64 Bearer token
D_LOG_DEF_PAIR="$TMP_DIR/log_def_pair"
mkdir -p "$D_LOG_DEF_PAIR"
cat > "$D_LOG_DEF_PAIR/logcat-raw.txt" <<'EOF'
11-30 20:05:00.000 D/VdPairing(12000): pairingCode=739201
11-30 20:05:01.000 D/VdPairing(12000): 配对码: 840312
11-30 20:05:02.000 D/Net(12000): Authorization: Bearer ab+c
EOF
EC=0; R_C3_04_OUT="$(python3 "$CHK_LOGCAT" "$D_LOG_DEF_PAIR" --json)" || EC=$?
assert_eq "$EC" "1" "R-C3-04: chk_logcat catches default pairingCode keyword and 4-char Bearer token"
assert_contains "$R_C3_04_OUT" "pairing_code_kw" "R-C3-04: detects pairing_code_kw without --pairing-code"
assert_contains "$R_C3_04_OUT" "bearer_token" "R-C3-04: detects 4-char Base64 bearer_token"
assert_not_contains "$R_C3_04_OUT" "739201" "R-C3-04: default pairingCode 739201 is redacted"
assert_not_contains "$R_C3_04_OUT" "840312" "R-C3-04: default Chinese pairing code 840312 is redacted"
assert_not_contains "$R_C3_04_OUT" "ab+c" "R-C3-04: 4-char Bearer token ab+c is redacted"

echo "=== [6/6] e2e-report.py & --check-only 完整四态验证 ==="
make_scene_artifacts() {
  local base="$1" sid="$2"
  local sd="$base/$sid"
  mkdir -p "$sd"
  make_valid_a11y "$sd"
  make_valid_gfx "$sd"
  make_valid_diag "$sd"
  : > "$sd/logcat-filtered.txt"
  printf '11-30 20:00:00.100 I/M0C     (12000): mika-start run=r1\n11-30 20:00:10.100 I/M0C     (12000): mika-end run=r1 ending=done rule=none\n' > "$sd/logcat-raw.txt"
  printf 'fake-jpeg-contact-sheet' > "$sd/contact-sheet.jpg"
  cat > "$sd/report.json" <<EOF
{"case": "$sid", "serial": "10AF3N0RRS003MT", "package": "dev.pocketagent.appui.proto", "endedLine": "mika-end run=r1 ending=done"}
EOF
}

RUN_ALL_PASS="$TMP_DIR/run_pass"
for sid in S1-install-selfheal S2-ui-visual-120hz S3-readonly-task-speed S4-vd-capsule-takeover S5-voice-safety-check S6-hotstart-deeplink; do
  make_scene_artifacts "$RUN_ALL_PASS" "$sid"
done
printf 'Performing Streamed Install\nSuccess\n' > "$RUN_ALL_PASS/S1-install-selfheal/install.log"

EC=0; CHK_ONLY_OUT="$(bash "$SUITE_SH" --check-only "$RUN_ALL_PASS" 2>&1)" || EC=$?
assert_eq "$EC" "0" "full synthetic S1-S6 run yields PASS (exit 0)"
assert_contains "$CHK_ONLY_OUT" "[e2e-report] PASS:" "summary reports PASS"
[ -s "$RUN_ALL_PASS/summary.json" ] || { echo "FAIL: summary.json missing" >&2; exit 1; }
[ -s "$RUN_ALL_PASS/summary.md" ] || { echo "FAIL: summary.md missing" >&2; exit 1; }
PASS_COUNT=$((PASS_COUNT + 2))

# 缺少 contact-sheet.jpg -> 必须判 UNVERIFIED (exit 4)
RUN_NO_CS="$TMP_DIR/run_no_cs"
make_scene_artifacts "$RUN_NO_CS" "S2-ui-visual-120hz"
rm -f "$RUN_NO_CS/S2-ui-visual-120hz/contact-sheet.jpg"
EC=0; python3 "$REPORT_PY" --run-dir "$RUN_NO_CS" --scenes S2 >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "4" "missing contact-sheet.jpg produces UNVERIFIED (exit 4)"

# gfxinfo 掉帧超标 -> 必须判 FAIL (exit 2)
RUN_JANK_FAIL="$TMP_DIR/run_jank_fail"
make_scene_artifacts "$RUN_JANK_FAIL" "S2-ui-visual-120hz"
printf 'Total frames rendered: 500\nJanky frames: 10 (2.00%%)\n95th percentile: 11ms\n' > "$RUN_JANK_FAIL/S2-ui-visual-120hz/gfxinfo.txt"
EC=0; python3 "$REPORT_PY" --run-dir "$RUN_JANK_FAIL" --scenes S2 >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "2" "janky gfxinfo produces FAIL (exit 2)"

# 锁屏阻断 -> 必须判 BLOCKED (exit 3)
RUN_BLOCKED="$TMP_DIR/run_blocked"
make_scene_artifacts "$RUN_BLOCKED" "S1-install-selfheal"
printf '{"sceneId":"S1-install-selfheal","runnerExit":4,"blocked":true,"blockedReason":"锁屏"}\n' > "$RUN_BLOCKED/S1-install-selfheal/runner-meta.json"
EC=0; python3 "$REPORT_PY" --run-dir "$RUN_BLOCKED" --scenes S1 >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "3" "runnerExit=4 produces BLOCKED (exit 3)"

# R-C1-01: 缺少 run-meta.json 且未传 --scenes，仅跑出 S1 PASS 子目录 -> 必须评估全量 6 场景并判 UNVERIFIED (exit 4)
RUN_PARTIAL_NOMETA="$TMP_DIR/run_partial_nometa"
make_scene_artifacts "$RUN_PARTIAL_NOMETA" "S1-install-selfheal"
EC=0; R_C1_01_OUT="$(python3 "$REPORT_PY" --run-dir "$RUN_PARTIAL_NOMETA" 2>&1)" || EC=$?
assert_eq "$EC" "4" "R-C1-01: partial run without run-meta.json yields UNVERIFIED (exit 4), not PASS"
assert_contains "$R_C1_01_OUT" "UNVERIFIED:" "R-C1-01: verdict state is UNVERIFIED"
R_C1_01_JSON="$(cat "$RUN_PARTIAL_NOMETA/summary.json")"
assert_contains "$R_C1_01_JSON" '"total": 6' "R-C1-01: evaluates all 6 scenarios"
assert_contains "$R_C1_01_JSON" '"UNVERIFIED": 5' "R-C1-01: marks 5 missing scenarios as UNVERIFIED"

# R-C1-02: 存在 run-blocked.json 且已有部分 S1 PASS 场景目录 -> 无 FAIL 时必须判 BLOCKED (exit 3)；若有 FAIL 则判 FAIL (exit 2)
RUN_BLOCKED_PARTIAL="$TMP_DIR/run_blocked_partial"
make_scene_artifacts "$RUN_BLOCKED_PARTIAL" "S1-install-selfheal"
printf '{"blocked": true, "reason": "设备离线"}\n' > "$RUN_BLOCKED_PARTIAL/run-blocked.json"
EC=0; R_C1_02A_OUT="$(python3 "$REPORT_PY" --run-dir "$RUN_BLOCKED_PARTIAL" --scenes S1 2>&1)" || EC=$?
assert_eq "$EC" "3" "R-C1-02a: run-blocked.json + passing S1 yields BLOCKED (exit 3), not PASS"
assert_contains "$R_C1_02A_OUT" "BLOCKED:" "R-C1-02a: verdict state is BLOCKED"

RUN_BLOCKED_WITH_FAIL="$TMP_DIR/run_blocked_with_fail"
make_scene_artifacts "$RUN_BLOCKED_WITH_FAIL" "S1-install-selfheal"
printf '{"blocked": true, "reason": "设备离线"}\n' > "$RUN_BLOCKED_WITH_FAIL/run-blocked.json"
printf '11-30 20:01:01.000 E/AndroidRuntime(12000): FATAL EXCEPTION: main\n' >> "$RUN_BLOCKED_WITH_FAIL/S1-install-selfheal/logcat-raw.txt"
EC=0; python3 "$REPORT_PY" --run-dir "$RUN_BLOCKED_WITH_FAIL" --scenes S1 >/dev/null 2>&1 || EC=$?
assert_eq "$EC" "2" "R-C1-02b: run-blocked.json + FAIL S1 yields FAIL (exit 2)"

# R-C10-01: activate-stage-b.sh 只读状态、M5 合并兼容与多模块按里程碑 dry-run 回归
ACTIVATE_SH="$SCRIPT_DIR/../activate-stage-b.sh"
if [ -f "$ACTIVATE_SH" ]; then
  EC=0; ACT_STATUS_OUT="$(bash "$ACTIVATE_SH" --status 2>&1)" || EC=$?
  assert_eq "$EC" "0" "R-C10-01a: activate-stage-b.sh --status exits 0"
  assert_contains "$ACT_STATUS_OUT" "pending_found=9, activated=0, isolated=9, not_created_yet=0" "R-C10-01a: status matches 9 canonical templates"

  EC=0; ACT_M5_OUT="$(bash "$ACTIVATE_SH" --milestone M5 2>&1)" || EC=$?
  assert_eq "$EC" "0" "R-C10-01b: activate-stage-b.sh --milestone M5 exits 0"
  assert_contains "$ACT_M5_OUT" "[INFO]" "R-C10-01b: --milestone M5 prints [INFO] merge notice"

  EC=0; ACT_M5_DRY_OUT="$(bash "$ACTIVATE_SH" --milestone M5 --dry-run 2>&1)" || EC=$?
  assert_eq "$EC" "0" "R-C10-01c: activate-stage-b.sh --milestone M5 --dry-run exits 0"
  assert_contains "$ACT_M5_DRY_OUT" "[INFO]" "R-C10-01c: --milestone M5 --dry-run prints [INFO] merge notice"

  EC=0; ACT_M2_DRY_OUT="$(bash "$ACTIVATE_SH" --milestone M2 --dry-run 2>&1)" || EC=$?
  assert_eq "$EC" "0" "R-C10-01d: activate-stage-b.sh --milestone M2 --dry-run exits 0"
  assert_contains "$ACT_M2_DRY_OUT" "M2DeviceAndCapsuleE2eTest" "R-C10-01d: --milestone M2 includes M2DeviceAndCapsuleE2eTest"
  assert_contains "$ACT_M2_DRY_OUT" "M2PortScannerE2eTest" "R-C10-01d: --milestone M2 includes M2PortScannerE2eTest"
  assert_contains "$ACT_M2_DRY_OUT" "预计激活文件数: 2" "R-C10-01d: --milestone M2 activates 2 files"

  EC=0; ACT_ALL_DRY_OUT="$(bash "$ACTIVATE_SH" --all --dry-run 2>&1)" || EC=$?
  assert_eq "$EC" "0" "R-C10-01e: activate-stage-b.sh --all --dry-run exits 0"
  assert_contains "$ACT_ALL_DRY_OUT" "预计激活文件数: 9" "R-C10-01e: --all --dry-run activates 9 files"
fi

# __pycache__ 洁净断言：确认脚本执行未在 device/ 下生成任何 __pycache__ 目录
PYCACHE_LEFTOVER="$(find "$SCRIPT_DIR" -name '__pycache__' 2>/dev/null || true)"
assert_eq "$PYCACHE_LEFTOVER" "" "__pycache__ clean: zero __pycache__ directories under device/"

echo "PASS: test-suite-offline.sh (所有 $PASS_COUNT 项断言全部通过)"
