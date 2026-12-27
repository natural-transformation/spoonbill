#!/usr/bin/env bash
# Two prepared classpaths, same counter fixture. See README.md.
set -euo pipefail
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
before=${1:?Supply the baseline classpath label}
after=${2:?Supply the candidate classpath label}
out=${3:?Supply a new result directory}
[[ "$before" != "$after" && -s "$here/target/cp-$before.txt" && -s "$here/target/cp-$after.txt" ]]
mkdir "$out"
unset BENCH_TRANSPORT BENCH_PHASES BENCH_LOGIN BENCH_RECONNECT
export BENCH_WARMUP_BARRIER=1
# The original publisher can overflow the default stack at disconnect.
# Give both builds the same space to finish the 5,000-click session.
export JDK_JAVA_OPTIONS=-Xss8m

compare() {
  local page=$1 rows=$2 users=$3 pair label log
  local order=("$before" "$after")
  for pair in 1 2 3; do
    for label in "${order[@]}"; do
      log="$out/$page-$rows-$users-$pair-$label.json"
      echo "Measuring $log"
      BENCH_PAGE="$page" BENCH_ROWS="$rows" bash "$here/run.sh" "$label" plain "$users" \
        "$((3000 / users))" "$((2000 / users))" > "$log"
      node -e '
        const { result } = JSON.parse(require("node:fs").readFileSync(process.argv[1], "utf8"));
        if (result.samples !== 3000 || result.reconnects || !(result.measuredClicksPerSecond > 0))
          throw new Error("Incomplete measurement");
      ' "$log"
    done
    order=("${order[1]}" "${order[0]}")
  done
}

compare plain 50 1
compare localized 50 1
compare plain 500 1
compare localized 500 1
compare components 256 1
compare components 512 1
compare components 256 4
