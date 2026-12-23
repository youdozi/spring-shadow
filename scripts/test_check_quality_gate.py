import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest


READER = Path(__file__).with_name("check-quality-gate.py")
INVALID = {
    "schema_version": 1, "decision": None, "exit_code": 3, "error": "invalid_or_unavailable_gate_report",
}


def passing_gate():
    return {
        "schema_version": 1, "decision": "PASS", "violations": [], "unknown": [],
        "criteria": {
            "minimum_valid_comparisons": 2, "minimum_match_percent": 50, "maximum_error_percent": 25,
            "maximum_p95_increase_percent": 20, "maximum_missing_percent": 50,
        },
        "metrics": {
            "opportunities": 4, "valid_comparisons": 2, "matches": 1, "mismatches": 1,
            "baseline_errors": 1, "comparison_errors": 0, "collector_errors": 0,
            "missing_comparisons": 2, "missing_without_error": 1,
            "match_percent": 50, "error_percent": 25, "comparison_missing_percent": 50,
            "timing_pairs": 2, "baseline_p95_ns": 100, "candidate_p95_ns": 120, "p95_approximate": False,
            "p95_increase_lower_percent": 20, "p95_increase_upper_percent": 20,
        },
    }


class CheckQualityGateTest(unittest.TestCase):
    def test_reads_a_report_written_by_the_published_0_9_1(self):
        path = Path(__file__).with_name("fixtures") / "report-0.9.1.json"
        result = subprocess.run([sys.executable, READER, path], capture_output=True, text=True)
        self.assertEqual(result.returncode, 1, (result.stdout, result.stderr))
        self.assertEqual(json.loads(result.stdout), {
            "schema_version": 1, "decision": "FAIL", "exit_code": 1, "violations": ["match_percent"], "unknown": [],
        })

    def check_gate(self, gate, code, replacements=None):
        report = json.dumps({"schema_version": 1, "quality_gate": gate})
        for original, replacement in (replacements or {}).items():
            self.assertIn(original, report)
            report = report.replace(original, replacement)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "report.json"
            path.write_text(report, encoding="utf-8")
            result = subprocess.run([sys.executable, READER, path], capture_output=True, text=True)
        self.assertEqual(result.returncode, code, (result.stdout, result.stderr))
        expected = INVALID if code == 3 else {
            "schema_version": 1, "decision": gate["decision"], "exit_code": code,
            "violations": gate["violations"], "unknown": gate["unknown"],
        }
        self.assertEqual(json.loads(result.stdout), expected)

    def test_zero_of_ten_matches_at_95_percent(self):
        gate = passing_gate()
        gate["criteria"].update(minimum_valid_comparisons=10, minimum_match_percent=95)
        gate["metrics"].update(opportunities=10, valid_comparisons=10, matches=0, mismatches=10,
                               baseline_errors=0, missing_comparisons=0, missing_without_error=0,
                               match_percent=0, error_percent=0, comparison_missing_percent=0, timing_pairs=10)
        self.check_gate(gate, 3)
        gate["metrics"]["match_percent"] = 100
        self.check_gate(gate, 3)

    def test_distributed_reader_recomputes_membership_coverage_and_merged_p95(self):
        empty = {"counts": {}, "baseline": {}, "candidate": {}, "offered_by_slice": [0] * 4,
                 "valid_by_slice": [0] * 4}

        def assessment(offered, matches, mismatches, buckets, p95, decision="READY", violations=()):
            counts = {"OPPORTUNITIES": offered, "MATCH": matches, "MISMATCH": mismatches}
            evidence = {"counts": counts, "baseline": buckets, "candidate": buckets,
                        "offered_by_slice": [offered, 0, 0, 0], "valid_by_slice": [matches + mismatches, 0, 0, 0]}
            return {"decision": decision, "evidence": evidence, "violations": list(violations), "metrics": {
                "opportunities": offered, "valid_comparisons": matches + mismatches, "matches": matches,
                "mismatches": mismatches, "timing_pairs": matches + mismatches, "pending": 0, "baseline_p95_ns": p95,
                "candidate_p95_ns": p95, "coverage_percent": 100,
                "baseline_p95_lower_ns": p95, "baseline_p95_upper_ns": p95 + (p95 == 200),
                "candidate_p95_lower_ns": p95, "candidate_p95_upper_ns": p95 + (p95 == 200),
            }}

        now = time.time_ns() // 1_000_000
        end = now - now % 60_000
        members = {}
        for name, value in (("a", assessment(99, 99, 0, {"100": 99}, 100)),
                            ("b", assessment(1, 0, 1, {"164": 1}, 200, "NOT_READY", ["match_percent"]))):
            members[name] = {"state": "complete", "decision": value["decision"], "assessment": value,
                             "operations": {"quote": value, "_other": empty}}
        gate = {
            "schema_version": 1, "deployment": "synthetic", "expected_instances": ["a", "b"], "operations": ["quote"],
            "window_start_ms": end - 60_000, "window_end_ms": end, "settlement_ms": now - end,
            "assessed_at_ms": now, "expires_at_ms": now + 60_000, "live": True, "decision": "NOT_READY",
            "criteria": {"minimum_valid_comparisons": 1, "minimum_coverage_percent": 100,
                         "minimum_match_percent": 95, "maximum_error_percent": 0, "maximum_p95_increase_percent": 5},
            "aggregate": assessment(100, 99, 1, {"100": 99, "164": 1}, 100), "instances": members,
        }

        def read(code, **updates):
            with tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "window.json"
                path.write_text(json.dumps({"distributed_readiness": {**gate, **updates}}), encoding="utf-8")
                result = subprocess.run([sys.executable, READER, "--distributed-readiness", path],
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, code, result.stdout)

        read(1)
        for operation, code in (("com.shop.Pricing$Inner#quote", 1), ("가격.계산#견적", 1), ("a" * 256, 1),
                                ("a" * 257, 3), ("a b", 3), ("#quote", 3)):
            read(code, operations=[operation], instances={
                name: {**member, "operations": {operation: member["operations"]["quote"], "_other": empty}}
                for name, member in members.items()})
        read(2, live=False)
        read(3, decision="READY")
        read(3, expected_instances=["a", "a", "b"])
        read(3, instances={"a": members["a"]})
        read(3, aggregate=assessment(100, 99, 1, {"100": 99, "164": 1}, 101))
        ready = assessment(1, 1, 0, {"100": 1}, 100)
        matching = {**members, "b": {"state": "complete", "decision": "READY", "assessment": ready,
                                    "operations": {"quote": ready, "_other": empty}}}
        fresh = {**gate, "instances": matching, "decision": "READY",
                 "aggregate": assessment(100, 100, 0, {"100": 100}, 100), "generated_at_ms": now,
                 "evidence_status": "observed", "fresh_after_ms": end - 60_000}
        read(0, **fresh)
        read(3, **{**fresh, "fresh_after_ms": end - 60_000 + 1})
        read(3, **{**fresh, "evidence_status": "store_unavailable"})
        read(3, **{**fresh, "evidence_status": "awaiting_fresh_window"})
        read(3, **{**fresh, "generated_at_ms": now - 1})
        read(3, **{**fresh, "generated_at_ms": fresh["expires_at_ms"]})

    def test_each_threshold_is_inclusive(self):
        self.check_gate(passing_gate(), 0)
        for name, value in (
            ("minimum_valid_comparisons", 3), ("minimum_match_percent", 50.00000000000001),
            ("maximum_error_percent", 24.99999999999999), ("maximum_missing_percent", 49.99999999999999),
            ("maximum_p95_increase_percent", 19.99999999999999),
        ):
            with self.subTest(criterion=name):
                gate = passing_gate()
                gate["criteria"][name] = value
                self.check_gate(gate, 3)

    def test_permissive_thresholds_and_negative_p95_limit(self):
        gate = passing_gate()
        gate["criteria"].update(minimum_match_percent=0, maximum_error_percent=100, maximum_missing_percent=100,
                                maximum_p95_increase_percent=-100)
        gate["metrics"].update(matches=0, mismatches=2, match_percent=0, candidate_p95_ns=0,
                               p95_increase_lower_percent=-100, p95_increase_upper_percent=-100)
        self.check_gate(gate, 0)
        gate["metrics"]["timing_pairs"] = 0
        self.check_gate(gate, 3)
        self.check_gate(None, 3)

    def test_reported_p95_upper_bound_controls_approximate_results(self):
        gate = passing_gate()
        gate["metrics"].update(p95_approximate=True, candidate_p95_ns=119, p95_increase_lower_percent=18)
        self.check_gate(gate, 0)
        gate["metrics"]["p95_increase_upper_percent"] = 21
        self.check_gate(gate, 3)
        gate["metrics"]["p95_increase_upper_percent"] = 18
        self.check_gate(gate, 3)

    def test_decimal128_rounding_without_binary_float_rounding(self):
        gate = passing_gate()
        gate["criteria"]["minimum_match_percent"] = 33.33333333333333
        gate["metrics"].update(matches=1, mismatches=2, valid_comparisons=3, timing_pairs=3,
                               missing_comparisons=1, missing_without_error=0, comparison_missing_percent=25)
        rounded = {'"match_percent": 50': '"match_percent": 33.33333333333333333333333333333333'}
        self.check_gate(gate, 0, rounded)
        gate["criteria"]["minimum_match_percent"] = 33.33333333333334
        self.check_gate(gate, 3, rounded)

    def test_rounded_equality_can_hide_a_match_violation(self):
        gate = passing_gate()
        gate["criteria"]["minimum_match_percent"] = 33.33333333333333
        valid = 9_219_999_999_999_999_997
        matches = 3_073_333_333_333_333_025
        gate["metrics"].update(opportunities=valid, valid_comparisons=valid, matches=matches,
                               mismatches=valid - matches, timing_pairs=valid, baseline_errors=0,
                               missing_comparisons=0, missing_without_error=0, error_percent=0,
                               comparison_missing_percent=0, match_percent=33.33333333333333)
        self.check_gate(gate, 3)

    def test_inconsistent_metrics_and_invalid_numbers(self):
        for name, value in (
            ("opportunities", 0), ("valid_comparisons", 3), ("matches", 2), ("timing_pairs", 1),
            ("missing_comparisons", 3), ("missing_without_error", 0), ("collector_errors", 1),
            ("baseline_errors", 2), ("comparison_errors", 2), ("error_percent", 0),
            ("comparison_missing_percent", 0), ("baseline_p95_ns", 0), ("candidate_p95_ns", 121),
            ("p95_approximate", 1), ("p95_increase_upper_percent", "20"),
            ("p95_increase_lower_percent", None), ("match_percent", True), ("mismatches", -1),
            ("opportunities", 1 << 63), ("match_percent", float("nan")), ("error_percent", float("inf")),
        ):
            with self.subTest(metric=name, value=value):
                gate = passing_gate()
                gate["metrics"][name] = value
                self.check_gate(gate, 3)

    def test_required_evidence_and_criteria(self):
        for section in ("criteria", "metrics"):
            for name in passing_gate()[section]:
                with self.subTest(section=section, missing=name):
                    gate = passing_gate()
                    del gate[section][name]
                    self.check_gate(gate, 3)
        for name, value in (
            ("minimum_valid_comparisons", 0), ("minimum_valid_comparisons", True),
            ("minimum_match_percent", -1), ("maximum_error_percent", 101),
            ("maximum_missing_percent", None), ("maximum_p95_increase_percent", -101),
        ):
            with self.subTest(criterion=name, value=value):
                gate = passing_gate()
                gate["criteria"][name] = value
                self.check_gate(gate, 3)

    def test_nonpassing_verdicts_can_have_unavailable_evidence(self):
        gate = passing_gate()
        gate["metrics"]["p95_increase_upper_percent"] = None
        gate.update(decision="INCONCLUSIVE", unknown=["p95_unavailable"])
        self.check_gate(gate, 2)
        gate.update(decision="FAIL", violations=["match_percent"])
        self.check_gate(gate, 1)
        gate["decision"] = "PASS"
        self.check_gate(gate, 3)


if __name__ == "__main__":
    unittest.main()
