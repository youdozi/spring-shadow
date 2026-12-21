from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

seconds = int(sys.argv[1])
name = sys.argv[2]
assert (seconds, name) in {(90, "pilot"), (3660, "soak")}
if name == "soak":
    pilot = json.loads(Path("evidence/pilot/verification.json").read_text())
    assert pilot["seconds"] == 90 and pilot["verdict"] == "pass"

assigned = sorted(os.sched_getaffinity(0))
if len(assigned) < 4:
    raise SystemExit(f"Four distinct available CPUs are required for the two processes; found {len(assigned)}.")
output = Path("evidence") / name
output.mkdir(parents=True)
dependencies = sorted(Path("inputs/dependencies").glob("*.jar"), reverse=True)
assert len(dependencies) == 6
state = {"seconds": seconds, "epoch_seconds": time.time(), "cpu_sets": {},
         "inputs": {file.name: hashlib.sha256(file.read_bytes()).hexdigest()
                    for file in [*dependencies, Path("inputs/improved.jar"), Path("inputs/legacy.jar"), Path("inputs/starter.jar")]}}
results = {}
with ExitStack() as stack:
    runs = {}
    try:
        for n, label in enumerate(("improved", "legacy")):
            directory = output / label
            directory.mkdir()
            cpus = assigned[2*n:2*n+2]
            state["cpu_sets"][label] = cpus
            libraries = [Path(f"inputs/{label}.jar")]
            if label == "improved":
                libraries.append(Path("inputs/starter.jar"))
            cp = ":".join(map(str, [Path("classes"), *libraries, *dependencies]))
            args = ["taskset", "-c", ",".join(map(str, cpus)), "java", "-Xms64m", "-Xmx128m",
                    f"-Dshadow.pacing.dir={directory}", f"-Dshadow.public.starter={label == 'improved'}",
                    f"-Xlog:gc*,safepoint:file={directory / 'jvm.log'}:time,uptimemillis,tags",
                    "-cp", cp, "ShadowSoak", str(seconds), "120", "capacity"]
            log = stack.enter_context((directory / "run.jsonl").open("xb"))
            runs[label] = subprocess.Popen(args, stdout=log, stderr=log)
        (output / "processes.json").write_text(json.dumps(state, indent=2) + "\n")
        print(time.strftime("%FT%TZ", time.gmtime()), name, state["cpu_sets"], flush=True)
        while True:
            results = {label: proc.poll() for label, proc in runs.items()}
            if any(code not in (0, None) for code in results.values()):
                raise SystemExit(f"JVM failure {results}")
            if all(code == 0 for code in results.values()):
                break
            time.sleep(5 if name == "pilot" else 15)
    finally:
        for proc in runs.values():
            if proc.poll() is None:
                proc.terminate()
        for proc in runs.values():
            proc.wait(timeout=15)
(output / "closed.json").write_text(json.dumps(results) + "\n")
