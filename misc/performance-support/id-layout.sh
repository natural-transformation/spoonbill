#!/usr/bin/env bash
# id-layout.sh CHECKOUT
# Prints `typed-ids` when the checkout's core module defines the device id and
# the session id as types of their own: opaque types over `String` from 12.0,
# classes from 14.0. Prints `string-ids` otherwise: before, both were `String`,
# also on main between the package move and these types. So this does not
# follow from package-layout.sh. Benchmark preparers use it to add
# string-ids/IdAliases.scala next to a fixture that builds ids.
set -euo pipefail
checkout="$1"
[[ -f "$checkout/build.sbt" && -d "$checkout/modules/spoonbill/src/main" ]] ||
  { echo "Not a Spoonbill checkout: $checkout" >&2; exit 1; }
if [[ -d "$checkout/modules/core/src/main" ]] &&
  grep -rqsxE --include='*.scala' 'opaque type DeviceId = String|final class DeviceId[ (].*' "$checkout/modules/core/src/main"; then
  echo typed-ids
else
  echo string-ids
fi
