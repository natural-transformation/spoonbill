#!/usr/bin/env bash
# Pass the external round 8 review directory. BUSY=1 adds the native load
# measurements. MIGRATION=1 checks a proposed tighter native round budget.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
probes=$(cd "${1:?Pass the directory of the round 8 review}/probes" && pwd -P)
source "$here/../common.sh"
base=$(git -C "$repo" rev-parse HEAD)
prepare effect ce3 zio zio2
echo "Reviewing $base"
failed=0
for module in effect ce3 zio zio2; do
  sources=("$probes/Turns.scala" "$probes/turns/$module.scala")
  if [[ ${BUSY:-0} == 1 && $module != effect ]]; then
    sources+=("$probes"/{Host,BusyPage,runs/Runs}.scala "$probes"/{hosts,runs,busy}/"$module.scala")
  fi
  compile "$module" "$module" "" "${sources[@]}"
  run "$module" "$module" 2 2g spoonbill.effect.scoped.TheTurns | tee "$module-turns.log" | tr ';' '\n'

  # Turns subtracts the empty effect. Each batch waiting at the start of
  # a drain costs one round. Allow cooperative yields in the longer loop.
  limit=19
  yields=4
  if [[ ${MIGRATION:-0} == 1 ]]; then limit=9; fi
  if [[ $module == effect ]]; then limit=2; yields=0; fi
  if ! awk -F '[|;] *' -v limit="$limit" -v yields="$yields" '
    /^(reported |broken\|)/ { bad = 1 }
    NF == 10 {
      for (i = 2; i <= NF; i++) {
        if ($i !~ /: [0-9]+ tasks in [0-9]+ rounds$/) bad = 1
        n = split($i, words, " ")
        if ($i ~ /^one source, 10 values:/)  { short++; a = words[n-1] + 0 }
        if ($i ~ /^one source, 100 values:/) { long++;  b = words[n-1] + 0 }
      }
    }
    END { exit (bad || short != 1 || long != 1 || a > limit || b > limit + yields) }
  ' "$module-turns.log"; then
    echo "Check $module-turns.log. Round limits for 10 and 100 values are $limit and $((limit + yields))." >&2
    failed=1
  fi
done

if [[ ${BUSY:-0} == 1 ]]; then
  # The external load generator supplies fibers for these three runtimes.
  for module in ce3 zio zio2; do
    run "$module" "$module" 4 2g spoonbill.effect.scoped.BusyPageMain | tee "$module-busy.log"
    # BusyPage catches errors and can still exit with status zero.
    if grep -q '^broken|' "$module-busy.log" || [[ $(grep -c 'busy fibers|.*|median ' "$module-busy.log") != 6 ]]; then
      echo "Incomplete run. Check $module-busy.log." >&2
      failed=1
    fi
  done
fi
exit "$failed"
