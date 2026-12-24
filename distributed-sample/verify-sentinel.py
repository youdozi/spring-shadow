#!/usr/bin/env python3
"""Verify distributed readiness in a disposable three-Sentinel Redis topology."""

import argparse
import json
from pathlib import Path
import subprocess
import time
from urllib.error import URLError
from urllib.request import urlopen
from uuid import uuid4


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True).strip()


def wait_for(poll, timeout=45):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            result = poll()
            if result:
                return result
        except (URLError, ConnectionError, TimeoutError, subprocess.CalledProcessError):
            pass
        time.sleep(0.04)
    raise AssertionError("Timed out waiting for " + poll.__name__)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--java-image", default="eclipse-temurin:17-jre-jammy")
    parser.add_argument("--redis-image", default="redis:7.4-alpine")
    parser.add_argument("--baseline", action="store_true")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    network = "shadow-sentinel-" + uuid4().hex[:10]
    containers = []
    redis_nodes = ("primary", "replica-a", "replica-b")
    sentinels = ("sentinel-a", "sentinel-b", "sentinel-c")
    apps = ("shop-a", "shop-b", "shop-c")
    endpoints = {}
    docker("network", "create", network)

    def start(name, *command):
        containers.append(name)
        return docker("run", "-d", "--name", network + "-" + name, "--network", network,
                      "--network-alias", name, *command)

    def ip(name):
        return docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                      network + "-" + name)

    def redis(name, *command, port="6379"):
        return docker("exec", network + "-" + name, "redis-cli", "-p", port, *command)

    def sentinel_view(sentinel):
        """Return the replicas as one Sentinel last read them, by IP address."""
        fields = redis(sentinel, "SENTINEL", "REPLICAS", "shadow", port="26379").splitlines()
        replicas = []
        for key, value in zip(fields[::2], fields[1::2]):
            if key == "name":
                replicas.append({})
            replicas[-1][key] = value
        return {replica["ip"]: replica for replica in replicas}

    def http(name, path):
        with urlopen(f"http://{endpoints[name]}{path}", timeout=2) as response:
            return json.load(response)

    def load():
        for app in apps:
            assert http(app, "/demo/comparison?amount=100") == {"total": 105}

    def report(app=apps[0]):
        return http(app, "/demo/readiness")["distributed_readiness"]

    def ready_after(start):
        load()
        windows = [report(app) for app in apps]
        return windows if all(row["decision"] == "READY" and row["window_start_ms"] >= start
                              for row in windows) else None

    def record(name, value):
        (args.out / (name + ".json")).write_text(json.dumps(value, indent=2) + "\n")

    try:
        for name in redis_nodes:
            replication = () if name == "primary" else ("--replicaof", ip("primary"), "6379",
                                                        "--replica-priority", "10" if name == "replica-a" else "20")
            start(name, args.redis_image, "redis-server", "--save", "", "--appendonly", "no", *replication)
        original = ip("primary")
        for name in sentinels:
            settings = "\n".join(("port 26379", "bind 0.0.0.0", "protected-mode no", "dir /tmp",
                                  f"sentinel monitor shadow {original} 6379 2",
                                  "sentinel down-after-milliseconds shadow 850",
                                  "sentinel failover-timeout shadow 10000", "sentinel parallel-syncs shadow 1"))
            start(name, args.redis_image, "sh", "-ec",
                  'printf "%s\\n" "$1" >/tmp/shadow-sentinel.conf; exec redis-server /tmp/shadow-sentinel.conf --sentinel',
                  "--", settings)
        wait_for(lambda: all("OK 3 usable Sentinels" in redis(s, "SENTINEL", "CKQUORUM", "shadow", port="26379")
                             for s in sentinels))
        wait_for(lambda: all("master_link_status:up" in redis(n, "INFO", "replication") for n in redis_nodes[1:]))
        def start_app(app, member):
            start(app, "-p", "127.0.0.1::8080", "-v", f"{args.jar.resolve()}:/shadow-demo.jar:ro",
                  "--entrypoint", "java", args.java_image, "-Xms48m", "-Xmx160m", "-jar", "/shadow-demo.jar",
                  "--shadow.mode=LOCAL", "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false",
                  "--shadow.demo.readiness=true", "--management.health.redis.enabled=false",
                  "--spring.data.redis.sentinel.master=shadow",
                  "--spring.data.redis.sentinel.nodes=" + ",".join(s + ":26379" for s in sentinels),
                  "--spring.data.redis.timeout=400ms", "--spring.data.redis.connect-timeout=400ms",
                  "--shadow.readiness-windows.enabled=true", "--shadow.readiness-windows.deployment=sentinel-test",
                  "--shadow.readiness-windows.backend=REDIS", f"--shadow.readiness-windows.instance={member}",
                  "--shadow.readiness-windows.window=5s", "--shadow.readiness-windows.settlement=600ms",
                  "--shadow.readiness-windows.refresh=500ms", "--shadow.readiness-windows.history-windows=5",
                  "--shadow.readiness-windows.expected-instances=" + ",".join(apps),
                  "--shadow.readiness-windows.operations=demo-quote",
                  "--shadow.readiness-windows.minimum-valid-comparisons=3",
                  "--shadow.readiness-windows.maximum-p95-increase-percent=1000000")
            endpoints[app] = docker("port", network + "-" + app, "8080/tcp")

        for app in apps:
            start_app(app, app)
        normal = wait_for(lambda: ready_after(0))
        record("normal", normal)

        def fresh():
            load()
            row = report()
            now = time.time_ns() // 1_000_000
            return row if (row["decision"] == "READY" and 0 <= now - row["assessed_at_ms"] < 180
                           and now + 1300 < row["window_end_ms"] + 5_600) else None

        normal = wait_for(fresh)
        docker("pause", network + "-replica-b")
        assert docker("exec", network + "-primary", "sh", "-ec",
                      'printf "SET shadow:sentinel:test %s\\nWAIT 1 400\\n" "$1" | redis-cli --raw',
                      "--", network).splitlines() == ["OK", "1"]
        crash_ms = time.time_ns() // 1_000_000
        docker("kill", network + "-primary")
        killed_ms = time.time_ns() // 1_000_000
        observations = []
        detected = False

        def promoted():
            nonlocal detected
            load()
            row = report()
            observations.append({"observed_at_ms": time.time_ns() // 1_000_000, "report": row})
            if not args.baseline:
                assert row["decision"] != "READY" or row["window_start_ms"] >= crash_ms, (
                    f"Unexpected stale READY after primary kill: {row}"
                )
            if (row["decision"] == "INCONCLUSIVE" and row["window_start_ms"] == normal["window_start_ms"]
                    and (args.baseline or row["evidence_status"] != "observed")):
                detected = True
            return detected and "role:master" in redis("replica-a", "INFO", "replication")

        wait_for(promoted)
        record("crash", {"started_at_ms": crash_ms, "kill_completed_at_ms": killed_ms,
                         "observations": observations})
        cached_ready_after_kill = sum(
            1 for entry in observations
            if entry["report"]["decision"] == "READY" and entry["report"]["window_start_ms"] < crash_ms
        )
        first_inconclusive_ms = next(
            (entry["observed_at_ms"] - killed_ms for entry in observations
             if entry["report"]["decision"] == "INCONCLUSIVE"),
            None,
        )
        if args.baseline:
            last_cached = max((entry["observed_at_ms"] - crash_ms for entry in observations
                               if entry["report"]["decision"] == "READY"), default=-1)
            assert last_cached >= 0, "Expected a cached READY after the kill"
            print(json.dumps({"verdict": "baseline_reproduced", "last_cached_ready_ms": last_cached}))
            return
        docker("unpause", network + "-replica-b")
        promoted_ip = ip("replica-a")
        wait_for(lambda: f"master_host:{promoted_ip}" in redis("replica-b", "INFO", "replication")
                 and redis("replica-b", "GET", "shadow:sentinel:test") == network)
        recovered = wait_for(lambda: ready_after(crash_ms))
        record("promoted", recovered)
        docker("start", network + "-primary")
        wait_for(lambda: "role:slave" in redis("primary", "INFO", "replication"))
        redis("replica-b", "CONFIG", "SET", "replica-priority", "0")
        restarted, excluded = ip("primary"), ip("replica-b")

        def sentinels_ready_for_failback():
            # Sentinels read replicas every 10 seconds. One that still has the old priority can promote
            # replica-b. One that still has the restarted primary as a master sees its promotion as a
            # stale role and turns it back into a replica (+convert-to-slave), which aborts the failover.
            views = {sentinel: sentinel_view(sentinel) for sentinel in sentinels}
            ready = all(restarted in view and excluded in view
                        and view[excluded]["slave-priority"] == "0"
                        and view[restarted]["flags"] == "slave"
                        and view[restarted]["role-reported"] == "slave"
                        and view[restarted]["master-link-status"] == "ok" for view in views.values())
            return views if ready else None

        record("failback-views", wait_for(sentinels_ready_for_failback))
        restore_ms = time.time_ns() // 1_000_000
        assert redis(sentinels[0], "SENTINEL", "FAILOVER", "shadow", port="26379") == "OK"
        wait_for(lambda: "role:master" in redis("primary", "INFO", "replication"))
        wait_for(lambda: "role:slave" in redis("replica-a", "INFO", "replication"))

        def fresh_after_failback():
            result = ready_after(restore_ms)
            return result if result and all(item["fresh_after_ms"] >= restore_ms for item in result) else None

        restored = wait_for(fresh_after_failback)
        record("restored", restored)
        for item in recovered + restored:
            assert item["evidence_status"] == "observed"
            assert item["fresh_after_ms"] <= item["window_start_ms"]
            assert item["assessed_at_ms"] <= item["generated_at_ms"] < item["expires_at_ms"]
            total = item["aggregate"]["metrics"]["valid_comparisons"]
            assert total == sum(member["assessment"]["metrics"]["valid_comparisons"]
                                for member in item["instances"].values())
        duplicate = "shop-c-duplicate"
        duplicate_started = time.time_ns() // 1_000_000
        start_app(duplicate, apps[-1])

        def ready_with_duplicate():
            assert http(duplicate, "/demo/comparison?amount=100") == {"total": 105}
            duplicate_report = report(duplicate)
            assert duplicate_report["decision"] == "INCONCLUSIVE"
            result = ready_after(duplicate_started)
            if result and duplicate_report["evidence_status"] == "store_unavailable":
                return {"roster": result, "duplicate": duplicate_report}
            return None

        record("duplicate", wait_for(ready_with_duplicate))
        print(json.dumps({"verdict": "passed", "boot_instances": 3, "sentinels": 3,
                          "redis_replicas": 2, "duplicate": "excluded", "original_http_errors": 0,
                          "cached_ready_after_kill": cached_ready_after_kill,
                          "first_inconclusive_after_kill_ms": first_inconclusive_ms}))
    finally:
        for name in containers:
            with (args.out / (name + ".log")).open("w") as log:
                subprocess.run(["docker", "logs", network + "-" + name], stdout=log, stderr=log)
        if containers:
            subprocess.run(["docker", "rm", "-f", *(network + "-" + name for name in containers)],
                           capture_output=True)
        subprocess.run(["docker", "network", "rm", network], capture_output=True)


if __name__ == "__main__":
    main()
