#!/usr/bin/env python3
"""Upgrade and roll back one instance over stored history: verify-published-upgrade.py OLD_JAR NEW_JAR OUT."""
import json, re, subprocess, sys, time
from pathlib import Path
from urllib.error import URLError
from urllib.request import urlopen

old, new, out = sys.argv[1], sys.argv[2], Path(sys.argv[3])
out.mkdir(parents=True, exist_ok=True)


def get(port, path):
    with urlopen(f"http://127.0.0.1:{port}{path}", timeout=3) as response:
        return json.loads(response.read())


def start(jar, log, options):
    with log.open("wb") as output:
        process = subprocess.Popen(["java", "-Xmx160m", "-jar", jar, "--server.port=0", "--shadow.mode=LOCAL",
            "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false", "--shadow.demo.readiness=true",
            "--management.health.redis.enabled=false", "--shadow.readiness-windows.enabled=true",
            "--shadow.readiness-windows.deployment=upgrade", "--shadow.readiness-windows.instance=shop-a",
            "--shadow.readiness-windows.expected-instances=shop-a", "--shadow.readiness-windows.operations=demo-quote",
            "--shadow.readiness-windows.window=5s", "--shadow.readiness-windows.settlement=600ms",
            "--shadow.readiness-windows.refresh=400ms", "--shadow.readiness-windows.history-windows=60",
            "--shadow.readiness-windows.minimum-valid-comparisons=3",
            "--shadow.readiness-windows.maximum-p95-increase-percent=1000000", *options],
            stdout=output, stderr=subprocess.STDOUT)
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline and process.poll() is None:
        match = re.search(r"Tomcat started on port\D*(\d+)\s", log.read_text(errors="replace"))
        if match:
            try:
                assert get(match[1], "/demo/comparison?amount=100") == {"total": 105}
                return process, match[1]
            except URLError:
                pass
        time.sleep(0.2)
    raise AssertionError(log.read_text(errors="replace")[-3000:])


def stable(report):
    report = report["distributed_readiness"]
    return {key: report[key] for key in ("aggregate", "instances", "decision", "window_start_ms", "window_end_ms")}


def run(backend, options):
    seen, results = {}, []
    for step, jar in (("0.9.1", old), ("0.10.0", new), ("0.9.1-rollback", old)):
        process, port = start(jar, out / f"{backend}-{step}.log", options)
        try:
            for window, (writer, stored) in seen.items():
                read = stable(get(port, f"/demo/readiness?start={window}"))
                assert read == stored, (backend, step, "misread history written by", writer, read, stored)
                results.append(f"{step} read history written by {writer}")
            deadline = time.monotonic() + 40
            while True:
                get(port, "/demo/comparison?amount=100")
                report = get(port, "/demo/readiness")["distributed_readiness"]
                if report["decision"] == "READY":
                    break
                assert time.monotonic() < deadline, (backend, step, report)
                time.sleep(0.05)
            window = report["window_start_ms"]
            assert window not in seen
            history = stable(get(port, f"/demo/readiness?start={window}"))
            assert history["aggregate"]["metrics"]["valid_comparisons"] >= 3, history
            seen[window] = (step, history)
        finally:
            process.terminate()
            process.wait(15)
    assert len(results) == 3
    print(json.dumps({"backend": backend, "reads": results}), flush=True)


run("FILE", ["--shadow.readiness-windows.backend=FILE", f"--shadow.readiness-windows.history-directory={out / 'history'}"])
redis = subprocess.check_output(["docker", "run", "--rm", "-d", "-p", "127.0.0.1::6379", "redis:7.4-alpine"], text=True).strip()
try:
    port = subprocess.check_output(["docker", "port", redis, "6379/tcp"], text=True).strip().rsplit(":", 1)[-1]
    run("REDIS", ["--shadow.readiness-windows.backend=REDIS", "--spring.data.redis.host=127.0.0.1", f"--spring.data.redis.port={port}"])
finally:
    subprocess.run(["docker", "rm", "-f", redis], capture_output=True)
