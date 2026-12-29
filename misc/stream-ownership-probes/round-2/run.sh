#!/usr/bin/env bash
# Second review, 2026-12-28. See ../README.md.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
source "$here/../common.sh"
modules=(effect zio2 ce3 zio ce2 monix)
prepare "${modules[@]}" fs2ce3
models
for v in written changed; do
  shim=ModelText
  if [[ $v == changed ]]; then shim=ModelPatched; fi
  compile effect "$v/classes" '' "$v"/stream-scope-model/*.scala "$here"/{"$shim",Walk,Trial,Check,Cost,Native,NativeCheck}.scala
done

api() {
  local f n expected actual
  for f in "$here"/api/*.scala; do
    n=$(basename "$f" .scala)
    expected=$(sed -n '1s,^// expected: \([^.]*\)\..*,\1,p' "$f")
    if compile effect "api-$n" written/classes "$f" > "api-$n.log" 2>&1; then
      actual=compiles
    elif grep -q 'Error:' "api-$n.log"; then
      actual='does not compile'
    else
      cat "api-$n.log" >&2
      exit 1
    fi
    echo "$n $actual (expected $expected)"
    [[ $actual == "$expected" ]] || exit 1
  done
}

for step in "${@:-model}"; do
  case "$step" in
    model) for v in written changed; do check_model "$v"; walk "$v" 3000000; done ;;
    api) api ;;
    trial)
      for v in written changed; do
        for part in required doubts programs; do
          run effect "$v/classes" 4 2g "$proposal.Check" "$part" "$seconds" | tee "$v/$part.log"
        done
      done ;;
    native)
      for v in written changed; do
        for m in "${modules[@]}"; do
          backend "$v" "$m"
          run "$m" "$v/on-$m:$v/classes" 3 2g "$proposal.HostMain" "$seconds" | tee "$v/native-$m.log"
        done
      done
      for m in zio2 ce3; do
        module=zio2
        if [[ $m == ce3 ]]; then module=fs2-ce3; fi
        compile "$module" "today-$m" '' "$here/backends/today-$m.scala"
        run "$module" "today-$m" 3 2g probe.TodayNative | tee "today-$m.log"
      done ;;
    cost)
      for part in values wide; do
        for v in written changed; do
          run effect "$v/classes" 3 2g "$proposal.Cost" "$part" | tee "$v/cost-$part.log"
        done
      done ;;
    plant) for v in written changed; do plant "$v" "$here/plant.py"; done ;;
    follow-up)
      for m in effect ce3 zio2; do
        case "$m" in
          effect) probe=More; stop='' ;;
          ce3) probe=Self; stop=cats.effect.IO.canceled ;;
          zio2) probe=Self; stop=zio.ZIO.interrupt ;;
        esac
        sed "s/SELFSTOP/$stop/" "$here/follow-up/$probe.scala" > "$m.scala"
        follow_up "$m" "$probe" "$m.scala"
      done ;;
    *) echo "Choose model, api, trial, native, cost, plant or follow-up" >&2; exit 2 ;;
  esac
done
