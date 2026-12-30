#!/usr/bin/env bash
# Run from the repository root in the pinned development shell.
set -euo pipefail
count=${1:-1000}
first=${2:-0}
[[ $count =~ ^[1-9][0-9]*$ && $first =~ ^-?[0-9]+$ && $# -le 2 ]] || {
  echo "Usage: bash run.sh [positive-count] [first-seed]" >&2
  exit 2
}
here=misc/stream-ownership-probes/revision-5/native
export SPOONBILL_NATIVE_PROBE
SPOONBILL_NATIVE_PROBE=$(mktemp -d)
trap 'rm -f "$SPOONBILL_NATIVE_PROBE/NativeGenerator.scala"; rmdir "$SPOONBILL_NATIVE_PROBE"' EXIT
awk -f "$here/generator.awk" "$here/../../round-3/Programs.scala" > "$SPOONBILL_NATIVE_PROBE/NativeGenerator.scala"
commands=()
for module in ce3 zio2 zio; do
  commands+=("set $module / Test / unmanagedSources ++= Seq(file(sys.env(\"SPOONBILL_NATIVE_PROBE\")) / \"NativeGenerator.scala\", file(\"$here/Diagnostic.scala\").getCanonicalFile, file(\"$here/$module.scala\").getCanonicalFile)")
  commands+=("$module/Test/runMain spoonbill.effect.scoped.NativeMain $count $first")
done
sbt --batch --supershell=false -Dsbt.server.autostart=false "${commands[@]}"
