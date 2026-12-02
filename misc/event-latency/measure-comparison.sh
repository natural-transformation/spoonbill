#!/usr/bin/env bash
# Run from a prepared checkout inside its Nix shell. Every sample gets a fresh database.
set -euo pipefail
out=${1:?Supply an empty result directory}
suite=${2:-all}
[[ "$suite" == all || "$suite" == shared ]] || exit 2
mkdir "$out"
run() {
  local sample=$1
  shift
  echo "Measuring $sample"
  bash scripts/with-test-postgres.sh env PG_DELAY_MS=0.25 "$@" > "$out/$sample.log"
}
git rev-parse HEAD > "$out/revision"
if [[ "$suite" == all ]]; then
  for trial in 1 2 3; do
    run "exclusive-serial-$trial" BENCH_MAINTENANCE_MS=600000 bash misc/event-latency/run.sh local jdbc 8 60 10 200
    run "exclusive-concurrent-$trial" BENCH_MAINTENANCE_MS=600000 BENCH_CAP=8 bash misc/event-latency/run.sh local jdbc-concurrent 16 60 10 200
  done
fi
export SPOONBILL_BENCH_SQL_PROFILE=1
for setting in legacy:0 held:0 held:8; do
  run "shared-${setting%:*}-${setting#*:}" "BENCH_SHARED_HOST=${setting%:*}" "BENCH_SHARED_CAP=${setting#*:}" \
    bash misc/event-latency/run.sh local jdbc-shared 1 100 30
done
