#!/usr/bin/env python3
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener


ROOT = Path(__file__).resolve().parent
LOCAL_HTTP = build_opener(ProxyHandler({}))


def request(url, headers=None):
    message = Request(url, headers=headers or {})
    with LOCAL_HTTP.open(message, timeout=3) as response:
        return response.read().decode("utf-8")


def await_result(label, operation):
    deadline = time.monotonic() + 60
    last = None
    while time.monotonic() < deadline:
        try:
            if operation():
                return
        except (OSError, ValueError) as error:
            last = str(error)
        time.sleep(1)
    raise SystemExit(f"{label} failed ({last or 'condition not met'})")


def outcome_count(source, *statuses):
    metrics = request(f"{source}/actuator/prometheus")
    observed = re.findall(
        r'^shadow_outcomes_total\{[^\n]*status="([A-Z_]+)"[^\n]*\} ([\d.eE+-]+)$', metrics, re.M)
    return sum(float(value) for status, value in observed if status in statuses)


def prometheus_has_mismatch(grafana):
    query = 'shadow_checks_total{job="shadow",role="source",scope="final",axis="value",verdict="MISMATCH"}'
    result = json.loads(request(f"{grafana}/api/datasources/proxy/uid/shadow-prometheus/api/v1/query?"
                                + urlencode({"query": query})))
    return any(float(row["value"][1]) >= 1 for row in result["data"]["result"])


def quote(source):
    result = json.loads(request(f"{source}/quote?amount=100", {
        "Authorization": "Bearer synthetic-business-credential",
        "X-Shadow-Api-Key": "synthetic-unrelated-key",
    }))
    if result != {"total": 105}:
        raise SystemExit(f"Unexpected AS-IS response: {result}")


def main():
    parser = argparse.ArgumentParser(description="Verify the local Spring Shadow Compose sample")
    parser.add_argument("--fault-demo", action="store_true", help="Stop and restart the local demo TARGET")
    parser.add_argument("--project-name", default="distributed-sample", help="Compose project name for --fault-demo")
    args = parser.parse_args()
    try:
        source_port = int(os.environ.get("SHADOW_DEMO_SOURCE_PORT") or "18080")
        grafana_port = int(os.environ.get("SHADOW_DEMO_GRAFANA_PORT") or "13000")
        if not all(1 <= port <= 65535 for port in (source_port, grafana_port)):
            raise ValueError()
    except ValueError:
        parser.error("SHADOW_DEMO_SOURCE_PORT and SHADOW_DEMO_GRAFANA_PORT must be ports from 1 to 65535")
    source = f"http://127.0.0.1:{source_port}"
    grafana = f"http://127.0.0.1:{grafana_port}"
    await_result("SOURCE readiness", lambda: json.loads(request(f"{source}/actuator/health"))["status"] == "UP")
    await_result("Connection preparation", lambda: json.loads(request(f"{source}/demo/preflight"))["status"] != "RUNNING")
    preparation = json.loads(request(f"{source}/demo/preflight"))["status"]
    if preparation != "SUCCEEDED":
        raise SystemExit(f"Connection preparation: {preparation}. Check TARGET TLS and the REMOTE credential.")
    compared = outcome_count(source, "COMPARED")
    quote(source)
    await_result("Successful comparison", lambda: outcome_count(source, "COMPARED") > compared)
    await_result("Provisioned Grafana dashboard", lambda: json.loads(
        request(f"{grafana}/api/dashboards/uid/spring-shadow"))["dashboard"]["uid"] == "spring-shadow")
    await_result("Prometheus final mismatch", lambda: prometheus_has_mismatch(grafana))
    if args.fault_demo:
        compose = ["docker", "compose", "-p", args.project_name, "-f", str(ROOT / "compose.yml")]
        outage_statuses = ("REMOTE_TRANSPORT_FAILED", "TIMED_OUT")
        failures = outcome_count(source, *outage_statuses)
        subprocess.run([*compose, "stop", "target"], check=True, timeout=30)
        try:
            quote(source)
            await_result("TARGET down result", lambda: outcome_count(source, *outage_statuses) > failures)
            print("Verified that a TARGET outage leaves the AS-IS quote available.")
        finally:
            subprocess.run([*compose, "start", "target"], check=True, timeout=30)
    print("Verified HTTPS/API Key preparation, AS-IS total, REMOTE mismatch, and Grafana/Prometheus.")


if __name__ == "__main__":
    main()
