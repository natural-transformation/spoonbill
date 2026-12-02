#!/usr/bin/env bash
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
legacy_checkout=${1:?Usage: prepare.sh /absolute/path/to/new/temporary-checkout}
if [[ "$legacy_checkout" != /* || -e "$legacy_checkout" ]]; then
  echo "Provide an absolute path that does not exist." >&2
  exit 1
fi
git clone --shared --no-checkout "$repo" "$legacy_checkout"
git -C "$legacy_checkout" switch --detach v11.1.0
cp "$repo/misc/migration-v8-proof/V8LegacyBinaryProofSpec.scala" \
  "$legacy_checkout/modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/"
for resource in \
  spoonbill/migrations/postgresql/V8__normalize_browser_auth_columns.sql \
  spoonbill/rollback/postgresql/V8__restore_browser_auth_columns.sql; do
  destination="$legacy_checkout/modules/security-jdbc/src/test/resources/$resource"
  mkdir -p "$(dirname "$destination")"
  cp "$repo/modules/security-jdbc/src/main/resources/$resource" "$destination"
done
printf '%s\n' "$legacy_checkout"
