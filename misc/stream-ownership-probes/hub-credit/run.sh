#!/usr/bin/env bash
# Run from the checkout root with the pinned JDK.
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/../common.sh"
base=62d7dc16d633c8a903ba7ff6bf27682a30d43df2
mode=${1:-decisions}
case "$mode" in
  decisions) prepare effect ;;
  fanout)
    probes=$(cd "${2:?Pass the directory of the round 6 review}/probes" && pwd -P)
    prepare effect zio2
    ;;
  pages)
    probes=$(cd "${2:?Pass the directory of the round 7 review}/probes" && pwd -P)
    read -r -a modules <<< "${3:-ce3 zio2}"
    read -r -a widths <<< "${4:-30 100 300 1000}"
    read -r -a variants <<< "${5:-baseline updated}"
    required=(effect)
    for module in "${modules[@]}"; do
      case "$module" in
        effect) ;;
        ce3|zio|zio2) required+=("$module") ;;
        *) echo "Unknown module $module" >&2; exit 2 ;;
      esac
    done
    for width in "${widths[@]}"; do
      # Each warmup sends one quarter of 300,000 deliveries across the pages.
      if [[ ! $width =~ ^[1-9][0-9]*$ ]] || (( width > 75000 )); then
        echo "Expected a page count between 1 and 75000" >&2; exit 2
      fi
    done
    for variant in "${variants[@]}"; do
      case "$variant" in
        baseline|updated) ;;
        *) echo "Unknown variant $variant" >&2; exit 2 ;;
      esac
    done
    prepare "${required[@]}"
    ;;
  *)
    echo 'Use decisions, fanout <round-6-directory> or pages <round-7-directory> ["ce3 zio2"] ["30 100 300 1000"] ["baseline updated"]' >&2
    exit 2
    ;;
esac
pkg=spoonbill.effect.scoped
src="$repo/modules/effect/src/main/scala/spoonbill/effect"
compile effect updated "" "$src/StreamRoutingMachine.scala" "$src/scoped/HubMachine.scala"
if [[ $mode == decisions ]]; then
  for variant in baseline updated; do
    compile effect "probe-$variant" "$variant" "$here/HubCost.scala"
    echo "$variant"
    run effect "probe-$variant:$variant" 4 2g "$pkg.HubCost" | tee "$variant.log"
  done
elif [[ $mode == pages ]]; then
  # Each adapter has its own TheHost. Start a fresh JVM for each measurement.
  for module in "${modules[@]}"; do
    compile "$module" "probe-$module" "" "$probes"/{Host,Steady}.scala "$probes/hosts/$module.scala"
    for width in "${widths[@]}"; do
      for variant in "${variants[@]}"; do
        echo "$module $width pages $variant"
        log="pages-$module-$width-$variant.log"
        run "$module" "probe-$module:$variant" 4 3g "$pkg.SteadyMain" "$width" 300000 | tee "$log"
        if grep -q '^reported ' "$log" || ! grep -Fq "|$width pages|" "$log"; then
          echo "Review $log" >&2; exit 1
        fi
      done
    done
  done
else
  for module in effect zio2; do
    compile "$module" "probe-$module" "" "$probes"/{Host,Fill,Fanout}.scala "$probes/hosts/$module.scala"
    for variant in baseline updated public; do
      kind=scoped
      if [[ $variant == public ]]; then kind=public; fi
      echo "$module $variant"
      log="$module-$variant.log"
      run "$module" "probe-$module:$variant" 4 2g "$pkg.FillMain" "$kind" 1000 1000 | tee "$log"
      run "$module" "probe-$module:$variant" 4 2g "$pkg.FanoutMain" "$kind" 1000 16 0 | tee -a "$log"
      if grep -q '^broken|' "$log"; then exit 1; fi
    done
  done
fi
