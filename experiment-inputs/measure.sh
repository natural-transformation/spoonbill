#!/usr/bin/env bash
set -euo pipefail
out="$1"
test -n "$IN_NIX_SHELL"
node - "$out" <<'NODE'
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const root=process.argv[2],read=name=>fs.readFileSync(path.join(root,name),'utf8');
const parts=name=>JSON.parse(read(name+'.cp.manifest.json'));
const jars=m=>m.entries.filter(e=>e.kind==='file').map(e=>e.sha256);
const control=parts('base');
for(const arm of ['receipt','observer']){
 const m=parts(arm);
 assert.deepEqual(jars(m),jars(control));assert.equal(m.fixtureSha256,control.fixtureSha256);
 assert.equal(read(arm+'.cp.java-version'),read('base.cp.java-version'));
}
NODE
for attempt in {1..120}; do
  if awk '$1 <= 2 { eligible=1 } END { exit !eligible }' /proc/loadavg; then break; fi
  sleep 15
done
node -e 'const os=require("node:os");const p={utc:new Date().toISOString(),load:os.loadavg(),cpus:os.availableParallelism(),model:os.cpus()[0].model,bytes:os.totalmem()};console.log(JSON.stringify(p));if(p.load[0]>2 || p.cpus<4)process.exit(75)' > "$out/screen-preflight.json"
bash misc/extension-contention/run.sh "$out/base.cp" "$out/receipt.cp" "$out/screen" 6 5 "$out/observer.cp" observer > "$out/collection.log" 2>&1
node misc/extension-contention/analyze.mjs "$out/screen" 6 baseline,cas,observer > "$out/analysis.log"
for arm in cas observer; do
  node misc/extension-contention/check-gate.mjs "$out/screen/summary.json" "$arm" > "$out/screen/$arm-parent-budgets.json" || test -s "$out/screen/$arm-parent-budgets.json"
done
