#!/usr/bin/env bash
# Optional reproduction using the reviewer's separately supplied fixtures.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 5 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
for module in effect ce3 zio zio2; do
  compile "$module" "$module" "" "$here/ReviewAdapter.scala" "$probes/hosts/$module.scala" \
    "$probes"/{Host,Openings,Foreign,SameError,Accept,Sinks,Waiting,Races,Live,Delivery,Hubs,SharedFailure}.scala
  for probe in OpeningsMain Foreign SameError AcceptMain SinksMain WaitingMain RacesMain LiveMain DeliveryMain HubsMain SharedFailureMain; do
    if [[ $module == effect && $probe == DeliveryMain ]]; then continue; fi
    log="$module-$probe.log"
    run "$module" "$module" 3 2g "spoonbill.effect.scoped.$probe" "$seconds" 1 | tee "$log"
    [[ -s "$log" ]] || exit 1
    if grep -Eq 'WRONG|^broken\||[1-9][0-9]* wrong|NOBODY [1-9]|twice [1-9]|nobody hears of it [1-9]' "$log"; then
      echo "Check $log" >&2
      exit 1
    fi
  done
done
