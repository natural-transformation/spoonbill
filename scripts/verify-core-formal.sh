#!/usr/bin/env bash
# Verifies the invariants of the pure core (modules/core):
#
#   1. Lean checks the proofs of the models in modules/core/formal.
#   2. The audit checks that no proof rests on `sorry` or on the compiler.
#   3. Every theorem that the catalogue names exists.
#   4. The models print their decision tables, and the Scala code of
#      modules/core answers every row of them the same way.
#
# Run it in the formal shell, from any directory:
#
#   nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
#
# Step 4 is what ties the theorems to the Scala code. If it fails, the code
# and its model have drifted apart: change the model to match the code (or
# the code to match the model), and prove the theorems again.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
formal="$root/modules/core/formal"
out="$root/target/core-formal"
tables="$out/tables"

for tool in lake lean sbt; do
  command -v "$tool" >/dev/null || {
    echo "Missing $tool. Run this script in the formal shell: nix develop .#formal" >&2
    exit 1
  }
done

rm -rf "$out"
mkdir -p "$tables"

echo "== 1/4 Lean checks the proofs"
(cd "$formal" && lake build)

echo "== 2/4 No proof rests on sorry or on the compiler"
# Lean prints an error on standard output, which is the list of theorems here.
# So a failed audit shows that output: it names the theorem and its axioms.
if ! (cd "$formal" && lake env lean Audit.lean >"$out/theorems.txt"); then
  cat "$out/theorems.txt" >&2
  exit 1
fi
grep '^#' "$out/theorems.txt"

echo "== 3/4 The catalogue names existing theorems"
# A row of the catalogue starts with the id of its invariant, such as `| G4 |`,
# and names its theorems in the last cell. A theorem's full name has the
# library's prefix. Each row is checked on its own: it must name a theorem,
# and each one it names must exist.
rows=0
failed=0
: >"$out/cited.txt"
while IFS= read -r line; do
  rows=$((rows + 1))
  id="$(printf '%s\n' "$line" | awk -F'|' '{gsub(/ /, "", $2); print $2}')"
  names="$(printf '%s\n' "$line" | awk -F'|' '{print $(NF - 1)}' | grep -oE '`[^`]+`' | tr -d '`' || true)"
  if [ -z "$names" ]; then
    echo "The catalogue names no theorem for $id" >&2
    failed=1
    continue
  fi
  while IFS= read -r name; do
    echo "$name" >>"$out/cited.txt"
    if ! grep -qxF "SpoonbillCore.$name" "$out/theorems.txt"; then
      echo "The catalogue cites a theorem that does not exist: $name, for $id" >&2
      failed=1
    fi
  done <<<"$names"
done < <(grep -E '^\| [A-Z][0-9]+ \|' "$formal/README.md")
if [ "$rows" -eq 0 ]; then
  echo "The catalogue has no invariant" >&2
  exit 1
fi
[ "$failed" -eq 0 ] || exit 1
echo "$rows invariants, $(sort -u "$out/cited.txt" | wc -l | tr -d ' ') cited theorems, all exist"

echo "== 4/4 The Scala code answers as the models do"
(cd "$formal" && lake env lean --run Tables.lean "$tables")
(cd "$root" && SBT_NATIVE_CLIENT=false sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "core/Test/runMain spoonbill.core.formal.CheckCoreModels $tables")

echo "The core invariants are verified."
