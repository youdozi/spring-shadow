#!/usr/bin/env python3
import argparse
import base64
import concurrent.futures
import csv
import json
import math
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

from test_validation_html import run_mutation_tests
from validation_html import (AXIS_COUNTS, DECISIONS, FLOW, SAMPLING, STATISTICS, STATUS, displayed_number,
                             exactly_one, metric_key, parse_report, require, verify_rendered)

ROOT = Path(__file__).resolve().parents[1]
DASHBOARD = ROOT / "config/grafana/shadow-validation.json"
SNAPSHOT_DASHBOARD = ROOT / "config/grafana/shadow-validation-snapshot.json"
SERVICES = ("orders-local", "orders-source", "orders-target")
SCOPES = {
    "최종": ("final", 19, 3, 0),
    "discount": ("step.discount", 17, 3, 2),
    "shipping": ("step.shipping", 15, 0, 2),
}


SCOPE_LABELS = {label: scope for label, (scope, *_) in SCOPES.items()}
PHASES = {
    "empty": ("INSUFFICIENT", (0, 0, 0), (0, 0, 0)),
    "pass": ("PASS", (8, 8, 6), (0, 0, 0)),
    "one-sided": ("HOLD", (10, 10, 6), (0, 0, 2)),
    "required-missing": ("HOLD", (12, 10, 8), (0, 2, 2)),
}


def request(url, body=None, headers=None):
    req = Request(url, data=None if body is None else json.dumps(body).encode(),
                  headers={"Content-Type": "application/json", **(headers or {})})
    with urlopen(req, timeout=10) as response:
        return response.read().decode()


def read_json(url, body=None, headers=None):
    return json.loads(request(url, body, headers))


def wait_for(action, timeout=30):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            result = action()
            if result:
                return result
        except (URLError, TimeoutError):
            pass
        time.sleep(0.1)
    raise TimeoutError("Loopback service readiness or sample completion timed out")


def free_ports(count):
    sockets = []
    try:
        for _ in range(count):
            sock = socket.socket()
            sockets.append(sock)
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]
    finally:
        for sock in sockets:
            sock.close()


def at(port, path=""):
    return f"http://127.0.0.1:{port}{path}"


def exposed_values(text, name, **labels):
    for row in text.splitlines():
        matched = re.fullmatch(re.escape(name) + r'(?:\{([^}]*)\})? (\S+)', row)
        if matched:
            row_labels = dict(re.findall(r'(\w+)="([^"]*)"', matched[1] or ""))
            if all(row_labels.get(key) == value for key, value in labels.items()):
                yield float(matched[2])


def exposed(text, name, **labels):
    return sum(exposed_values(text, name, **labels))


def exact(text, name, expect, **labels):
    actual = exposed(text, name, **labels)
    require(actual == expect, f"{name}/{labels}: actual {actual}, expected {expect}")


def verify_html_and_scrape(display, text, batches, remote, regressions):
    counts = {label: int(display[metric_key("flow", kind=kind)]) // batches for kind, label in FLOW.items()}
    status = "REMOTE_AUTHENTICATION_FAILED"
    require(exactly_one(exposed_values(text, "shadow_outcomes_total", status=status), status) == 0,
            f"{status} should be present and zero in the normal sample")
    for name, expected, labels in (
        ("shadow_outcomes_total", 17, {"status": "COMPARED"}),
        ("shadow_outcomes_total", 1, {"status": "CANDIDATE_FAILED"}),
        ("shadow_collection_delivered_total", 20, {}),
        ("shadow_collection_failures_total", 0, {}),
        ("shadow_sampling_decisions_total", 1, {"decision": "FIXED_SKIP"}),
        ("shadow_remote_http_seconds_count", 20 if remote else 0, {}),
        ("shadow_queue_seconds_count", 20, {"started": "true"}),
    ):
        exact(text, name, expected * batches, **labels)
    scopes = {}
    for scope, count, mismatch, excluded in SCOPES.values():
        time_regressions = regressions[scope]
        for axis, verdict, expected in (
            ("value", "MATCH", (count - mismatch) * batches), ("value", "MISMATCH", mismatch * batches),
            ("time", "WITHIN_TOLERANCE", count * batches - time_regressions), ("time", "REGRESSION", time_regressions),
            ("value", "EXCLUDED", excluded * batches), ("time", "EXCLUDED", excluded * batches),
        ):
            exact(text, "shadow_checks_total", expected, scope=scope, axis=axis, verdict=verdict)
        stats = {}
        for statistic, label in STATISTICS.items():
            stats[label] = [float(display[metric_key("execution_milliseconds", scope=scope,
                                                     statistic=statistic, side=side)])
                            for side in ("as-is", "to-be")]
            stats[label].append(display[metric_key("improvement_percent", scope=scope, statistic=statistic)])
        for index, side in enumerate(("as-is", "to-be")):
            exact(text, "shadow_execution_seconds_count", count * batches, scope=scope, side=side)
            exact(text, "shadow_execution_distribution_seconds_bucket", count * batches, scope=scope, side=side, le="+Inf")
            require(exposed(text, "shadow_execution_seconds", scope=scope, side=side, quantile="0.95") > 0,
                    "Existing execution summary p95 is missing")
            expected = exposed(text, "shadow_execution_seconds_sum", scope=scope, side=side) * 1000 / (count * batches)
            require(math.isclose(stats["평균"][index], expected, abs_tol=0.000001), f"{scope}/{side} mean")
            values = [stats[key][index] for key in ("p50", "p95", "p99", "최대")]
            require(values == sorted(values), f"{scope}/{side} percentile order")
        for _, (left, right, change) in stats.items():
            require(abs(float(change[:-1]) - 100 * (left - right) / left) < 0.002, f"{scope} improvement")
        scopes[scope] = stats
    require(scopes["final"]["p95"][0] > scopes["final"]["p95"][1], "Final p95 must improve")
    require(scopes["step.shipping"]["p95"][0] < scopes["step.shipping"]["p95"][1], "Shipping p95 must regress")
    return {"flow_per_batch": counts, "scopes": scopes,
            "queue_mean_ms": exposed(text, "shadow_queue_seconds_sum") * 1000 / (20 * batches),
            "http_mean_ms": exposed(text, "shadow_remote_http_seconds_sum") * 1000 / (20 * batches) if remote else None}


def proc(args, name, scratch, processes, env=None):
    with (scratch / f"{name}.log").open("w") as log:
        process = subprocess.Popen([str(arg) for arg in args], env=env, stdout=log, stderr=subprocess.STDOUT)
    processes.append((name, process))
    return process


def run_batch(base, n):
    triggered = time.time() - 0.001
    read_json(base + "/sample/run", {})
    def completed():
        current = read_json(base + "/sample/state")
        if current["batch"] == n:
            require(current["status"] != "FAILED", f"Workload failed in batch {n}")
            return current["status"] == "DONE"
        return False
    wait_for(completed)
    return triggered, time.time()


def prom_query(base, expression, end):
    response = read_json(base + "/api/v1/query?" + urlencode({"query": expression, "time": end}))
    require(response["status"] == "success", "Prometheus query failed")
    return response["data"]["result"]


def dashboard_queries(prom, start, end, path=DASHBOARD, first_regressions=None, final_regressions=None):
    seconds = end - start
    dashboard = json.loads(path.read_text())
    results = {}
    for panel in dashboard["panels"]:
        queries = {}
        for target in panel["targets"]:
            expression = target["expr"].replace("${service:regex}", "orders-local|orders-source")
            expression = expression.replace("${instance:regex}", ".*").replace("${scope:regex}", ".*")
            expression = expression.replace("$__rate_interval", f"{seconds}s").replace("$__range", f"{seconds}s")
            result = prom_query(prom, expression, end)
            require(result, f"Empty Prometheus result for panel {panel['id']}/{target['refId']}")
            queries[target["refId"]] = [{"labels": value["metric"], "value": float(value["value"][1])} for value in result]
            require(all(math.isfinite(row["value"]) for row in queries[target["refId"]]), f"Nonfinite panel {panel['id']}")
        results[panel["id"]] = queries
    if path == SNAPSHOT_DASHBOARD:
        return results
    for job in SERVICES[:2]:
        def row(panel, ref, **labels):
            return next(result["value"] for result in results[panel][ref]
                        if result["labels"].get("job") == job
                        and all(result["labels"].get(key) == value for key, value in labels.items()))
        for scope, count, mismatch, excluded in SCOPES.values():
            old = first_regressions[job][scope]
            regression = final_regressions[job][scope] - old
            require(abs(row(5, "A", scope=scope) - 100 * (count - mismatch) / count) < 1e-7, f"Panel match rate {job}/{scope}")
            actual_rate = row(5, "B", scope=scope)
            if old or not regression:
                require(abs(actual_rate - 100 * regression / count) < 1e-7, f"Panel regression rate {job}/{scope}")
            else:
                require(0 <= actual_rate <= 100 * regression / count + 1e-7, f"Panel first regression {job}/{scope}")
            for side in ("as-is", "to-be"):
                estimated = row(4, "A", scope=scope, side=side)
                require(abs(estimated - count) < 3, f"Panel timing n {job}/{scope}/{side}: {estimated}")
            for axis in ("value", "time"):
                require(abs(row(6, "A", scope=scope, axis=axis, verdict="COMPARABLE") - count) < 3,
                        f"Panel comparable denominator {job}/{scope}/{axis}")
            for axis, verdict, expected in (("value", "MISMATCH", mismatch), ("time", "REGRESSION", regression if old else 0),
                                            ("value", "EXCLUDED", excluded), ("time", "EXCLUDED", excluded)):
                if expected:
                    require(abs(row(6, "A", scope=scope, axis=axis, verdict=verdict) - expected) < 1,
                            f"Panel {job}/{scope}/{verdict}")
        require(row(2, "A", scope="final") > 20 and row(2, "A", scope="step.shipping") < 0,
                f"Panel improvement sign {job}")
        require(abs(row(7, "A", status="COMPARED") / row(7, "A", status="CANDIDATE_FAILED") - 17) < 1e-6,
                f"Panel comparison throughput {job}")
        require(abs(row(9, "A") / row(7, "A", status="CANDIDATE_FAILED") - 20) < 1e-6, f"Panel delivery {job}")
        require(abs(row(8, "A", decision="FIXED_SKIP") / row(7, "A", status="CANDIDATE_FAILED") - 1) < 1e-6,
                f"Panel skip {job}")
        require(row(11, "A", started="true") >= 0, f"Panel queue {job}")
    require(all(row["labels"]["job"] == "orders-source" and row["value"] > 0 for row in results[12]["A"]),
            "HTTP duration belongs to the remote source")
    return results


def html_period(display):
    return [displayed_number("period_seconds", display[metric_key("period_seconds", boundary=boundary)])
            for boundary in ("start", "end")]


def phase_checks(prom, reports, job, finish):
    for phase, (decision, counts, excluded) in PHASES.items():
        display = reports[phase]
        verify_rendered(display, metric_key("decision", state=decision), 1)
        start, end = html_period(display)
        for index, (scope, *_) in enumerate(SCOPES.values()):
            for axis, ratio in (("value", 100), ("time", 0)):
                for name, number in (("comparable", counts[index]), ("excluded", excluded[index]),
                                     ("disabled", 0), ("error", 0)):
                    verify_rendered(display, metric_key("axis_count", scope=scope, axis=axis, kind=name), number)
                key = metric_key("axis_percent", scope=scope, axis=axis)
                if counts[index]:
                    verify_rendered(display, key, ratio)
                else:
                    require(key not in display and display[metric_key("axis_enabled", scope=scope, axis=axis)] == "—",
                            f"{job}/{phase}/{scope}/{axis} should show a blank ratio")
        if not prom:
            continue
        selector = f'service="{job}"'
        prefix = "shadow_validation_snapshot_"
        query = prefix + f'period_seconds{{{selector},boundary="end"}} == {end}'
        response = read_json(prom + "/api/v1/query_range?" + urlencode({
            "query": query, "start": end, "end": min(end + 3, finish), "step": 0.1}))
        matches = response["data"]["result"]
        require(len(matches) == 1, f"Historical scrape {job}/{phase}")
        at_time = matches[0]["values"][0][0]
        result = prom_query(prom, prefix + f'period_seconds{{{selector},boundary="start"}}', at_time)
        require(float(result[0]["value"][1]) == start, f"{job}/{phase} start")
        result = prom_query(prom, prefix + f'decision{{{selector}}} == 1', at_time)
        require(len(result) == 1 and result[0]["metric"]["state"] == decision, f"{job}/{phase} decision")
        result = prom_query(prom, prefix + f'axis_count{{{selector}}}', at_time)
        axes = {(item["metric"]["scope"], item["metric"]["axis"], item["metric"]["kind"]):
                float(item["value"][1]) for item in result}
        for index, (_, (scope, *_)) in enumerate(SCOPES.items()):
            for axis in ("value", "time"):
                require(axes[scope, axis, "comparable"] == counts[index], f"{job}/{phase}/{scope}/{axis} denominator")
                require(axes[scope, axis, "excluded"] == excluded[index], f"{job}/{phase}/{scope}/{axis} excluded")
        structure = prom_query(prom, prefix + f'structure{{{selector}}}', at_time)
        diagnostics = {(item["metric"]["scope"], item["metric"]["kind"]):
                       float(item["value"][1]) for item in structure}
        if phase in ("one-sided", "required-missing"):
            require(diagnostics["step.shipping", "MISSING"] == 2, f"{job}/{phase} one-sided gap")
        if phase == "required-missing":
            require(diagnostics["step.discount", "required_BOTH"] == 2, f"{job}/{phase} both required missing")


def expected_timing(samples, approximate):
    nanos = sorted(samples)
    stats = {"mean": sum(nanos) / len(nanos), "max": nanos[-1]}
    bounds = {}
    for percentile in (50, 95, 99):
        name = f"p{percentile}"
        value = nanos[(percentile * len(nanos) + 99) // 100 - 1]
        if approximate:
            # Above 127 ns each power-of-two interval is split into 64 equal buckets.
            width = 1 << max(0, value.bit_length() - 7)
            start = value // width * width
            lower, upper = max(start, nanos[0]), min(start + width - 1, nanos[-1])
        else:
            lower = upper = value
        bounds[name] = lower, upper
        stats[name] = (lower + upper) // 2
    return stats, bounds


def improvement(baseline, candidate):
    return 100 * (baseline - candidate) / baseline


def verify_snapshot_panels(panels, grafana_rows, args, ports, reports, batches, end, prom, time_bounds, regressions):
    records = []
    summary = {}
    mutation_tests = {}
    prefix = "shadow_validation_snapshot_"
    flow = {"COMPARED": 17, "DELIVERED": 20, "SKIPPED": 1, "FAILED": 3, "OBSERVED": 20}
    outcomes = {"COMPARED": 17, "REQUIRED_STEPS_MISSING": 2, "CANDIDATE_FAILED": 1}
    sampling = {"FIXED_SKIP": 1, "SELECTED": 20}
    for mode, job, port in zip(("local", "remote"), SERVICES, ports):
        observed_timings = read_json(at(port, "/sample/observed-timings"))
        display = reports[mode]["hold"]
        snapshot = json.loads((args.out / mode / "hold.json").read_text())
        json_scopes = {scope["scope"]: scope for scope in snapshot["scopes"]}
        start_period, end_period = html_period(display)
        output = request(at(port, "/sample/snapshot"))
        compared = set()
        panel_keys = set()

        def check(panel, name, expected, *, shown=True, bounds=None, **labels):
            key = metric_key(name, **labels)
            if bounds:
                rendered = display[key]
                period = displayed_number(name, rendered)
                require(bounds[0] <= period <= bounds[1], f"HTML period outside sampled run {job}/{labels}")
                target = period
            else:
                rendered = verify_rendered(display, key, expected) if shown else None
                target = expected
            if shown:
                compared.add(key)
            else:
                require(key not in display, f"Unexpected displayed metric {key}")
            raw = exactly_one(exposed_values(output, prefix + name, **labels), f"snapshot exposition {job}/{key}")
            require(math.isclose(raw, target, rel_tol=0, abs_tol=1e-9), f"{job}/{key}: {raw} != {target}")
            promql_value = None
            if panels:
                rows = [row["value"] for row in panels[panel]["A"] if row["labels"].get("service") == job
                        and all(row["labels"].get(label) == val for label, val in labels.items())]
                result = exactly_one(rows, f"Prometheus dashboard query {job}/{key}")
                promql_value = result / 1000 if panel == 1 else result
                require(math.isclose(promql_value, target, rel_tol=0, abs_tol=1e-9), f"Snapshot PromQL {job}/{key}")
                panel_keys.add((panel, key))
            grafana_value = None
            if grafana_rows:
                selected = [row["value"] for row in grafana_rows[prefix + name] if row["labels"].get("service") == job
                            and all(row["labels"].get(label) == val for label, val in labels.items())]
                result = exactly_one(selected, f"Grafana query response {job}/{key}")
                grafana_value = result / 1000 if panel == 1 else result
                require(math.isclose(grafana_value, target, rel_tol=0, abs_tol=1e-9), f"Snapshot Grafana {job}/{key}")
            records.append((job, name, labels.get("scope", ""), "; ".join(
                f"{label}={val}" for label, val in sorted(labels.items()) if label != "scope"),
                expected, json.dumps(bounds) if bounds else None, rendered, "displayed" if shown else "not_displayed",
                raw, promql_value, grafana_value))

        launch, ready, trigger, finished = time_bounds[mode]
        check(1, "period_seconds", None, bounds=(launch, ready), boundary="start")
        check(1, "period_seconds", None, bounds=(trigger, finished), boundary="end")
        check(2, "decision", 1, state="HOLD")
        for state in DECISIONS.keys() - {"HOLD"}:
            raw = exactly_one(exposed_values(output, prefix + "decision", state=state), f"inactive decision {job}/{state}")
            require(raw == 0, f"Unexpected active decision {job}/{state}")
        for kind in FLOW:
            check(7, "flow", flow.get(kind, 0) * batches, kind=kind)
        for status in STATUS:
            check(9, "outcomes", outcomes.get(status, 0) * batches, status=status)
        for decision in SAMPLING:
            check(10, "sampling", sampling.get(decision, 0) * batches, decision=decision)
        check(8, "structure", 2 * batches, scope="step.shipping", kind="MISSING")
        check(8, "structure", 2 * batches, scope="step.discount", kind="required_BOTH")
        for scope, count, mismatch, excluded in SCOPES.values():
            check(8, "structure", count * batches, scope=scope, kind="MATCHED")
            total = count * batches
            for axis, numerator in (("value", (count - mismatch) * batches), ("time", regressions[job][scope])):
                for kind, number in (("comparable", total), ("numerator", numerator), ("other", total - numerator),
                                     ("excluded", excluded * batches), ("disabled", 0), ("error", 0)):
                    check(3, "axis_count", number, shown=kind in AXIS_COUNTS[axis],
                          scope=scope, axis=axis, kind=kind)
                check(4, "axis_percent", 100 * numerator / total, scope=scope, axis=axis)
                check(11, "axis_enabled", 1, shown=False, scope=scope, axis=axis)
            approximate = total > (args.timing_capacity if args.timing_capacity is not None else 10_000)
            samples = observed_timings[scope]
            require(all(len(samples[side]) == total for side in ("as-is", "to-be")), f"{job}/{scope} timing sample count")
            baseline, baseline_bounds = expected_timing(samples["as-is"], approximate)
            candidate, candidate_bounds = expected_timing(samples["to-be"], approximate)
            json_scope = json_scopes[scope]
            require((json_scope["timing_pairs"], json_scope["p95_approximate"], json_scope["baseline_p95_ns"],
                     json_scope["candidate_p95_ns"]) == (total, approximate, baseline["p95"], candidate["p95"]),
                    f"{job}/{scope} JSON timing statistics")
            check(12, "quantiles_approximate", int(approximate), shown=approximate, scope=scope)
            for statistic in STATISTICS:
                left, right = baseline[statistic], candidate[statistic]
                for side, independent in (("as-is", left), ("to-be", right)):
                    check(5, "execution_milliseconds", independent / 1_000_000,
                          scope=scope, statistic=statistic, side=side)
                check(6, "improvement_percent", improvement(left, right), scope=scope, statistic=statistic)
                if statistic.startswith("p"):
                    for index, bound in enumerate(("lower", "upper")):
                        for side, bounds in (("as-is", baseline_bounds), ("to-be", candidate_bounds)):
                            check(13, "quantile_bound_milliseconds", bounds[statistic][index] / 1_000_000,
                                  shown=approximate, scope=scope,
                                  statistic=statistic, side=side, bound=bound)
                        limit = improvement(baseline_bounds[statistic][index], candidate_bounds[statistic][1 - index])
                        check(14, "improvement_bound_percent", limit, shown=approximate, scope=scope,
                              statistic=statistic, bound=bound)
            if scope == "final":
                html = (args.out / mode / "hold.html").read_text()
                mutation_tests[mode] = run_mutation_tests(
                    html, SCOPE_LABELS, batches, baseline["p99"], baseline_bounds["p99"] if approximate else None)
        require(compared == display.keys(), f"Unchecked displayed HTML metrics {job}: {display.keys() - compared}")
        if prom:
            # Check that no other series in the dashboard was left out of the comparison.
            actual_keys = [(panel, metric_key(PANEL_METRICS[panel], **{label: val for label, val in row["labels"].items()
                           if label not in {"__name__", "service", "job", "instance"}}))
                           for panel, queries in panels.items() for row in queries["A"] if row["labels"]["service"] == job]
            require(len(actual_keys) == len(panel_keys) and set(actual_keys) == panel_keys, f"Unexpected dashboard rows {job}")
            selected = prom_query(prom, prefix + f'period_seconds{{service="{job}",boundary="end"}}', end)
            require(len(selected) == 1 and float(selected[0]["value"][1]) == end_period, f"{job} service filter")
            instance = selected[0]["metric"]["instance"]
            query = prefix + f'axis_count{{service="{job}",instance="{instance}",scope="final"}}'
            require(len(prom_query(prom, query, end)) == 12, f"{job} instance and scope filters")
            require(not prom_query(prom, query.replace(job, "orders-target"), end), "Target has no report")
            require(not prom_query(prom, query, start_period - 1), f"{job} historical filter before report")
        summary[job] = {"html_compared": len(compared), "html_not_displayed": sum(
            row[0] == job and row[7] == "not_displayed" for row in records),
            "promql_rows_compared": len(panel_keys),
            "grafana_rows_compared": len(panel_keys) if grafana_rows else 0}
    with (args.out / "aggregate-comparison.csv").open("w", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(("service", "metric", "scope", "dimensions", "independent_expected", "expected_period_bounds_epoch_s",
                         "html", "html_status", "prometheus_exposition", "prometheus_promql", "grafana_query"))
        writer.writerows(records)
    return summary, mutation_tests


PANEL_METRICS = {1: "period_seconds", 2: "decision", 3: "axis_count", 4: "axis_percent", 5: "execution_milliseconds",
                 6: "improvement_percent", 7: "flow", 8: "structure", 9: "outcomes", 10: "sampling", 11: "axis_enabled",
                 12: "quantiles_approximate", 13: "quantile_bound_milliseconds", 14: "improvement_bound_percent"}


def pipeline(args, scratch, processes):
    local, source, target, wire, prom_port, grafana_port = free_ports(6)
    ports = (local, source, target)
    token = secrets.token_urlsafe(36)
    for name in ("local", "remote"):
        (args.out / name).mkdir()
    launch = {}
    for port, name, options in (
        (target, "target", ["--shadow.mode=REMOTE", "--shadow.role=TARGET", f"--shadow.target.port={wire}"]),
        (source, "source", ["--shadow.mode=REMOTE", "--shadow.role=SOURCE",
                            f"--shadow.target.url={at(wire, '/_shadow/v1/compare')}"]),
        (local, "local", []),
    ):
        if name != "target":
            options.extend(["--shadow.html-report.enabled=true",
                            "--shadow.html-report.quality-gate.enabled=true",
                            "--shadow.html-report.readiness.enabled=true",
                            "--shadow.html-report.readiness.minimum-valid-comparisons=6",
                            "--shadow.comparison.rules[0].path=$",
                            "--shadow.comparison.rules[0].kind=NUMERIC_TOLERANCE",
                            "--shadow.comparison.rules[0].numeric-tolerance=0",
                            f"--sample.output={args.out / ('local' if name == 'local' else 'remote')}"])
            if args.timing_capacity is not None:
                options.append(f"--shadow.html-report.timing-capacity={args.timing_capacity}")
            if args.prometheus:
                options.append("--sample.snapshot-pause-millis=1800")
        launch[port] = time.time() - 0.001
        proc([args.java, "-jar", args.jar, f"--server.port={port}", *options], name, scratch, processes,
             env={**os.environ, "SHADOW_TARGET_TOKEN": token})
    ready = {}
    for port in ports:
        wait_for(lambda: read_json(at(port, "/actuator/health"))["status"] == "UP")
        ready[port] = time.time()
    prom = None
    if args.prometheus:
        prom = at(prom_port)
        config = scratch / "prometheus.yml"
        config.write_text("global:\n  scrape_interval: 1s\n  scrape_timeout: 800ms\nscrape_configs:\n" +
                          "".join(f"  - job_name: {name}\n    metrics_path: /actuator/prometheus\n"
                                  f"    static_configs:\n      - targets: ['127.0.0.1:{port}']\n"
                                  for name, port in zip(SERVICES, ports)) +
                          "".join(f"  - job_name: {name}-snapshot\n    metrics_path: /sample/snapshot\n"
                                  f"    static_configs:\n      - targets: ['127.0.0.1:{port}']\n"
                                  f"        labels: {{service: {name}}}\n"
                                  for name, port in zip(SERVICES[:2], ports[:2])))
        proc([args.prometheus, f"--config.file={config}", f"--storage.tsdb.path={scratch / 'tsdb'}",
              f"--web.listen-address=127.0.0.1:{prom_port}"], "prometheus", scratch, processes)
        wait_for(lambda: len([item for item in read_json(prom + "/api/v1/targets")["data"]["activeTargets"]
                              if item["health"] == "up"]) == 5)
    with concurrent.futures.ThreadPoolExecutor() as pool:
        futures = [pool.submit(run_batch, at(port), 1) for port in (local, source)]
        windows = [future.result() for future in futures]
    def read_regressions():
        return {job: read_json(at(port, "/sample/expected-regressions")) for job, port in zip(SERVICES, ports[:2])}

    first_regressions = read_regressions()
    batches = 1
    if prom:
        # Ensure every lazily created series has an initial scrape before testing its increment.
        time.sleep(2.2)
        start = math.floor(time.time())
        time.sleep(2.2)
        with concurrent.futures.ThreadPoolExecutor() as pool:
            futures = [pool.submit(run_batch, at(port), 2) for port in (local, source)]
            windows = [future.result() for future in futures]
        time.sleep(4.2)
        end = math.floor(time.time())
        batches = 2
    regressions = read_regressions() if prom else first_regressions
    text = [request(at(port, "/actuator/prometheus")) for port in ports]
    exact(text[2], "shadow_remote_target_captures_total", 19 * batches)
    reports = {}
    for mode, job in zip(("local", "remote"), SERVICES):
        reports[mode] = {}
        for phase in (*PHASES, "hold"):
            html = (args.out / mode / f"{phase}.html").read_text()
            require("synthetic-repeat" not in html and "validation-order" not in html, "Runtime input leaked")
            reports[mode][phase] = parse_report(html, SCOPE_LABELS)
            snapshot = json.loads((args.out / mode / f"{phase}.json").read_text())
            require(snapshot["schema_version"] == 1
                    and metric_key("decision", state=snapshot["decision"]) in reports[mode][phase],
                    "JSON snapshot schema or decision differs from HTML")
            for status, count in snapshot["outcomes"].items():
                verify_rendered(reports[mode][phase], metric_key("outcomes", status=status), count)
            require(snapshot["timed_out"] == snapshot["outcomes"]["TIMED_OUT"], "JSON timeout tally differs")
            if phase in ("empty", "pass", "hold"):
                require((snapshot["work"], snapshot["baseline_version"], snapshot["candidate_version"],
                         snapshot["top_field_differences"], snapshot["tracked_field_paths"])
                        == ("합성 주문 정산", "sample-as-is", "sample-to-be", [], 0),
                        f"{mode} {phase}: expected synthetic report without collected field paths")
                verdict, code = {"empty": ("INCONCLUSIVE", 2), "pass": ("PASS", 0), "hold": ("FAIL", 1)}[phase]
                report_file = args.out / mode / f"{phase}.json"
                checked = subprocess.run([sys.executable, ROOT / "scripts/check-quality-gate.py", report_file],
                                         capture_output=True, text=True, check=False)
                result = json.loads(checked.stdout)
                require((result["schema_version"], result["decision"], result["exit_code"], checked.returncode)
                        == (1, verdict, code, code), f"{mode} {phase}: quality gate exit contract differs")
                readiness_decision = {"empty": "INCONCLUSIVE", "pass": "READY", "hold": "NOT_READY"}[phase]
                command = [sys.executable, ROOT / "scripts/check-quality-gate.py", "--readiness"]
                checked = subprocess.run([*command, report_file], capture_output=True, text=True, check=False)
                require((json.loads(checked.stdout)["decision"], checked.returncode) == (readiness_decision, code),
                        f"{mode} {phase}: readiness exit contract differs: {checked.stdout}")
                readiness = snapshot["readiness"]["metrics"]
                require(readiness["opportunities"] == {"empty": 0, "pass": 8, "hold": 21 * batches}[phase],
                        f"{mode} {phase}: readiness target denominator differs")
                require(sum(hour["outcomes"].get("COMPARED", 0) for hour in snapshot["hourly_trend"])
                        == snapshot["outcomes"]["COMPARED"], "Hourly comparisons disagree with report totals")
                if phase == "pass":
                    invalid_report = scratch / f"{mode}-invalid-ready.json"
                    before, readiness_section = report_file.read_text().split('"readiness":', 1)
                    for field, value in (("observed", 0), ("coverage_percent", 99),
                                         ("timing_pairs", 5), ("candidate_p95_upper_ns", 0)):
                        mutated, replacements = re.subn(rf'("{field}":\s*)\d+(?:\.\d+)?',
                                                        lambda match: f"{match[1]}{value}", readiness_section, count=1)
                        require(replacements == 1, f"{mode}: missing READY evidence for {field}")
                        invalid_report.write_text(before + '"readiness":' + mutated)
                        rejected = subprocess.run([*command, invalid_report], capture_output=True, check=False)
                        require(rejected.returncode == 3, f"{mode}: contradictory READY accepted for {field}")
                gate = snapshot["quality_gate"]
                samples = gate["metrics"]["timing_pairs"]
                capacity = args.timing_capacity if args.timing_capacity is not None else 10_000
                require(gate["metrics"]["p95_approximate"] is (samples > capacity),
                        f"{mode} {phase}: quality gate timing mode differs")
                if phase == "empty":
                    require(gate["metrics"]["opportunities"] == 0 and "applied_rules" not in snapshot,
                            "Empty quality gate reports opportunities or applied rules")
                else:
                    require(snapshot["applied_rules"] == [{"kind": "NUMERIC_TOLERANCE", "path": "$",
                                                           "reports": 8 if phase == "pass" else 19 * batches}],
                            "Rule application count differs")
                if phase == "hold":
                    counts = gate["metrics"]
                    require((counts["opportunities"], counts["valid_comparisons"], counts["comparison_errors"],
                             counts["fixed_sample_exclusions"], counts["missing_comparisons"])
                            == (20 * batches, 15 * batches, 3 * batches, batches, 5 * batches),
                            "Quality gate opportunity accounting differs")
            for scope in snapshot["scopes"]:
                samples = scope["matches"] + scope["mismatches"]
                expected_rate = scope["mismatches"] * 100 / samples if samples else None
                require(scope["mismatch_percent"] == expected_rate, "JSON mismatch denominator differs")
                for field, side in (("baseline_p95_ns", "as-is"), ("candidate_p95_ns", "to-be")):
                    if scope[field] is not None:
                        key = metric_key("execution_milliseconds", scope=scope["scope"], side=side, statistic="p95")
                        verify_rendered(reports[mode][phase], key, scope[field] / 1_000_000)
        phase_checks(prom, reports[mode], job, end if prom else None)
    invalid = subprocess.run([sys.executable, ROOT / "scripts/check-quality-gate.py", args.out / "missing.json"],
                             capture_output=True, text=True, check=False)
    require(invalid.returncode == 3 and json.loads(invalid.stdout) == {
        "schema_version": 1, "decision": None, "exit_code": 3, "error": "invalid_or_unavailable_gate_report",
    }, "Quality gate input failure exit contract differs")
    metrics = {"batches": batches, "local": verify_html_and_scrape(reports["local"]["hold"], text[0], batches, False, regressions[SERVICES[0]]),
               "remote": verify_html_and_scrape(reports["remote"]["hold"], text[1], batches, True, regressions[SERVICES[1]]),
               "remote_target_captures": 19 * batches}
    snapshot_panels = dashboard_queries(prom, start, end, SNAPSHOT_DASHBOARD) if prom else None
    bounds = {mode: (launch[port], ready[port], *window)
              for mode, port, window in zip(("local", "remote"), ports, windows)}
    if prom:
        panels = dashboard_queries(prom, start, end, first_regressions=first_regressions, final_regressions=regressions)
        metrics["scrape_targets_up"] = 5
        metrics["snapshot_panels"] = len(snapshot_panels)
        browser_expected = scratch / "browser-expected.json"
        expected_by_expression = {}
        for panel in json.loads(SNAPSHOT_DASHBOARD.read_text())["panels"]:
            name = panel["targets"][0]["expr"].split("{", 1)[0]
            expected_by_expression[name] = snapshot_panels[panel["id"]]["A"]
        browser_expected.write_text(json.dumps(expected_by_expression))
        metrics["promql_panels"] = len(panels)
        metrics["promql_queries"] = sum(len(queries) for queries in panels.values())
        metrics["window_seconds"] = end - start
        metrics["promql"] = {
            job: {str(panel): {key: [{**row["labels"], "value": row["value"]} for row in rows
                                     if row["labels"].get("job") == job] for key, rows in panels[panel].items()}
                  for panel in (1, 2, 3, 4, 5, 6, 11, 12)} for job in SERVICES[:2]}
    browser = []
    if args.grafana_home:
        base = at(grafana_port)
        password = secrets.token_urlsafe(24)
        env = {**os.environ, "GF_SERVER_HTTP_ADDR": "127.0.0.1", "GF_SERVER_HTTP_PORT": str(grafana_port),
               "GF_SERVER_ROOT_URL": base, "GF_PATHS_DATA": str(scratch / "grafana-data"),
               "GF_PATHS_LOGS": str(scratch / "grafana-logs"), "GF_PATHS_PLUGINS": str(scratch / "grafana-plugins"),
               "GF_SECURITY_ADMIN_PASSWORD": password, "GF_AUTH_ANONYMOUS_ENABLED": "true",
               "GF_AUTH_ANONYMOUS_ORG_ROLE": "Viewer", "GF_ANALYTICS_REPORTING_ENABLED": "false",
               "GF_ANALYTICS_CHECK_FOR_UPDATES": "false", "GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES": "false",
               "GF_PLUGINS_PUBLIC_KEY_RETRIEVAL_DISABLED": "true", "GF_PLUGINS_PLUGIN_ADMIN_ENABLED": "false",
               "GF_PLUGINS_PREINSTALL_DISABLED": "true",
               "GF_LOG_MODE": "console"}
        proc([args.grafana_home / "bin/grafana", "server", "--homepath", args.grafana_home],
             "grafana", scratch, processes, env)
        wait_for(lambda: read_json(base + "/api/health").get("database") == "ok")
        auth = {"Authorization": "Basic " + base64.b64encode(f"admin:{password}".encode()).decode()}
        read_json(base + "/api/datasources", {"name": "Shadow loopback", "uid": "shadow-loopback",
                  "type": "prometheus", "access": "proxy", "url": prom, "isDefault": True,
                  "jsonData": {"timeInterval": "1s", "prometheusType": "Prometheus"}}, auth)
        imported = read_json(base + "/api/dashboards/import",
                             {"dashboard": json.loads(DASHBOARD.read_text()), "overwrite": True, "inputs": []}, auth)
        require(imported["imported"] and imported["uid"] == "shadow-validation", "Grafana dashboard import")
        imported = read_json(base + "/api/dashboards/import",
                             {"dashboard": json.loads(SNAPSHOT_DASHBOARD.read_text()),
                              "overwrite": True, "inputs": []}, auth)
        require(imported["imported"] and imported["uid"] == "shadow-validation-snapshot", "Grafana snapshot import")
        metrics["grafana_import"] = True
        browser = [f"{base}/d/shadow-validation/shadow?from={start*1000}&to={end*1000}"
                   "&var-datasource=shadow-loopback&var-service=orders-local&var-service=orders-source",
                   f"{base}/d/shadow-validation-snapshot/snapshot?from={start*1000}&to={end*1000}"
                   "&var-datasource=shadow-loopback&var-service=orders-local&var-service=orders-source",
                   str(browser_expected)]
    grafana_rows = {}
    if args.chrome:
        completed = subprocess.run(["node", str(ROOT / "scripts/render-validation.cjs"),
                                    str(args.playwright), str(args.chrome), str(args.out), *browser],
                                   text=True, capture_output=True, timeout=90)
        if completed.returncode:
            raise RuntimeError(completed.stderr)
        metrics["browser"] = json.loads(completed.stdout)
        grafana_rows = metrics["browser"].pop("snapshotRows")
    metrics["comparison"], metrics["html_mutation_tests"] = verify_snapshot_panels(
        snapshot_panels, grafana_rows, args, ports, reports, batches, end if prom else None, prom, bounds, regressions)
    (args.out / "checks.json").write_text(json.dumps(metrics, ensure_ascii=False, indent=2) + "\n")
    print(f"Verified {batches} batch(es) in LOCAL and separate SOURCE/TARGET JVMs")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, required=True, help="New output directory")
    parser.add_argument("--java", default="java")
    parser.add_argument("--timing-capacity", type=int, help="Override the report's exact timing capacity")
    version = ET.parse(ROOT / "pom.xml").findtext("{*}version")
    parser.add_argument("--jar", type=Path,
                        default=ROOT / "validation-sample/target" / f"validation-sample-{version}.jar")
    parser.add_argument("--prometheus", type=Path)
    parser.add_argument("--grafana-home", type=Path)
    parser.add_argument("--chrome", type=Path)
    parser.add_argument("--playwright", type=Path, help="Absolute path to an installed playwright-core module")
    args = parser.parse_args()
    if args.timing_capacity is not None and args.timing_capacity < 1:
        parser.error("--timing-capacity must be positive")
    if (args.grafana_home and not args.prometheus) or bool(args.chrome) != bool(args.playwright):
        parser.error("Grafana needs Prometheus. Chrome needs playwright-core.")
    args.out = args.out.resolve()
    args.out.mkdir()
    processes = []
    with tempfile.TemporaryDirectory(prefix="shadow-validation-") as temp:
        scratch = Path(temp)
        try:
            pipeline(args, scratch, processes)
        except Exception:
            for path in sorted(scratch.glob("*.log")):
                print(f"{path.name}: {' '.join(path.read_text(errors='replace').splitlines()[-8:])}", flush=True)
            raise
        finally:
            for _, process in reversed(processes):
                if process.poll() is None:
                    process.terminate()
            for _, process in reversed(processes):
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


if __name__ == "__main__":
    main()
