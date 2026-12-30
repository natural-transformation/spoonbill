#!/usr/bin/env bash
# Use the supplemental review sources with the committed adapters.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 8 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce2 ce3 monix zio zio2
echo "Reviewing $base"
for module in effect ce2 ce3 monix zio zio2; do
  sources=("$probes"/{Rules,Throws,Deadline,runs/Runs}.scala "$probes/runs/$module.scala")
  if [[ $module == zio || $module == zio2 ]]; then
    sources+=("$probes/BusyPromiseF.scala" "$probes/busy/$module.scala")
  fi
  compile "$module" "$module" "" "${sources[@]}"
  # The legacy runtimes report losing late failures on stderr. Keep these
  # diagnostics separate from the observed outcome and registration order.
  check() {
    local main=$1
    shift
    run "$module" "$module" 4 2g "spoonbill.effect.scoped.$main" "$@" \
      2>> "$module.err" | tee -a "$module.log"
  }
  check ThrowsMain
  check RulesMain table random "$seconds"
  if [[ $module != effect ]]; then
    check DeadlineMain
    [[ $(grep -c 'random .* rounds, 0 wrong' "$module.log") == 2 ]]
    grep -Fq 'another caller gets 7, a later one gets 7, filled 1 times (40)' "$module.log"
  fi
  grep -Fq 'with recover it gets 5; 40 of 40 more end; after that the runtime still works' "$module.log"
  if grep -Eq '^broken\||waits forever|IT STAYS|[1-9][0-9]* wrong|\(the check\)|\(never\)' "$module.log"; then
    echo "Review $module.log" >&2
    exit 1
  fi
done
if [[ ${BUSY:-0} == 1 ]]; then
  for module in zio zio2; do
    run "$module" "$module" 4 2g spoonbill.effect.scoped.BusyPromiseFMain | tee "$module-busy.log"
    [[ $(grep -c 'busy fibers|.*|median ' "$module-busy.log") == 6 ]]
  done
fi
