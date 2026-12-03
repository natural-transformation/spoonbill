#!/usr/bin/env bash
# Run inside the repository's Nix shell. Compile the same fixture against a given checkout.
# Optional --runtime-only compiles just the measurement fixture, after separate contract validation.
# --with-cas-retries additionally compiles the historical CAS diagnostic on a compatible checkout.
set -euo pipefail
[[ -n "${IN_NIX_SHELL:-}" ]] || { echo 'Run through nix develop.' >&2; exit 1; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source "$here/../../../scripts/classpath-command.sh"
checkout="$1"
output="$2"
mode="${3:-contracts}"
[[ "$mode" == contracts || "$mode" == --runtime-only || "$mode" == --with-cas-retries ]] || { echo 'Unknown preparation mode' >&2; exit 1; }
mkdir -p "$(dirname -- "$output")"
sources="file(\"$here/ExtensionRuntimeBenchmark.scala\")"
assignment='++='
if [[ "$mode" == --runtime-only ]]; then
  assignment=':='
elif [[ "$mode" == --with-cas-retries ]]; then
  sources+=", file(\"$here/StateCellRetryBenchmark.scala\")"
fi
(cd "$checkout" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "set spoonbill / Test / unmanagedSources $assignment Seq($sources)" \
  'spoonbill/Test/compile' \
  "$(classpath_command "$checkout" spoonbill/Test)") > "$output.compile.log" 2>&1
node - "$output.compile.log" "$output" <<'NODE'
const fs = require('node:fs');
const log = fs.readFileSync(process.argv[2], 'utf8');
if (/^\[error\]/m.test(log)) throw new Error('Compilation failed; inspect the compile log');
const lines = log.split(/\r?\n/).filter(line => line.startsWith('/') && line.includes('/target/') && line.includes(':'));
if (lines.length !== 1) throw new Error('Expected one compiled classpath; inspect the compile log');
fs.writeFileSync(process.argv[3], lines[0] + '\n');
NODE
