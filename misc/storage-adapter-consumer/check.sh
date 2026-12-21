#!/usr/bin/env bash
set -euo pipefail

if [[ -z "${IN_NIX_SHELL:-}" ]]; then
  echo 'Run through the repository nix develop environment.' >&2
  exit 1
fi

cd "$(dirname "${BASH_SOURCE[0]}")"
export SBT_NATIVE_CLIENT=false
exec bash ../../scripts/with-test-postgres.sh \
  sbt --batch --supershell=false -Dsbt.server.autostart=false verifyKitGraph testFull
