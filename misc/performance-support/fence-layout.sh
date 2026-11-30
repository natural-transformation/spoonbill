#!/usr/bin/env bash
# fence-layout.sh CHECKOUT
# Prints `uuid-fences` when the checkout's view fence names its view by a UUID
# (`ViewSessionId`), as before 12.0 and on main until the fence took the view
# key, and `key-fences` otherwise. Benchmark preparers use it to add one of
# uuid-fences/ or key-fences/ next to a fixture that builds fences.
set -euo pipefail
checkout="$1"
[[ -f "$checkout/build.sbt" && -d "$checkout/modules/spoonbill/src/main" ]] ||
  { echo "Not a Spoonbill checkout: $checkout" >&2; exit 1; }
sources=("$checkout/modules/spoonbill/src/main")
[[ -d "$checkout/modules/core/src/main" ]] && sources+=("$checkout/modules/core/src/main")
if grep -rqsE --include='*.scala' '^\s*opaque type ViewSessionId = UUID\s*$' "${sources[@]}"; then
  echo uuid-fences
else
  echo key-fences
fi
