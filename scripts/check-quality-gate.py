#!/usr/bin/env python3
"""Return the verdict of a versioned Spring Shadow JSON report."""

import argparse
from decimal import Context, Decimal, DecimalException, localcontext
import json
from pathlib import Path
import sys


EXIT_CODES = {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 2}
READINESS_EXIT_CODES = {"READY": 0, "NOT_READY": 1, "INCONCLUSIVE": 2}
VIOLATIONS = {"match_percent", "error_percent", "comparison_missing_percent", "p95_increase_percent"}
UNKNOWN = {
    "unreconciled_window", "insufficient_valid_comparisons", "no_comparison_opportunities",
    "p95_unavailable", "p95_boundary_uncertain",
}

MAX_COUNT = (1 << 63) - 1
MAX_DOUBLE = Decimal("1.7976931348623157e308")
REPORT_PERCENT_CONTEXT = Context(prec=34)
BLOCKED = {"SATURATED", "REMOTE_CIRCUIT_OPEN", "LOCAL_CIRCUIT_OPEN", "CLOSED"}
OUTCOMES = BLOCKED | {
    "COMPARED", "TIMED_OUT", "CANDIDATE_FAILED", "COMPARATOR_FAILED", "COLLECTION_FAILED",
    "REMOTE_PROTOCOL_FAILED", "REMOTE_TRANSPORT_FAILED", "REMOTE_CONTRACT_MISMATCH", "REQUIRED_STEPS_MISSING",
    "STEP_BINDING_MISMATCH", "REMOTE_CIRCUIT_FAILED", "CANDIDATE_SIDE_EFFECT_BLOCKED",
    "REPLAY_MISSING", "REPLAY_EXTRA_CALL", "REPLAY_DUPLICATE", "REPLAY_REQUEST_CHANGED", "REPLAY_ORDER_CHANGED",
    "REPLAY_UNCONSUMED", "REPLAY_INVALID_KEY", "REPLAY_LIMIT_EXCEEDED", "REPLAY_UNSUPPORTED_RESPONSE",
    "REPLAY_SOURCE_CALL_FAILED", "REPLAY_EXPIRED", "REPLAY_CONTRACT_MISMATCH", "LOCAL_CIRCUIT_FAILED",
    "REMOTE_AUTHENTICATION_FAILED",
}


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


def check_ready(report, gate):
    metrics, criteria, outcomes = (gate[key] for key in ("metrics", "criteria", "outcomes"))
    check_pass({**criteria, "maximum_missing_percent": 100}, metrics)
    total = count(metrics, "opportunities", 1)
    valid = count(metrics, "valid_comparisons", 1)
    selected = count(metrics, "selected")
    fixed = count(metrics, "fixed_sample_exclusions")
    adaptive_rate = count(metrics, "adaptive_rate_exclusions")
    adaptive_queue = count(metrics, "adaptive_queue_skips")
    capacity = count(metrics, "report_capacity_skips")
    baseline_errors = count(metrics, "baseline_errors")
    if set(outcomes) != OUTCOMES or outcomes != report["outcomes"]:
        raise ValueError("inconsistent readiness outcomes")
    terminal = sum(count(outcomes, key) for key in OUTCOMES)
    blocked = sum(outcomes[key] for key in BLOCKED)
    compared = outcomes["COMPARED"]
    if (any(count(metrics, key) for key in ("pending", "drain_timeouts", "invalid_sample_rates"))
            or count(metrics, "observed") != terminal or count(metrics, "delivered") != terminal
            or selected != terminal + baseline_errors or compared != valid + count(metrics, "comparisons_without_usable_value")
            or blocked != count(metrics, "blocked_comparisons")
            or terminal - compared - blocked != count(metrics, "comparison_errors")
            or adaptive_rate + adaptive_queue != count(metrics, "adaptive_skips")
            or total != fixed + adaptive_rate + adaptive_queue + capacity + selected
            or total - fixed - adaptive_rate - valid != count(metrics, "lost_comparisons")):
        raise ValueError("unreconciled readiness window")
    for name, expected in (("FIXED_SKIP", fixed), ("ADAPTIVE_SKIP", adaptive_rate + adaptive_queue),
                           ("REPORT_CAPACITY_SKIP", capacity), ("SELECTED", selected)):
        if count(report["sampling"], name) != expected:
            raise ValueError("inconsistent readiness sampling counts")
    for name, expected in (("DELIVERED", terminal), ("OBSERVED", terminal), ("COMPARED", compared),
                           ("BLOCKED", blocked), ("FAILED", terminal - compared - blocked),
                           ("SKIPPED", fixed + adaptive_queue + adaptive_rate + capacity),
                           ("PENDING", 0), ("DRAIN_TIMEOUTS", 0), ("COLLECTOR_FAILURES", 0),
                           ("BASELINE_FAILURES", baseline_errors)):
        if count(report["flow"], name) != expected:
            raise ValueError("inconsistent readiness flow counts")
    minimum_coverage = number(criteria, "minimum_coverage_percent", 0, 100)
    if (minimum_coverage == 0 or valid * 100 < scaled_limit(minimum_coverage, total)
            or number(metrics, "coverage_percent", 0, 100) != reported_percent(valid, total)):
        raise ValueError("invalid readiness coverage")
    bounds = []
    for side, minimum in (("baseline", 1), ("candidate", 0)):
        lower = count(metrics, f"{side}_p95_lower_ns", minimum)
        upper = count(metrics, f"{side}_p95_upper_ns", minimum)
        estimate = count(metrics, f"{side}_p95_ns", minimum)
        if not lower <= estimate <= upper or (not metrics["p95_approximate"] and lower != upper):
            raise ValueError("inconsistent readiness p95 evidence")
        bounds.append((lower, upper))
    (baseline_lower, baseline_upper), (candidate_lower, candidate_upper) = bounds
    if (metrics["p95_increase_lower_percent"] != reported_percent(candidate_lower - baseline_upper, baseline_upper)
            or metrics["p95_increase_upper_percent"] != reported_percent(candidate_upper - baseline_lower, baseline_lower)
            or (candidate_upper - baseline_lower) * 100
            > scaled_limit(number(criteria, "maximum_p95_increase_percent", -100, MAX_DOUBLE), baseline_lower)):
        raise ValueError("inconsistent readiness p95 increase")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key")
        result[key] = value
    return result


def check(path, readiness=False):
    report = json.loads(path.read_text(encoding="utf-8"), parse_float=Decimal, parse_constant=invalid_number,
                        object_pairs_hook=unique_object)
    if type(report["schema_version"]) is not int or report["schema_version"] != 1:
        raise ValueError("unsupported report schema version")
    gate = report["readiness" if readiness else "quality_gate"]
    if type(gate["schema_version"]) is not int or gate["schema_version"] != 1:
        raise ValueError("unsupported quality gate schema version")
    violations = reasons(gate, "violations", VIOLATIONS | {"coverage_percent"} if readiness else VIOLATIONS)
    unknown = reasons(gate, "unknown", UNKNOWN)
    good, bad = ("READY", "NOT_READY") if readiness else ("PASS", "FAIL")
    decision = bad if violations else "INCONCLUSIVE" if unknown else good
    criteria = gate["criteria"]
    metrics = gate["metrics"]
    if gate["decision"] != decision or not isinstance(metrics, dict) or not isinstance(criteria, dict):
        raise ValueError("invalid quality gate result")
    for name in ("opportunities", "valid_comparisons", "matches", "mismatches", "timing_pairs"):
        count(metrics, name)
    if decision == good:
        if readiness:
            check_ready(report, gate)
        else:
            check_pass(criteria, metrics)
    return {
        "schema_version": 1, "decision": decision, "exit_code": (READINESS_EXIT_CODES if readiness else EXIT_CODES)[decision],
        "violations": violations, "unknown": unknown,
    }


def invalid_number(_):
    raise ValueError("invalid JSON number")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--readiness", action="store_true", help="require and validate cutover readiness")
    parser.add_argument("report", type=Path, nargs="?", help="settled JSON from HtmlValidationReport.writeJson")
    args, extra = parser.parse_known_args()
    try:
        if args.report is None or extra:
            raise ValueError("expected one report path")
        result = check(args.report, args.readiness)
    except (OSError, DecimalException, ValueError, KeyError, TypeError, RecursionError):
        result = {"schema_version": 1, "decision": None, "exit_code": 3, "error": "invalid_or_unavailable_gate_report"}
    print(json.dumps(result, separators=(",", ":")))
    return result["exit_code"]


if __name__ == "__main__":
    sys.exit(main())
