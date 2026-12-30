#!/usr/bin/env bash
# Run the supplied registration scenarios against the committed checkout.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 7 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
for module in ce3 zio zio2; do
  compile "$module" "$module" "" "$probes/hosts/$module.scala" "$probes"/{Host,PromiseF}.scala
  run "$module" "$module" 4 3g spoonbill.effect.scoped.PromiseFMain | tee "$module.log"
  for expected in 'work done, caller leaves (40 times)' 'work done, caller goes on (40 times)' \
    'the caller gets the failure (40 times)' 'the second caller gets Success(7), a later one gets Success(7), filled 1 times'; do
    if ! grep -Fq "|$expected" "$module.log"; then
      echo "Review $module.log" >&2
      exit 1
    fi
  done
done
