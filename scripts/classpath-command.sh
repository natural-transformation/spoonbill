# shellcheck shell=bash
# Source this file. It prints the sbt command that writes a checkout's absolute
# classpath on one log line, the line the benchmark and browser scripts read.
#
# sbt 1 builds print it with `export <project>/<Config>/fullClasspath`. sbt 2
# prints virtual references (`${OUT}/...`) there instead, so sbt 2 builds of this
# repository define `<project>/<Config>/printClasspath` (see build.sbt). Historical
# checkouts stay on sbt 1, so comparisons pick the command per checkout.
#
# Usage: classpath_command <checkout> <project>/<Config>
# <checkout> is resolved from the current directory: after `cd "$checkout"`,
# pass `.`, or a relative checkout path would be looked up twice.
classpath_command() {
  local properties="$1/project/build.properties"
  # Refuse rather than guess: falling back to `export` on an sbt 2 checkout
  # yields virtual references instead of a classpath.
  if [[ ! -f "$properties" ]]; then
    echo "classpath_command: no $properties" >&2
    return 1
  fi
  if grep -qE '^sbt\.version=2\.' "$properties"; then
    printf '%s/printClasspath\n' "$2"
  else
    printf 'export %s/fullClasspath\n' "$2"
  fi
}
