#!/usr/bin/env bash
# Checks that scripts/verify-core-formal.sh refuses what it says it refuses.
# Each probe plants one fault in a copy of modules/core/formal and expects the
# script to fail at a given step. Nothing in the checkout is changed: the copy
# is in target/core-formal/probes.
#
#   nix develop .#formal --no-write-lock-file --command \
#     bash misc/core-formal-probes/check-the-checks.sh
#
# The script stops before its last step in every probe, so sbt does not run.
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
probes="$root/target/core-formal/probes"
failed=0

# Makes a fresh copy: the script, and the Lean project without its build output.
fresh() {
  rm -rf "$probes"
  mkdir -p "$probes/scripts" "$probes/modules/core"
  cp "$root/scripts/verify-core-formal.sh" "$probes/scripts/"
  mkdir "$probes/modules/core/formal"
  (cd "$root/modules/core/formal" && tar cf - --exclude .lake .) | (cd "$probes/modules/core/formal" && tar xf -)
}

# Runs the copied script and expects it to fail with `text` in its output.
expect_failure() {
  local name="$1" text="$2" log="$probes/$1.log"
  if bash "$probes/scripts/verify-core-formal.sh" >"$log" 2>&1; then
    echo "FAIL $name: the script passed"
    failed=1
  elif grep -q "$text" "$log"; then
    echo "ok   $name: refused ($text)"
  else
    echo "FAIL $name: the script failed, but not with: $text"
    tail -5 "$log"
    failed=1
  fi
  cp "$log" "$root/target/core-formal/probe-$name.log"
}

formal="$probes/modules/core/formal"

# 1. A proof with `sorry` is a warning in Lean. The build treats it as an error.
fresh
printf '\ntheorem SpoonbillCore.Deadlines.planted : (1 : Nat) = 2 := by sorry\n' >>"$formal/SpoonbillCore/Deadlines.lean"
expect_failure sorry-fails-the-build "declaration uses 'sorry'"

# 2. With warnings allowed, the build passes. The audit must then refuse the axiom.
fresh
printf '\ntheorem SpoonbillCore.Deadlines.planted : (1 : Nat) = 2 := by sorry\n' >>"$formal/SpoonbillCore/Deadlines.lean"
sed 's/warningAsError = true/warningAsError = false/' "$formal/lakefile.toml" >"$formal/lakefile.new"
mv "$formal/lakefile.new" "$formal/lakefile.toml"
expect_failure sorry-fails-the-audit "planted rests on .*sorryAx"

# 3. `native_decide` gives no warning. It trusts the compiler, which the audit refuses.
fresh
printf '\ntheorem SpoonbillCore.Deadlines.planted : (2 : Nat) + 2 = 4 := by native_decide\n' >>"$formal/SpoonbillCore/Deadlines.lean"
# The axiom is in a proof term that Lean derives for the theorem, which the audit reads too.
expect_failure native-decide-fails-the-audit "planted.* rests on .*Lean.ofReduceBool"

# 4. A row of the catalogue that names a theorem that does not exist.
fresh
printf '| Z9 | A planted row. | `Nowhere.no_such_theorem` |\n' >>"$formal/README.md"
expect_failure missing-theorem-fails-the-catalogue "Nowhere.no_such_theorem"

# 5. A row that names no theorem, while every other row still names its own.
fresh
printf '| Z8 | A planted row without a theorem. | |\n' >>"$formal/README.md"
expect_failure uncited-row-fails-the-catalogue "names no theorem for Z8"

rm -rf "$probes"
exit "$failed"
