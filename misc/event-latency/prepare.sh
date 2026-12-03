#!/usr/bin/env bash
# Build the three harness variants and write their runtime classpaths to
# target/cp-{v1,v8,local}.txt. Run from the repository root inside its Nix shell:
#   nix develop --no-write-lock-file --command bash misc/event-latency/prepare.sh
set -euo pipefail
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd -- "$here/../.." && pwd)"
mkdir -p "$here/target"
# The local variant links the working tree's classes, not a published artifact.
# printClasspath prints one absolute classpath line per command (see build.sbt).
(cd "$root" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'pekko/Runtime/printClasspath' 'securityJdbc/Runtime/printClasspath') |
  grep '^/' | tr ':' '\n' | awk 'NF && !seen[$0]++' | paste -sd: - > "$here/target/local-classpath.txt"
# The three lines come in command order: v1, v8, local.
(cd "$here" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'v1/Runtime/printClasspath' 'v8/Runtime/printClasspath' 'local/Runtime/printClasspath') |
  grep '^/' > "$here/target/classpaths.txt"
test "$(wc -l < "$here/target/classpaths.txt")" -eq 3
line=1
for variant in v1 v8 local; do
  sed -n "${line}p" "$here/target/classpaths.txt" > "$here/target/cp-$variant.txt"
  line=$((line + 1))
done
wc -l "$here"/target/cp-*.txt
