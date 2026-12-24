#!/usr/bin/env python3
"""Summarizes measured scenarios. Reads every scenario file below the given directories."""

import argparse
import json
from pathlib import Path
import statistics

from harness import MIN_PAIRS, P95_LIMIT_MS, bad
from scenarios import NOT_RECOMMENDED, SCENARIOS

MACHINES = 3


def spread(values):
    values = sorted(values)
    return {"median": round(statistics.median(values), 3), "low": round(values[0], 3), "high": round(values[-1], 3)}


def summarize(runs):
    """Pairs hold the same requests, so differences are taken within a pair and then spread over pairs and machines."""
    differences = {key: [] for key in ("p50", "p95", "p99")}
    levels = {side: {key: [] for key in differences} for side in ("control", "tested")}
    per_run = {key: [] for key in differences}
    count = {side: {"requests": 0, "wrong": {}, "wait_failed": 0} for side in ("control", "tested")}
    waits = {side: [] for side in ("control", "tested")}
    shadow, cpu, peaks = {}, {"control": [], "tested": []}, {"control": {}, "tested": {}}
    databases, held = [], {"control": [], "tested": []}
    duplicates = late = planned = 0
    for run in runs:
        pairs = {}
        for block in run["blocks"]:
            side = "tested" if block["app"] == run["tested"] else "control"
            pairs.setdefault(block["pair"], {})[side] = block
            count[side]["requests"] += sum(block["outcomes"].values())
            for kind, number in bad(block).items():
                count[side]["wrong"][kind] = count[side]["wrong"].get(kind, 0) + number
            count[side]["wait_failed"] += block["original_wait"]["failed"]
            waits[side].append(block["original_wait"]["p95_ms"])
            cpu[side].append(block["cpu_cores"])
            if block.get("candidate_database", {}).get("mean_ms") is not None:
                databases.append(block["candidate_database"]["mean_ms"])
            if "connection_held_max_ms" in block:
                held[side].append(block["connection_held_max_ms"])
            for key, value in block["peaks"].items():
                peaks[side][key] = max(peaks[side].get(key, 0), value)
            late += block["late_starts"]
            planned += block["planned"]
            for key, value in block.get("shadow", {}).items():
                if isinstance(value, dict):
                    for status, number in value.items():
                        shadow.setdefault(key, {})
                        shadow[key][status] = shadow[key].get(status, 0) + number
                else:
                    shadow[key] = shadow.get(key, 0) + value
        for key in differences:
            found = [(p["tested"]["latency_us"][key] - p["control"]["latency_us"][key]) / 1000 for p in pairs.values()]
            differences[key] += found
            per_run[key].append(statistics.median(found))
            for side in levels:
                levels[side][key] += [p[side]["latency_us"][key] / 1000 for p in pairs.values()]
        duplicates += run["saved_quotes"]["duplicates"]
    memory = {side: [] for side in ("control", "tested")}
    for run in runs:
        for app, reading in run["memory"][-1].items():
            memory["tested" if app == run["tested"] else "control"].append(reading)
    known = lambda values: [value for value in values if value is not None]
    return {
        "tested": runs[0]["tested"], "runs": len(runs), "pairs": len(differences["p95"]),
        "fewest_pairs": min(len({block["pair"] for block in run["blocks"]}) for run in runs), "count": count, "duplicates": duplicates,
        "late_starts_percent": round(100 * late / planned, 3),
        "level_ms": {side: {key: spread(values)["median"] for key, values in keys.items()} for side, keys in levels.items()},
        "difference_ms": {key: {**spread(values), "by_run": [round(v, 3) for v in per_run[key]]} for key, values in differences.items()},
        "original_wait_p95_ms": {side: spread(known(values)) if known(values) else None for side, values in waits.items()},
        "cpu_cores": {side: round(statistics.median(values), 2) for side, values in cpu.items()},
        "candidate_database_mean_ms": spread(databases) if databases else None,
        "connection_held_max_ms": {side: max(values) if values else None for side, values in held.items()},
        "peaks": peaks, "shadow": shadow,
        "retained": {side: {key: int(statistics.median(r[key] for r in values)) for key in ("heap", "threads")}
                     for side, values in memory.items()}}


def verdict(name, value):
    """Every one of at least three machines must stay within the limit. Those for noise and causes are not judged."""
    if name.startswith(("noise", "cause")) or name in NOT_RECOMMENDED:
        return "not judged"
    clean = not value["count"]["tested"]["wrong"] and not value["duplicates"]
    if not clean or max(value["difference_ms"]["p95"]["by_run"]) > P95_LIMIT_MS:
        return "FAIL"
    return "PASS" if value["runs"] >= MACHINES and value["fewest_pairs"] >= MIN_PAIRS else "INCOMPLETE"


def table(found):
    lines = ["| Scenario | Requests | Wrong or failed (control / Shadow) | p50 ms | p95 ms | p99 ms | p95 difference by machine | "
             "Connection wait p95 ms | Valid comparisons | Verdict |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for name, value in found.items():
        control, tested = value["level_ms"]["control"], value["level_ms"]["tested"]
        wrong = " / ".join(str(sum(value["count"][side]["wrong"].values())) for side in ("control", "tested"))
        wait = [value["original_wait_p95_ms"][side] for side in ("control", "tested")]
        shadow = value["shadow"]
        # LOCAL also counts the 5% of requests for unknown customers, whose original fails and has nothing to compare.
        offered = shadow.get("targets", 0) * (.95 if value["tested"] == "shadow" else 1)
        valid = f"{min(100, 100 * shadow['valid'] / offered):.1f}%" if offered else "-"
        lines.append(f"| {name} | {value['count']['tested']['requests']} | {wrong} | " + " | ".join(
            f"{control[key]:.1f} → {tested[key]:.1f}" for key in ("p50", "p95", "p99"))
            + f" | {', '.join(f'{v:+.1f}' for v in value['difference_ms']['p95']['by_run'])} | "
            + " → ".join(f"{w['median']:.2f}" if w else "-" for w in wait) + f" | {valid} | {verdict(name, value)} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directories", nargs="+", type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()
    runs = {}
    for directory in args.directories:
        for name in SCENARIOS:
            for path in sorted(directory.rglob(f"{name}.json")):
                runs.setdefault(name, []).append(json.loads(path.read_text()))
    found = {name: summarize(runs[name]) for name in SCENARIOS if name in runs}
    if args.json:
        args.json.write_text(json.dumps(found, indent=1) + "\n")
    print(table(found))


if __name__ == "__main__":
    main()
