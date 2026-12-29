#!/usr/bin/env bash
# Run from the checkout root in the pinned shell.
set -euo pipefail
probe=misc/stream-ownership-probes/readiness-0470c6e8
commands=(
  "set effect / Test / unmanagedSources += file(\"$probe/Readiness.scala\").getCanonicalFile"
  'effect/Test/runMain spoonbill.effect.scoped.Readiness'
  'effect/testOnly spoonbill.effect.scoped.*'
)
if [[ ${1:-} == native ]]; then
  for module in ce3 zio zio2; do
    commands+=("set $module / Test / unmanagedSources ++= Seq(\"Matrix\", \"NativeGate\", \"$module\").map(n => file(\"$probe/native/\" + n + \".scala\").getCanonicalFile)")
    commands+=("$module/Test/runMain spoonbill.effect.scoped.NativeChecks")
  done
fi
sbt --batch --supershell=false -Dsbt.server.autostart=false "${commands[@]}"
