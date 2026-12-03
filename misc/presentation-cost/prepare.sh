#!/usr/bin/env bash
# prepare.sh <checkout> <new-frozen-directory> <classpath-output>
set -euo pipefail
[[ -n "${IN_NIX_SHELL:-}" ]] || { echo 'Run through nix develop.' >&2; exit 1; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source "$here/../../scripts/classpath-command.sh"
checkout="$1"
frozen="$2"
output="$3"
[[ ! -e "$frozen" ]] || { echo 'Preserve frozen classpaths; choose a new directory.' >&2; exit 1; }
# The fixture is written for 12.0; a checkout from before 12.0 gets aliases for
# the core types that 12.0 moved.
sources="file(\"$here/PresentationBenchmark.scala\")"
if [[ "$(bash "$here/../performance-support/package-layout.sh" "$checkout")" == before-12 ]]; then
  sources="$sources, file(\"$here/../performance-support/before-12/SecurityAliases.scala\")"
fi
# The fixture builds its ids through the factories of 12.0; a checkout whose ids
# are strings gets aliases for them, whatever its package layout.
if [[ "$(bash "$here/../performance-support/id-layout.sh" "$checkout")" == string-ids ]]; then
  sources="$sources, file(\"$here/../performance-support/string-ids/IdAliases.scala\")"
fi
# The fixture builds its fences through a helper for the checkout's fence.
fences="$(bash "$here/../performance-support/fence-layout.sh" "$checkout")"
sources="$sources, file(\"$here/../performance-support/$fences/BenchmarkFences.scala\")"
mkdir -p "$(dirname -- "$output")"
(cd "$checkout" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "set spoonbill / Test / unmanagedSources := Seq($sources)" \
  'spoonbill/Test/compile' "$(classpath_command "$checkout" spoonbill/Test)") > "$output.compile.log" 2>&1
node - "$output.compile.log" "$frozen" "$output" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const log = fs.readFileSync(process.argv[2], 'utf8');
if (/^\[error\]/m.test(log)) throw new Error('Compilation failed; inspect log');
const lines = log.split(/\r?\n/).filter(line => line.startsWith('/') && line.includes('/target/') && line.includes(':'));
if (lines.length !== 1) throw new Error('Expected one classpath');
const frozen = process.argv[3];
fs.mkdirSync(frozen);
const entries = lines[0].split(path.delimiter).map((entry, index) => {
  if (!fs.statSync(entry).isDirectory() && !entry.includes('/target/')) return entry;
  const target = path.join(frozen, `${index}-${path.basename(entry)}`);
  fs.cpSync(entry, target, {recursive: true});
  return target;
});
fs.writeFileSync(process.argv[4], entries.join(path.delimiter) + '\n');
NODE
