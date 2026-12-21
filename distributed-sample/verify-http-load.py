#!/usr/bin/env python3
"""Offer paced synthetic traffic to the real comparison endpoint on loopback."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection, HTTPException
import json
from pathlib import Path
import re
import socket
import subprocess
from threading import BoundedSemaphore, local
import time


NS = 1_000_000_000


def status(port, path):
    connection = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", path)
        response = connection.getresponse()
        if response.status != 200:
            raise ValueError(f"{path} returned HTTP {response.status}")
        return response.read()
    finally:
        connection.close()


def exercise(port, rate, seconds, output):
    total = rate * seconds
    start = time.monotonic_ns() + 100_000_000
    rows = [None] * total
    workers = local()
    slots = BoundedSemaphore(32)

    def offer(index, due, next_due):
        begin = time.monotonic_ns()
        if begin >= next_due:
            rows[index] = (due - start, None, None, "worker_late")
            slots.release()
            return
        amount = index % 10_000 + 1
        outcome = "ok"
        try:
            if not hasattr(workers, "connection"):
                workers.connection = HTTPConnection("127.0.0.1", port, timeout=3)
            workers.connection.request("GET", f"/demo/comparison?amount={amount}")
            response = workers.connection.getresponse()
            content = response.read()
            if response.status != 200:
                outcome = f"http_{response.status}"
            elif json.loads(content) != {"total": amount + 5}:
                outcome = "wrong_original"
        except (OSError, HTTPException, ValueError):
            outcome = "request_error"
            workers.connection.close()
        finally:
            rows[index] = (due - start, begin - start, time.monotonic_ns() - start, outcome)
            slots.release()

    with ThreadPoolExecutor(max_workers=32) as pool:
        for index in range(total):
            due, next_due = start + index * NS // rate, start + (index + 1) * NS // rate
            remaining = due - time.monotonic_ns()
            if remaining > 150_000:
                time.sleep((remaining - 100_000) / NS)
            while time.monotonic_ns() < due:
                pass
            if time.monotonic_ns() >= next_due:
                rows[index] = (due - start, None, None, "scheduler_late")
            elif not slots.acquire(blocking=False):
                rows[index] = (due - start, None, None, "workers_busy")
            else:
                pool.submit(offer, index, due, next_due)
    with output.open("w") as stream:
        for row in rows:
            stream.write(json.dumps(row, separators=(",", ":")) + "\n")
    outcomes = Counter(outcome for _, _, _, outcome in rows)
    durations = sorted(end - begin for _, begin, end, _ in rows if end is not None)
    return {"rate": rate, "seconds": seconds, "planned": total, "outcomes": outcomes,
            "started": len(durations), "completed_after_window": sum(
                end >= seconds * NS for _, _, end, _ in rows if end is not None),
            "catch_up": 0, "p95_ns": durations[(len(durations) * 95 + 99) // 100 - 1] if durations else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=30)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    with (args.out / "boot.log").open("w") as log:
        process = subprocess.Popen([
            "java", "-Xms64m", "-Xmx256m", f"-Xlog:gc:file={args.out / 'jvm.log'}",
            "-jar", args.jar.resolve(), "--server.address=127.0.0.1", f"--server.port={port}",
            "--shadow.mode=LOCAL", "--shadow.final-check.mode=BOTH", "--shadow.tracing.enabled=false",
            "--management.health.redis.enabled=false",
            "--shadow.demo.readiness=true", "--shadow.readiness-windows.enabled=true",
            "--shadow.readiness-windows.deployment=http-load", "--shadow.readiness-windows.instance=one",
            "--shadow.readiness-windows.expected-instances=one", "--shadow.readiness-windows.operations=demo-quote",
            "--shadow.adaptive-sampling.enabled=true", "--shadow.adaptive-sampling.max-rate=1",
            "--logging.level.local.shadow.boot.ShadowAutoConfiguration=WARN",
        ], stdout=log, stderr=subprocess.STDOUT)
    try:
        for _ in range(160):
            assert process.poll() is None
            try:
                status(port, "/actuator/health")
                break
            except (OSError, HTTPException):
                time.sleep(.25)
        else:
            raise RuntimeError("Boot HTTP server did not start")
        exercise(port, 120, 5, args.out / "warmup.jsonl")
        phases = []
        for rate in (120, 500, 1000, 120):
            label = f"{len(phases) + 1}-{rate}"
            phases.append(exercise(port, rate, args.seconds, args.out / f"{label}.jsonl"))
            for _ in range(30):
                metrics = status(port, "/actuator/prometheus")
                if re.search(rb"(?m)^shadow_collection_outstanding 0(?:\.0)?$", metrics):
                    break
                time.sleep(.1)
            else:
                raise AssertionError("Comparison delivery did not settle")
            (args.out / f"{label}-metrics.txt").write_bytes(metrics)
        (args.out / "http-load.json").write_text(json.dumps(phases, indent=2) + "\n")
        print(json.dumps(phases))
        for phase in phases:
            outcomes = phase["outcomes"]
            assert outcomes["ok"] == phase["started"] and phase["started"] > 0, phase
    finally:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


if __name__ == "__main__":
    main()
