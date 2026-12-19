#!/usr/bin/env python3
"""Return the verdict of a versioned Spring Shadow JSON report."""

import argparse
from decimal import Decimal
import json
from pathlib import Path
import sys


EXIT_CODES = {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 2}
VIOLATIONS = {"match_percent", "error_percent", "comparison_missing_percent", "p95_increase_percent"}
UNKNOWN = {
    "unreconciled_window", "insufficient_valid_comparisons", "no_comparison_opportunities",
    "p95_unavailable", "p95_boundary_uncertain",
}


def reasons(gate, name, allowed):
    values = gate[name]
    if not isinstance(values, list) or any(not isinstance(value, str) or value not in allowed for value in values):
        raise ValueError("invalid gate reasons")
    return values


def check(path):
    report = json.loads(path.read_text(encoding="utf-8"), parse_float=Decimal, parse_constant=invalid_number)
    if type(report["schema_version"]) is not int or report["schema_version"] != 1:
        raise ValueError("unsupported report schema version")
    gate = report["quality_gate"]
    if type(gate["schema_version"]) is not int or gate["schema_version"] != 1:
        raise ValueError("unsupported quality gate schema version")
    violations = reasons(gate, "violations", VIOLATIONS)
    unknown = reasons(gate, "unknown", UNKNOWN)
    decision = "FAIL" if violations else "INCONCLUSIVE" if unknown else "PASS"
    if gate["decision"] != decision or not isinstance(gate["metrics"], dict) or not isinstance(gate["criteria"], dict):
        raise ValueError("invalid quality gate result")
    for name in ("opportunities", "valid_comparisons", "matches", "mismatches", "timing_pairs"):
        if type(gate["metrics"][name]) is not int or gate["metrics"][name] < 0:
            raise ValueError("invalid gate counts")
    if decision == "PASS" and any(
        type(gate["metrics"][name]) not in (int, Decimal)
        for name in ("match_percent", "error_percent", "comparison_missing_percent", "p95_increase_upper_percent")
    ):
        raise ValueError("missing passing metrics")
    return {
        "schema_version": 1, "decision": decision, "exit_code": EXIT_CODES[decision],
        "violations": violations, "unknown": unknown,
    }


def invalid_number(_):
    raise ValueError("invalid JSON number")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path, nargs="?", help="settled JSON from HtmlValidationReport.writeJson")
    args, extra = parser.parse_known_args()
    try:
        if args.report is None or extra:
            raise ValueError("expected one report path")
        result = check(args.report)
    except (OSError, ValueError, KeyError, TypeError, RecursionError):
        result = {"schema_version": 1, "decision": None, "exit_code": 3, "error": "invalid_or_unavailable_gate_report"}
    print(json.dumps(result, separators=(",", ":")))
    return result["exit_code"]


if __name__ == "__main__":
    sys.exit(main())
