# 14-day trial

Version `0.10.2`. **9 of 14 consecutive days passed.**

`MISSED` means that no run was recorded for the date. It ends the streak, as `FAIL` and `INCOMPLETE` do.

| Date (UTC) | Result | Streak | Workers | p95 increase ms (busiest rounds) | History of the previous day | Run |
| --- | --- | --- | --- | --- | --- | --- |
| 2026-12-25 | PASS | 1 | 1 | shadow +1.5 (+1.6), source +2.8 (+4.6) | none | [51737673330](https://github.com/youdozi/spring-shadow/actions/runs/51737673330) |
| 2026-12-26 | PASS | 2 | 2 | shadow +0.4 (+0.3), source +0.5 (+0.5) | shadow 5/5, source 5/5 | [51887801832](https://github.com/youdozi/spring-shadow/actions/runs/51887801832) |
| 2026-12-27 | PASS | 3 | 2 | shadow +0.1 (+0.1), source +0.3 (+0.3) | shadow 5/5, source 5/5 | [52048085868](https://github.com/youdozi/spring-shadow/actions/runs/52048085868) |
| 2026-12-28 | PASS | 4 | 2 | shadow +0.0 (+0.2), source +0.3 (+0.3) | shadow 5/5, source 5/5 | [52213961065](https://github.com/youdozi/spring-shadow/actions/runs/52213961065) |
| 2026-12-29 | PASS | 5 | 1 | shadow +2.5 (+2.5), source +2.2 (+2.2) | shadow 5/5, source 5/5 | [52437971024](https://github.com/youdozi/spring-shadow/actions/runs/52437971024) |
| 2026-12-30 | PASS | 6 | 2 | shadow +0.7 (+0.7), source +0.8 (+0.8) | shadow 5/5, source 5/5 | [52667802298](https://github.com/youdozi/spring-shadow/actions/runs/52667802298) |
| 2026-12-31 | PASS | 7 | 2 | shadow +0.2 (+0.2), source +0.3 (+0.3) | shadow 5/5, source 5/5 | [52890854405](https://github.com/youdozi/spring-shadow/actions/runs/52890854405) |
| 2027-01-01 | PASS | 8 | 2 | shadow +0.6 (+0.5), source +0.6 (+0.7) | shadow 5/5, source 5/5 | [53079689021](https://github.com/youdozi/spring-shadow/actions/runs/53079689021) |
| 2027-01-02 | PASS | 9 | 2 | shadow -0.2 (-0.1), source -0.3 (-0.1) | shadow 5/5, source 5/5 | [53239544712](https://github.com/youdozi/spring-shadow/actions/runs/53239544712) |

## Comparisons

Recorded only. They do not decide a day.

| Date | Mode | Version | Valid | TIMED_OUT | of these not started | Match / mismatch | Wrong verdicts |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 2026-12-25 | LOCAL | tested | 100.0% | 0.0% | - | 307779 / 0 | 0 |
| 2026-12-25 | LOCAL | rollback | 100.0% | 0.0% | - | 110792 / 0 | 0 |
| 2026-12-25 | REMOTE | tested | 94.589% | 5.411% | 28.7% | 145568 / 0 | 0 |
| 2026-12-25 | REMOTE | rollback | 29.679% | 70.321% | 49.4% | 16431 / 0 | 0 |
| 2026-12-26 | LOCAL | tested | 61.155% | 0.0% | - | 215659 / 1892 | 0 |
| 2026-12-26 | LOCAL | rollback | 61.068% | 0.0% | - | 78506 / 660 | 0 |
| 2026-12-26 | REMOTE | tested | 56.708% | 0.0% | - | 97846 / 1011 | 0 |
| 2026-12-26 | REMOTE | rollback | 38.127% | 0.006% | 0.0% | 24022 / 249 | 0 |
| 2026-12-27 | LOCAL | tested | 100.0% | 0.0% | - | 615542 / 0 | 0 |
| 2026-12-27 | LOCAL | rollback | 100.0% | 0.0% | - | 221561 / 0 | 0 |
| 2026-12-27 | REMOTE | tested | 100.0% | 0.0% | - | 307779 / 0 | 0 |
| 2026-12-27 | REMOTE | rollback | 37.999% | 0.004% | 0.0% | 42100 / 0 | 0 |
| 2026-12-28 | LOCAL | tested | 71.12% | 13.777% | 99.8% | 248044 / 0 | 0 |
| 2026-12-28 | LOCAL | rollback | 57.231% | 24.849% | 44.7% | 72753 / 0 | 0 |
| 2026-12-28 | REMOTE | tested | 53.801% | 28.07% | 29.0% | 93789 / 0 | 0 |
| 2026-12-28 | REMOTE | rollback | 40.493% | 41.742% | 28.3% | 25777 / 0 | 0 |
| 2026-12-29 | LOCAL | tested | 90.121% | 0.0% | - | 418153 / 0 | 0 |
| 2026-12-29 | LOCAL | rollback | 15.587% | 0.0% | - | 27050 / 0 | 0 |
| 2026-12-29 | REMOTE | tested | 83.867% | 0.0% | - | 193600 / 0 | 0 |
| 2026-12-29 | REMOTE | rollback | 5.427% | 0.002% | 0.0% | 4510 / 0 | 0 |
| 2026-12-30 | LOCAL | tested | 99.196% | 0.0% | - | 605460 / 5132 | 0 |
| 2026-12-30 | LOCAL | rollback | 99.212% | 0.0% | - | 217945 / 1869 | 0 |
| 2026-12-30 | REMOTE | tested | 99.05% | 0.0% | - | 301768 / 3088 | 0 |
| 2026-12-30 | REMOTE | rollback | 45.391% | 42.909% | 18.2% | 49775 / 515 | 0 |
| 2026-12-31 | LOCAL | tested | 100.0% | 0.0% | - | 307777 / 0 | 0 |
| 2026-12-31 | LOCAL | rollback | 100.0% | 0.0% | - | 110808 / 0 | 0 |
| 2026-12-31 | REMOTE | tested | 100.0% | 0.0% | - | 153901 / 0 | 0 |
| 2026-12-31 | REMOTE | rollback | 84.446% | 15.554% | 0.0% | 46773 / 0 | 0 |
| 2027-01-01 | LOCAL | tested | 65.672% | 0.0% | - | 203842 / 1758 | 0 |
| 2027-01-01 | LOCAL | rollback | 65.426% | 0.0% | - | 73117 / 631 | 0 |
| 2027-01-01 | REMOTE | tested | 61.727% | 0.0% | - | 93997 / 998 | 0 |
| 2027-01-01 | REMOTE | rollback | 48.115% | 0.0% | - | 26384 / 254 | 0 |
| 2027-01-02 | LOCAL | tested | 88.467% | 10.419% | 99.1% | 408426 / 0 | 0 |
| 2027-01-02 | LOCAL | rollback | 59.367% | 37.276% | 22.3% | 98636 / 0 | 0 |
| 2027-01-02 | REMOTE | tested | 60.07% | 28.507% | 0.0% | 138708 / 0 | 0 |
| 2027-01-02 | REMOTE | rollback | 33.564% | 54.602% | 0.0% | 27892 / 0 | 0 |

In REMOTE, `not started` means that the source did not begin to send. Whether the candidate of the target ran is unknown.
