#!/usr/bin/env python3
"""Exercise readiness against three Spring Boot processes and a disposable Redis container."""

import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]
MEMBERS = ("shop-a", "shop-b", "shop-c")


def call(*args):
    return subprocess.check_output(args, text=True).strip()


def bound_port(log):
    """The port this application's own server reports, or None before it listens."""
    started = re.search(r"Tomcat started on port\D*(\d+)\s", log.read_text(errors="replace"))
    return int(started.group(1)) if started else None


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
        # The reader starts another process, so leave it time to finish before a decisive report expires.
        remaining = report["expires_at_ms"] - time.time_ns() // 1_000_000
        if condition(report) and (report["decision"] == "INCONCLUSIVE" or remaining >= 500):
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
    parser.add_argument("--peer-jar", type=Path, help="released sample JAR for shop-b, sharing Redis with --jar")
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

        # Every application binds port 0 and its log names the port. A port picked here can be taken, even by another
        # member, before the application binds it. That member then exits while another application answers for it.
        # Leases last three refreshes. At 250ms, unlucky timing between instances left every report under 500ms.
        def start(member, suffix="", mismatch=False, refresh="400ms", timeout="400ms"):
            path = args.out / f"{member}{suffix}.log"
            jar = args.peer_jar if args.peer_jar and member == MEMBERS[1] else args.jar
            with path.open("wb") as log:
                process = subprocess.Popen([
                    args.java, "-Xms48m", "-Xmx128m", "-jar", str(jar.resolve()),
                    "--server.port=0", "--server.address=127.0.0.1", "--shadow.mode=LOCAL",
                    "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false", "--shadow.demo.readiness=true",
                    "--logging.level.local.shadow.boot.ShadowAutoConfiguration=WARN",
                    "--management.health.redis.enabled=false", "--spring.data.redis.host=127.0.0.1",
                    f"--spring.data.redis.port={redis_port}", f"--spring.data.redis.timeout={timeout}",
                    "--spring.data.redis.connect-timeout=400ms", "--shadow.readiness-windows.enabled=true",
                    "--shadow.readiness-windows.deployment=synthetic-verify", "--shadow.readiness-windows.backend=REDIS",
                    f"--shadow.readiness-windows.instance={member}", "--shadow.readiness-windows.window=5s",
                    "--shadow.readiness-windows.settlement=600ms", f"--shadow.readiness-windows.refresh={refresh}",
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
            return path, process

        def booted(log, process):
            deadline = time.monotonic() + 35
            while time.monotonic() < deadline and process.poll() is None:
                endpoint = bound_port(log)
                if endpoint:
                    try:
                        load([endpoint])
                        return endpoint
                    except (URLError, TimeoutError, ConnectionError):
                        pass
                time.sleep(0.15)
            tail = "\n".join(log.read_text(errors="replace").splitlines()[-20:])
            raise AssertionError(f"application did not start, exit={process.poll()}, {log}:\n{tail}")

        def redis_cli(*command):
            return call("docker", "exec", redis, "redis-cli", "--raw", *command)

        def lease(member):
            key = redis_cli("--scan", "--pattern", f"shadow:readiness:*:lease:{member}")
            owner = redis_cli("GET", key) if key else ""
            return key, owner, int(redis_cli("PTTL", key)) if owner else 0

        def leased(member, previous=""):
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                current = lease(member)
                if current[1] and current[1] != previous:
                    return current
                time.sleep(0.05)
            raise AssertionError(f"{member} did not acquire its lease")

        def exit_gracefully(process):
            started = time.monotonic()
            process.terminate()
            process.wait(8)
            return round((time.monotonic() - started) * 1000)

        def save(label, report, expected):
            path = args.out / f"{label}.json"
            path.write_bytes(report["_raw"])
            result = subprocess.run([sys.executable, ROOT / "scripts/check-quality-gate.py",
                                     "--distributed-readiness", path], capture_output=True, text=True)
            assert result.returncode == expected, (result.stdout, result.stderr)

        instances = [start(member) for member in MEMBERS]
        ports = [booted(log, process) for log, process in instances]
        observer = ports[0]
        normal, normal_times = until(observer, ports, lambda item: item["decision"] == "READY")
        save("normal", normal, 0)
        # Each version must read the windows the other one stored.
        seen, _ = until(ports[1], ports, lambda item: item["decision"] == "READY")
        save("normal-peer", seen, 0)
        metrics = body(observer, "/actuator/prometheus").decode()
        assert "shadow_readiness_window_coverage_percent" in metrics and 'shadow_instance="shop-c"' in metrics

        log, duplicate_process = start(MEMBERS[2], "-duplicate")
        duplicate = booted(log, duplicate_process)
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

        log, process = start(MEMBERS[2], "-mismatch", mismatch=True)
        mismatch = booted(log, process)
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

        log, process = start(MEMBERS[2], "-restarted")
        ports[2] = booted(log, process)
        recovered, _ = until(observer, ports, lambda item: item["decision"] == "READY")
        save("instance-recovery", recovered, 0)

        # A 4.5 s refresh gives a 13.5 s lease, which outlives a graceful stop.
        stop(process)
        log, process = start(MEMBERS[2], "-foreign-owner", refresh="4500ms")
        booted(log, process)
        key, _, _ = leased(MEMBERS[2])
        assert redis_cli("SET", key, "another-owner", "PX", "60000") == "OK"
        exit_gracefully(process)
        assert lease(MEMBERS[2])[1] == "another-owner", "Shutdown removed another owner's lease"
        assert redis_cli("DEL", key) == "1"

        log, process = start(MEMBERS[2], "-long-lease", refresh="4500ms")
        booted(log, process)
        _, owner, remaining = leased(MEMBERS[2])
        assert remaining > 5_000, remaining
        lease_ends = time.monotonic() + remaining / 1000
        exit_gracefully(process)
        assert lease(MEMBERS[2])[1] == "", "Graceful shutdown left its own lease"
        assert time.monotonic() < lease_ends, "The old lease could have expired before the release check"
        log, process = start(MEMBERS[2], "-immediate-restart")
        assert leased(MEMBERS[2], owner)[1] != owner
        restart_margin = round((lease_ends - time.monotonic()) * 1000)
        ports[2] = booted(log, process)
        reused, _ = until(observer, ports, lambda item: item["decision"] == "READY")
        save("immediate-restart", reused, 0)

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

        stop(process)
        log, process = start(MEMBERS[2], "-outage-exit", timeout="60s")
        booted(log, process)
        leased(MEMBERS[2])
        call("docker", "pause", redis)
        paused = True
        time.sleep(0.5)
        outage_exit = exit_gracefully(process)
        call("docker", "unpause", redis)
        paused = False
        assert json.loads(body(observer, "/demo/comparison?amount=100")) == {"total": 105}
        print(json.dumps({"verdict": "passed", "boot_instances": 3, "released_peer": bool(args.peer_jar), "duplicates": "excluded",
                          "hidden_instance_mismatch": "NOT_READY", "redis_unavailable": "INCONCLUSIVE",
                          "foreign_lease": "preserved", "restart_before_old_lease_expiry_ms": restart_margin,
                          "outage_exit_with_60s_redis_timeout_ms": outage_exit,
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
