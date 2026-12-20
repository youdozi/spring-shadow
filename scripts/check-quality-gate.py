#!/usr/bin/env python3
"""Return the verdict of a versioned Spring Shadow JSON report."""

import argparse
from decimal import Context, Decimal, DecimalException, localcontext
import json
from pathlib import Path
import sys


EXIT_CODES = {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 2}
VIOLATIONS = {"match_percent", "error_percent", "comparison_missing_percent", "p95_increase_percent"}
UNKNOWN = {
    "unreconciled_window", "insufficient_valid_comparisons", "no_comparison_opportunities",
    "p95_unavailable", "p95_boundary_uncertain",
}

MAX_COUNT = (1 << 63) - 1
MAX_DOUBLE = Decimal("1.7976931348623157e308")
REPORT_PERCENT_CONTEXT = Context(prec=34)


def reasons(gate, name, allowed):
    values = gate[name]
    if not isinstance(values, list) or any(not isinstance(value, str) or value not in allowed for value in values):
        raise ValueError("invalid gate reasons")
    return values


def count(values, name, minimum=0):
    value = values[name]
    if type(value) is not int or not minimum <= value <= MAX_COUNT:
        raise ValueError("invalid gate count")
    return value


def number(values, name, minimum, maximum):
    value = values[name]
    if type(value) not in (int, Decimal):
        raise ValueError("invalid gate number")
    value = Decimal(value)
    if not value.is_finite() or not minimum <= value <= maximum:
        raise ValueError("invalid gate number")
    return value


def reported_percent(numerator, denominator):
    return REPORT_PERCENT_CONTEXT.divide(Decimal(numerator * 100), Decimal(denominator))


def scaled_limit(limit, denominator):
    # Java compares the exact ratio before rounding the serialized percentage.
    with localcontext() as context:
        context.prec = len(limit.as_tuple().digits) + len(str(denominator))
        return limit * denominator


def check_pass(criteria, metrics):
    minimum = count(criteria, "minimum_valid_comparisons", 1)
    min_match = number(criteria, "minimum_match_percent", 0, 100)
    max_error = number(criteria, "maximum_error_percent", 0, 100)
    max_missing = number(criteria, "maximum_missing_percent", 0, 100)
    max_p95 = number(criteria, "maximum_p95_increase_percent", -100, MAX_DOUBLE)

    opportunities = metrics["opportunities"]
    valid = metrics["valid_comparisons"]
    matches = metrics["matches"]
    errors = count(metrics, "baseline_errors") + count(metrics, "comparison_errors")
    missing = opportunities - valid
    if (not minimum <= valid <= opportunities or valid != matches + metrics["mismatches"]
            or errors > missing or count(metrics, "collector_errors") != 0
            or count(metrics, "missing_comparisons") != missing
            or count(metrics, "missing_without_error") != missing - errors
            or metrics["timing_pairs"] != valid):
        raise ValueError("inconsistent passing gate counts")

    for name, numerator, denominator in (
        ("match_percent", matches, valid),
        ("error_percent", errors, opportunities),
        ("comparison_missing_percent", missing, opportunities),
    ):
        if number(metrics, name, 0, 100) != reported_percent(numerator, denominator):
            raise ValueError("inconsistent passing gate percentage")

    if (matches * 100 < scaled_limit(min_match, valid)
            or errors * 100 > scaled_limit(max_error, opportunities)
            or missing * 100 > scaled_limit(max_missing, opportunities)):
        raise ValueError("passing gate percentage violates criteria")

    baseline = count(metrics, "baseline_p95_ns", 1)
    candidate = count(metrics, "candidate_p95_ns")
    approximate = metrics["p95_approximate"]
    if type(approximate) is not bool:
        raise ValueError("invalid gate p95 approximation flag")
    low = number(metrics, "p95_increase_lower_percent", -100, (MAX_COUNT - 1) * 100)
    high = number(metrics, "p95_increase_upper_percent", -100, (MAX_COUNT - 1) * 100)
    increase = candidate - baseline
    estimate = reported_percent(increase, baseline)
    if not low <= estimate <= high or high > max_p95:
        raise ValueError("inconsistent passing gate p95 bounds")
    if not approximate and (low != high or increase * 100 > scaled_limit(max_p95, baseline)):
        raise ValueError("inconsistent passing gate p95")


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
    criteria = gate["criteria"]
    metrics = gate["metrics"]
    if gate["decision"] != decision or not isinstance(metrics, dict) or not isinstance(criteria, dict):
        raise ValueError("invalid quality gate result")
    for name in ("opportunities", "valid_comparisons", "matches", "mismatches", "timing_pairs"):
        count(metrics, name)
    if decision == "PASS":
        check_pass(criteria, metrics)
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
    except (OSError, DecimalException, ValueError, KeyError, TypeError, RecursionError):
        result = {"schema_version": 1, "decision": None, "exit_code": 3, "error": "invalid_or_unavailable_gate_report"}
    print(json.dumps(result, separators=(",", ":")))
    return result["exit_code"]


if __name__ == "__main__":
    sys.exit(main())
