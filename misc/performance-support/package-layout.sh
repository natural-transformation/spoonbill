#!/usr/bin/env bash
# package-layout.sh CHECKOUT
# Prints the package layout of a Spoonbill checkout: `from-12` when it has the
# packages of 12.0 (spoonbill.core.*, spoonbill.http.io, spoonbill.standalone),
# `before-12` otherwise. 12.0 moved all of them in one change, so the core
# package tells both apart. Benchmark preparers use it to add the aliases in
# before-12/ next to a fixture that is written for 12.0.
set -euo pipefail
checkout="$1"
# Every Spoonbill checkout has a build and the runtime module. The core module
# came later: 2.0.0 keeps its security types in the runtime module.
[[ -f "$checkout/build.sbt" && -d "$checkout/modules/spoonbill/src/main" ]] ||
  { echo "Not a Spoonbill checkout: $checkout" >&2; exit 1; }
if [[ -d "$checkout/modules/core/src/main" ]] &&
  grep -rqsx --include='*.scala' 'package spoonbill.core.security' "$checkout/modules/core/src/main"; then
  echo from-12
else
  echo before-12
fi
