#!/usr/bin/env bash
# vivo-watch.sh — Live filtered logcat watcher and summary tool for vivo device testing.
#
# Usage:
#   loop/tools/vivo-watch.sh <adb-serial> [--out <log-file>]
#   loop/tools/vivo-watch.sh --stdin [--out <log-file>]
#   loop/tools/vivo-watch.sh --summary <saved-log-file>
#
# Live mode streams `adb -s <serial> logcat -v time`, filters to Miodo/Mika tags and key
# Android system lines (ActivityManager freezer / process death, AccessibilityManager unbind),
# prefixes each matching line with a short label, prints to stdout, and saves a copy under
# `loop/evidence/vivo-1129/<HHMMSS>.log` (relative to repo root).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
DEFAULT_OUT_DIR="${VIVO_WATCH_OUT_DIR:-$REPO_ROOT/loop/evidence/vivo-1129}"

usage() {
    cat <<'EOF'
Usage:
  vivo-watch.sh <adb-serial> [--out <log-file>]
  vivo-watch.sh --stdin [--out <log-file>]
  vivo-watch.sh --summary <log-file>

Options:
  <adb-serial>        adb device serial (e.g. from `adb devices`)
  --stdin             read raw `logcat -v time` lines from stdin (useful for testing)
  --out <log-file>    write copy to this path instead of loop/evidence/vivo-1129/<HHMMSS>.log
  --summary <file>    summarize a saved log: counts per label and last ending reason
  -h, --help          show this help
EOF
}

# Shared awk classifier: prints `[LABEL] <line>` for matching lines, drops unrelated noise.
# Works on both raw `logcat -v time` lines and already-labeled lines.
FILTER_AWK='
function classify(line,    tag, msg) {
    # If already labeled by vivo-watch.sh, preserve the label.
    if (match(line, /^\[(AWAKE|CHECK|END|FRAME|OBS|LAUNCH|MUTE|SHELL|SYS|MIODO)\] /)) {
        return substr(line, 2, RLENGTH - 3)
    }

    # Explicit high-priority tags
    if (line ~ /MiodoAwake/) return "AWAKE"
    if (line ~ /MiodoSelfCheck/) return "CHECK"
    if (line ~ /MiodoLaunch|MiodoLink/) return "LAUNCH"

    # Key system lines (ActivityManager freezer / kills, AccessibilityManager unbind/disconnect)
    if (line ~ /ActivityManager/) {
        if (line ~ /[Ff]reez|FROZEN|[Uu]nfreez|Killing |Force stopping|Process .* has died|pocketagent/) {
            return "SYS"
        }
        return ""
    }
    if (line ~ /AccessibilityManager/) {
        if (line ~ /[Uu]nbind|[Dd]isconnect|died|ServiceConnection|pocketagent|M0cService/) {
            return "SYS"
        }
        return ""
    }

    # Only inspect our own app/helper tags below this point
    if (line !~ /(M0C|EngineSession|M0TARGET)/) {
        return ""
    }

    # Ending & failure lines on Mika / engine path
    if (line ~ /(mika-end |engine-ended |run-ended |model-failed |plan-failed |loop failed|staged task failed|task display refused)/) {
        return "END"
    }

    # Frame capture & live stream (LANE-FRAME)
    if (line ~ /(frame-refused|frame-ok|frame-stat-diag|frame-reply-ready|frame-inline-ok|frame-inline-promoted|frame-inline-refused|ERROR frame-|capture display=|live-stream )/) {
        return "FRAME"
    }

    # Observation, planning view, VD escape/linger (LANE-OBS)
    if (line ~ /(vd-observe|planning-view|vd-escape|vd-linger|observation-bracket-held|fg-event|main-capture|main-wait)/) {
        return "OBS"
    }

    # App launch & routing
    if (line ~ /(open_app |target launch |launch-main-display-path|plan-open-target|plan-open-refused)/) {
        return "LAUNCH"
    }

    # Mute channel (VIVO-BUGS H2/C2)
    if (line ~ /(mute outcome=|muted apps still to restore|mute release failed)/) {
        return "MUTE"
    }

    # Shell / transport / helper lifecycle & input
    if (line ~ /(transport-arm|adb-port|shell cleared|svc-interrupt|svc-destroy|gesture-enqueue|double-tap-enqueue|swipe-enqueue|physical-event|debug-send)/) {
        return "SHELL"
    }

    return "MIODO"
}

{
    label = classify($0)
    if (label != "") {
        if ($0 ~ /^\[[A-Z]+\] /) {
            print $0
        } else {
            printf "[%s] %s\n", label, $0
        }
        fflush()
    }
}
'

SUMMARY_AWK='
function strip_label(line) {
    sub(/^\[[A-Z]+\] /, "", line)
    return line
}

function extract_ending(line,    s) {
    s = strip_label(line)
    if (match(s, /mika-end .*/))            return substr(s, RSTART, RLENGTH)
    if (match(s, /run-ended .*/))           return substr(s, RSTART, RLENGTH)
    if (match(s, /engine-ended .*/))        return substr(s, RSTART, RLENGTH)
    if (match(s, /model-failed .*/))        return substr(s, RSTART, RLENGTH)
    if (match(s, /plan-failed .*/))         return substr(s, RSTART, RLENGTH)
    if (match(s, /task display refused.*/)) return substr(s, RSTART, RLENGTH)
    if (match(s, /staged task failed.*/))   return substr(s, RSTART, RLENGTH)
    if (match(s, /loop failed.*/))          return substr(s, RSTART, RLENGTH)
    return s
}

function classify(line) {
    if (match(line, /^\[(AWAKE|CHECK|END|FRAME|OBS|LAUNCH|MUTE|SHELL|SYS|MIODO)\] /)) {
        return substr(line, 2, RLENGTH - 3)
    }
    if (line ~ /MiodoAwake/) return "AWAKE"
    if (line ~ /MiodoSelfCheck/) return "CHECK"
    if (line ~ /MiodoLaunch|MiodoLink/) return "LAUNCH"
    if (line ~ /ActivityManager/) {
        if (line ~ /[Ff]reez|FROZEN|[Uu]nfreez|Killing |Force stopping|Process .* has died|pocketagent/) return "SYS"
        return ""
    }
    if (line ~ /AccessibilityManager/) {
        if (line ~ /[Uu]nbind|[Dd]isconnect|died|ServiceConnection|pocketagent|M0cService/) return "SYS"
        return ""
    }
    if (line !~ /(M0C|EngineSession|M0TARGET)/) return ""
    if (line ~ /(mika-end |engine-ended |run-ended |model-failed |plan-failed |loop failed|staged task failed|task display refused)/) return "END"
    if (line ~ /(frame-refused|frame-ok|frame-stat-diag|frame-reply-ready|frame-inline-ok|frame-inline-promoted|frame-inline-refused|ERROR frame-|capture display=|live-stream )/) return "FRAME"
    if (line ~ /(vd-observe|planning-view|vd-escape|vd-linger|observation-bracket-held|fg-event|main-capture|main-wait)/) return "OBS"
    if (line ~ /(open_app |target launch |launch-main-display-path|plan-open-target|plan-open-refused)/) return "LAUNCH"
    if (line ~ /(mute outcome=|muted apps still to restore|mute release failed)/) return "MUTE"
    if (line ~ /(transport-arm|adb-port|shell cleared|svc-interrupt|svc-destroy|gesture-enqueue|double-tap-enqueue|swipe-enqueue|physical-event|debug-send)/) return "SHELL"
    return "MIODO"
}

BEGIN {
    total = 0
    last_end = ""
    order[1] = "AWAKE"
    order[2] = "CHECK"
    order[3] = "END"
    order[4] = "FRAME"
    order[5] = "OBS"
    order[6] = "LAUNCH"
    order[7] = "MUTE"
    order[8] = "SHELL"
    order[9] = "SYS"
    order[10] = "MIODO"
    n_order = 10
}

{
    label = classify($0)
    if (label == "") next
    counts[label]++
    total++
    if (label == "END") {
        last_end = extract_ending($0)
    }
}

END {
    print "=== vivo-watch summary ==="
    for (i = 1; i <= n_order; i++) {
        k = order[i]
        if (counts[k] + 0 > 0) {
            printf "  %-8s %d\n", "[" k "]", counts[k]
        }
    }
    printf "  %-8s %d\n", "TOTAL", total
    if (last_end != "") {
        printf "Last ending reason: %s\n", last_end
    } else {
        print "Last ending reason: (none)"
    }
}
'

MODE="live"
SERIAL=""
SUMMARY_FILE=""
OUT_FILE=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h|--help)
            usage
            exit 0
            ;;
        --summary)
            MODE="summary"
            if [[ $# -lt 2 ]]; then
                echo "error: --summary requires a log file path" >&2
                exit 2
            fi
            SUMMARY_FILE="$2"
            shift 2
            ;;
        --stdin)
            MODE="stdin"
            shift
            ;;
        --out)
            if [[ $# -lt 2 ]]; then
                echo "error: --out requires a file path" >&2
                exit 2
            fi
            OUT_FILE="$2"
            shift 2
            ;;
        -*)
            echo "error: unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
        *)
            if [[ -z "$SERIAL" ]]; then
                SERIAL="$1"
                shift
            else
                echo "error: unexpected argument: $1" >&2
                usage >&2
                exit 2
            fi
            ;;
    esac
done

if [[ "$MODE" == "summary" ]]; then
    if [[ ! -f "$SUMMARY_FILE" ]]; then
        echo "error: log file not found: $SUMMARY_FILE" >&2
        exit 1
    fi
    awk "$SUMMARY_AWK" "$SUMMARY_FILE"
    exit 0
fi

if [[ "$MODE" == "live" && -z "$SERIAL" ]]; then
    echo "error: adb serial is required (or use --summary <log-file>)" >&2
    usage >&2
    exit 2
fi

if [[ -z "$OUT_FILE" ]]; then
    mkdir -p "$DEFAULT_OUT_DIR"
    OUT_FILE="$DEFAULT_OUT_DIR/$(date +%H%M%S).log"
else
    mkdir -p "$(dirname "$OUT_FILE")"
fi

if [[ "$MODE" == "stdin" ]]; then
    awk "$FILTER_AWK" | tee "$OUT_FILE"
    exit 0
fi

echo "vivo-watch: streaming adb -s $SERIAL logcat -> $OUT_FILE (Ctrl-C to stop)" >&2
adb -s "$SERIAL" logcat -v time | awk "$FILTER_AWK" | tee "$OUT_FILE"
