#!/usr/bin/env bash
# Motion audit (feel skill, Compose port): every motion is a spring; durations, easing curves, keyframes and timers
# that move things fail, unless the line says why it is a clock: "// ambient" (a loop nobody touched) or "// clock"
# (a lifetime, a poll, a delay that is not motion). Usage: loop/tools/motion-audit.sh [dir]
set -euo pipefail
dir="${1:-appui/src/main/java}"
pattern='tween\(|keyframes *\{|CubicBezierEasing\(|durationMillis|DecelerateInterpolator|setDuration\(|duration *= *[0-9]|withFrameNanos|delay\('
hits=$(grep -rnE "$pattern" "$dir" --include='*.kt' | grep -vE '// (ambient|clock)' | grep -vE '^[^:]+:[0-9]+: *(\*|//|/\*)' || true)
if [ -n "$hits" ]; then
  echo "motion-audit: failed — hand-picked timing without a reason:"; echo "$hits"; exit 1
fi
echo "motion-audit: passed"
