from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import struct
import subprocess
import sys

root = Path(__file__).resolve().parent
run = root / "evidence" / sys.argv[1]
source = (root / "evidence" / "verification-revision.txt").read_text().strip()
subprocess.run(["sha256sum", "-c", "harness.sha256"], cwd=root, check=True, stdout=sys.stderr)
subprocess.run(["sha256sum", "-c", "inputs.sha256"], cwd=root, check=True, stdout=sys.stderr)
assert json.loads((run / "closed.json").read_text()) == {"improved": 0, "legacy": 0}
state = json.loads((run / "processes.json").read_text())
seconds = state["seconds"]
phases = ("normal", "overload", "recovery")
rate = 120
nanos = 1_000_000_000
measurements = {}
errors = []


def distribution(values):
    if not values:
        return {}
    values.sort()
    return {"min": values[0], "p50": values[(len(values) + 1) // 2 - 1],
            "p95": values[(len(values) * 95 + 99) // 100 - 1],
            "p99": values[(len(values) * 99 + 99) // 100 - 1], "max": values[-1]}


for version in ("improved", "legacy"):
    folder = run / version
    rows = [json.loads(line) for line in (folder / "run.jsonl").read_text().splitlines()]
    assert rows[-1]["phase"] == "closed" and rows[-1]["seconds"] >= seconds and rows[-1]["shadow_threads"] == 0
    expected_jar = f"/inputs/{version}.jar"
    assert rows[0]["core_code_source"].endswith(expected_jar)
    if version == "improved":
        assert rows[0]["starter_code_source"].endswith("/inputs/starter.jar")
    windows = [row for row in rows if "window" in row]
    assert [row["window"] for row in windows] == list(phases)
    assert sum(row["seconds"] for row in windows) == seconds
    stats = {}
    for window in windows:
        phase = window["window"]
        count = window["seconds"] * rate
        assert window["rate"] == rate and isinstance(window["start_monotonic_ns"], int)
        cutoff = window["seconds"] * nanos
        by_lane = {}
        for lane in ("direct", "fixed", "adaptive"):
            raw = (folder / f"{phase}-{lane}.bin").read_bytes()
            attempts = list(struct.iter_unpack(">qqB", raw))
            assert len(attempts) == count
            counts = Counter(status for _, _, status in attempts)
            assert set(counts).issubset({1, 2, 3, 4, 5, 6})
            buckets = [0] * window["seconds"]
            bins = [0] * (window["seconds"] * 10)
            starts, lags, duration = [], [], []
            on_time = late = 0
            for i, (start, end, status) in enumerate(attempts):
                if status >= 4:
                    assert start == end == 0
                    continue
                lower, upper = i * nanos // rate, (i + 1) * nanos // rate
                assert lower <= start < upper and start <= end
                buckets[start // nanos] += 1
                bins[start // (nanos // 10)] += 1
                starts.append(start)
                lags.append(start - lower)
                duration.append(end - start)
                if end < cutoff:
                    on_time += 1
                else:
                    late += 1
            attempted = len(starts)
            assert attempted + sum(counts[i] for i in (4, 5, 6)) == count
            assert attempted == on_time + late
            if min(buckets) != rate or max(buckets) != rate or min(bins) != rate // 10 or max(bins) != rate // 10:
                errors.append(f"{version}/{phase}/{lane}: {attempted}/{count} starts, {min(buckets)}–{max(buckets)}/s")
            if counts[2] or counts[3] or late:
                errors.append(f"{version}/{phase}/{lane}: original errors={counts[2]+counts[3]} after_window={late}")
            metrics = {"planned": count, "attempted": attempted, "completed_in_window": on_time,
                       "completed_after_window": late, "original_errors": counts[2], "incorrect_originals": counts[3], "catch_up": 0,
                       "scheduler_missed": counts[4], "mailbox_busy": counts[5], "worker_missed": counts[6],
                       "starts_per_second": buckets, "min_100ms": min(bins), "max_100ms": max(bins),
                       "start_lag_ns": distribution(lags), "latency_ns": distribution(duration),
                       "actual_gap_ns": distribution([b-a for a, b in zip(starts, starts[1:])]),
                       "sha256": sha256(raw).hexdigest()}
            if lane != "direct":
                report, = [row for row in rows if row.get("phase") == phase and row.get("variant") == lane
                           and "offered" in row]
                assert report["offered"] == attempted and report["unoffered"] == count - attempted
                assert report["original_errors"] == metrics["original_errors"]
                if report["incorrect_comparisons"] or report["matches"] != report["valid"]:
                    errors.append(f"{version}/{phase}/{lane}: incorrect comparisons={report['incorrect_comparisons']}")
                metrics["comparison"] = report
                metrics["coverage_percent"] = 100 * report["valid"] / attempted if attempted else None
                metrics["comparison_outcomes"] = {row["outcome"]: row["count"] for row in rows
                                                   if row.get("variant") == f"{phase}/{lane}"}
            by_lane[lane] = metrics
        telemetry = (folder / f"{phase}-telemetry.bin").read_bytes()
        samples = list(struct.iter_unpack(">qdqii", telemetry))
        assert len(samples) == window["seconds"] * 20
        stats[phase] = {"window": window, "lanes": by_lane,
                        "telemetry": {"sha256": sha256(telemetry).hexdigest(),
                                      "fixed_peak_queue": max(s[3] for s in samples),
                                      "adaptive_peak_queue": max(s[4] for s in samples),
                                      "rate_95_ms": next((s[0] / 1e6 for s in samples if s[1] >= .95), None),
                                      "adaptive_valid_observed_through_window": max(s[2] for s in samples if s[0] < cutoff)}}
    measurements[version] = stats
result = {"source": source, "seconds": seconds, "rate": rate, "verdict": "pass" if not errors else "hold",
          "deviations": errors, "runs": measurements}
print(json.dumps(result, indent=2))
