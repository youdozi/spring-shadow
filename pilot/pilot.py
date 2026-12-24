#!/usr/bin/env python3
"""Checks that Spring Shadow leaves the original responses alone, with a real PostgreSQL and Redis."""

import argparse
import json
from pathlib import Path
import secrets
import signal
import subprocess
import sys

from day import day
from harness import MIN_PAIRS, OTHER_CPUS, P95_LIMIT_MS, TARGET_PORT, Lab, bad, http, leaking, p95_increase
from scenarios import LOCAL, REMOTE, SCENARIOS

RATE = 100


def selftest(lab, jars):
    """Damages responses on purpose. The tool must report exactly the damaged number, and none for a clean run."""
    results = {}
    control = lab.start("control", jars["control"])
    lab.golden(control)
    lab.block(control, 10, RATE)
    clean = lab.block(control, 15, RATE)
    results["clean"] = {"injected": 0, "reported": sum(bad(clean).values()), "caught": not bad(clean)}
    control.stop()
    for fault, kind in (("body", "body"), ("status", "status_500"), ("header", "headers"), ("drop", "broken")):
        app = lab.start("control", jars["control"], f"--pilot.fault={fault}", "--pilot.fault-every=100")
        record = lab.block(app, 10, RATE)
        injected = json.loads(http(app.port, "/pilot/faults"))["injected"]
        results[fault] = {"injected": injected, "reported": bad(record), "caught": bad(record) == {kind: injected} and injected > 0,
                          "sample": record["samples"][:1]}
        app.stop()
    app = lab.start("control", jars["control"], "--pilot.fault=delay", "--pilot.fault-every=10")
    lab.block(app, 5, RATE)
    slow = lab.block(app, 15, RATE)
    rise = p95_increase([(clean, slow)])
    results["delay"] = {"injected": "20 ms for 10% of requests", "p95_increase_ms": rise, "caught": rise > P95_LIMIT_MS}
    app.stop()
    app = lab.start("control", jars["control"], "--pilot.fault=leak", "--pilot.fault-every=5")
    lab.block(app, 5, RATE)
    readings = []
    for _ in range(6):
        readings.append(app.memory())
        lab.block(app, 5, RATE)
    results["leak"] = {"readings": readings, "reported": leaking(readings), "caught": {"heap", "threads"} <= set(leaking(readings))}
    app.stop()
    app = lab.start("shadow", jars["shadow"], *LOCAL, "--pilot.candidate.mismatch-every=10", "--pilot.flip-every=50")
    record = lab.block(app, 10, RATE)["shadow"]
    results["verdict"] = {"injected": record["verdicts_made"] // 50, "reported": record["verdicts_wrong"], "mismatches": record["mismatches"],
                          "caught": record["verdicts_wrong"] == record["verdicts_made"] // 50 > 0 and record["verdicts_invented"] == 0}
    app.stop()
    before = lab.saved_quotes()
    lab.sql("insert into saved_quote select * from saved_quote limit 1")
    results["second-write"] = {"before": before, "after": lab.saved_quotes(),
                               "caught": before["duplicates"] == 0 and lab.saved_quotes()["duplicates"] == 1}
    return {"results": results, "passed": all(result["caught"] for result in results.values())}


def measure(lab, jars, name, pairs, seconds):
    """Alternates between both applications in the order ABBA. The other application is idle meanwhile."""
    about, both, shadow, traffic = SCENARIOS[name]
    control = lab.start("control", jars["control"], *both)
    lab.golden(control)
    # The reference requests warmed up this JVM. A new one starts as cold as the application beside it.
    control.stop()
    control = lab.start("control", jars["control"], *both)
    target = None
    if traffic.get("apart"):
        # Leaves core 3 to the target alone. Databases and driver keep core 2, for both halves of each pair.
        for container in lab.containers:
            subprocess.run(["docker", "update", "--cpuset-cpus=2", container], check=True, capture_output=True)
        subprocess.run(["taskset", "-a", "-cp", "2", str(lab.driver.process.pid)], check=True, capture_output=True)
    target_cpus = "3" if traffic.get("apart") else OTHER_CPUS
    if "plain_target" in traffic:
        target = lab.start("target", jars["control"], cpus=target_cpus)
        tested = lab.start("control-b", jars["control"], *both,
                           f"--pilot.background-url=http://127.0.0.1:{target.port}/pilot/burn?millis={traffic['plain_target']}")
    elif shadow is None:
        tested = lab.start("control-b", jars["control"], *both, *traffic.get("tested", []))
    elif "target" in traffic:
        token = {"SHADOW_TARGET_TOKEN": secrets.token_hex(32)}
        remote = [*REMOTE, f"--shadow.target.port={TARGET_PORT}"]
        target = lab.start("target", jars["shadow"], *remote, "--shadow.role=TARGET", *traffic["target"],
                           env={**token, "JAVA_TOOL_OPTIONS": traffic.get("target_jvm", "")}, cpus=target_cpus)
        tested = lab.start("source", jars["shadow"], *both, *shadow, f"--shadow.target.port={TARGET_PORT}",
                           "--shadow.role=SOURCE", env=token)
    else:
        tested = lab.start("shadow", jars["shadow"], *both, *shadow)
    # REMOTE compares the total only, so its traffic consists of totals.
    options = {"mix": "total:95,unknown:5"} if target else {}
    rate, seconds = traffic.get("rate", RATE), traffic.get("seconds", seconds)
    if "burst" in traffic:
        options["burst"] = traffic["burst"]
    for app in (control, tested, control, tested):
        lab.block(app, 20, max(rate, RATE), **options)
    if traffic.get("fault") == "freeze":
        target.process.send_signal(signal.SIGSTOP)
    elif traffic.get("fault") == "kill":
        target.stop(signal.SIGKILL)
    blocks, readings = [], []
    for pair in range(pairs):
        order = (control, tested) if pair % 2 == 0 else (tested, control)
        for app in order:
            # Both halves of a pair send the same requests.
            blocks.append({"pair": pair, **lab.block(app, seconds, rate, seed=pair + 1, **options)})
        readings.append({app.name: app.memory() for app in (control, tested)})
    quotes = sum(block["quotes_ok"] for block in blocks)
    lab.golden(control)
    return {"scenario": name, "about": about, "rate": rate, "seconds": seconds, "tested": tested.name, "blocks": blocks,
            "memory": readings, "saved_quotes": lab.saved_quotes(), "quotes_ok_measured": quotes}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, help="Java for the applications")
    parser.add_argument("--driver-java", required=True, help="Java 21 or later for the driver")
    parser.add_argument("--jars", type=Path, required=True, help="directory with control.jar, shadow.jar and rollback.jar")
    parser.add_argument("--out", type=Path, required=True)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("selftest")
    measuring = commands.add_parser("measure")
    measuring.add_argument("scenarios", nargs="+", choices=SCENARIOS)
    measuring.add_argument("--pairs", type=int, default=MIN_PAIRS)
    measuring.add_argument("--seconds", type=int, default=20)
    daily = commands.add_parser("day")
    daily.add_argument("--plan", type=int, required=True, help="number of the daily plan, from 0")
    daily.add_argument("--minutes", type=float, required=True)
    daily.add_argument("--window", required=True, help="readiness window in minutes")
    daily.add_argument("--state", type=Path, required=True, help="history of the previous day, replaced at the end")
    args = parser.parse_args()
    jars = {name: (args.jars / f"{name}.jar").resolve() for name in ("control", "shadow", "rollback")}
    args.out.mkdir(parents=True, exist_ok=True)

    def lab(out, **options):
        return Lab(out, args.java, args.driver_java, **options)

    def save(name, value):
        (args.out / f"{name}.json").write_text(json.dumps(value, indent=1) + "\n")

    if args.command == "measure":
        for name in args.scenarios:
            bench = lab(args.out / name)
            try:
                save(name, measure(bench, jars, name, args.pairs, args.seconds))
            finally:
                bench.close()
        return 0
    if args.command == "selftest":
        bench = lab(args.out / "selftest")
        try:
            result = selftest(bench, jars)
        finally:
            bench.close()
        save("selftest", result)
        print(json.dumps(result, indent=1))
        return 0 if result["passed"] else 1
    result = day(lab, jars, args)
    save("day", result)
    print(json.dumps({key: result[key] for key in ("status", "violations", "incomplete", "history", "latency", "p95_increase_ms")}, indent=1))
    return 0 if result["status"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
