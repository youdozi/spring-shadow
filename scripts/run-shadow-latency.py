#!/usr/bin/env python3
import argparse
from collections import Counter
from datetime import datetime
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("shadow_load", ROOT / "scripts/run-shadow-load.py")
LOAD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(LOAD)
JFR_EVENTS = ("shadow.BurstCall", "jdk.JavaMonitorEnter", "jdk.ThreadPark", "jdk.ClassLoad",
              "jdk.Compilation", "jdk.GarbageCollection", "jdk.SafepointBegin", "jdk.ExecuteVMOperation",
              "jdk.ExecutionSample")


def timestamp_ns(value):
    seconds = value.split(".")[0] if "." in value else value.rstrip("Z")
    part = re.search(r"\.(\d+)", value)
    return int(datetime.fromisoformat(seconds + "+00:00").timestamp()) * 10**9 + (
        int(part[1].ljust(9, "0")) if part else 0)


def duration_ns(value):
    return round(float(value[2:-1]) * 10**9)


def diagnose(trace, jfr):
    obj = json.loads(subprocess.check_output([jfr, "print", "--json", "--stack-depth", "24", "--events",
                                               ",".join(JFR_EVENTS), str(trace)], text=True, timeout=30))
    events = []
    for item in obj["recording"]["events"]:
        values = item["values"]
        start = timestamp_ns(values["startTime"])
        end = start + duration_ns(values.get("duration", "PT0S"))
        thread = (values.get("eventThread") or values.get("sampledThread") or {}).get("javaThreadId")
        events.append((item["type"], start, end, thread, values))
    calls = []
    for name, start, end, thread, values in events:
        if name != "shadow.BurstCall":
            continue
        local = Counter()
        global_events = Counter()
        contention = Counter()
        for event, left, right, other_thread, details in events:
            if event == name or left > end or right < start:
                continue
            if event in ("jdk.GarbageCollection", "jdk.SafepointBegin", "jdk.ExecuteVMOperation", "jdk.Compilation"):
                global_events[event] += 1
            if other_thread != thread:
                continue
            local[event] += 1
            if event in ("jdk.JavaMonitorEnter", "jdk.ThreadPark"):
                frames = (details.get("stackTrace") or {}).get("frames", [])
                stack = []
                for frame in frames:
                    method = frame["method"]
                    class_name = method["type"]["name"].replace("/", ".")
                    class_name = re.sub(r"\$\$Lambda.*", "$$Lambda", class_name)
                    if class_name.startswith(("local.shadow.", "java.util.concurrent.", "java.security.",
                                              "io.micrometer.", "sun.security.")):
                        stack.append(class_name + "." + method["name"])
                lock = details.get("monitorClass") or details.get("parkedClass") or {}
                key = lock.get("name", "") + " " + " > ".join(stack[:8])
                contention[key] += max(0, min(end, right) - max(start, left))
        calls.append({"burst": values["round"], "order": values["order"], "jfr_ns": end - start,
                      "thread_cpu_ns": values["cpuNanos"], "thread_events": dict(local),
                      "global_overlap": dict(global_events), "contention_ns": dict(contention)})
    if not calls:
        raise RuntimeError("No diagnostic call events were captured")
    return sorted(calls, key=lambda value: (value["burst"], value["order"]))


def extract_classpath(root, source, temp, env):
    jars = list((root / "order-sample/target").glob("order-sample-*.jar"))
    if len(jars) != 1:
        raise RuntimeError(f"Build {root} first with mvn clean verify")
    temp.mkdir()
    with zipfile.ZipFile(jars[0]) as jar:
        for member in jar.namelist():
            if member.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                jar.extract(member, temp)
    cp = os.pathsep.join(str(temp / name) for name in ("classes", "BOOT-INF/classes", "BOOT-INF/lib/*"))
    subprocess.run(["javac", "-cp", cp, "-d", str(temp / "classes"), str(source)],
                   cwd=temp, env=env, check=True, timeout=30)
    return cp


def percentiles(samples):
    ordered = sorted(samples)
    return {"n": len(samples), **{f"p{p}": ordered[math.ceil(len(samples) * p / 100) - 1]
                                  for p in (50, 95, 99, 100)}}


def summarize(results):
    groups = {}
    for build in {r["build"] for r in results}:
        groups[build] = {}
        for condition in ("first", "warmed"):
            matched = [r for r in results if r["build"] == build and r["condition"] == condition]
            if not matched:
                continue
            raw = [sample for r in matched for sample in r["burst_response_ns"]]
            concurrent = [sample for r in matched for sample in r["burst_response_ns"][1:]]
            legacy = [sample for r in matched for sample in
                      [r["burst_response_ns"][0] + r["burst_start_offsets_ns"][0], *r["burst_response_ns"][1:]]]
            groups[build][condition] = {label: percentiles(values)
                                        for label, values in (("method", raw), ("concurrent", concurrent), ("legacy", legacy))}
    return groups


def main():
    parser = argparse.ArgumentParser(description="Compare first and warmed 33-request report bursts on loopback")
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--previous", type=Path, required=True)
    parser.add_argument("--callback-control", type=Path, help="Optional build with only the circuit callback fix")
    parser.add_argument("--without-current", action="store_true", help="Measure reference builds only")
    parser.add_argument("--direct-burst-release", action="store_true",
                        help="Opt in to waking each burst caller directly")
    parser.add_argument("--source-zgc", action="store_true",
                        help="Use ZGC for the SOURCE JVM only")
    parser.add_argument("--repeats", type=int, default=6)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--diagnostics", type=Path, help="Private directory for JFR recordings")
    args = parser.parse_args()
    if args.repeats < 1 or not 1 <= args.rounds <= 4:
        parser.error("Use positive repeats and 1–4 rounds per JVM")
    roots = {"baseline": args.baseline.resolve(), "previous": args.previous.resolve()}
    if not args.without_current:
        roots["current"] = ROOT
    if args.callback_control:
        roots["callback_only"] = args.callback_control.resolve()
    env = {key: value for key, value in os.environ.items() if not key.startswith(("SPRING_", "SHADOW_", "LOADER_"))
           and key not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH")}
    out = args.out.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    results = []
    errors = []
    jfr = None
    if args.diagnostics:
        args.diagnostics = args.diagnostics.resolve()
        args.diagnostics.mkdir(parents=True, exist_ok=True)
        jfr = str(Path(subprocess.check_output(["java", "-XshowSettings:properties", "-version"],
                                               stderr=subprocess.STDOUT, text=True)
                       .split("java.home = ", 1)[1].splitlines()[0]) / "bin/jfr")
        settings = args.diagnostics / "burst.jfc"
        subprocess.run([jfr, "configure", "--input", "profile", "--output", str(settings),
                        "jdk.JavaMonitorEnter#threshold=0ms", "jdk.ThreadPark#threshold=0ms",
                        "jdk.ClassLoad#enabled=true", "jdk.ExecutionSample#period=1ms",
                        "+shadow.BurstCall#enabled=true"], check=True)
    with tempfile.TemporaryDirectory(prefix="shadow-burst-latency-") as folder:
        temp = Path(folder)
        paths = {build: extract_classpath(root, LOAD.SOURCE, temp / build, env) for build, root in roots.items()}
        builds = list(roots)
        for repetition in range(args.repeats):
            order = builds[repetition % len(builds):] + builds[:repetition % len(builds)]
            if (repetition // len(builds)) % 2:
                order.reverse()
            for position, build in enumerate(order, 1):
                print(f"Repeat {repetition + 1}, order {position}: {build}", flush=True)
                flags = [f"-Dshadow.load.burst.rounds={args.rounds}"]
                if args.direct_burst_release:
                    flags.append("-Dshadow.load.burst.direct-release=true")
                if args.source_zgc:
                    flags.append("-XX:+UseZGC")
                if jfr:
                    trace = args.diagnostics / f"{repetition + 1}-{build}.jfr"
                    flags += ["-Dshadow.load.burst.diagnostics=true",
                              f"-XX:StartFlightRecording=settings={settings},filename={trace},dumponexit=true"]
                command = ["java", "-Xms64m", "-Xmx256m", *flags, "-cp", paths[build],
                           "local.shadow.boot.ShadowLoad", "remote", "delivery-burst", str(LOAD.CONTRACT)]
                stdout, stderr, code = LOAD.run(command, temp, env)
                bursts = [row for row in LOAD.rows(stdout) if row["phase"] == "burst"]
                if code or len(bursts) != args.rounds:
                    print(stderr, end="")
                    errors.append(f"{repetition + 1}/{build}: exit {code}, bursts {len(bursts)}")
                details = diagnose(trace, jfr) if jfr and bursts else []
                for r in bursts:
                    for key in ("source_pid", "target_pid", "target_port"):
                        r.pop(key, None)
                    r["burst_response_ns"] = json.loads(r["burst_response_ns"])
                    r["burst_start_offsets_ns"] = json.loads(r["burst_start_offsets_ns"])
                    if "burst_setup_ns" in r:
                        r["burst_setup_ns"] = dict(zip(("wall_clock", "circuit_snapshot", "sampling_snapshot"),
                                                       json.loads(r["burst_setup_ns"])))
                    r.update(build=build, repetition=repetition + 1, position=position,
                             condition="first" if r["repeat"] == 1 else "warmed")
                    if jfr:
                        r["diagnostics"] = [item for item in details if item["burst"] == r["repeat"]]
                    failures = r["report_submission_rejected"]
                    expected_failures = 16 if build == "baseline" else 0
                    if (r["started"] != 33 or r["completed"] != 33 or r["baseline_calls"] != 34
                            or r["wrong"] or r["failed"] or r["sampled"] != 33 or r["circuit_blocked"] != 33
                            or r["report_capacity_skipped"] or r["collector_delayed_calls"] != 1
                            or r["duplicates_detected"] or r["report_collector_failed"] or failures != expected_failures
                            or r["reports"] != 33 - failures or r["remote_unique_ids"] != r["reports"]
                            or len(r["burst_response_ns"]) != 33 or not all(r["burst_response_ns"])):
                        errors.append(f"{repetition + 1}/{build}/{r['repeat']}: burst reconciliation")
                    results.append(r)
                out.write_text(json.dumps({"diagnostics": bool(jfr), "rounds": args.rounds,
                                           "source_gc": "zgc" if args.source_zgc else "jvm-default",
                                           "direct_burst_release": args.direct_burst_release,
                                           "phases": results, "aggregate": summarize(results),
                                           "validation_problems": errors}, indent=2) + "\n", encoding="utf-8")
    if errors:
        raise RuntimeError("; ".join(errors))


if __name__ == "__main__":
    main()
