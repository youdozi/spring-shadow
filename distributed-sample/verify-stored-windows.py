#!/usr/bin/env python3
"""Check that a released version and this checkout read each other's stored FILE and Redis windows.

One instance runs the released version, then this checkout, then the released version again. Each start keeps the same
settings and store, so it must report every retained window exactly as the version that stored it did. This is checked
for READY windows, and for NOT_READY windows that also list an operation with a default annotation ID.
"""

import argparse
import json
from pathlib import Path
import re
import subprocess
import time
from urllib.error import URLError
from urllib.request import urlopen


INSTANCE = "shop-a"
VALID = 20
DEFAULT_ID = "com.shop.Pricing#quote"
# The released sample has no operation with a default ID, so that one is stored with zero comparisons.
CASES = {"READY": (["demo-quote"], False), "NOT_READY": (["demo-quote", DEFAULT_ID], True)}


def call(*args):
    return subprocess.check_output(args, text=True).strip()


def get(port, path):
    with urlopen(f"http://127.0.0.1:{port}{path}", timeout=5) as response:
        return json.load(response)


def bound_port(log):
    started = re.search(r"Tomcat started on port\D*(\d+)\s", log.read_text(errors="replace"))
    return int(started.group(1)) if started else None


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(5)


def boot(java, jar, log, options):
    with log.open("wb") as output:
        process = subprocess.Popen([
            java, "-Xms48m", "-Xmx128m", "-jar", str(jar.resolve()),
            "--server.port=0", "--server.address=127.0.0.1", "--shadow.mode=LOCAL",
            "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false", "--shadow.demo.readiness=true",
            "--logging.level.local.shadow.boot.ShadowAutoConfiguration=WARN",
            "--management.health.redis.enabled=false", "--shadow.readiness-windows.enabled=true",
            "--shadow.readiness-windows.deployment=stored-verify", f"--shadow.readiness-windows.instance={INSTANCE}",
            f"--shadow.readiness-windows.expected-instances={INSTANCE}",
            "--shadow.readiness-windows.window=2s",
            "--shadow.readiness-windows.settlement=500ms", "--shadow.readiness-windows.refresh=250ms",
            # Retain two minutes, so a window outlives both restarts.
            "--shadow.readiness-windows.history-windows=60",
            f"--shadow.readiness-windows.minimum-valid-comparisons={VALID}",
            "--shadow.readiness-windows.minimum-coverage-percent=95",
            "--shadow.readiness-windows.minimum-match-percent=90",
            "--shadow.readiness-windows.maximum-p95-increase-percent=1000000", *options,
        ], stdout=output, stderr=subprocess.STDOUT)
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline and process.poll() is None:
        port = bound_port(log)
        if port:
            try:
                get(port, "/demo/comparison?amount=100")
                return process, port
            except (URLError, TimeoutError, ConnectionError):
                pass
        time.sleep(0.1)
    stop(process)
    tail = "\n".join(log.read_text(errors="replace").splitlines()[-20:])
    raise AssertionError(f"application did not start, exit={process.poll()}, {log}:\n{tail}")


def history(port, start):
    """What a version concludes from one stored window, without the times of the request itself."""
    report = get(port, f"/demo/readiness?start={start}")["distributed_readiness"]
    assert report["evidence_status"] == "historical" and report["window_start_ms"] == start, report
    return {key: report[key] for key in ("window_start_ms", "window_end_ms", "settlement_ms", "deployment",
                                         "expected_instances", "operations", "criteria", "decision", "aggregate",
                                         "instances")}


def store_window(port, decision):
    """Compare under load until this process reports a complete window with this decision that it stored itself."""
    operations, mismatch = CASES[decision]
    deadline = time.monotonic() + 30
    report = None
    while time.monotonic() < deadline:
        for _ in range(5):
            assert get(port, "/demo/comparison?amount=100") == {"total": 105}
        report = get(port, "/demo/readiness")["distributed_readiness"]
        instance = report["instances"][INSTANCE]
        # Mismatches make a window NOT_READY even when it is partial or has few comparisons.
        if (report["decision"] == decision and instance["state"] == "complete"
                and report["aggregate"]["metrics"]["valid_comparisons"] >= VALID):
            stored = history(port, report["window_start_ms"])
            instance = stored["instances"][INSTANCE]
            assert (stored["decision"], instance["state"]) == (decision, "complete"), stored
            assert stored["aggregate"]["metrics"]["match_percent"] == (0 if mismatch else 100), stored
            assert set(operations) < set(instance["operations"]), stored
            return stored
        time.sleep(0.03)
    raise AssertionError(f"no {decision} window was stored: {report}")


def verify(backend, decision, versions, java, out, options, raw_windows):
    operations, mismatch = CASES[decision]
    options = [*options, f"--shadow.readiness-windows.operations={','.join(operations)}",
               f"--shadow.demo.candidate-mismatch={str(mismatch).lower()}"]
    windows = []  # (version that stored it, what that version reported)
    checks = []
    for index, (version, jar) in enumerate(versions):
        process, port = boot(java, jar, out / f"{backend}-{decision}-{index}-{version}.log".lower(), options)
        try:
            before = raw_windows()
            for writer, expected in windows:
                start = expected["window_start_ms"]
                assert any(str(start) in name for name in before), f"{backend} window {start} is no longer stored"
                actual = history(port, start)
                assert actual == expected, (f"{version} reads the {decision} {backend} window stored by {writer} differently:\n"
                                            f"stored {json.dumps(expected)}\nread   {json.dumps(actual)}")
                checks.append({"backend": backend, "decision": decision, "stored_by": writer, "read_by": version, "window_start_ms": start,
                               "valid_comparisons": actual["aggregate"]["metrics"]["valid_comparisons"]})
            windows.append((version, store_window(port, decision)))
            after = raw_windows()
            for _, expected in windows[:-1]:
                kept = {name: data for name, data in before.items() if str(expected["window_start_ms"]) in name}
                assert kept.items() <= after.items(), f"{version} changed a {backend} window that it did not store"
        finally:
            stop(process)
    return checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="sample JAR built from this checkout")
    parser.add_argument("--released-jar", type=Path, required=True, help="sample JAR built from the release")
    parser.add_argument("--java", default="java")
    parser.add_argument("--redis-image", default="redis:7.4-alpine")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    versions = [("released", args.released_jar), ("current", args.jar), ("released", args.released_jar)]

    directory = args.out / "windows"
    directory.mkdir()

    def files():
        return {str(path.relative_to(directory)): path.read_text() for path in directory.rglob("*")
                if path.suffix in {".window", ".conflict"}}

    checks = []
    for decision in CASES:
        checks += verify("FILE", decision, versions, args.java, args.out, [
            "--shadow.readiness-windows.backend=FILE",
            f"--shadow.readiness-windows.history-directory={directory.resolve()}"], files)

    redis = call("docker", "run", "--rm", "-d", "-p", "127.0.0.1::6379", args.redis_image)
    try:
        port = call("docker", "port", redis, "6379/tcp").rsplit(":", 1)[-1]

        def redis_cli(*command):
            return call("docker", "exec", redis, "redis-cli", "--raw", *command)

        def keys():
            names = redis_cli("--scan", "--pattern", "shadow:readiness:*:window:*").split()
            return {name: redis_cli("GET", name) for name in names}

        for decision in CASES:
            checks += verify("REDIS", decision, versions, args.java, args.out, [
                "--shadow.readiness-windows.backend=REDIS", "--spring.data.redis.host=127.0.0.1",
                f"--spring.data.redis.port={port}", "--spring.data.redis.timeout=2s"], keys)
    finally:
        subprocess.run(["docker", "rm", "-f", redis], capture_output=True)
    for backend in ("FILE", "REDIS"):
        for decision in CASES:
            for pair in (("released", "current"), ("current", "released")):
                assert any((check["backend"], check["decision"], check["stored_by"], check["read_by"])
                           == (backend, decision, *pair) for check in checks), (backend, decision, pair)
    print(json.dumps({"verdict": "passed", "checks": checks}))


if __name__ == "__main__":
    main()
