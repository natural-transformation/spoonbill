#!/usr/bin/env bash
# Supplemental revision 4 experiments between the two reviews.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
source "$here/../common.sh"
prepare effect
older=$root/round-2
mkdir -p written/stream-scope-model
cp "$root"/shared/*.scala "$root"/round-3/model/*.scala written/stream-scope-model/
mkdir affected
cp written/stream-scope-model/ScopeMachine.scala affected/
(cd affected && git apply "$here/affected.diff")

# Reuse the second review's trial and API. Here "patched" enables read
# accounting. The entire comparison uses the same successful workload.
cost() {
  local variant n=0
  sed 's/val patched = false/val patched = true/' "$older/ModelText.scala" > ModelCost.scala
  compile effect affected/classes '' affected/ScopeMachine.scala ModelCost.scala \
    "$older"/model/{StreamApi,PullMachine,FileReadMachine}.scala \
    "$root"/shared/{OfferMachine,QueueReadMachine}.scala "$older"/{Trial,Cost}.scala
  for variant in iterator scan; do
    mkdir "$variant"
    cp affected/ScopeMachine.scala "$variant/"
    (cd "$variant" && git apply "$here/$variant.diff")
    compile effect "$variant/classes" affected/classes "$variant/ScopeMachine.scala"
  done
  for variant in iterator affected affected iterator scan; do
    n=$((n + 1))
    echo "Cost run $n, $variant"
    run effect "$variant/classes:affected/classes" 3 2g "$proposal.Cost" wide | tee "$n-$variant.log"
  done
}

for step in "${@:-walk}"; do
  case "$step" in
    walk)
      compile effect old/classes '' affected/ScopeMachine.scala "$older"/model/StreamApi.scala "$older"/{ModelText,Walk}.scala
      walk old 3000000 ;;
    cost) cost ;;
    plant)
      compile effect written/classes '' written/stream-scope-model/*.scala
      check_model written
      plant written "$here/mutations.py" ;;
    *) echo "Choose walk, cost or plant" >&2; exit 2 ;;
  esac
done
