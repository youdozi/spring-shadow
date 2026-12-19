#!/usr/bin/env python3
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener


ROOT = Path(__file__).resolve().parent
SOURCE = "http://127.0.0.1:18080"
GRAFANA = "http://127.0.0.1:13000"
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
        except (URLError, TimeoutError, ValueError) as error:
            last = str(error)
        time.sleep(1)
    raise SystemExit(f"{label} failed ({last or 'condition not met'})")


def outcome_count(status):
    metrics = request(f"{SOURCE}/actuator/prometheus")
    return sum(float(value) for value in re.findall(
        rf'^shadow_outcomes_total\{{[^\n]*status="{status}"[^\n]*\}} ([\d.eE+-]+)$', metrics, re.M))


def prometheus_has_mismatch():
    query = 'shadow_checks_total{job="shadow",role="source",scope="final",axis="value",verdict="MISMATCH"}'
    result = json.loads(request(f"{GRAFANA}/api/datasources/proxy/uid/shadow-prometheus/api/v1/query?"
                                + urlencode({"query": query})))
    return any(float(row["value"][1]) >= 1 for row in result["data"]["result"])


def quote():
    result = json.loads(request(f"{SOURCE}/quote?amount=100", {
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
    await_result("SOURCE readiness", lambda: json.loads(request(f"{SOURCE}/actuator/health"))["status"] == "UP")
    await_result("Connection preparation", lambda: json.loads(request(f"{SOURCE}/demo/preflight"))["status"] != "RUNNING")
    preparation = json.loads(request(f"{SOURCE}/demo/preflight"))["status"]
    if preparation != "SUCCEEDED":
        raise SystemExit(f"Connection preparation: {preparation}. Check TARGET TLS and the REMOTE credential.")
    compared = outcome_count("COMPARED")
    quote()
    await_result("Successful comparison", lambda: outcome_count("COMPARED") > compared)
    await_result("Provisioned Grafana dashboard", lambda: json.loads(
        request(f"{GRAFANA}/api/dashboards/uid/spring-shadow"))["dashboard"]["uid"] == "spring-shadow")
    await_result("Prometheus final mismatch", prometheus_has_mismatch)
    if args.fault_demo:
        compose = ["docker", "compose", "-p", args.project_name, "-f", str(ROOT / "compose.yml")]
        failures = outcome_count("REMOTE_TRANSPORT_FAILED")
        subprocess.run([*compose, "stop", "target"], check=True, timeout=30)
        try:
            quote()
            await_result("TARGET down result", lambda: outcome_count("REMOTE_TRANSPORT_FAILED") > failures)
        finally:
            subprocess.run([*compose, "start", "target"], check=True, timeout=30)
    print("Verified HTTPS/API Key preparation, AS-IS total, REMOTE mismatch, and Grafana/Prometheus.")


if __name__ == "__main__":
    main()
