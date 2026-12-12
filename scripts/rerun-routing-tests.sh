#!/usr/bin/env bash
# Run from the repository root with nix develop --no-write-lock-file --command bash scripts/rerun-routing-tests.sh
set -euo pipefail
: "${IN_NIX_SHELL:?Run this script in the repository Nix shell}"

# Keep the entire run, including the subject above a repeated ScalaTest
# case name and the full stack trace. Run each suite even if the other fails.
mkdir -p target
logs=$(mktemp -d target/spoonbill-routing.XXXXXXXX)
echo "Routing and JDBC test logs in $logs"
status=0
for target in effect browserAuthExample; do
  if [[ $target == effect ]]; then
    suite=spoonbill.effect.StreamRoutingDispatchSpec
  else
    suite=example.browserauth.JdbcAccountsSpec
  fi
  # Invoke ScalaTest directly so every rerun executes the cases even when
  # sbt can reuse a previous test result.
  sbt --batch --supershell=false -Dsbt.server.autostart=false "$target/Test/printClasspath" > "$logs/$target.build" 2>&1 || {
    cat "$logs/$target.build" >&2
    exit 1
  }
  classpath=$(grep '^/.*target/.*:' "$logs/$target.build")
  [[ $classpath != *$'\n'* ]] || { echo "Expected one test classpath for $target" >&2; exit 1; }
  runner=(java -cp "$classpath" org.scalatest.tools.Runner -oDFW -s "$suite")
  if [[ $target == browserAuthExample ]]; then
    runner=(bash scripts/with-test-postgres.sh "${runner[@]}")
  fi
  "${runner[@]}" 2>&1 | tee "$logs/$target.log" || status=1
done
exit "$status"
