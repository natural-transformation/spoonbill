#!/usr/bin/env bash
# Run in the project's JDK 21 shell after compiling SkipCost.scala with ../prepare.sh.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
baseline=${1:?Supply the baseline effect JAR}
candidate=${2:?Supply the candidate effect JAR}
cp=$(cat "${3:?Supply the fixture classpath file}")
out=${4:?Supply a new output directory}
test -f "$baseline"
test -f "$candidate"
mkdir "$out"
{ date -u; uptime; java -version; } > "$out/system.log" 2>&1
manifest() {
  shasum -a 256 "$here/SkipCost.scala" "$here/compare.sh" "$baseline" "$candidate"
  while IFS= read -r entry; do
    shasum -a 256 "$entry"
  done < <(printf '%s\n' "$cp" | tr ':' '\n')
}
manifest > "$out/sha256.txt"
for cell in collect-all collect-half flatmap-1 merge4-16 unchunk-16 unchunk-gaps; do
  for pair in 1 2 3; do
    order=(baseline candidate)
    if [[ $pair == 2 ]]; then order=(candidate baseline); fi
    for variant in "${order[@]}"; do
      artifact=$baseline
      if [[ $variant == candidate ]]; then artifact=$candidate; fi
      java -Xss1m -Xms256m -Xmx256m -XX:+UseG1GC -XX:ActiveProcessorCount=8 \
        -cp "$artifact:$cp" probe.SkipCost "$cell" "$variant" "$pair" "$artifact" \
        2> "$out/$cell-$pair-$variant.stderr" | tee -a "$out/trials.jsonl"
    done
  done
done
{ date -u; uptime; } >> "$out/system.log"
manifest | diff "$out/sha256.txt" -
node - "$out/trials.jsonl" <<'NODE' | tee "$out/summary.txt"
const rows = require('node:fs').readFileSync(process.argv[2], 'utf8').trim().split('\n').map(line => JSON.parse(line))
if (rows.length !== 36 || !rows.every(r => r.correct && r.values === 2097152)) throw Error('Incomplete data')
for (const name of new Set(rows.map(r => r.case))) {
  for (const metric of ['cpuNs', 'allocatedBytes', 'wallNs']) {
    const stats = ['baseline', 'candidate'].map(variant => {
      const values = rows.filter(r => r.case === name && r.variant === variant).map(r => r[metric] / r.values).sort((a,b) => a-b)
      if (values.length !== 3) throw Error('Expected three JVMs')
      return values
    })
    const ranges = stats.map(([lo,mid,hi]) => mid.toFixed(2) + ' (' + lo.toFixed(2) + '..' + hi.toFixed(2) + ')')
    console.log(name, metric + '/output', ranges.join(' -> '), 'ratio', (stats[1][1] / stats[0][1]).toFixed(3))
  }
}
NODE
