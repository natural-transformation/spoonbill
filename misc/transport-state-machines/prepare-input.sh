#!/usr/bin/env bash
set -euo pipefail
[[ -n "${IN_NIX_SHELL:-}" ]] || { echo 'Run through nix develop.' >&2; exit 1; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source "$here/../../scripts/classpath-command.sh"
checkout="$1"
output="$2"
fixture="${3:-$here/SetupInputPullBenchmark.scala}"
# The handoff is package-private, and 12.0 moved its package: open it through
# the access file of the checkout's layout, so both sides run the same fixture.
layout="$(bash "$here/../performance-support/package-layout.sh" "$checkout")"
access="$here/input-access/$layout/SetupInputAccess.scala"
mkdir -p "$(dirname -- "$output")"
(cd "$checkout" && sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "set standalone / Test / unmanagedSources ++= Seq(file(\"$fixture\"), file(\"$access\"))" \
  'standalone/Test/compile' "$(classpath_command "$checkout" standalone/Test)") > "$output.compile.log" 2>&1
node - "$output.compile.log" "$output" <<'NODE'
const fs = require('node:fs');
const log = fs.readFileSync(process.argv[2], 'utf8');
if (/^\[error\]/m.test(log)) throw new Error('Compilation failed');
const paths = log.split(/\r?\n/).filter(line => line.startsWith('/') && line.includes('/target/') && line.includes(':'));
if (paths.length !== 1) throw new Error('Expected one classpath');
fs.writeFileSync(process.argv[3], paths[0] + '\n');
NODE
