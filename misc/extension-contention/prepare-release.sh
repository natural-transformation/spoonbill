#!/usr/bin/env bash
# Preparation and provenance only: never starts a measurement JVM.
# Run in the target checkout's Nix environment with <checkout> <classpath-output>.
set -euo pipefail
[[ -n "${IN_NIX_SHELL:-}" ]] || { echo 'Run through nix develop.' >&2; exit 1; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
checkout="$1"
output="$2"
[[ ! -e "$output" ]] || { echo 'Choose a fresh preparation output path.' >&2; exit 1; }
bash "$here/prepare.sh" "$checkout" "$output" --runtime-only
java -version > "$output.java-version" 2>&1
command -v java > "$output.java-path"
node - "$output" "$here/ExtensionRuntimeBenchmark.scala" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const cp = process.argv[2];
const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
function files(root, directory = root) {
  return fs.readdirSync(directory).sort().flatMap(name => {
    const entry = path.join(directory, name);
    return fs.statSync(entry).isDirectory() ? files(root, entry)
      : [{path: path.relative(root, entry), sha256: hash(fs.readFileSync(entry))}];
  });
}
const entries = fs.readFileSync(cp, 'utf8').trim().split(path.delimiter).map(entry => {
  if (fs.statSync(entry).isDirectory()) {
    const contents = files(entry);
    return {path: entry, kind: 'directory', sha256: hash(JSON.stringify(contents)), files: contents};
  }
  return {path: entry, kind: 'file', sha256: hash(fs.readFileSync(entry))};
});
fs.writeFileSync(cp + '.manifest.json', JSON.stringify({
  classpathSha256: hash(fs.readFileSync(cp)),
  fixtureSha256: hash(fs.readFileSync(process.argv[3])),
  directoryHashProtocol: 'SHA256(JSON.stringify(sorted recursive relative-path and content-SHA256 records))',
  entries,
}, null, 2) + '\n');
NODE
