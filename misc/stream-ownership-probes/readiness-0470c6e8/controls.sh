#!/usr/bin/env bash
# Supplemental controls on the original implementation, in a temporary build.
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/../common.sh"
base=bc752464d5ba760c4153a6bb2fd944df332a533d
count=${1:-100}
[[ $count =~ ^[1-9][0-9]*$ ]] || exit 2
prepare effect ce3 zio zio2
pkg=spoonbill.effect.scoped
engine=modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala
probes=misc/stream-ownership-probes
native=$build/$probes/revision-5/native

compile effect busy "" "$here/BusyWorker.scala"
run effect busy 1 512m -Dscala.concurrent.context.minThreads=1 \
  -Dscala.concurrent.context.numThreads=1 -Dscala.concurrent.context.maxThreads=1 "$pkg.BusyWorker"

cp "$build/$engine" StreamEngine.scala
git apply --no-index "$here/read-only.diff"
compile effect read "" StreamEngine.scala "$build/$probes/readiness-0470c6e8/Readiness.scala"
run effect read 3 1g "$pkg.Readiness" | tee read.log
grep -q 'read closedBeforePhysicalExit=true' read.log
grep -q 'evalMap closedBeforePhysicalExit=true' read.log

cp "$build/$engine" StreamEngine.scala
cp "$native/Diagnostic.scala" Diagnostic.scala
git apply --no-index "$here/trace.diff"
compile effect trace "" StreamEngine.scala
awk -f "$native/generator.awk" "$build/$probes/round-3/Programs.scala" > NativeGenerator.scala
export SHOW=1
for module in ce3 zio zio2; do
  compile "$module" "$module" trace NativeGenerator.scala Diagnostic.scala "$native/$module.scala"
  run "$module" "$module:trace" 3 1g "$pkg.NativeMain" "$count" 0 | tee "$module.log"
done
