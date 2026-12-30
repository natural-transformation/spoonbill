#!/usr/bin/env bash
# The supplemental review fixtures are external to the PR.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 7 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
for module in effect ce3 zio zio2; do
  extra=()
  if [[ $module == zio ]]; then extra+=("$probes/BusyPromise.scala"); fi
  compile "$module" "$module" "" "$probes/hosts/$module.scala" \
    "$probes"/{Host,CloseErrors}.scala "${extra[@]}"
  main=spoonbill.effect.scoped.CloseErrorsMain
  run "$module" "$module" 4 3g "$main" | tee "$module.log"
  run "$module" "$module" 4 3g "$main" 5000 | tee -a "$module.log"
  # The fixture can catch a broken run and still exit successfully.
  expected=2
  if [[ $module == effect ]]; then expected=1; fi
  if grep -Eq '^broken\||DOES NOT END|NOBODY|caller (true|false)' "$module.log" ||
     [[ $(grep -c '5000 times|first log: 5000$' "$module.log") != "$expected" ]]; then
    echo "Review $module.log" >&2
    exit 1
  fi
done
run zio zio 4 3g spoonbill.effect.scoped.BusyPromiseMain | tee busy.log
