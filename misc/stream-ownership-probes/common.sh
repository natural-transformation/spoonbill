# Shared by the archived review runners. Run in the JDK 21 Nix shell.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
repo=$(cd "$root/../.." && pwd -P)
base=2124fe2aaed89951bad142d9259f4a81464fad24
proposal=spoonbill.effect.proposal
work=$(mktemp -d "${TMPDIR:-/tmp}/spoonbill-probes.XXXXXXXX")
work=$(cd "$work" && pwd -P)
printf 'Probe output in %s\n' "$work"
export TMPDIR="$work"
seconds=${PROBE_SECONDS:-6}
[[ $seconds =~ ^[1-9][0-9]*$ ]] || { echo 'PROBE_SECONDS must be a positive integer' >&2; exit 2; }

classpath() {
  cat "$build/target/out/jvm/scala-3.3.9/spoonbill-$1/test-classpath.txt"
}

prepare() {
  local tasks=() module library maven file dir artifact
  if [[ -n ${PROBE_BASE:-} ]]; then
    # Read a previous pinned build without writing to it.
    build=$(cd "$PROBE_BASE" && pwd -P)
  else
    build="$work/base"
    mkdir "$build"
    git -C "$repo" archive "$base" | tar -xf - -C "$build"
    for module in "$@"; do tasks+=("$module/Test/printClasspath"); done
    (cd "$build" && sbt --batch --supershell=false -Dsbt.server.autostart=false "${tasks[@]}") \
      > "$work/build.log" 2>&1 || { tail -60 "$work/build.log" >&2; exit 1; }
  fi
  cd "$work"
  # Find the Maven cache that sbt used, on either macOS or Linux.
  compiler=${PROBE_COMPILER_CP:-}
  if [[ -z $compiler ]]; then
    library=$(classpath effect | tr ':' '\n' | grep '/scala3-library_3/3.3.9/scala3-library_3-3.3.9.jar$')
    maven=${library%/scala-lang/scala3-library_3/*}
    for artifact in scala-lang/{scala3-compiler_3,scala3-interfaces,scala3-library_3,tasty-core_3}/3.3.9 \
                    scala-lang/scala-library/2.13.18 scala-lang/modules/scala-asm/9.9.0-scala-1 \
                    scala-sbt/compiler-interface/1.12.0; do
      dir=${artifact%/*}
      file="$maven/$artifact/${dir##*/}-${artifact##*/}.jar"
      [[ -f $file ]] || { echo "Missing $file. Supply PROBE_COMPILER_CP." >&2; exit 1; }
      compiler="${compiler:+$compiler:}$file"
    done
  fi
}

# These two reviews used different, now superseded, models. Reconstruct
# both variants in new directories, leaving each original source untouched.
models() {
  mkdir -p written/stream-scope-model
  cp "$root"/shared/*.scala "$here"/model/*.scala written/stream-scope-model/
  cp -R written changed
  (cd changed && git apply "$here/1-model.diff")
}

compile() {
  local module=$1 dest=$2 front=$3 cp
  shift 3
  cp=$(classpath "$module")
  mkdir -p "$dest"
  java "-Djava.io.tmpdir=$work" -Xss4m -XX:ActiveProcessorCount=3 -cp "$compiler" dotty.tools.dotc.Main -color:never \
    -language:implicitConversions,higherKinds,postfixOps -Ykind-projector \
    -classpath "${front:+$front:}$cp" -d "$dest" "$@"
}

run() {
  local module=$1 front=$2 cpus=$3 memory=$4 cp
  shift 4
  cp=$(classpath "$module")
  java "-Djava.io.tmpdir=$work" -Xss2m "-Xmx$memory" "-XX:ActiveProcessorCount=$cpus" -cp "$front:$cp" "$@"
}

# Each backend defines its own HostMain, so give it a separate classpath.
backend() {
  local v=$1 module=$2
  if [[ ! -d $v/on-$module ]]; then
    compile "$module" "$v/on-$module" "$v/classes" "$here/backends/$module.scala"
  fi
}

follow_up() {
  local m=$1 probe=$2 source=$3 cp="changed/on-$1:changed/classes" n
  backend changed "$m"
  compile "$m" "extra-$m" "$cp" "$source"
  for n in 1 2 3; do
    echo "$m run $n"
    run "$m" "extra-$m:$cp" 3 2g "$proposal.$probe" | tee "follow-up-$m-$n.log"
  done
}

check_model() {
  local variant=$1
  run effect "$variant/classes" 3 2g org.scalatest.tools.Runner -R "$variant/classes" -oW \
    | tee "$variant/tests.log"
}

walk() {
  local variant=$1 cap=$2 size
  for size in '1 1' '2 1' '1 2'; do
    run effect "$variant/classes" 2 5g "$proposal.Walk" $size "$cap" \
      | tee "$variant/walk-${size// /-}.log"
  done
}

plant() {
  local v=$1 catalog=$2
  python3 -I "$root/mutate.py" "$catalog" "$work/$v/stream-scope-model" "$work/$v/classes" \
    "$compiler" "$(classpath effect)"
}
