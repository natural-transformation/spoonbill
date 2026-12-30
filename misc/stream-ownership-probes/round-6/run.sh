#!/usr/bin/env bash
# The supplemental review fixtures are external to the PR.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 6 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
# The original fixture wraps a backend from before observeFailure existed.
# Adapt only the temporary copy, leaving the supplied review intact.
hub="$probes/HubPrograms.scala"
if ! grep -q 'def observeFailure' "$hub"; then
  awk '/def handoff\[A\]/ {
    print "        def observeFailure[A](task: F[A])(record: Throwable => Unit) = native.observeFailure(task)(record)"
  } { print }' "$hub" > "$work/HubPrograms.scala"
  hub="$work/HubPrograms.scala"
fi
ops=scoped,useResource,use,foreach,open,offer,transfer,receipt,hub,queue,using,merge,session
for module in effect ce3 zio zio2; do
  extra=()
  if [[ $module == effect ]]; then extra+=("$probes/Evidence.scala" "$probes/HooksNew.scala"); fi
  compile "$module" "$module" "" "$probes/hosts/$module.scala" \
    "$probes"/{Host,StartStop,Order,LateRegistration,Sockets}.scala "$hub" "${extra[@]}"
  check_case() {
    local main=$1
    shift
    run "$module" "$module" 4 2g "spoonbill.effect.scoped.$main" "$@" | tee -a "$module.log"
  }
  check_case StartStopMain "$seconds" 4 "$ops" stop
  if [[ $module == effect ]]; then
    check_case EvidenceMain
    check_case HooksNew 5
  else
    check_case StartStopMain "$seconds" 4 scoped,use,transfer,hub interrupt
    check_case OrderMain
    check_case LateRegistrationMain bare "$seconds"
    check_case LateRegistrationMain churn "$seconds" 20
  fi
  check_case HubProgramsMain "$seconds" 1
  if [[ ${SOCKETS:-0} == 1 ]]; then
    check_case SocketsMain "$seconds" "$work" 1500
  fi
  if grep -Eq '^broken\||WRONG|[1-9][0-9]* never end|handles left open: [1-9]|[1-9][0-9]* wrong|closed, registered|undone, registered|before it is registered: [1-9]|cancelled value arrives in [1-9]|reads that never end: [1-9]|links left: [1-9]|failure is reported (0|[2-9]|[1-9][0-9]+) times' "$module.log"; then
    echo "Review $module.log" >&2
    exit 1
  fi
done
