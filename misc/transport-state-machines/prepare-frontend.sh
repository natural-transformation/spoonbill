#!/usr/bin/env bash
set -euo pipefail
[[ -n "${IN_NIX_SHELL:-}" ]] || { echo 'Run through nix develop.' >&2; exit 1; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source "$here/../../scripts/classpath-command.sh"
checkout="$1"
output="$2"
fixture="${3:-$here/FrontendFrameBenchmark.scala}"
# The fixture is written for 12.0; a checkout from before 12.0 gets aliases for
# the core types that 12.0 moved.
sources="file(\"$fixture\")"
if [[ "$(bash "$here/../performance-support/package-layout.sh" "$checkout")" == before-12 ]]; then
  sources="$sources, file(\"$here/../performance-support/before-12/SecurityAliases.scala\")"
fi
mkdir -p "$(dirname -- "$output")"
(cd "$checkout" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "set spoonbill / Test / unmanagedSources ++= Seq($sources)" \
  'spoonbill/Test/compile' "$(classpath_command "$checkout" spoonbill/Test)") > "$output.compile.log" 2>&1
node - "$output.compile.log" "$output" <<'NODE'
const fs = require('node:fs');
const log = fs.readFileSync(process.argv[2], 'utf8');
if (/^\[error\]/m.test(log)) throw new Error('Compilation failed');
const paths = log.split(/\r?\n/).filter(line => line.startsWith('/') && line.includes('/target/') && line.includes(':'));
if (paths.length !== 1) throw new Error('Expected one classpath');
fs.writeFileSync(process.argv[3], paths[0] + '\n');
NODE
