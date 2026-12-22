import importlib.util
from pathlib import Path
import unittest


MODULE_PATH = Path(__file__).with_name("verify-release-baseline.py")
SPEC = importlib.util.spec_from_file_location("verify_release_baseline", MODULE_PATH)
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)


def make_run(*, overload_adaptive_coverage=0.56, overload_adaptive_timeouts=0,
             recovery_rate_95_ms=4_000.0, recovery_adaptive_p95_ns=15_000,
             base_p95_ns=15_000):
    def phase(coverage, p95_ns, timeouts=0):
        return {
            "lanes": {
                "direct": {"p95_ns": p95_ns},
                "fixed": {"coverage": 0.99, "p95_ns": p95_ns, "timeouts": 0},
                "adaptive": {"coverage": coverage, "p95_ns": p95_ns, "timeouts": timeouts},
            }
        }

    return {
        "windows": {
            "normal": phase(0.99, base_p95_ns),
            "overload": phase(overload_adaptive_coverage, base_p95_ns, overload_adaptive_timeouts),
            "recovery": {
                **phase(0.99, recovery_adaptive_p95_ns),
                "adaptive_rate_95_ms": recovery_rate_95_ms,
            },
        }
    }


class VerifyReleaseBaselineTest(unittest.TestCase):
    def test_overload_55_percent_boundary_when_required(self):
        runs = {
            "baseline": make_run(overload_adaptive_coverage=0.55),
            "candidate": make_run(overload_adaptive_coverage=0.55),
        }
        result, failed = VERIFIER.evaluate_comparison(
            runs, [], 360, 120, {}, required_goals=("overload_valid_at_least_55_percent",)
        )
        self.assertFalse(failed)
        self.assertTrue(result["goals"]["overload_valid_at_least_55_percent"])
        self.assertEqual(result["required_goal_failures"], [])
        self.assertEqual(result["regressions"], [])

        below_runs = {
            "baseline": make_run(overload_adaptive_coverage=0.55),
            "candidate": make_run(overload_adaptive_coverage=0.5499),
        }
        below_result, below_failed = VERIFIER.evaluate_comparison(
            below_runs, [], 360, 120, {}, required_goals=("overload_valid_at_least_55_percent",)
        )
        self.assertTrue(below_failed)
        self.assertFalse(below_result["goals"]["overload_valid_at_least_55_percent"])
        self.assertEqual(below_result["required_goal_failures"], ["overload_valid_at_least_55_percent"])
        self.assertEqual(below_result["regressions"], [])

    def test_passes_relative_3pp_check_but_fails_below_55_percent_when_required(self):
        # Regression case matching CI 50775964012: relative delta is within 3pp, but candidate is 53.63% (< 55%).
        runs = {
            "baseline": make_run(overload_adaptive_coverage=0.54),
            "candidate": make_run(overload_adaptive_coverage=0.5363),
        }
        without_goal, failed_without = VERIFIER.evaluate_comparison(runs, [], 360, 120, {})
        self.assertFalse(failed_without)
        self.assertEqual(without_goal["regressions"], [])

        with_goal, failed_with = VERIFIER.evaluate_comparison(
            runs, [], 360, 120, {}, required_goals=("overload_valid_at_least_55_percent",)
        )
        self.assertTrue(failed_with)
        self.assertEqual(with_goal["regressions"], [])
        self.assertEqual(with_goal["required_goal_failures"], ["overload_valid_at_least_55_percent"])

    def test_relative_3pp_regression_still_fails_above_55_percent(self):
        runs = {
            "baseline": make_run(overload_adaptive_coverage=0.60),
            "candidate": make_run(overload_adaptive_coverage=0.56),
        }
        result, failed = VERIFIER.evaluate_comparison(
            runs, [], 360, 120, {}, required_goals=("overload_valid_at_least_55_percent",)
        )
        self.assertTrue(failed)
        self.assertTrue(result["goals"]["overload_valid_at_least_55_percent"])
        self.assertEqual(result["required_goal_failures"], [])
        self.assertEqual(
            result["regressions"],
            ["overload/adaptive lost more than 3 percentage points of valid coverage"],
        )

    def test_requiring_overload_goal_does_not_bundle_other_goals_or_missing_starts(self):
        runs = {
            "baseline": make_run(overload_adaptive_coverage=0.55, recovery_adaptive_p95_ns=40_000),
            "candidate": make_run(
                overload_adaptive_coverage=0.55,
                overload_adaptive_timeouts=2,
                recovery_rate_95_ms=15_000.0,
                recovery_adaptive_p95_ns=40_000,
            ),
        }
        missing_starts = ["candidate/overload/adaptive has missing starts or late completions"]
        result, failed = VERIFIER.evaluate_comparison(
            runs, missing_starts, 360, 120, {}, required_goals=("overload_valid_at_least_55_percent",)
        )
        self.assertFalse(failed)
        self.assertFalse(result["goals"]["overload_timeouts_at_most_one"])
        self.assertFalse(result["goals"]["recovery_rate_95_within_12_seconds"])
        self.assertFalse(result["goals"]["recovery_original_p95_at_most_30us"])
        self.assertEqual(result["required_goal_failures"], [])

        # Exact mode still enforces all other goals and missing-start deviations.
        _, exact_failed = VERIFIER.evaluate_comparison(runs, missing_starts, 360, 120, {}, exact=True)
        self.assertTrue(exact_failed)

        # Correctness deviations still fail even without exact mode.
        _, correctness_failed = VERIFIER.evaluate_comparison(
            runs,
            ["candidate/overload/adaptive produced incorrect original responses"],
            360,
            120,
            {},
            required_goals=("overload_valid_at_least_55_percent",),
        )
        self.assertTrue(correctness_failed)

    def test_unknown_required_goal_rejected(self):
        runs = {"candidate": make_run()}
        with self.assertRaises(ValueError):
            VERIFIER.evaluate_comparison(runs, [], 60, 120, {}, required_goals=("nonexistent_goal",))


if __name__ == "__main__":
    unittest.main()
