set -u
# 30 runs per test class under CI-like conditions: 2 workers, CPU saturated.
cd /Users/cc/orca/workspaces/pocket-agent/f8-files
export ANDROID_HOME=/Users/cc/Library/Android/sdk
EV=loop/evidence/CI-DEFLAKE-2/loop
mkdir -p "$EV"

burners=""
for i in 1 2 3 4 5 6 7 8; do (while :; do :; done) & burners="$burners $!"; done
trap 'kill $burners 2>/dev/null' EXIT

run30 () {
  local label="$1" module="$2" filter="$3"
  local pass=0 fail=0
  for i in $(seq 1 30); do
    timeout 900 ./gradlew "$module" --tests "$filter" -Pmiodo.unseeded --offline --rerun \
      --max-workers=2 -Dorg.gradle.workers.max=2 > "$EV/$label-$i.log" 2>&1
    if [ $? -eq 0 ]; then pass=$((pass+1)); else fail=$((fail+1)); echo "  $label run $i FAIL"; fi
  done
  echo "$label PASS=$pass FAIL=$fail"
}

run30 planapp :appui:testDebugUnitTest '*PlanAppPinningTest*'
run30 queue   :appui:testDebugUnitTest '*QueueConversationScopeTest*'
run30 downloader :voice:testDebugUnitTest '*ModelDownloaderTest*'

echo "load=$(uptime)"
