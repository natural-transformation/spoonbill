#!/usr/bin/env bash
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/../common.sh"
prepare effect
# Use the prepared build for dependencies and compile the checkout's effect
# sources ahead of it. The archived production jar predates scoped streams.
src="$repo/modules/effect/src/main/scala/spoonbill/effect"
compile effect classes "" "$src"/*.scala "$src"/*/*.scala "$here/TransferCheck.scala"
run effect classes 4 2g spoonbill.effect.scoped.TransferCheck "$@" | tee transfer.log
