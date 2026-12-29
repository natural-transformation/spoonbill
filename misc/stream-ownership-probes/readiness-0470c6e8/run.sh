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
    commands+=("$module/testOnly *StreamLifecycleSpec")
  done
fi
sbt --batch --supershell=false -Dsbt.server.autostart=false "${commands[@]}"
