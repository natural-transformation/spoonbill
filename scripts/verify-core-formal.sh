#!/usr/bin/env bash
# Verify the pure core and the response lifetime across the owning modules.
#
#   1. Lean checks the proofs of the models in modules/core/formal.
#   2. The audit checks that no proof rests on `sorry` or on the compiler,
#      that every model runs as its definition says, and that Lean has read
#      every source file of the library.
#   3. Every row of the catalogue names theorems, and each of them exists.
#   4. The models print their decision tables, and the Scala code of
#      each owning module answers every row the same way.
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

# The first line of a mark, without spaces; nothing for a mark that is gone.
first_line() {
  head -n 1 "$1" 2>/dev/null | tr -d '[:space:]' || true
}

# Whether a process id names a process that still runs. A process id of 0
# would ask after the whole process group, which always runs.
alive() {
  [[ "$1" =~ ^[1-9][0-9]*$ ]] && kill -0 "$1" 2>/dev/null
}

# This script marks target/core-formal while it runs, with a file beside it,
# target/core-formal.lock, that holds its process id. The probes refuse to
# start while that process runs, since they would read tables that are not
# printed yet. Another run of this script is refused too: it would clear the
# tables under this one. That look comes before the mark is written, so two
# runs that start at the same moment can both pass it.
mine="$out.lock"
other="$(first_line "$mine")"
if alive "$other" && [ "$other" != "$$" ]; then
  echo "This script runs already, as process $other, which holds target/core-formal.lock. Nothing was deleted." >&2
  exit 1
fi
mkdir -p "$(dirname "$out")"
echo "$$" >"$mine"
trap 'if [ "$(first_line "$mine")" = "$$" ]; then rm -f "$mine"; fi' EXIT

# A probe of misc/core-formal-probes works in a directory of target/core-formal,
# and marks it with a file of the same name in target/core-formal-locks, with
# `.lock`, that holds the probe's process id. The marks are kept outside
# target/core-formal, so clearing it never meets a mark that a probe writes at
# that moment. Clearing target/core-formal under a running probe would break
# that probe, so the script refuses to start while one runs, and deletes
# nothing. A mark whose process has ended is stale: it is reported, and
# removed.
#
# This script wrote its own mark before it reads the probes' marks, and a
# probe writes its own mark before it reads this script's. So of a probe and
# this script that start at the same moment, at least one sees the other.
locks="$root/target/core-formal-locks"
busy=0
stale=()
for lock in "$locks"/*.lock; do
  [ -e "$lock" ] || continue
  name="${lock##*/}"
  held="target/core-formal/${name%.lock}"
  # The mark is read once. A probe that ends now removes its mark: a mark that
  # is gone after the read is passed over, as is one that was gone before it.
  pid="$(first_line "$lock")"
  [ -e "$lock" ] || continue
  if alive "$pid"; then
    echo "A probe uses $held: process $pid holds target/core-formal-locks/$name." >&2
    busy=1
  else
    echo "A stale mark: target/core-formal-locks/$name names no running process (${pid:-nothing}). It is removed."
    stale+=("$lock")
  fi
done
if [ "$busy" -ne 0 ]; then
  echo "Nothing was deleted. Wait for the probe to end, or stop it, and start again." >&2
  echo "If no probe runs, the process id is used by another program now: remove the .lock file." >&2
  exit 1
fi
# An empty list is not expanded: the bash of macOS refuses that under `set -u`.
if [ "${#stale[@]}" -gt 0 ]; then rm -f "${stale[@]}"; fi

rm -rf "$out"
mkdir -p "$tables"

echo "== 1/4 Lean checks the proofs"
(cd "$formal" && lake build)

echo "== 2/4 No proof rests on sorry or on the compiler, and every model runs as defined"
# Lean prints an error on standard output, which is the list of theorems here.
# So a failed audit shows that output: it names the constant and what is wrong.
if ! (cd "$formal" && lake env lean Audit.lean >"$out/theorems.txt"); then
  cat "$out/theorems.txt" >&2
  exit 1
fi
grep '^#' "$out/theorems.txt"

echo "== 3/4 The catalogue names existing theorems"
# The catalogue is every table between the heading `## The invariants` and the
# next heading of its level. Each row there is read: the head of a table, the
# rule below it, or one invariant, which has an id such as `G4`, its text, and
# its theorems in backticks. A row that is none of these fails the check, so no
# row is passed over for its spacing. A row with such an id is read wherever it
# stands. A theorem's full name has the library's prefix. Each row must name a
# theorem, and each one it names must exist.
: >"$out/cited.txt"
rows="$(awk -F'|' -v listed="$out/theorems.txt" -v cited="$out/cited.txt" '
  function trim(text) { gsub(/^[[:space:]]+|[[:space:]]+$/, "", text); return text }
  function fail(message) { print message >"/dev/stderr"; failed = 1 }
  BEGIN { while ((getline name <listed) > 0) exists[name] = 1 }
  /^## / { inside = ($0 == "## The invariants"); next }
  !/^[[:space:]]*\|/ { next }
  # Another table of the document, unless its row starts with the id of an invariant.
  !inside && trim($2) !~ /^[A-Z][0-9]+$/ { next }
  NF != 5 || trim($1) != "" || trim($5) != "" {
    fail("The catalogue has a row that is not three cells, in line " NR ": " $0)
    next
  }
  {
    id = trim($2)
    if (id == "Id" || id ~ /^:?-+:?$/) next
    if (id !~ /^[A-Z][0-9]+$/) {
      fail("The catalogue has a row without the id of an invariant, in line " NR ": " $0)
      next
    }
    if (id in seen) fail("The catalogue has two rows for " id)
    seen[id] = 1
    rows++
    names = trim($4)
    if (names == "") {
      fail("The catalogue names no theorem for " id)
      next
    }
    count = split(names, parts, ",")
    for (at = 1; at <= count; at++) {
      name = trim(parts[at])
      if (name !~ /^`[^`]+`$/) {
        fail("The catalogue cites something that is no theorem in backticks, for " id ": " name)
        continue
      }
      name = substr(name, 2, length(name) - 2)
      print name >cited
      if (!(("SpoonbillCore." name) in exists))
        fail("The catalogue cites a theorem that does not exist: " name ", for " id)
    }
  }
  END {
    if (rows == 0) fail("The catalogue has no invariant")
    if (failed) exit 1
    print rows
  }
' "$formal/README.md")"
echo "$rows invariants, $(sort -u "$out/cited.txt" | wc -l | tr -d ' ') cited theorems, all exist"

echo "== 4/4 The Scala code answers as the models do"
(cd "$formal" && lake env lean --run Tables.lean "$tables" && lake env lean --run LifetimeTables.lean "$out/lifetime")
# sbt splits a command at its spaces, and a checkout may be in a directory with
# a space in its name. So the tables are named from the root, where sbt runs.
# A JAVA_HOME of the host would choose another JDK than the one of this shell.
(cd "$root" && env -u JAVA_HOME SBT_NATIVE_CLIENT=false sbt --batch --supershell=false \
  -Dsbt.server.autostart=false "core/Test/runMain spoonbill.core.formal.CheckCoreModels target/core-formal/tables" \
  "effect/Test/runMain spoonbill.effect.io.CheckFileSelection target/core-formal/lifetime/file-selection.tsv" \
  "effect/Test/runMain spoonbill.effect.CheckAcquisition target/core-formal/lifetime/acquisition.tsv" \
  "http/Test/runMain spoonbill.http.CheckCommitment target/core-formal/lifetime/commitment.tsv" \
  "spoonbill/Test/runMain spoonbill.server.internal.services.CheckConnection target/core-formal/lifetime/connection.tsv" \
  "spoonbill/Test/runMain spoonbill.server.internal.services.CheckListener target/core-formal/lifetime/listener.tsv" \
  "spoonbill/Test/runMain spoonbill.internal.CheckDownloadRelease target/core-formal/lifetime/download.tsv" \
  "zioHttp/Test/runMain spoonbill.zio.http.CheckResponseScope target/core-formal/lifetime/response-scope.tsv")

echo "The core invariants are verified."
