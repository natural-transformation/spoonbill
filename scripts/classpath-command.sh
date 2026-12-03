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
classpath_command() {
  if grep -qE '^sbt\.version=2\.' "$1/project/build.properties"; then
    printf '%s/printClasspath\n' "$2"
  else
    printf 'export %s/fullClasspath\n' "$2"
  fi
}
