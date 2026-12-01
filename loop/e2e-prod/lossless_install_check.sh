#!/usr/bin/env bash
# lossless_install_check.sh — Three-phase lossless `adb install -r` verification (zero data wipe, M0cService rebind).
#
# Usage:
#   lossless_install_check.sh --serial <id> --apk <path> [--pkg <pkg>] [--out-dir <dir>] [--json-out <file>] [--fast-test]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ADB_BIN="${ADB_BIN:-adb}"
PKG="dev.pocketagent.appui.proto"
ACT="dev.pocketagent.appui.MainActivity"
SERIAL=""
APK=""
OUT_DIR=""
JSON_OUT=""
SKIP_SLEEP=0

while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="${2:-}"; shift 2 ;;
    --apk) APK="${2:-}"; shift 2 ;;
    --pkg) PKG="${2:-}"; shift 2 ;;
    --out-dir) OUT_DIR="${2:-}"; shift 2 ;;
    --json-out) JSON_OUT="${2:-}"; shift 2 ;;
    --fast-test) SKIP_SLEEP=1; shift ;;
    -h|--help)
      sed -n '2,5p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

[ -n "$SERIAL" ] || { echo "Missing --serial" >&2; exit 2; }
[ -n "$APK" ] || { echo "Missing --apk" >&2; exit 2; }
[ -f "$APK" ] || { echo "APK not found: $APK" >&2; exit 2; }

STAMP="$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)"
OUT_DIR="${OUT_DIR:-$REPO_ROOT/loop/evidence/vivo-prod/${STAMP}-lossless-install}"
mkdir -p "$OUT_DIR"
JSON_OUT="${JSON_OUT:-$OUT_DIR/lossless-install.json}"
A11Y_SVC="$PKG/dev.pocketagent.m0c.M0cService"

adb_exec() {
  "$ADB_BIN" -s "$SERIAL" "$@"
}

pause_sec() {
  if [ "$SKIP_SLEEP" = "1" ]; then return 0; fi
  sleep "$1"
}

STATE="$(adb_exec get-state 2>/dev/null | tr -d '\r' || true)"
[ "$STATE" = "device" ] || { echo "Device $SERIAL not ready (state=$STATE)" >&2; exit 3; }

# Phase 1: Pre-install read-only snapshot
PRE_PM_PATH="$(adb_exec shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1 || true)"
PRE_DUMP_FILE="$OUT_DIR/pre-package-dump.txt"
adb_exec shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' > "$PRE_DUMP_FILE" || true
PRE_VNAME="$(sed -n 's/^ *versionName=//p' "$PRE_DUMP_FILE" | head -1 || true)"
PRE_VCODE="$(sed -n 's/^ *versionCode=\([0-9][0-9]*\).*/\1/p' "$PRE_DUMP_FILE" | head -1 || true)"
PRE_A11Y="$(adb_exec shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
PRE_FILES_LIST="$OUT_DIR/pre-files.txt"
PRE_FILES_ERR="$OUT_DIR/pre-files.err"
set +e
adb_exec shell "if [ -d /sdcard/Android/data/$PKG/files ]; then find /sdcard/Android/data/$PKG/files -type f; fi" > "$PRE_FILES_LIST.raw" 2> "$PRE_FILES_ERR"
PRE_FIND_RC=$?
set -e
tr -d '\r' < "$PRE_FILES_LIST.raw" | sort > "$PRE_FILES_LIST"

# Clear logcat BEFORE Phase 2 so only crashes during this install/launch are evaluated
adb_exec logcat -c >/dev/null 2>&1 || true

# Phase 2: Lossless `adb install -r` + accessibility rebind
INSTALL_LOG="$OUT_DIR/install.log"
set +e
adb_exec install -r "$APK" > "$INSTALL_LOG" 2>&1
INSTALL_RC=$?
set -e
pause_sec 2

REBIND_OK=0
if [ "$INSTALL_RC" -eq 0 ] && grep -q "Success" "$INSTALL_LOG"; then
  current="$(adb_exec shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  if [ "$current" = "null" ] || [ -z "$current" ]; then
    merged="$A11Y_SVC"
  else
    rest="$(printf '%s' "$current" | tr ':' '\n' | grep -vx "$A11Y_SVC" | paste -sd: - || true)"
    merged="${rest:+${rest}:}${A11Y_SVC}"
  fi
  adb_exec shell settings put secure enabled_accessibility_services "''" >/dev/null 2>&1 || true
  pause_sec 0.5
  for _attempt in 1 2 3; do
    adb_exec shell settings put secure enabled_accessibility_services "'$merged'" >/dev/null 2>&1 || true
    adb_exec shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
    pause_sec 1
    got="$(adb_exec shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
    enabled="$(adb_exec shell settings get secure accessibility_enabled 2>/dev/null | tr -d '\r' || true)"
    if printf '%s' ":$got:" | grep -q ":$A11Y_SVC:" && [ "$enabled" = "1" ]; then
      REBIND_OK=1
      break
    fi
  done
fi

# Phase 3: Post-install verify (signature, package, preserved files, launch & crash check)
adb_exec shell "am start -n $PKG/$ACT --ez skipWelcome true" >/dev/null 2>&1 || true
pause_sec 3

POST_PM_PATH="$(adb_exec shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1 || true)"
POST_DUMP_FILE="$OUT_DIR/post-package-dump.txt"
adb_exec shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' > "$POST_DUMP_FILE" || true
POST_VNAME="$(sed -n 's/^ *versionName=//p' "$POST_DUMP_FILE" | head -1 || true)"
POST_VCODE="$(sed -n 's/^ *versionCode=\([0-9][0-9]*\).*/\1/p' "$POST_DUMP_FILE" | head -1 || true)"
POST_FILES_LIST="$OUT_DIR/post-files.txt"
POST_FILES_ERR="$OUT_DIR/post-files.err"
set +e
adb_exec shell "if [ -d /sdcard/Android/data/$PKG/files ]; then find /sdcard/Android/data/$PKG/files -type f; fi" > "$POST_FILES_LIST.raw" 2> "$POST_FILES_ERR"
POST_FIND_RC=$?
set -e
tr -d '\r' < "$POST_FILES_LIST.raw" | sort > "$POST_FILES_LIST"
A11Y_DUMP="$OUT_DIR/accessibility-dump.txt"
adb_exec shell dumpsys accessibility > "$A11Y_DUMP" 2>&1 || true
LOGCAT_POST="$OUT_DIR/post-install-logcat.txt"
adb_exec logcat -d -v time > "$LOGCAT_POST" 2>&1 || true

python3 - "$JSON_OUT" "$SERIAL" "$PKG" "$APK" "$INSTALL_RC" "$INSTALL_LOG" \
  "$PRE_PM_PATH" "$PRE_VNAME" "$PRE_VCODE" "$PRE_DUMP_FILE" "$PRE_FILES_LIST" "$PRE_FILES_ERR" "$PRE_FIND_RC" \
  "$POST_PM_PATH" "$POST_VNAME" "$POST_VCODE" "$POST_DUMP_FILE" "$POST_FILES_LIST" "$POST_FILES_ERR" "$POST_FIND_RC" \
  "$REBIND_OK" "$A11Y_DUMP" "$LOGCAT_POST" <<'PY'
import json, re, sys
(
    json_out, serial, pkg, apk, install_rc_s, install_log_p,
    pre_pm, pre_vn, pre_vc, pre_dump_p, pre_files_p, pre_err_p, pre_find_rc_s,
    post_pm, post_vn, post_vc, post_dump_p, post_files_p, post_err_p, post_find_rc_s,
    rebind_ok_s, a11y_dump_p, logcat_p
) = sys.argv[1:24]

def extract_sig(dump_text: str) -> str:
    m = re.search(r"^\s*signatures=(\[[^\]]+\]|.+)$", dump_text, re.MULTILINE)
    if m and m.group(1).strip() not in {"[]", "null", ""}:
        return m.group(1).strip()
    m = re.search(
        r"(?:signingDetails|SigningInfo|pastSigningCertificates)[\s\S]{0,600}?"
        r"(?:sha256[:=]\s*([0-9a-fA-F:]{8,})|signatures=(\[[^\]]+\]))",
        dump_text,
        re.IGNORECASE,
    )
    if m:
        return (m.group(1) or m.group(2) or "").strip()
    m = re.search(r"SigningCertificate[^\n]*?([0-9a-fA-F:]{8,})", dump_text)
    if m:
        return m.group(1).strip()
    return ""

def _extract_brace_block(text: str, key: str) -> str:
    parts: list[str] = []
    for m in re.finditer(rf"{re.escape(key)}[ \t]*", text):
        idx = m.end()
        if idx < len(text) and text[idx] == "{":
            depth = 0
            i = idx
            n = len(text)
            while i < n:
                ch = text[i]
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                    if depth == 0:
                        break
                i += 1
            inner = text[idx + 1 : i] if depth == 0 else text[idx + 1 :]
        else:
            line_end = text.find("\n", idx)
            inner = text[idx : len(text) if line_end == -1 else line_end]
        inner = inner.strip()
        if inner:
            parts.append(inner)
    return " ".join(parts)

def _extract_service_entries(bound_str: str) -> list[str]:
    entries: list[str] = []
    pos = 0
    marker = "Service["
    n = len(bound_str)
    while True:
        idx = bound_str.find(marker, pos)
        if idx == -1:
            break
        depth = 0
        i = idx + len("Service")
        start = i + 1
        while i < n:
            ch = bound_str[i]
            if ch == "[":
                depth += 1
            elif ch == "]":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        entries.append(bound_str[start:i] if depth == 0 else bound_str[start:])
        pos = i + 1
    return entries

def check_a11y_bound(a11y_text: str, pkg_name: str) -> tuple[bool, list[str]]:
    reasons: list[str] = []
    if not a11y_text.strip():
        return False, ["accessibility-dump.txt is empty"]
    bound_str = _extract_brace_block(a11y_text, "Bound services:")
    enabled_str = _extract_brace_block(a11y_text, "Enabled services:")
    crashed_str = _extract_brace_block(a11y_text, "Crashed services:")

    crashed_hit = ("M0cService" in crashed_str) or (pkg_name in crashed_str)
    if crashed_hit:
        reasons.append("M0cService listed in Crashed services")

    bound_nonempty = bool(bound_str) and bound_str.lower() not in {"none", "null", "{}"}
    direct_bound = ("M0cService" in bound_str) or (pkg_name in bound_str)
    enabled_has_target = ("M0cService" in enabled_str) or (pkg_name in enabled_str)

    anon_label_bound = False
    if not direct_bound and bound_nonempty and enabled_has_target and not crashed_hit:
        for svc in _extract_service_entries(bound_str):
            if "M0cService" in svc or pkg_name in svc:
                direct_bound = True
                break
            has_foreign_pkg = bool(re.search(r"(?:[A-Za-z_][A-Za-z0-9_]*\.[A-Za-z_][A-Za-z0-9_.]*|/)", svc))
            if has_foreign_pkg:
                continue
            m_lbl = re.search(r"\blabel=([^,\]]+)", svc)
            if m_lbl:
                lbl = m_lbl.group(1).strip()
                if lbl in {"Miodo", "喵办", "M0cService", pkg_name}:
                    anon_label_bound = True
                    break
            else:
                anon_label_bound = True
                break

    if not (bound_nonempty and (direct_bound or anon_label_bound)):
        reasons.append("M0cService not actively bound in Bound services")
    return len(reasons) == 0, reasons

def find_ok(rc_s: str, files_list: list[str], err_txt: str) -> tuple[bool, list[str]]:
    rc = int(rc_s)
    joined_err = (err_txt + "\n" + "\n".join(files_list)).lower()
    if rc != 0 or "permission denied" in joined_err or "operation not permitted" in joined_err or "find:" in joined_err:
        return False, []
    return True, files_list

install_rc = int(install_rc_s)
install_log = open(install_log_p, encoding="utf-8", errors="ignore").read()
pre_dump = open(pre_dump_p, encoding="utf-8", errors="ignore").read()
post_dump = open(post_dump_p, encoding="utf-8", errors="ignore").read()
pre_sig = extract_sig(pre_dump)
post_sig = extract_sig(post_dump)

raw_pre = [l.strip() for l in open(pre_files_p, encoding="utf-8", errors="ignore") if l.strip()]
raw_post = [l.strip() for l in open(post_files_p, encoding="utf-8", errors="ignore") if l.strip()]
pre_err = open(pre_err_p, encoding="utf-8", errors="ignore").read()
post_err = open(post_err_p, encoding="utf-8", errors="ignore").read()
pre_find_ok, pre_files = find_ok(pre_find_rc_s, raw_pre, pre_err)
post_find_ok, post_files = find_ok(post_find_rc_s, raw_post, post_err)
missing_files = sorted(set(pre_files) - set(post_files)) if (pre_find_ok and post_find_ok) else []

a11y_dump = open(a11y_dump_p, encoding="utf-8", errors="ignore").read()
logcat_txt = open(logcat_p, encoding="utf-8", errors="ignore").read()

# Since logcat -c was executed before install, capture crashes for this package or new FATAL EXCEPTION
log_lines = logcat_txt.splitlines()
fatal_hits = []
for i, line in enumerate(log_lines):
    if pkg in line and ("AndroidRuntime" in line or "FATAL EXCEPTION" in line):
        fatal_hits.append(line)
    elif "FATAL EXCEPTION" in line:
        ctx = "\n".join(log_lines[i : i + 4])
        if "Process:" not in ctx or pkg in ctx:
            fatal_hits.append(line)

m0c_bound, a11y_reasons = check_a11y_bound(a11y_dump, pkg)

violations = []
unverified = []

if install_rc != 0 or "Success" not in install_log:
    violations.append(f"adb install -r failed (rc={install_rc})")
if not post_pm:
    violations.append(f"package {pkg} missing after install")
if pre_sig and post_sig and pre_sig != post_sig:
    violations.append(f"signing certificate mismatch: pre={pre_sig} post={post_sig}")
elif pre_pm and (not pre_sig or not post_sig):
    unverified.append("unable to extract pre/post signing certificate from dumpsys package")
if not pre_find_ok or not post_find_ok:
    unverified.append("unable to enumerate /sdcard/Android/data/<pkg>/files (permission or shell error)")
elif missing_files:
    violations.append(f"pre-existing external files lost after install: {missing_files}")
if rebind_ok_s != "1":
    violations.append("accessibility service rebind verification failed")
if not m0c_bound:
    violations.extend(a11y_reasons)
if fatal_hits:
    violations.append(f"FATAL EXCEPTION observed after launch: {fatal_hits[:3]}")

if violations:
    verdict = "FAIL"
    exit_code = 2
elif unverified:
    verdict = "UNVERIFIED"
    exit_code = 4
else:
    verdict = "PASS"
    exit_code = 0

doc = {
    "schema": "miodo.e2e-prod.lossless-install/1",
    "verdict": verdict,
    "pass": verdict == "PASS",
    "serial": serial,
    "package": pkg,
    "apk": apk,
    "pmClearExecutedCount": 0,
    "pre": {
        "pmPath": pre_pm,
        "versionName": pre_vn,
        "versionCode": pre_vc,
        "signature": pre_sig,
        "findOk": pre_find_ok,
        "fileCount": len(pre_files),
    },
    "post": {
        "pmPath": post_pm,
        "versionName": post_vn,
        "versionCode": post_vc,
        "signature": post_sig,
        "findOk": post_find_ok,
        "fileCount": len(post_files),
        "rebindOk": rebind_ok_s == "1",
        "m0cServiceBound": m0c_bound,
    },
    "missingPreFiles": missing_files,
    "fatalHits": fatal_hits,
    "violations": violations,
    "unverifiedReasons": unverified,
}
with open(json_out, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
print(f"lossless_install_check: {doc['verdict']} preFiles={len(pre_files)} postFiles={len(post_files)} rebind={rebind_ok_s == '1'}")
for v in violations + unverified:
    print(f"  - {v}")
sys.exit(exit_code)
PY
