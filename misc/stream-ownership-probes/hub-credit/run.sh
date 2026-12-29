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
  *) echo "Use decisions or fanout <round-6-directory>" >&2; exit 2 ;;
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
