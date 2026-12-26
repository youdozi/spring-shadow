import importlib.util
from io import BytesIO
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile


MODULE_PATH = Path(__file__).with_name("verify-release-baseline.py")
SPEC = importlib.util.spec_from_file_location("verify_release_baseline", MODULE_PATH)
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)


def make_run(*, overload_adaptive_coverage=0.56, overload_adaptive_timeouts=0,
             recovery_rate_95_ms=4_000.0, recovery_adaptive_p95_ns=15_000,
             base_p95_ns=15_000, fixed_normal_coverage=0.99, fixed_overload_coverage=0.99):
    def phase(coverage, p95_ns, timeouts=0, fixed=0.99):
        return {
            "lanes": {
                "direct": {"p95_ns": p95_ns},
                "fixed": {"coverage": fixed, "p95_ns": p95_ns, "timeouts": 0},
                "adaptive": {"coverage": coverage, "p95_ns": p95_ns, "timeouts": timeouts},
            }
        }

    return {
        "windows": {
            "normal": phase(0.99, base_p95_ns, fixed=fixed_normal_coverage),
            "overload": phase(overload_adaptive_coverage, base_p95_ns, overload_adaptive_timeouts,
                              fixed_overload_coverage),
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

    def test_fixed_sampling_must_beat_the_baseline_and_keep_99_percent(self):
        required = ("fixed_normal_valid_at_least_99_percent", "fixed_overload_valid_above_baseline")
        cases = ((0.99, 0.0002, []), (0.9899, 0.0002, required[:1]), (0.99, 0.0001, required[1:]))
        for normal, overload, failures in cases:
            with self.subTest(normal=normal, overload=overload):
                runs = {"baseline": make_run(fixed_overload_coverage=0.0001),
                        "candidate": make_run(fixed_normal_coverage=normal, fixed_overload_coverage=overload)}
                result, failed = VERIFIER.evaluate_comparison(runs, [], 360, 120, {}, required_goals=required)
                self.assertEqual(result["required_goal_failures"], list(failures))
                self.assertEqual(failed, bool(failures))

    def test_a_baseline_that_skips_late_candidates_allows_equal_overload_coverage_within_3pp(self):
        for coverage, expected in ((0.66, False), (0.64, False), (0.62, True)):
            runs = {"baseline": make_run(fixed_overload_coverage=0.66),
                    "candidate": make_run(fixed_overload_coverage=coverage)}
            for release in ("0.10.1", "0.10.2"):
                _, failed = VERIFIER.evaluate_comparison(runs, [], 3660, 120, {}, exact=True, baseline_release=release)
                self.assertEqual(failed, expected)
            _, failed = VERIFIER.evaluate_comparison(runs, [], 3660, 120, {}, exact=True, baseline_release="0.9.1")
            self.assertTrue(failed)

    def test_unknown_required_goal_rejected(self):
        runs = {"candidate": make_run()}
        with self.assertRaises(ValueError):
            VERIFIER.evaluate_comparison(runs, [], 60, 120, {}, required_goals=("nonexistent_goal",))

    def test_apps_must_run_the_release_and_a_different_build_from_the_same_jdk(self):
        def app(name, *, version="0.10.2", jdk="17", starter=b"released"):
            path = Path(directory) / name
            with ZipFile(path, "w") as archive:
                for module, content in (("shadow-core", b"same"), ("shadow-spring-boot-starter", starter)):
                    library = BytesIO()
                    with ZipFile(library, "w") as jar:
                        jar.writestr("META-INF/MANIFEST.MF", f"Manifest-Version: 1.0\nBuild-Jdk-Spec: {jdk}\n")
                        jar.writestr("local/shadow/Example.class", content)
                    archive.writestr(f"BOOT-INF/lib/{module}-{version}.jar", library.getvalue())
            return path

        with tempfile.TemporaryDirectory() as directory:
            released = app("released.jar")
            VERIFIER.compare_apps("0.10.2", released, app("changed.jar", starter=b"changed"))
            for arguments, reason in (
                ((released, app("same.jar")), "same library classes"),
                ((app("old.jar", version="0.10.1"), released), "not 0.10.2"),
                ((released, app("jdk.jar", jdk="21", starter=b"changed")), "same build JDK"),
            ):
                with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, reason):
                    VERIFIER.compare_apps("0.10.2", *arguments)


if __name__ == "__main__":
    unittest.main()
