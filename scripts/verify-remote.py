#!/usr/bin/env python3
import argparse
import json
import math
import os
from pathlib import Path
import secrets
import socket
import statistics
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid


ROOT = Path(__file__).resolve().parent.parent
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
PRICE = 10_000
EXPECTED = {
    "SAME": {"discount": (1000, 1000), "points": (500, 500), "shipping": (0, 0), "final": (8500, 8500)},
    "OFFSET": {"discount": (1000, 900), "points": (500, 600), "shipping": (0, 0), "final": (8500, 8500)},
    "SLOW_SHIPPING": {"discount": (1000, 1000), "points": (500, 500), "shipping": (0, 0), "final": (8500, 8500)},
    "FINAL_MISMATCH": {"discount": (1000, 900), "points": (500, 500), "shipping": (0, 0), "final": (8500, 8600)},
}
SLOW = "SLOW_SHIPPING"
SCOPES = ("final", "discount", "points", "shipping", "scenario")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def get(port, path, method="GET"):
    request = urllib.request.Request(f"http://127.0.0.1:{port}{path}", method=method)
    with HTTP.open(request, timeout=8) as response:
        return json.load(response)


def wait_ready(process, port, path, expected):
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        require(process.poll() is None, f"JVM exited before port {port} became ready")
        request = urllib.request.Request(f"http://127.0.0.1:{port}{path}")
        try:
            with HTTP.open(request, timeout=0.5) as response:
                if response.status == expected:
                    return
        except urllib.error.HTTPError as response:
            with response:
                if response.code == expected:
                    return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(0.1)
    raise RuntimeError(f"Port {port} did not become ready")


def start(role, env, log, *properties):
    artifact = f"remote-{role}-sample"
    jars = list((ROOT / artifact / "target").glob(f"{artifact}-*.jar"))
    require(len(jars) == 1, f"Build {artifact} with mvn clean verify first")
    command = [env.get("JAVA", "java"), "-jar", str(jars[0].relative_to(ROOT)), *properties]
    print(f"{role.upper()} command {' '.join(command)}", flush=True)
    with log.open("w") as output:
        process = subprocess.Popen(command, cwd=ROOT, env=env, stdout=output, stderr=subprocess.STDOUT)
    print(f"{role.upper()} JVM PID={process.pid}", flush=True)
    return process


def stop(process):
    if process is None or process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=8)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def order(port, scenario, price=PRICE):
    return get(port, f"/demo/order/{scenario}?price={price}", "POST")


def scenario_report(port, name, seen, price=PRICE, expected=None):
    if expected is None:
        expected = EXPECTED[name]
    require(order(port, name, price) == {"payable": expected["final"][0]}, f"{name}: unexpected AS-IS response")
    sample = get(port, "/demo/report")
    report = sample["report"]
    require(report["status"] == "COMPARED" and report["operation"] == "synthetic-order",
            f"{name}: expected a comparison, got {report['status']}")
    identity = uuid.UUID(report["comparisonId"])
    require(identity.version == 4 and identity not in seen, f"{name}: invalid or repeated comparison ID")
    seen.add(identity)
    by_scope = {"final": report["finalCheck"]}
    for step in report["steps"]:
        require(step["key"]["repeatKey"] == "@ShadowStep", f"{name}: unexpected repeat key")
        scope = step["key"]["stepId"]
        require(scope not in by_scope, f"{name}: duplicate step")
        by_scope[scope] = step
    require(set(by_scope) == set(SCOPES), f"{name}: unexpected step IDs")
    require(set(sample["prices"]) == set(expected), f"{name}: unexpected numeric observations")
    for scope, check in by_scope.items():
        require((check["structure"], check["baselineCount"], check["candidateCount"]) == ("MATCHED", 1, 1),
                f"{name}/{scope}: expected 1:1 observations")
        if scope == "scenario":
            require(check["value"] == "DISABLED", f"{name}/{scope}: value should be disabled")
        else:
            values = sample["prices"][scope]
            pair = values["asIs"], values["toBe"]
            require(pair == expected[scope], f"{name}/{scope}: unexpected values {pair}")
            verdict = "MATCH" if pair[0] == pair[1] else "MISMATCH"
            require(check["value"] == verdict, f"{name}/{scope}: unexpected value verdict")
        require(check["time"] in {"WITHIN_TOLERANCE", "REGRESSION"} and check["timing"] is not None,
                f"{name}/{scope}: expected a timing verdict")
    return report, by_scope


def latency(samples):
    ordered = sorted(sample / 1_000_000 for sample in samples)
    p95 = ordered[math.ceil(0.95 * len(ordered)) - 1]
    return (f"n={len(ordered)} mean={statistics.mean(ordered):.4f} "
            f"p50={statistics.median(ordered):.4f} p95={p95:.4f} max={ordered[-1]:.4f}")


def run_measured(port, warmup, runs):
    seen = set()
    time_regressions = dict.fromkeys(SCOPES, 0)
    for name, expected in EXPECTED.items():
        warm = [scenario_report(port, name, seen) for _ in range(warmup)]
        measured = [scenario_report(port, name, seen) for _ in range(runs)]
        print(f"\n{name} input={PRICE} value-pairs={expected}")
        for scope in SCOPES:
            warm_regressions = sum(checks[scope]["time"] == "REGRESSION" for _, checks in warm)
            regressions = sum(checks[scope]["time"] == "REGRESSION" for _, checks in measured)
            time_regressions[scope] += warm_regressions + regressions
            left = [checks[scope]["timing"]["baselineNanos"] for _, checks in measured]
            right = [checks[scope]["timing"]["candidateNanos"] for _, checks in measured]
            print(f"  {scope} regressions={regressions}/{runs} warmup={warm_regressions}/{warmup}")
            print(f"    AS-IS ms {latency(left)}")
            print(f"    TO-BE ms {latency(right)}")
            if name == SLOW and scope == "shipping":
                require(regressions > 0, "Intentional shipping delay was never detected")
                if regressions < runs:
                    print("    Shipping regression was missed in some measured requests")
        print("  SOURCE queue ms " + latency([report["queueNanos"] for report, _ in measured]))
        print("  SOURCE HTTP RTT ms " + latency([report["httpNanos"] for report, _ in measured]))
    return seen, time_regressions


def meter(meters, name, metric, default=None, **tags):
    values = []
    for item in meters:
        actual = {tag["key"]: tag["value"] for tag in item["tags"]}
        if item["name"] == name and actual == tags:
            values.extend(entry["value"] for entry in item["measurements"] if entry["statistic"] == metric)
    if not values and default is not None:
        return default
    require(len(values) == 1, f"Expected one {metric} for {name} {tags}")
    return values[0]


def verify_meters(meters, total, per_scenario, time_regressions):
    require(meter(meters, "shadow.outcomes", "COUNT", status="COMPARED") == total, "Unexpected comparison count")
    require(meter(meters, "shadow.remote.http", "COUNT") == total, "Unexpected HTTP sample count")
    require(meter(meters, "shadow.queue", "COUNT", started="true") == total, "Unexpected queue sample count")
    for scope in SCOPES:
        name = "final" if scope == "final" else "step." + scope
        for side in ("as-is", "to-be"):
            require(meter(meters, "shadow.execution", "COUNT", scope=name, side=side) == total,
                    f"{name}/{side}: missing execution timings")
        if scope == "scenario":
            require(meter(meters, "shadow.checks", "COUNT", scope=name, axis="value", verdict="DISABLED") == total,
                    f"{name}: missing disabled value verdicts")
        else:
            mismatches = per_scenario * sum(expected[scope][0] != expected[scope][1] for expected in EXPECTED.values())
            require(meter(meters, "shadow.checks", "COUNT", scope=name, axis="value", verdict="MATCH")
                    == total - mismatches, f"{name}: unexpected value match count")
            if mismatches:
                require(meter(meters, "shadow.checks", "COUNT", scope=name, axis="value", verdict="MISMATCH")
                        == mismatches, f"{name}: unexpected mismatch count")
        for verdict, count in (("REGRESSION", time_regressions[scope]),
                               ("WITHIN_TOLERANCE", total - time_regressions[scope])):
            require(meter(meters, "shadow.checks", "COUNT", default=0, scope=name, axis="time", verdict=verdict)
                    == count, f"{name}: unexpected timing verdict count")
        require(meter(meters, "shadow.structure", "COUNT", scope=name, verdict="MATCHED") == total,
                f"{name}: unexpected structure count")
    print(f"\nSOURCE Micrometer compared={total} HTTP={total} queue={total}; each scope and both sides n={total}"
          " (warmup included)")


def main():
    parser = argparse.ArgumentParser(description="Build first, then verify two independent loopback Boot JVMs")
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--runs", type=int, default=25)
    parser.add_argument("--source-port", type=int, default=18731)
    parser.add_argument("--target-port", type=int, default=18732)
    args = parser.parse_args()
    if (args.warmup < 0 or args.runs < 1 or args.source_port == args.target_port
            or not all(1 <= port <= 65535 for port in (args.source_port, args.target_port))):
        parser.error("Use distinct source/target ports, nonnegative warmup and positive runs")
    for port in (args.source_port, args.target_port):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))
    env = dict(os.environ, SHADOW_TARGET_TOKEN=secrets.token_hex(32))
    print(f"Input is synthetic. Per scenario warmup={args.warmup}, measured={args.runs}."
          " Warmup is included in the Micrometer counts only.", flush=True)
    with tempfile.TemporaryDirectory(prefix="shadow-remote-apps-") as workspace:
        source = target = None
        target_log = Path(workspace) / "target.log"
        source_log = Path(workspace) / "source.log"
        try:
            target = start("target", env, target_log, f"--shadow.target.port={args.target_port}")
            wait_ready(target, args.target_port, "/_shadow/v1/compare", 405)
            source = start("source", env, source_log, f"--server.port={args.source_port}",
                           f"--shadow.target.url=http://127.0.0.1:{args.target_port}/_shadow/v1/compare")
            wait_ready(source, args.source_port, "/demo/ready", 200)
            seen, time_regressions = run_measured(args.source_port, args.warmup, args.runs)
            verify_meters(get(args.source_port, "/demo/meters"), len(seen), args.warmup + args.runs, time_regressions)
            boundary = {"discount": (1000, 1000), "points": (500, 500),
                        "shipping": (2500, 2500), "final": (10999, 10999)}
            scenario_report(args.source_port, "SAME", seen, price=9999, expected=boundary)
            print(f"Shipping boundary input=9999 value-pairs={boundary} (outside timing population)")
            sampling = get(args.source_port, "/demo/sampling", "POST")
            require(len(sampling) == 4, "Expected four request sampling rows")
            selected = 0
            for rate, row in zip((0, 0.1, 0.5, 1), sampling):
                observation = row["sampling"]
                admitted = observation["admission"] == "SELECTED"
                selected += admitted
                require(observation["requestedRate"] == observation["effectiveProbability"] == rate
                        and row["payable"] == 8500 and row["outcome"] == ("COMPARED" if admitted else None),
                        "Unexpected request sampling observation")
                require(rate not in (0, 1) or admitted == bool(rate), "Request sampling endpoint failed")
            print(f"Request sampling demo rates=0,0.1,0.5,1 selected={selected}/4 (outside timing population)")
            total = len(seen) + selected
            stop(target)
            lines = [line for line in target_log.read_text().splitlines() if line.startswith("TARGET ")]
            require(f"TARGET captures={total}" in lines, "Unexpected TARGET capture count")
            for scope in SCOPES:
                name = "final" if scope == "final" else "step." + scope
                require(any(line.startswith(f"TARGET scope={name} n={total} ") for line in lines),
                        f"{name}: unexpected TARGET metrics count")
            print("\n".join(lines) + " (warmup and boundary probe included)")
            require(order(args.source_port, "SAME") == {"payable": 8500}, "AS-IS changed after TARGET stopped")
            sample = get(args.source_port, "/demo/report")
            require(sample["report"]["status"] == "REMOTE_TRANSPORT_FAILED" and sample["report"]["finalCheck"] is None
                    and not sample["prices"], "TARGET failure did not produce a single transport failure report")
            failed = meter(get(args.source_port, "/demo/meters"), "shadow.outcomes", "COUNT",
                           status="REMOTE_TRANSPORT_FAILED")
            require(failed == 1, "Expected one transport failure in the SOURCE registry")
            print("TARGET stopped: AS-IS=8500, REMOTE_TRANSPORT_FAILED=1")
        except Exception:
            for log in (target_log, source_log):
                if log.exists():
                    for line in log.read_text().splitlines()[-15:]:
                        print(line.replace(env["SHADOW_TARGET_TOKEN"], "[redacted]"))
            raise
        finally:
            stop(source)
            stop(target)
    require(source.poll() is not None and target.poll() is not None, "JVM cleanup failed")
    print("Both JVMs stopped")


if __name__ == "__main__":
    main()
