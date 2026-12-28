#!/usr/bin/env bash
# Run from the repository root after prepare.sh. See docs/stream-loops-2026-12-28.md.
set -euo pipefail
dir=misc/event-latency
out=${1:?Supply a new result directory}
mkdir "$out"
unset BENCH_TRANSPORT BENCH_PHASES BENCH_LOGIN BENCH_RECONNECT
export BENCH_WARMUP_BARRIER=1
for workload in plain-50-1 plain-50-4 components-256-1; do
  IFS=- read -r page rows users <<< "$workload"
  order=(beforeLoops afterLoops)
  for pair in {1..5}; do
    for variant in "${order[@]}"; do
      file="$out/$workload-$pair-$variant.json"
      BENCH_PAGE="$page" BENCH_ROWS="$rows" bash "$dir/run.sh" "$variant" plain "$users" \
        "$((3000 / users))" "$((2000 / users))" > "$file"
      node -e '
        const {result: r} = JSON.parse(require("node:fs").readFileSync(process.argv[1]));
        if (r.samples !== 3000 || r.reconnects || !(r.measuredClicksPerSecond > 0))
          throw new Error("Incomplete measurement");
        console.log(process.argv[1], r.measuredClicksPerSecond, r.patchMs.p99)
      ' "$file"
    done
    order=("${order[1]}" "${order[0]}")
  done
done
