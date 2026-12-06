#!/usr/bin/env bash
# Checks that scripts/verify-core-formal.sh refuses what it says it refuses.
# Each probe plants one fault in a copy of modules/core/formal and expects the
# script to fail in a given step, with a given text. Nothing in the checkout is
# changed: the copy is in target/core-formal/probes.
#
#   nix develop .#formal --no-write-lock-file --command \
#     bash misc/core-formal-probes/check-the-checks.sh
#
# The script stops before its last step in every probe, so sbt does not run.
# A fault that the script lets through fails in that last step instead, because
# the copy holds no build for sbt: the probe then says which step was expected.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
probes="$root/target/core-formal/probes"
formal="$probes/modules/core/formal"
failures=0
count=0

# The copy is marked as in use while this program runs, as the other probes
# mark theirs, so scripts/verify-core-formal.sh does not clear it. The mark is
# target/core-formal-locks/probes.lock, outside the directory that the script
# clears. The copied script runs in the copy, so the marks that it reads are
# the copy's own, and there are none.
lock="$root/target/core-formal-locks/probes.lock"
mkdir -p "$root/target/core-formal-locks"
echo "$$" >"$lock"
# Whether the mark is still this run's: another run may have taken it since.
owned() {
  [ "$(head -n 1 "$lock" 2>/dev/null)" = "$$" ]
}
# Until this run may use the copy, its end removes only its own mark.
trap 'if owned; then rm -f "$lock"; fi' EXIT
# While the script runs in the checkout, it holds target/core-formal.lock and
# may clear target/core-formal: this program then refuses to start. Its own
# mark is written first and the script's read second, as the other probes do.
script="$(head -n 1 "$root/target/core-formal.lock" 2>/dev/null | tr -d '[:space:]' || true)"
if [[ "$script" =~ ^[1-9][0-9]*$ ]] && kill -0 "$script" 2>/dev/null; then
  echo "scripts/verify-core-formal.sh runs, as process $script, and clears target/core-formal." \
    "Start this probe again when it has ended." >&2
  exit 2
fi
# From here on the copy is this run's. Its end removes the copy with the mark,
# unless another run has taken the mark, and with it the copy, since.
trap 'if owned; then rm -rf "$probes"; rm -f "$lock"; fi' EXIT
rm -rf "$probes"

# Puts the script and the Lean project into the copy as the checkout has them.
# The build output of the copy stays, so Lean builds again only what a probe
# has changed.
fresh() {
  mkdir -p "$probes/scripts" "$formal"
  cp "$root/scripts/verify-core-formal.sh" "$probes/scripts/"
  find "$formal" -mindepth 1 -maxdepth 1 ! -name .lake -exec rm -rf {} +
  (cd "$root/modules/core/formal" && tar cf - --exclude .lake .) | (cd "$formal" && tar xf -)
}

# Appends a declaration to the model of the checked records. Only one table
# reads that model, so little is built again.
plant() {
  printf '\n%s\n' "$1" >>"$formal/SpoonbillCore/Records.lean"
}

# Puts a row into the catalogue, below the row of A1.
plant_row() {
  awk -v row="$1" '{ print } /^\| A1 \|/ { print row }' "$formal/README.md" >"$formal/README.new"
  mv "$formal/README.new" "$formal/README.md"
}

# Runs the copied script. It must fail in step `step` of four, and what it
# prints from that step on must hold `text`. A script that fails in a later
# step has let the fault through the step that ought to refuse it.
expect_failure() {
  local name="$1" step="$2" text="$3" log="$probes/$1.log" reached
  count=$((count + 1))
  if bash "$probes/scripts/verify-core-formal.sh" >"$log" 2>&1; then
    echo "FAIL $name: the script passed"
    failures=$((failures + 1))
  else
    reached="$(grep -E '^== [1-4]/4 ' "$log" | tail -1 | cut -c4 || true)"
    sed -n "/^== $step\/4 /,\$p" "$log" >"$log.step"
    if [ "$reached" != "$step" ]; then
      echo "FAIL $name: the script failed in step ${reached:-0}, not in step $step"
      tail -5 "$log"
      failures=$((failures + 1))
    elif grep -q -- "$text" "$log.step"; then
      echo "ok   $name: refused in step $step ($text)"
    else
      echo "FAIL $name: step $step failed, but not with: $text"
      tail -5 "$log"
      failures=$((failures + 1))
    fi
  fi
  cp "$log" "$root/target/core-formal/probe-$name.log"
}

# 1. A proof with `sorry` is a warning in Lean. The build treats it as an
#    error, so the script never comes to the audit.
fresh
plant 'theorem SpoonbillCore.Records.planted : (1 : Nat) = 2 := by sorry'
expect_failure sorry-fails-the-build 1 "error: .*declaration uses 'sorry'"

# 2. `native_decide` gives no warning. It trusts the compiler, which the audit refuses.
fresh
plant 'theorem SpoonbillCore.Records.planted : (2 : Nat) + 2 = 4 := by native_decide'
# The axiom is in a proof term that Lean derives for the theorem, which the audit reads too.
expect_failure native-decide-fails-the-audit 2 "planted.* rests on .*Lean.ofReduceBool"

# 3. `implemented_by` gives no warning and no axiom. Lean then runs other code
#    than the definition that the theorems are about, so a table would say what
#    no theorem says. Here a host principal would hold its two versions
#    exchanged. A stamp holds the proof of its own rule, so the planted code
#    builds stamps through their constructor too.
fresh
plant 'def SpoonbillCore.Records.planted (subject : Option SpoonbillCore.Text) (securityVersion policyVersion : Int)
    (expiresAt : Option Int) : Option SpoonbillCore.Records.HostPrincipal :=
  SpoonbillCore.Records.HostPrincipal.ofStamp
    (SpoonbillCore.Records.Stamp.make subject policyVersion securityVersion expiresAt)'
plant 'attribute [implemented_by SpoonbillCore.Records.planted] SpoonbillCore.Records.HostPrincipal.make'
expect_failure implemented-by-fails-the-audit 2 "Records.HostPrincipal.make runs other code than its definition"

# 4. `extern` does the same with foreign code.
fresh
plant '@[extern "lean_nat_add"] def SpoonbillCore.Records.planted (first second : Nat) : Nat := first * second'
expect_failure extern-fails-the-audit 2 "Records.planted runs foreign code"

# 5. The kernel does not check an unsafe definition.
fresh
plant 'unsafe def SpoonbillCore.Records.planted (value : Nat) : Nat := value'
expect_failure unsafe-fails-the-audit 2 "Records.planted is unsafe"

# 6. A partial definition is opaque: no theorem reads it.
fresh
plant 'partial def SpoonbillCore.Records.planted (value : Nat) : Nat := planted (value + 1)'
expect_failure partial-fails-the-audit 2 "Records.planted is opaque"

# 7. An axiom of the library, also one that no theorem uses yet.
fresh
plant 'axiom SpoonbillCore.Records.planted : (1 : Nat) = 2'
expect_failure axiom-fails-the-audit 2 "Records.planted is an axiom"

# 8. A source file that no module imports. Lean does not build it, so the
#    false theorem in it would stand unchecked.
fresh
printf 'theorem SpoonbillCore.planted : (1 : Nat) = 2 := rfl\n' >"$formal/SpoonbillCore/Planted.lean"
expect_failure unread-file-fails-the-audit 2 "No module imports .*SpoonbillCore/Planted.lean"

# 9. A row of the catalogue that names a theorem that does not exist.
fresh
plant_row '| Z9 | A planted row. | `Nowhere.no_such_theorem` |'
expect_failure missing-theorem-fails-the-catalogue 3 "does not exist: Nowhere.no_such_theorem"

# 10. A row that names no theorem, while every other row still names its own.
fresh
plant_row '| Z8 | A planted row without a theorem. | |'
expect_failure uncited-row-fails-the-catalogue 3 "names no theorem for Z8"

# 11. The same row as a formatter aligns it, with spaces after the id.
fresh
plant_row '| Z7   | A planted row without a theorem, aligned.   |     |'
expect_failure aligned-row-fails-the-catalogue 3 "names no theorem for Z7"

# 12. A theorem without backticks beside one that exists.
fresh
plant_row '| Z6 | A planted row. | `Deadlines.before_iff`, Nowhere.no_such_theorem |'
expect_failure bare-name-fails-the-catalogue 3 "no theorem in backticks, for Z6"

# 13. A row that does not close its last cell: its theorems would be read from its text.
fresh
plant_row '| Z5 | A planted row with `code` in its text. | `Deadlines.before_iff`'
expect_failure open-row-fails-the-catalogue 3 "not three cells"

# 14. A row whose id is marked up, which a pattern for plain ids would pass over.
fresh
plant_row '| **Z4** | A planted row. | |'
expect_failure marked-id-fails-the-catalogue 3 "without the id of an invariant"

# 15. An invariant that the catalogue holds twice.
fresh
plant_row '| A1 | A planted second row. | `Deadlines.before_iff` |'
expect_failure double-id-fails-the-catalogue 3 "two rows for A1"

# 16. A row at the end of the document, below every other table.
fresh
printf '| Z3 | A planted row outside the catalogue. | |\n' >>"$formal/README.md"
expect_failure last-row-fails-the-catalogue 3 "names no theorem for Z3"

# 17. The same `sorry` with warnings allowed: the build passes, and the audit
#     must refuse the axiom. This probe is the last one because it changes an
#     option of the build, and Lean builds the whole library again for that.
fresh
plant 'theorem SpoonbillCore.Records.planted : (1 : Nat) = 2 := by sorry'
sed 's/warningAsError = true/warningAsError = false/' "$formal/lakefile.toml" >"$formal/lakefile.new"
mv "$formal/lakefile.new" "$formal/lakefile.toml"
expect_failure sorry-fails-the-audit 2 "planted rests on .*sorryAx"

echo "refused $((count - failures)) of $count faults"
[ "$failures" -eq 0 ]
