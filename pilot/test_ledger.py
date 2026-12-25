from datetime import date
import unittest

from ledger import page, status


def run(day, result="PASS", version="0.10.2", minutes=300, kind="trial", history="shadow 9/9, source 9/9"):
    return {"kind": kind, "date": f"2027-01-{day:02d}", "version": version, "run": "1", "status": result, "minutes": minutes,
            "history": history}


class LedgerTest(unittest.TestCase):
    def test_fourteen_days_in_a_row_complete_the_trial(self):
        found = status([run(day) for day in range(1, 15)], date(2027, 1, 14))
        self.assertEqual((14, True), (found["streak"], found["complete"]))
        self.assertFalse(status([run(day) for day in range(1, 14)], date(2027, 1, 14))["complete"])

    def test_a_day_without_a_run_is_missed_and_not_passed(self):
        found = status([run(1), run(2), run(4)], date(2027, 1, 4))
        self.assertEqual(["PASS", "PASS", "MISSED", "PASS"], [day["status"] for day in found["days"]])
        self.assertEqual(1, found["streak"])
        self.assertEqual("MISSED", status([run(1)], date(2027, 1, 3))["days"][1]["status"])

    def test_today_is_pending_until_it_runs(self):
        found = status([run(1)], date(2027, 1, 2))
        self.assertEqual(("PENDING", 1), (found["days"][-1]["status"], found["streak"]))

    def test_failed_short_and_rehearsal_runs_do_not_count(self):
        self.assertEqual(0, status([run(1, "FAIL")], date(2027, 1, 1))["streak"])
        self.assertEqual(0, status([run(1, minutes=14)], date(2027, 1, 1))["streak"])
        self.assertEqual([], status([run(1, kind="rehearsal")], date(2027, 1, 1))["days"])

    def test_a_violation_stays_and_an_incomplete_run_can_be_repeated(self):
        self.assertEqual(0, status([run(1, "FAIL"), run(1)], date(2027, 1, 1))["streak"])
        self.assertEqual(1, status([run(1, "INCOMPLETE"), run(1)], date(2027, 1, 1))["streak"])

    def test_only_the_first_day_may_start_without_history(self):
        found = status([run(1, history="none"), run(2), run(3, history="expired")], date(2027, 1, 3))
        self.assertEqual(["PASS", "PASS", "INCOMPLETE"], [day["status"] for day in found["days"]])

    def test_a_new_version_restarts_the_count(self):
        found = status([run(day) for day in range(1, 11)] + [run(day, version="0.10.3") for day in range(11, 13)], date(2027, 1, 12))
        self.assertEqual(("0.10.3", 2), (found["version"], found["streak"]))


    def test_the_page_shows_the_workers_of_a_day(self):
        with_workers = {**run(1), "workers": {"shadow": [1], "source": [1], "target": [1]}}
        text = page(status([with_workers, run(2)], date(2027, 1, 2)))
        self.assertIn("| 2027-01-01 | PASS | 1 | 1 | - |", text)
        self.assertIn("| 2027-01-02 | PASS | 2 | - | - |", text)


if __name__ == "__main__":
    unittest.main()
