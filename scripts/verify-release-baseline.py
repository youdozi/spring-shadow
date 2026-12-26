#!/usr/bin/env python3
"""Compare the reactor libraries to byte-verified Maven Central releases."""

import argparse
from collections import Counter
from contextlib import ExitStack
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import time
from urllib.parse import unquote, urlsplit
from urllib.error import URLError
from urllib.request import urlopen
import xml.etree.ElementTree as ET
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
RELEASE = "0.8.0"
CENTRAL = ("https://maven-central.storage-download.googleapis.com/maven2/", "https://repo.maven.apache.org/maven2/")
MODULES = {
    "shadow-core": "32f9b0e6b38cbc96994534d834f6542abf092f74c383a0eea8a0c67dae4f14d2",
    "shadow-spring-boot-starter": "a71eb104ec012c179899d876d1fd267b1ccd469ec4bce7af30807b13a9d2c6de",
}
# The default performance baseline stays at 0.8.0. API checks also cover every later published release.
LATER_RELEASES = {
    "0.9.0": {
        "shadow-core": "e49f9fc505a4e5116dd010e230bc784d0a645ccea608c4012de59ba661b5aca4",
        "shadow-spring-boot-starter": "13e644219407b248eef1f05ecf02b357d25e4c1585ea0a1a660bb74d49129484",
    },
    "0.9.1": {
        "shadow-core": "4c28defae8a5faacd80b641f12a56138b6ab2e2d6e9ca86ac7ccc917ec90742a",
        "shadow-spring-boot-starter": "cffc3fd9bfb538eb2531e838c7671ca8f3d4917dff47887b47ae02a9b4e81163",
    },
    "0.10.0": {
        "shadow-core": "092e1c319c350525f6f91f23457c4ac66a9f151ebb3a87407bae910feac3b9fc",
        "shadow-spring-boot-starter": "5fafbebaded0b0ef4da400906d3e7403552c2bd0df8db0a7434f53601563c950",
    },
    "0.10.1": {
        "shadow-core": "33e8fdd2f44a0d9df90eaa248aef32ea81360bb434f75e24e8656a56f8e25559",
        "shadow-spring-boot-starter": "370d20fbece21c1ed1e17ca13c2aa7cc671b8971a959e42b32a430d406235885",
    },
    "0.10.2": {
        "shadow-core": "8769b063e644d54d0ce8a678b866c8d1bc71d55d53ce32020eaeb4065f1602b1",
        "shadow-spring-boot-starter": "d78a3aab98a4a6ee14486aa417f6b97c75d8baf3f7e8f203d98bbaa70313da7a",
    },
}
# These already skip late candidates, so fixed overload coverage has to stay within 3 points instead of rising.
SKIPS_LATE_CANDIDATES = {"0.10.0", "0.10.1", "0.10.2"}
DEPENDENCIES = {
    "opentelemetry-api": "921398d19e2723a356a4e86442daa8e7cb3d8edd84e97e44f5e34807e9b46c2a",
    "opentelemetry-context": "9ca2a322fbe6736c610086e2fecec8d292daca6fd755bd5670f751bb373c2b70",
}
JAPICMP = ("com/github/siom79/japicmp/japicmp/0.25.0/japicmp-0.25.0-jar-with-dependencies.jar",
           "3414e4ef03a4f70f309efd5e973cde65febca1d0d70fc54081592f6388f5f2bc")
PHASES = ("normal", "overload", "recovery")
LANES = ("direct", "fixed", "adaptive")
GOALS = (
    "overload_valid_at_least_55_percent",
    "overload_timeouts_at_most_one",
    "recovery_rate_95_within_12_seconds",
    "recovery_original_p95_at_most_30us",
    "fixed_normal_valid_at_least_99_percent",
    "fixed_overload_valid_above_baseline",
)
NS = 1_000_000_000


def fetch(directory, relative, expected):
    path = directory / relative.rsplit("/", 1)[-1]
    if not path.exists():
        for mirror in CENTRAL:
            try:
                with urlopen(mirror + relative, timeout=20) as response:
                    data = response.read(64 * 1024 * 1024 + 1)
                break
            except (URLError, TimeoutError) as unavailable:
                print(f"Maven Central endpoint unavailable for {path.name}: {unavailable}", flush=True)
        else:
            raise OSError(f"Both Maven Central endpoints failed for {relative}")
        if sha256(data).hexdigest() != expected:
            raise ValueError(f"Unexpected Maven Central bytes for {relative}")
        path.write_bytes(data)
    if sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"Unexpected local bytes for {path.name}")
    return path


def packaged_library(app, module):
    """The version, build JDK and class digests of one library inside a Spring Boot application JAR."""
    with ZipFile(app) as archive:
        name, = [name for name in archive.namelist()
                 if re.fullmatch(rf"BOOT-INF/lib/{module}-\d[^/]*\.jar", name)]
        with ZipFile(BytesIO(archive.read(name))) as library:
            manifest = library.read("META-INF/MANIFEST.MF").decode().splitlines()
            classes = {entry: sha256(library.read(entry)).hexdigest()
                       for entry in library.namelist() if entry.endswith(".class")}
    jdk, = [line for line in manifest if line.startswith("Build-Jdk-Spec: ")]
    if not classes:
        raise ValueError(f"{name} in {app} has no classes")
    return name.removeprefix(f"BOOT-INF/lib/{module}-").removesuffix(".jar"), jdk, classes


def compare_apps(release, released_app, candidate_app):
    """Prove that a mixed-version check runs two different builds, even while both have the same version number.

    Build both with the same JDK. Another compiler changes class files of the same source, which would hide that both
    applications run the same library.
    """
    changed = []
    for module in MODULES:
        version, released_jdk, released = packaged_library(released_app, module)
        if version != release:
            raise ValueError(f"{released_app} runs {module} {version}, not {release}")
        _, candidate_jdk, candidate = packaged_library(candidate_app, module)
        if released_jdk != candidate_jdk:
            raise ValueError(f"The applications need the same build JDK: {released_jdk}, {candidate_jdk}")
        changed += sorted(name for name in released.keys() | candidate.keys()
                          if released.get(name) != candidate.get(name))
    if not changed:
        raise ValueError(f"Both applications run the same library classes, so nothing would test {release} "
                         "against another build")
    print(f"{candidate_app.name} differs from {released_app.name} in {len(changed)} library classes, "
          f"including {', '.join(changed[:3])}")


def compare_api(output, release, baseline, candidate):
    tool = fetch(output, *JAPICMP)
    command = ["java", "-jar", str(tool), "-a", "protected", "--only-modified",
               "--error-on-binary-incompatibility", "--error-on-source-incompatibility",
               "--ignore-missing-classes",
               "--old", ";".join(map(str, baseline)), "--new"]
    result = subprocess.run([*command, ";".join(map(str, candidate))], text=True, capture_output=True, timeout=30)
    (output / f"api-{release}.txt").write_text(result.stdout + result.stderr)
    result.check_returncode()
    broken = output / "mutated-shadow-core.jar"
    with ZipFile(candidate[0]) as source, ZipFile(broken, "w") as target:
        removed = "local/shadow/Shadow.class"
        assert removed in source.namelist()
        for item in source.infolist():
            if item.filename != removed:
                target.writestr(item, source.read(item))
    mutation = subprocess.run([*command, ";".join(map(str, (broken, candidate[1])))],
                              text=True, capture_output=True, timeout=30)
    (output / f"api-mutation-{release}.txt").write_text(mutation.stdout + mutation.stderr)
    assert mutation.returncode == 1 and "REMOVED CLASS: PUBLIC" in mutation.stdout and "local.shadow.Shadow" in mutation.stdout


def percentile(values, percent):
    return sorted(values)[(len(values) * percent + 99) // 100 - 1] if values else None


def window_stats(folder, rows, rate):
    result = {}
    windows = [row for row in rows if "window" in row]
    assert [row["window"] for row in windows] == list(PHASES)
    for window in windows:
        phase, seconds = window["window"], window["seconds"]
        cutoff, planned = seconds * NS, seconds * rate
        assert window["rate"] == rate
        lanes = {}
        for lane in LANES:
            raw = (folder / f"{phase}-{lane}.bin").read_bytes()
            durations, delays, buckets, statuses, started, late = [], [], [0] * seconds, Counter(), 0, 0
            assert len(raw) == planned * struct.calcsize(">qqB")
            for index, (begin, end, status) in enumerate(struct.iter_unpack(">qqB", raw)):
                statuses[status] += 1
                assert 1 <= status <= 6
                if status >= 4:
                    assert begin == end == 0
                    continue
                due, next_due = index * NS // rate, (index + 1) * NS // rate
                assert due <= begin < next_due and begin <= end
                buckets[begin // NS] += 1
                delays.append(begin - due)
                durations.append(end - begin)
                started += 1
                late += end >= cutoff
            metrics = {"planned": planned, "started": started, "completed_in_window": started - late,
                       "completed_after_window": late, "original_errors": statuses[2], "original_wrong": statuses[3],
                       "scheduler_missed": statuses[4], "mailbox_busy": statuses[5], "worker_missed": statuses[6],
                       "catch_up": 0, "starts_per_second": buckets, "p95_ns": percentile(durations, 95),
                       "start_lag_p95_ns": percentile(delays, 95), "sha256": sha256(raw).hexdigest()}
            if lane != "direct":
                comparison, = [row for row in rows if row.get("phase") == phase and row.get("variant") == lane
                               and "offered" in row]
                assert comparison["offered"] == started and comparison["unoffered"] == planned - started
                assert comparison["original_errors"] == statuses[2]
                metrics["coverage"] = comparison["valid"] / started if started else 0
                metrics["comparison"] = comparison
                metrics["timeouts"] = next((row["count"] for row in rows
                                            if row.get("outcome") == "TIMED_OUT"
                                            and row.get("variant") == f"{phase}/{lane}"), 0)
            lanes[lane] = metrics
        raw = (folder / f"{phase}-telemetry.bin").read_bytes()
        samples = list(struct.iter_unpack(">qdqii", raw))
        assert len(samples) == seconds * 20
        result[phase] = {
            "window": window, "lanes": lanes, "adaptive_rate_95_ms": next(
                (elapsed / 1e6 for elapsed, sample, *_ in samples if sample >= .95), None),
            "adaptive_queue_peak": max(row[4] for row in samples), "fixed_queue_peak": max(row[3] for row in samples),
            "adaptive_valid_observed_through_window": max((row[2] for row in samples if row[0] < cutoff), default=0),
            "telemetry_sha256": sha256(raw).hexdigest(),
            "resources": [row for row in rows if row.get("resource_phase") == phase],
        }
    return result


def evaluate_comparison(runs, deviations, seconds, rate, allocation, *, exact=False, required_goals=(),
                        baseline_release=RELEASE):
    unknown = set(required_goals) - set(GOALS)
    if unknown:
        raise ValueError(f"Unknown required goals: {sorted(unknown)}")
    current = runs["candidate"]["windows"]
    recovery = current["recovery"]["adaptive_rate_95_ms"]
    adaptive = current["overload"]["lanes"]["adaptive"]
    recovery_p95 = current["recovery"]["lanes"]["adaptive"]["p95_ns"]
    goals = {"overload_valid_at_least_55_percent": adaptive["coverage"] >= .55,
             "overload_timeouts_at_most_one": adaptive["timeouts"] <= 1,
             "recovery_rate_95_within_12_seconds": recovery is not None and recovery <= 12_000,
             "recovery_original_p95_at_most_30us": recovery_p95 is not None and recovery_p95 <= 30_000,
             "fixed_normal_valid_at_least_99_percent": current["normal"]["lanes"]["fixed"]["coverage"] >= .99}
    regressions = []
    if "baseline" in runs:
        previous = runs["baseline"]["windows"]
        if baseline_release not in SKIPS_LATE_CANDIDATES:
            goals["fixed_overload_valid_above_baseline"] = (
                current["overload"]["lanes"]["fixed"]["coverage"] > previous["overload"]["lanes"]["fixed"]["coverage"])
        for phase in PHASES:
            for lane in ("fixed", "adaptive"):
                old = previous[phase]["lanes"][lane]
                new = current[phase]["lanes"][lane]
                if new["coverage"] + .03 < old["coverage"]:
                    regressions.append(f"{phase}/{lane} lost more than 3 percentage points of valid coverage")
                if new["p95_ns"] is None or old["p95_ns"] is None or new["p95_ns"] > old["p95_ns"] * 1.25 + 5_000:
                    regressions.append(f"{phase}/{lane} original p95 exceeded the regression allowance")
    required_goal_failures = [name for name in required_goals if not goals.get(name)]
    result = {"seconds": seconds, "rate": rate, "cpu_sets": allocation, "goals": goals,
              "required_goals": list(required_goals), "required_goal_failures": required_goal_failures,
              "deviations": deviations, "regressions": regressions, "runs": runs}
    correctness_failures = any("incorrect" in item for item in deviations)
    failed = bool(correctness_failures or regressions or required_goal_failures
                  or (exact and (deviations or not all(goals.values()))))
    return result, failed


def compare_performance(args, baseline, candidate):
    output = args.out
    dependencies = [fetch(output, f"io/opentelemetry/{module}/1.68.0/{module}-1.68.0.jar", digest)
                    for module, digest in DEPENDENCIES.items()]
    classes = output / "classes"
    classes.mkdir()
    subprocess.run(["javac", "-cp", os.pathsep.join(map(str, [*baseline, *dependencies])),
                    "-d", classes, ROOT / "scripts/ShadowSoak.java"], check=True)
    libraries = {"candidate": candidate} if args.candidate_only else {"baseline": baseline, "candidate": candidate}
    cpus = sorted(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else []
    if args.isolated and len(cpus) < len(libraries) * 2:
        raise ValueError("The comparison requires two distinct available CPUs per JVM")
    allocation = {}
    with ExitStack() as stack:
        processes = {}
        for index, (label, jars) in enumerate(libraries.items()):
            folder = output / label
            folder.mkdir()
            log = stack.enter_context((folder / "run.jsonl").open("w"))
            allocation[label] = cpus[index * 2:index * 2 + 2] if args.isolated else []
            affinity = ["taskset", "-c", ",".join(map(str, allocation[label]))] if args.isolated else []
            processes[label] = subprocess.Popen([
                *affinity, "java", "-Xms64m", "-Xmx128m", "-Dshadow.public.starter=true",
                f"-Dshadow.pacing.dir={folder}", f"-Xlog:gc*,safepoint:file={folder / 'jvm.log'}:time,uptimemillis,tags",
                "-cp", os.pathsep.join(map(str, [classes, *jars, *dependencies])),
                "ShadowSoak", str(args.seconds), str(args.rate), "independent",
            ], stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + args.seconds + 90
            while any(proc.poll() is None for proc in processes.values()):
                if any(proc.poll() not in (None, 0) for proc in processes.values()) or time.monotonic() > deadline:
                    raise ValueError("An independent JVM failed or exceeded the measurement deadline")
                time.sleep(1)
            failures = {label: proc.returncode for label, proc in processes.items() if proc.returncode}
            if failures:
                raise ValueError(f"Independent JVM exit codes {failures}. See the per-JVM run.jsonl files.")
        finally:
            for proc in processes.values():
                if proc.poll() is None:
                    proc.kill()
                proc.wait()
    runs = {}
    deviations = []
    for label, jars in libraries.items():
        folder = output / label
        rows = [json.loads(line) for line in (folder / "run.jsonl").read_text().splitlines()]
        for key, jar in zip(("core_code_source", "starter_code_source"), jars, strict=True):
            location = urlsplit(rows[0][key])
            assert location.scheme == "file" and not location.netloc and Path(unquote(location.path)).resolve() == jar
        assert rows[-1]["phase"] == "closed" and rows[-1]["seconds"] >= args.seconds
        assert rows[-1]["shadow_threads"] == 0
        stats = window_stats(folder, rows, args.rate)
        assert sum(row["window"]["seconds"] for row in stats.values()) == args.seconds
        for phase, row in stats.items():
            for lane, counts in row["lanes"].items():
                if counts["original_errors"] or counts["original_wrong"]:
                    deviations.append(f"{label}/{phase}/{lane} produced incorrect original responses")
                if any(count != args.rate for count in counts["starts_per_second"]) or counts["completed_after_window"]:
                    deviations.append(f"{label}/{phase}/{lane} has missing starts or late completions")
                if lane != "direct" and counts["comparison"]["incorrect_comparisons"]:
                    deviations.append(f"{label}/{phase}/{lane} produced incorrect comparisons")
        runs[label] = {"windows": stats, "closed": rows[-1],
                       "shutdown_threads_wait_ns": next((row["shutdown_threads_wait_ns"] for row in rows
                                                        if "shutdown_threads_wait_ns" in row), None),
                       "inputs": {jar.name: sha256(jar.read_bytes()).hexdigest() for jar in [*jars, *dependencies]}}
    result, failed = evaluate_comparison(runs, deviations, args.seconds, args.rate, allocation,
                                         exact=args.exact, required_goals=args.require_goal,
                                         baseline_release=args.release)
    (output / "comparison.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps({**result, "runs": list(runs)}))
    return failed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["api", "apps", "performance"])
    parser.add_argument("--out", type=Path, help="Evidence directory, required except for the apps check")
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--rate", type=int, default=120)
    parser.add_argument("--isolated", action="store_true")
    parser.add_argument("--candidate-only", action="store_true")
    parser.add_argument("--release", choices=[RELEASE, *LATER_RELEASES], default=RELEASE,
                        help="Published baseline for the performance comparison and the released version for the apps check")
    parser.add_argument("--released-app", type=Path, help="Spring Boot JAR built from the --release source")
    parser.add_argument("--candidate-app", type=Path, help="Spring Boot JAR built from this checkout")
    parser.add_argument("--exact", action="store_true")
    parser.add_argument("--require-goal", action="append", choices=GOALS, default=[])
    args = parser.parse_args()
    if args.mode == "apps":
        if not (args.released_app and args.candidate_app):
            parser.error("The apps check requires --released-app and --candidate-app")
        compare_apps(args.release, args.released_app, args.candidate_app)
        return 0
    if not args.out:
        parser.error("--out is required")
    args.out = args.out.resolve()
    args.out.mkdir(parents=True, exist_ok=True)
    version = ET.parse(ROOT / "pom.xml").findtext("{*}version")
    releases = {RELEASE: MODULES, **LATER_RELEASES}
    if args.mode == "api":
        args.release = RELEASE
    baseline = [fetch(args.out, f"io/github/youdozi/{name}/{args.release}/{name}-{args.release}.jar", digest)
                for name, digest in releases[args.release].items()]
    candidate = [(ROOT / name / "target" / f"{name}-{version}.jar").resolve(strict=True) for name in MODULES]
    published = {digest for modules in releases.values() for digest in modules.values()}
    if any(sha256(jar.read_bytes()).hexdigest() in published for jar in candidate):
        raise ValueError("A candidate JAR is a published JAR, not a build of this checkout")
    if args.mode == "api":
        compare_api(args.out, RELEASE, baseline, candidate)
        for release, modules in LATER_RELEASES.items():
            jars = [fetch(args.out, f"io/github/youdozi/{name}/{release}/{name}-{release}.jar", digest)
                    for name, digest in modules.items()]
            compare_api(args.out, release, jars, candidate)
        return 0
    return compare_performance(args, baseline, candidate)


if __name__ == "__main__":
    raise SystemExit(main())
