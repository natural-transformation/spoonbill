#!/usr/bin/env bash
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/../common.sh"
base=0470c6e8b715ed629e59c3ae945dd318d733d43a
prepare effect

# prepare leaves us in a new temporary directory. Both patches target this file.
git -C "$repo" show "$base:modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala" > StreamQueue.scala
for order in owner-first reader-first; do
  git apply --no-index "$here/$order.diff"
  compile effect "$order" "" StreamQueue.scala "$here/QueueOrders.scala"
  run effect "$order" 2 512m spoonbill.effect.scoped.QueueOrders "$order"
done

scoped="$repo/modules/effect/src/main/scala/spoonbill/effect/scoped"
compile effect checkout "" "$scoped/QueueReadMachine.scala" "$scoped/StreamQueue.scala" "$here/QueueOrders.scala"
run effect checkout 2 512m spoonbill.effect.scoped.QueueOrders checkout
