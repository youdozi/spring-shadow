# 14-day trial

Version `0.10.2`. **1 of 14 consecutive days passed.**

`MISSED` means that no run was recorded for the date. It ends the streak, as `FAIL` and `INCOMPLETE` do.

| Date (UTC) | Result | Streak | Workers | p95 increase ms (busiest rounds) | History of the previous day | Run |
| --- | --- | --- | --- | --- | --- | --- |
| 2026-12-25 | PASS | 1 | 1 | shadow +1.5 (+1.6), source +2.8 (+4.6) | none | [51737673330](https://github.com/youdozi/spring-shadow/actions/runs/51737673330) |

## Comparisons

Recorded only. They do not decide a day.

| Date | Mode | Version | Valid | TIMED_OUT | of these not started | Match / mismatch | Wrong verdicts |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 2026-12-25 | LOCAL | tested | 100.0% | 0.0% | - | 307779 / 0 | 0 |
| 2026-12-25 | LOCAL | rollback | 100.0% | 0.0% | - | 110792 / 0 | 0 |
| 2026-12-25 | REMOTE | tested | 94.589% | 5.411% | 28.7% | 145568 / 0 | 0 |
| 2026-12-25 | REMOTE | rollback | 29.679% | 70.321% | 49.4% | 16431 / 0 | 0 |

In REMOTE, `not started` means that the source did not begin to send. Whether the candidate of the target ran is unknown.
