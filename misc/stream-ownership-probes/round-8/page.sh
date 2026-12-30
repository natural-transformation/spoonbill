#!/usr/bin/env bash
# BUSY=1 adds native load measurements. MIGRATION=1 checks the proposed budget.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
failed=0
for module in effect ce3 zio zio2; do
  compile "$module" "$module" "" "$here/Turns.scala" "$here/BusyPage.scala" "$here/turns/$module.scala"

  # Turns subtracts the empty effect. Each batch waiting at the start of
  # a drain costs one round. Allow cooperative yields in the longer loop.
  limit=19
  yields=4
  if [[ ${MIGRATION:-0} == 1 ]]; then limit=9; fi
  if [[ $module == effect ]]; then limit=2; yields=0; fi
  if ! run "$module" "$module" 2 2g spoonbill.effect.scoped.TheTurns "$limit" "$((limit + yields))" |
      tee "$module-turns.log"; then
    failed=1
  fi
done

if [[ ${BUSY:-0} == 1 ]]; then
  for module in ce3 zio zio2; do
    run "$module" "$module" 4 2g spoonbill.effect.scoped.TheBusyPage | tee "$module-busy.log"
  done
fi
exit "$failed"
