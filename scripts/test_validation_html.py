import re
import unittest

from validation_html import metric_key, parse_report, verify_rendered


def run_mutation_tests(source, scopes, batches, expected_p99, expected_p99_bounds):
    class GeneratedReportTest(unittest.TestCase):
        def test_rejects_missing_duplicate_and_changed_axis_counts(self):
            for axis, kind, label in (("value", "disabled", "값 비활성"), ("time", "disabled", "시간 비활성"),
                                      ("value", "error", "값 비교 오류"), ("time", "error", "시간 비교 오류")):
                node = f"<div><dt>{label}</dt><dd>0</dd></div>"
                self.assertIn(node, source)
                key = metric_key("axis_count", scope="final", axis=axis, kind=kind)
                for case, replacement, message in (
                    ("missing", "", "Missing HTML count"),
                    ("duplicate", node * 2, "Duplicate HTML count"),
                    ("changed", node.replace(">0<", ">1<"), "differs from expected"),
                ):
                    with self.subTest(axis=axis, kind=kind, case=case), self.assertRaisesRegex(AssertionError, message):
                        verify_rendered(parse_report(source.replace(node, replacement, 1), scopes), key, 0)

        def test_rejects_missing_duplicate_and_changed_status_counts(self):
            count = 2 * batches
            node = f"<div><dt>REQUIRED_STEPS_MISSING</dt><dd>{count}</dd></div>"
            self.assertIn(node, source)
            key = metric_key("outcomes", status="REQUIRED_STEPS_MISSING")
            for case, replacement, message in (
                ("missing", "", "HTML flow fields missing"),
                ("duplicate", node * 2, "Duplicate HTML count"),
                ("unexpected", node + node.replace("REQUIRED_STEPS_MISSING", "UNKNOWN_STATUS"), "unexpected=.*UNKNOWN_STATUS"),
                ("changed", node.replace(f">{count}<", f">{count + 1}<"), "differs from expected"),
            ):
                with self.subTest(case=case), self.assertRaisesRegex(AssertionError, message):
                    verify_rendered(parse_report(source.replace(node, replacement, 1), scopes), key, count)

        def test_rejects_altered_ratio_or_axis_status(self):
            ratio = f"{100 * 16 / 19:.3f}%"
            original = f"값 일치율 {ratio} · 시간 퇴행률 "
            self.assertIn(original, source)
            for replacement, metric, value, message in (
                (original.replace(ratio, "1.000%"), "axis_percent", 100 * 16 / 19, "differs from expected"),
                (original.replace(ratio, "비활성"), "axis_enabled", 1, "differs from expected"),
                (original.replace(ratio, "—"), "axis_percent", 100 * 16 / 19, "Missing HTML metric"),
            ):
                with self.subTest(replacement=replacement), self.assertRaisesRegex(AssertionError, message):
                    key = metric_key(metric, scope="final", axis="value")
                    verify_rendered(parse_report(source.replace(original, replacement, 1), scopes), key, value)

        def test_rejects_missing_duplicate_and_changed_timing_rows(self):
            row = re.search(r'<tr><th scope="row">p95</th><td>([0-9.]+)</td>.*?</tr>', source)
            self.assertIsNotNone(row)
            value = float(row[1])
            key = metric_key("execution_milliseconds", scope="final", side="as-is", statistic="p95")
            for case, replacement, message in (
                ("missing", "", "Wrong HTML timing row count"),
                ("duplicate", row[0] * 2, "Wrong HTML timing row count"),
                ("changed", row[0].replace(row[1], f"{value + 1:.6f}", 1), "differs from expected"),
            ):
                with self.subTest(case=case), self.assertRaisesRegex(AssertionError, message):
                    verify_rendered(parse_report(source.replace(row[0], replacement, 1), scopes), key, value)

        def test_rejects_invalid_timing_units_and_duplicate_decision(self):
            self.assertIn("AS-IS (ms)", source)
            with self.assertRaisesRegex(AssertionError, "Invalid HTML timing units"):
                parse_report(source.replace("AS-IS (ms)", "AS-IS (s)", 1), scopes)
            heading = '<h2 class="HOLD">HOLD</h2>'
            self.assertIn(heading, source)
            with self.assertRaisesRegex(AssertionError, "one decision heading"):
                parse_report(source.replace(heading, heading * 2, 1), scopes)

        def test_rejects_changed_p99(self):
            row = re.search(r'<tr><th scope="row">p99</th><td>([0-9.]+)</td>', source)
            self.assertIsNotNone(row)
            changed = row[0].replace(row[1], f"{(expected_p99 + 1) / 1_000_000:.6f}")
            key = metric_key("execution_milliseconds", scope="final", side="as-is", statistic="p99")
            with self.assertRaisesRegex(AssertionError, "differs from expected"):
                verify_rendered(parse_report(source.replace(row[0], changed, 1), scopes), key, expected_p99 / 1_000_000)

        def test_rejects_changed_approximation_evidence(self):
            key = metric_key("quantiles_approximate", scope="final")
            note = '<p class="note">p50·p95·p99와 해당 개선율은 근사치입니다.</p>'
            if expected_p99_bounds is None:
                self.assertNotIn(key, parse_report(source, scopes))
                return
            with self.assertRaisesRegex(AssertionError, "approximation note"):
                parse_report(source.replace(note, "", 1), scopes)
            low, high = expected_p99_bounds
            bounds = f"p99 · AS-IS {low}–{high} ·"
            self.assertIn(bounds, source)
            broken = source.replace(bounds, f"p99 · AS-IS {low}–{high + 1} ·", 1)
            key = metric_key("quantile_bound_milliseconds", scope="final", side="as-is", statistic="p99", bound="upper")
            with self.assertRaisesRegex(AssertionError, "differs from expected"):
                verify_rendered(parse_report(broken, scopes), key, high / 1_000_000)

    suite = unittest.defaultTestLoader.loadTestsFromTestCase(GeneratedReportTest)
    result = unittest.TestResult()
    suite.run(result)
    if not result.wasSuccessful():
        raise AssertionError("\n".join(trace for _, trace in result.failures + result.errors))
    return result.testsRun
