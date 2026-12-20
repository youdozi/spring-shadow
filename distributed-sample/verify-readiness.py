#!/usr/bin/env python3
"""Exercise readiness against three Spring Boot processes and a disposable Redis container."""

import argparse
import json
from pathlib import Path
import socket
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]
MEMBERS = ("shop-a", "shop-b", "shop-c")


def call(*args):
    return subprocess.check_output(args, text=True).strip()


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def body(endpoint, path):
    with urlopen(f"http://127.0.0.1:{endpoint}{path}", timeout=2) as response:
        return response.read()


def load(endpoints):
    timings = []
    for endpoint in endpoints:
        before = time.monotonic_ns()
        assert json.loads(body(endpoint, "/demo/comparison?amount=100")) == {"total": 105}
        timings.append(time.monotonic_ns() - before)
    return timings


def read(endpoint, query=""):
    raw = body(endpoint, "/demo/readiness" + query)
    report = json.loads(raw)["distributed_readiness"]
    report["_raw"] = raw
    return report


def until(endpoint, endpoints, condition, timeout=25):
    deadline = time.monotonic() + timeout
    report = None
    timings = []
    while time.monotonic() < deadline:
        timings.extend(load(endpoints))
        report = read(endpoint)
        if condition(report):
            return report, timings
        time.sleep(0.1)
    raise AssertionError(f"readiness condition not reached: {report}")


def p95(values):
    return sorted(values)[len(values) - len(values) // 20 - 1]


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--redis-image", default="redis:7.4-alpine")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    redis = call("docker", "run", "--rm", "-d", "-p", "127.0.0.1::6379", args.redis_image)
    processes = []
    paused = False
    try:
        redis_port = call("docker", "port", redis, "6379/tcp").rsplit(":", 1)[-1]

        def start(member, suffix="", mismatch=False):
            endpoint = port()
            with (args.out / f"{member}{suffix}.log").open("wb") as log:
                process = subprocess.Popen([
                    args.java, "-Xms48m", "-Xmx128m", "-jar", str(args.jar.resolve()),
                    f"--server.port={endpoint}", "--server.address=127.0.0.1", "--shadow.mode=LOCAL",
                    "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false", "--shadow.demo.readiness=true",
                    "--logging.level.local.shadow.boot.ShadowAutoConfiguration=WARN",
                    "--management.health.redis.enabled=false", "--spring.data.redis.host=127.0.0.1",
                    f"--spring.data.redis.port={redis_port}", "--spring.data.redis.timeout=400ms",
                    "--spring.data.redis.connect-timeout=400ms", "--shadow.readiness-windows.enabled=true",
                    "--shadow.readiness-windows.deployment=synthetic-verify", "--shadow.readiness-windows.backend=REDIS",
                    f"--shadow.readiness-windows.instance={member}", "--shadow.readiness-windows.window=5s",
                    "--shadow.readiness-windows.settlement=600ms", "--shadow.readiness-windows.refresh=250ms",
                    "--shadow.readiness-windows.history-windows=4",
                    f"--shadow.readiness-windows.expected-instances={','.join(MEMBERS)}",
                    "--shadow.readiness-windows.operations=demo-quote",
                    "--shadow.readiness-windows.minimum-valid-comparisons=3",
                    "--shadow.readiness-windows.minimum-coverage-percent=95",
                    "--shadow.readiness-windows.minimum-match-percent=90",
                    "--shadow.readiness-windows.maximum-p95-increase-percent=1000000",
                    f"--shadow.demo.candidate-mismatch={str(mismatch).lower()}",
                ], stdout=log, stderr=subprocess.STDOUT)
            processes.append(process)
            return endpoint, process

        def booted(endpoint, process):
            deadline = time.monotonic() + 35
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    load([endpoint])
                    return
                except (URLError, TimeoutError, ConnectionError):
                    time.sleep(0.15)
            raise AssertionError(f"application did not start on {endpoint}, exit={process.poll()}")

        def save(label, report, expected):
            path = args.out / f"{label}.json"
            path.write_bytes(report["_raw"])
            result = subprocess.run([sys.executable, ROOT / "scripts/check-quality-gate.py",
                                     "--distributed-readiness", path], capture_output=True, text=True)
            assert result.returncode == expected, (result.stdout, result.stderr)

        instances = [start(member) for member in MEMBERS]
        for endpoint, process in instances:
            booted(endpoint, process)
        ports = [endpoint for endpoint, _ in instances]
        observer = ports[0]
        normal, normal_times = until(observer, ports, lambda item: item["decision"] == "READY")
        save("normal", normal, 0)
        metrics = body(observer, "/actuator/prometheus").decode()
        assert "shadow_readiness_window_coverage_percent" in metrics and 'shadow_instance="shop-c"' in metrics

        duplicate, duplicate_process = start(MEMBERS[2], "-duplicate")
        booted(duplicate, duplicate_process)
        assert read(duplicate)["decision"] == "INCONCLUSIVE"
        ready, _ = until(observer, [*ports, duplicate], lambda item: item["decision"] == "READY")
        valid = ready["aggregate"]["metrics"]["valid_comparisons"]
        assert valid == sum(member["assessment"]["metrics"]["valid_comparisons"] for member in ready["instances"].values())
        history = read(observer, f"?start={ready['window_start_ms']}")
        assert history["aggregate"]["evidence"] == ready["aggregate"]["evidence"]
        save("duplicate-history", history, 2)
        stop(duplicate_process)

        stop(instances[-1][1])
        missing, _ = until(observer, ports[:2], lambda item: item["decision"] == "INCONCLUSIVE"
                           and item["instances"][MEMBERS[-1]]["state"] in {"missing", "unavailable"})
        save("stopped", missing, 2)

        mismatch, process = start(MEMBERS[2], "-mismatch", mismatch=True)
        booted(mismatch, process)
        ports[2] = mismatch
        a_load = [ports[0]] * 4 + [ports[1]] * 10 + [mismatch]
        refuted, _ = until(observer, a_load, lambda item: item["decision"] == "NOT_READY"
                           and item["aggregate"]["decision"] == "READY")
        assert refuted["instances"][MEMBERS[-1]]["decision"] == "NOT_READY"
        save("hidden-mismatch", refuted, 1)
        forged = {**refuted, "_raw": refuted["_raw"].replace(
            b',"decision":"NOT_READY","deployment":', b',"decision":"READY","deployment":', 1)}
        assert forged["_raw"] != refuted["_raw"]
        save("false-ready", forged, 3)
        stop(process)

        restarted, process = start(MEMBERS[2], "-restarted")
        booted(restarted, process)
        ports[2] = restarted
        recovered, _ = until(observer, ports, lambda item: item["decision"] == "READY")
        save("instance-recovery", recovered, 0)

        call("docker", "pause", redis)
        paused = True
        lost, outage_times = until(observer, ports, lambda item: item["decision"] == "INCONCLUSIVE"
                                  and all(member["state"] == "unavailable" for member in item["instances"].values()))
        save("redis-unavailable", lost, 2)
        outage_times.extend(load(ports))
        call("docker", "unpause", redis)
        paused = False
        restored, _ = until(observer, ports, lambda item: item["decision"] == "READY")
        save("redis-recovered", restored, 0)
        assert json.loads(body(observer, "/demo/comparison?amount=100")) == {"total": 105}
        print(json.dumps({"verdict": "passed", "boot_instances": 3, "duplicates": "excluded",
                          "hidden_instance_mismatch": "NOT_READY", "redis_unavailable": "INCONCLUSIVE",
                          "original_normal_http_p95_ns": p95(normal_times),
                          "original_redis_outage_http_p95_ns": p95(outage_times)}))
    finally:
        for process in processes:
            stop(process)
        if paused:
            subprocess.run(["docker", "unpause", redis], capture_output=True)
        subprocess.run(["docker", "rm", "-f", redis], capture_output=True)


if __name__ == "__main__":
    main()
