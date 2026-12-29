"""Recompile one changed machine at a time and run the original suites."""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile


def main(catalog, model, classes, compiler, dependencies):
    model = Path(model)
    data = runpy.run_path(catalog, init_globals={"model": model})
    mutations = data["P"]
    limit = int(os.environ.get("PROBE_LIMIT", len(mutations)))
    if limit < 1:
        sys.exit("PROBE_LIMIT must be positive")
    for machine, name, before, _ in mutations:
        if (model / (machine + ".scala")).read_text().count(before) != 1:
            sys.exit(f"Expected one match in {machine} for {name}")

    out = Path(tempfile.mkdtemp(prefix="mutants-"))
    cp = os.pathsep.join([classes, dependencies])
    java = ["java", "-XX:ActiveProcessorCount=2", "-Xss4m"]

    def check(index):
        machine, name, before, after = mutations[index]
        dest = out / str(index)
        dest.mkdir()
        source = dest / (machine + ".scala")
        source.write_text((model / source.name).read_text().replace(before, after))
        with (dest / "compile.log").open("w") as log:
            subprocess.run(java + [
                "-cp", compiler, "dotty.tools.dotc.Main", "-color:never",
                "-classpath", cp, "-d", str(dest), "-language:implicitConversions,higherKinds",
                str(source),
            ], stdout=log, stderr=subprocess.STDOUT, timeout=120, check=True)
        result = subprocess.run(java + [
            "-cp", os.pathsep.join([str(dest), cp]), "org.scalatest.tools.Runner",
            "-R", classes, "-oW",
        ], capture_output=True, text=True, timeout=120)
        (dest / "tests.log").write_text(result.stdout + result.stderr)
        if "aborted 0" in result.stdout:
            if result.returncode == 1 and "*** FAILED ***" in result.stdout:
                return True
            if result.returncode == 0 and "All tests passed." in result.stdout:
                return False
        raise RuntimeError(f"Unexpected test result for {name}, see {dest}/tests.log")

    n = min(limit, len(mutations))
    print(f"{model.parent.name}, testing {n} of {len(mutations)} changes in {out}", flush=True)
    with ThreadPoolExecutor(max_workers=3) as pool:
        caught = list(pool.map(check, range(n)))
    print(f"{sum(caught)} of {n} planted defects caught")
    for index, failed in enumerate(caught):
        if not failed:
            machine, name, _, _ = mutations[index]
            print(f"  Survived in {machine}, {name}")


if __name__ == "__main__":
    main(*sys.argv[1:])
