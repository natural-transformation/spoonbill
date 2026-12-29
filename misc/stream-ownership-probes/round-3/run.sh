#!/usr/bin/env bash
# Third review, 2026-12-29. See ../README.md.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
source "$here/../common.sh"
modules=(effect zio2 ce3 zio)
prepare "${modules[@]}"
models
for v in written changed; do
  shim=ModelText
  if [[ $v == changed ]]; then shim=ModelPatched; fi
  compile effect "$v/classes" '' "$v"/stream-scope-model/*.scala "$here"/{"$shim",Walk,Trial,Host,Check,Programs,Cost}.scala
done

host() {
  local v=changed variant=$1 m=$2 cpus=$3 memory=$4
  shift 4
  if [[ $variant == written ]]; then v=written; fi
  backend "$v" "$m"
  run "$m" "$v/on-$m:$v/classes" "$cpus" "$memory" "$proposal.HostMain" "$variant" "$@"
}

for step in "${@:-model}"; do
  case "$step" in
    model) for v in written changed; do check_model "$v"; walk "$v" 1500000; done ;;
    checks)
      results=()
      for variant in written changed inline masked; do
        parts=(required native doubts)
        if [[ $variant == masked ]]; then parts=(doubts); fi
        for part in "${parts[@]}"; do
          for m in "${modules[@]}"; do
            log="$variant-$part-$m.log"
            host "$variant" "$m" 2 1g "$part" > "$log"
            results+=("$log")
          done
        done
      done
      python3 -I "$here/table.py" "${results[@]}" ;;
    programs)
      for variant in written changed inline; do
        for m in "${modules[@]}"; do
          host "$variant" "$m" 3 2g programs "$seconds" | tee "$variant-programs-$m.log"
        done
      done ;;
    cost)
      for m in "${modules[@]}"; do host changed "$m" 3 2g cost | tee "cost-$m.log"; done
      host inline ce3 2 1g native ;;
    plant) for v in written changed; do plant "$v" "$here/plant.py"; done ;;
    follow-up)
      run effect changed/classes 3 2g "$proposal.Walk" 1 1 1500000 nobody
      for m in "${modules[@]}"; do
        probe=OwnerStop
        if [[ $m == effect ]]; then probe=Followup; fi
        follow_up "$m" "$probe" "$here/follow-up/$probe.scala"
      done ;;
    *) echo "Choose model, checks, programs, cost, plant or follow-up" >&2; exit 2 ;;
  esac
done
