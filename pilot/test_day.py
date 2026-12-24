import unittest

from day import comparisons, increases, judge


def block(app, round, p95_ms, partner=None, rate=60, phase="published"):
    return {"app": app, "round": round, "partner": partner, "rate": rate, "phase": phase, "latency_us": {"p95": p95_ms * 1000}}


def rounds(count, rise, app="shadow", rate=60, start=0):
    return [b for n in range(start, start + count) for b in (block(app, n, 3 + rise, rate=rate), block("control", n, 3, app, rate))]


class JudgeTest(unittest.TestCase):
    def judged(self, blocks):
        return judge({"shadow": increases(blocks)["shadow"]})

    def test_the_limit_itself_passes_and_more_fails(self):
        self.assertEqual(([], []), self.judged(rounds(12, 5)))
        violations, _ = self.judged(rounds(12, 5.1))
        self.assertEqual(2, len(violations))

    def test_too_few_pairs_never_pass(self):
        self.assertEqual((0, 2), tuple(map(len, self.judged(rounds(11, 0)))))
        self.assertEqual((0, 1), tuple(map(len, self.judged(rounds(30, 0) + rounds(11, 0, rate=180, start=30)))))
        self.assertEqual((0, 2), tuple(map(len, self.judged([]))))

    def test_too_few_pairs_still_fail(self):
        self.assertEqual(2, len(self.judged(rounds(3, 6))[0]))

    def test_a_rise_during_the_peak_is_not_hidden_by_quiet_rounds(self):
        violations, incomplete = self.judged(rounds(30, 0) + rounds(12, 9, rate=180, start=30))
        self.assertEqual((1, 0), (len(violations), len(incomplete)))
        self.assertIn("busiest", violations[0])

    def test_only_blocks_of_the_same_round_mix_and_version_are_paired(self):
        blocks = rounds(12, 0) + rounds(12, 50, "source") + [block("shadow", 99, 500), block("shadow", 5, 900, phase="rolled-back")]
        found = increases(blocks)
        self.assertEqual({"pairs": 12, "ms": 0}, found["shadow"]["all"])
        self.assertEqual({"pairs": 12, "ms": 50}, found["source"]["all"])


class ComparisonsTest(unittest.TestCase):
    def test_rates_leave_out_failed_originals_and_keep_versions_apart(self):
        shadow = {"targets": 105, "original_failures": 5, "valid": 90, "outcomes": {"COMPARED": 90, "TIMED_OUT": 8, "SATURATED": 2},
                  "not_started": 6, "matches": 88, "mismatches": 2, "verdicts_wrong": 1, "verdicts_unknown": 0, "verdicts_invented": 0}
        found = comparisons([{"app": "shadow", "version": version, "shadow": shadow} for version in ("shadow", "shadow", "rollback")])
        tested = found["shadow"]["shadow"]
        self.assertEqual((200, 90.0, 8.0, 75.0, {"SATURATED": 4}, 2), tuple(tested[key] for key in (
            "eligible", "valid_percent", "timed_out_percent", "not_started_percent_of_timed_out", "other_outcomes", "wrong_verdicts")))
        self.assertEqual(100, found["shadow"]["rollback"]["eligible"])

    def test_nothing_compared(self):
        self.assertEqual({}, comparisons([{"app": "control", "version": "shadow"}]))


if __name__ == "__main__":
    unittest.main()
