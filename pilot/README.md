# 공개 버전 시험 / Published version trial

[English](#english)

Maven Central에 공개된 Spring Shadow를 실제 PostgreSQL과 Redis를 쓰는 별도 앱에서 시험합니다. 이 폴더는 루트 빌드에 속하지 않으며 라이브러리 소스를 참조하지 않습니다. 데이터는 모두 행 번호로 계산한 합성 값입니다. 여기서 얻은 결과는 실제 운영 트래픽을 검증하지 않습니다.

## 구성

| 파일 | 내용 |
| --- | --- |
| `common`, `control`, `app` | 같은 앱입니다. `control`에는 Spring Shadow가 없고 `app`에는 공개 Starter가 있습니다. |
| `driver/PilotDriver.java` | 정한 속도로 요청을 보내고 모든 응답의 상태, 헤더, 본문을 `control`의 답과 바이트 단위로 비교합니다. |
| `harness.py`, `pilot.py`, `scenarios.py` | 컨테이너와 앱을 띄우고 측정합니다. |
| `day.py`, `ledger.py` | 하루 시험과 날짜별 기록입니다. |
| `report.py` | 받은 측정 파일을 표로 요약합니다. |

원본은 주문마다 한 번씩 조회하고, 후보는 조회 한 번으로 같은 결과를 만듭니다. 견적 요청의 원본은 행을 하나 저장하므로 원본이 두 번 실행되면 드러납니다. LOCAL은 세 업무를 모두, REMOTE는 정수로 보낼 수 있는 합계만 비교합니다.

앱은 코어 2개를 혼자 쓰고 DB, Redis, REMOTE TARGET, 부하 도구는 나머지 2개를 씁니다. 측정할 때는 두 앱을 ABBA 순서로 번갈아 부르며, 한 앱을 재는 동안 다른 앱은 쉽니다. 응답 시간은 요청을 보내기로 한 시각부터 잽니다.

## 원본 p95 판정

소유자가 정한 한도는 5ms입니다. 아래 방식은 0.10.1의 5시간 결과와 0.10.2 결과를 보기 전에 정했습니다. 결과를 본 뒤 한도를 올리거나, 조건을 빼거나, 넘은 날을 다시 돌려 통과시키지 않습니다.

| | 판정에 쓰는 값 | 필요한 짝 |
| --- | --- | --- |
| 하루 시험 | 그날 짝지은 차이 전체의 중앙값, 그리고 요청이 가장 많은 차례만 모은 중앙값. LOCAL과 REMOTE를 따로 봅니다. | 전체 12, 가장 많은 차례 12 |
| 과부하 측정 | 서버마다 구한 중앙값. 서버 3대가 모두 한도 안이어야 합니다. | 서버마다 12 |

- 짝은 같은 서버에서 같은 요청량과 구성으로 이어서 잰 대조군과 시험 앱입니다. 앱을 부르는 순서는 번갈아 바꿉니다.
- 값이 5ms를 넘으면 짝 수와 관계없이 `FAIL`입니다. 넘지 않았어도 짝이 모자라면 `INCOMPLETE`이고 통과가 아닙니다. 같은 날짜의 `FAIL`은 나중 실행으로 지워지지 않습니다.
- 앱을 다시 띄울 때는 대조군도 함께 다시 띄우고 같은 시간 동안 예열합니다. 막 뜬 JVM은 느리기 때문입니다. 이 항목은 결과를 본 뒤에 고쳤습니다. 0.10.1로 줄인 하루(실행 51541961329)가 REMOTE +8.3ms로 `FAIL`이었는데, 그때 대조군은 처음부터 떠 있었고 `shadow.enabled=false` 구간에서도 p95가 14~17ms 높았습니다. 판정 값, 짝 수, 한도는 이때 바꾸지 않았습니다.
- 하루 시험은 서버 한 대에서 돌므로 서버별 값과 하루 값이 같습니다. 여러 날을 합쳐 평균 내지 않습니다.
- 과부하 측정에서 서버를 합친 중앙값을 쓰지 않는 이유는 서버 차이가 실제로 크기 때문입니다. 합치면 느린 서버의 결과가 가려집니다.
- 부하가 몰리는 차례는 하루의 1/4뿐이라 전체 중앙값만으로는 그때의 증가가 보이지 않습니다. 그래서 따로 판정합니다.

짝 수의 근거는 Shadow 없는 같은 앱 두 개를 비교한 편차입니다. 서버 3대에서 6짝씩 잰 p95 차이는 짝 하나로는 -0.55~+0.68ms였습니다. 이 편차를 다시 뽑아 계산하면 중앙값의 99.9%가 다음 범위에 듭니다.

| 짝 수 | 3 | 6 | 8 | 12 | 17 |
| --- | --- | --- | --- | --- | --- |
| 측정 편차(ms) | -0.73~+0.48 | -0.46~+0.43 | -0.33~+0.36 | -0.18~+0.24 | -0.18~+0.16 |

하루 계획의 가장 낮은 부하와 가장 높은 부하에서도 서버 3대에서 12짝씩 40초 블록으로 쟀습니다.

| 짝 수 | 3 | 6 | 8 | 12 | 17 |
| --- | --- | --- | --- | --- | --- |
| 초당 24건(ms) | -0.32~+0.50 | -0.18~+0.34 | -0.16~+0.32 | -0.14~+0.26 | -0.12~+0.24 |
| 초당 180건, 20건씩 몰림(ms) | -0.50~+2.49 | -0.35~+1.10 | -0.27~+0.86 | -0.26~+0.29 | -0.18~+0.22 |

12짝이면 이 세 부하에서 편차가 약 0.3ms로 한도의 약 6%이고, 그 뒤로는 조금만 줄어듭니다. 처음에는 가장 많은 차례를 8짝으로 정했지만 최고 부하에서 편차가 0.86ms까지 커서, 5시간 결과를 열기 전에 12짝으로 올렸습니다. 한 차례를 156초로 줄여 5시간에 약 65번, 가장 많은 차례가 약 16번 나오게 했습니다.

이 방식이 막지 못하는 것도 있습니다. 초당 30건이 20건씩 몰리면 12짝이어도 편차가 -1.4~+1.2ms입니다. 짝 수와 기준을 정한 뒤에 0.10.2로 잰 값이며(실행 51574479180), 방식은 바꾸지 않았습니다. 실제 하루에서는 이런 차례가 45번 이상이라 편차가 더 작습니다.

같은 실행에서 도구가 공정한지도 확인했습니다. 20건씩 몰리는 초당 180건과 30건에서, `shadow.enabled=false`인 앱의 서버별 차이는 -0.4~+0.5ms, Shadow 없는 앱끼리는 -0.3~+0.9ms였습니다. 모든 요청을 비교하면 LOCAL은 +1.9~+2.6ms, REMOTE는 +2.8~+3.4ms였습니다.

CPU를 50ms 쓰는 후보를 워커 4개로 돌린 `cpu-4`의 서버별 증가는 +2.8, +4.8, +3.8ms였습니다(0.10.1, 6짝). CPU 후보에서는 짝끼리의 편차도 커서 12짝의 중앙값이 -0.4~+1.3ms 움직입니다. 따라서 이 조건은 실제 증가가 5ms보다 작아도 `FAIL`이 될 수 있습니다. 그래도 조건과 한도는 그대로 둡니다. `cpu-4`는 과부하 측정에만 있고, 하루 계획의 CPU 후보는 10ms를 쓰며 워커는 [1개](#계획-3-8-12의-워커-수)입니다.

### 계획 3, 8, 12의 워커 수

CPU를 쓰는 후보가 있는 계획 3, 8, 12(0부터 센 번호)는 `shadow.workers=1`로 시험합니다. LOCAL, SOURCE, TARGET과 되돌린 0.9.1에 모두 적용합니다. 나머지 11개 계획은 기본값 2개를 그대로 씁니다.

**이 설정은 결과를 본 뒤에 바꿨습니다.** 워커 2개로는 5ms 한도를 넘었습니다. 0.10.2로 계획 8을 5시간 돌린 예행연습(실행 51589419565)은 REMOTE +7.15ms로 `FAIL`이었습니다. 가장 바쁜 부하만 서버 3대 이상에서 12짝씩 재면 서버별 p95 증가는 다음과 같았습니다.

| 계획 | LOCAL 2개 | LOCAL 1개 | REMOTE 2개 | REMOTE 1개 |
| --- | --- | --- | --- | --- |
| 3 | +2.8~+4.8 | +1.1~+2.3 | **+5.4~+8.4** | +2.8~+4.1 |
| 8 | +2.7~+3.3 | +1.3~+2.4 | **+6.3~+7.9** | +4.0~+4.7 |
| 12 | **+13.1~+15.3** | +2.5~+4.5 | **+7.4~+10.1** | +3.4~+4.2 |

소유자가 이 결과를 보고 워커 1개를 권장 설정으로 정했습니다. 부하, 표집, Boot와 JDK, 5ms 한도, 필요한 짝 수, 판정 방식은 바꾸지 않았습니다. 따라서 이 세 계획의 통과는 워커 1개에서만 성립하고, 기본값 2개가 안전하다는 근거가 아닙니다. 앱을 띄울 때마다 앱이 실제로 받은 워커 수를 읽어 계획과 다르면 그날을 멈추고 `INCOMPLETE`로 남깁니다. 읽은 값은 결과와 날짜별 기록에 적습니다.

공유 풀의 연결을 후보가 모두 차지할 수 있는 시나리오는 권장 설정이 아니므로 재기만 합니다.

## 실행

GitHub Actions의 [Pilot verification](../.github/workflows/pilot.yml)을 수동으로 실행합니다.

```sh
gh workflow run pilot.yml -f mode=selftest                       # 일부러 낸 문제를 잡는지 확인
gh workflow run pilot.yml -f mode=measure -f version=0.10.2       # DB, CPU, REMOTE 측정
gh workflow run pilot.yml -f mode=day -f minutes=14 -f window=1   # 줄인 하루
gh workflow run pilot.yml -f mode=day                             # 5시간 하루
gh workflow run pilot.yml -f mode=measure -f candidate=<커밋 SHA 40자>  # 배포 전 후보. 14일에 세지 않음
python3 pilot/report.py <받은 결과 폴더>
```

## 14일 시험

0.10.2의 시험이 진행 중입니다. `pilot.yml`이 매일 01:23 UTC에 예약 실행되며, 첫날(UTC 2026-12-25)만 수동으로 시작합니다. 첫날은 이력 없이 시작하고, 그 전의 예행연습 이력은 읽지 않습니다. 시험을 멈추려면 `schedule` 두 줄을 다시 주석으로 막습니다. 예약 실행과 `trial=true`로 실행한 결과만 14일에 셉니다.

- 하루는 공개 버전, 재시작, 강제 종료, 실행 중 끄기와 켜기, `shadow.enabled=false`, 0.9.1로 되돌리기, 다시 올리기 순서입니다. 요청량, 버스트, 표집, 후보 비용, Boot와 JDK는 14가지 계획이 날마다 바뀝니다.
- 전날의 FILE 폴더와 Redis 덤프를 복원하고, 남아 있어야 할 시간창이 전날 읽은 값과 같은지 확인합니다. 시간창은 30분이고 60개를 보관하므로 이력은 30시간 동안 유효합니다.
- 14일에 세지 않는 예행연습은 이력을 따로 보관하고, 계획이 다르면 동시에 돌 수 있습니다. 동시에 끝나면 나중 실행이 최신 기록을 다시 받아 덧붙입니다.
- 결과는 `verify/1.0-ledger` 브랜치에 쌓입니다. `PASS`가 14일 연속이어야 끝납니다. 기록이 없는 날은 `MISSED`이고, `FAIL`, `INCOMPLETE`, `MISSED`는 연속 일수를 0으로 되돌립니다. 라이브러리 버전이 바뀌면 처음부터 셉니다.
- LOCAL과 REMOTE의 유효 비교율, `TIMED_OUT` 비율, 그중 `candidateStarted`가 false인 비율, 일치와 불일치 수를 기록합니다. 원본이 실패한 요청은 분모에서 뺍니다. 합격 기준에는 넣지 않습니다. REMOTE의 `candidateStarted`는 SOURCE가 전송을 시작했는지를 뜻하며, TARGET의 후보가 실제로 실행됐는지는 알 수 없습니다.
- 앱은 정답을 알고 있으므로 비교 판정도 확인합니다. Starter가 만든 비교기를 감싸 결과를 그대로 전달하면서, 틀린 판정과 내린 적 없는 판정이 보고된 수를 셉니다.
- `FAIL`은 Spring Shadow가 있는 앱에서 응답 차이, 오류, 중복 실행, 이력 차이, 계속 늘어나는 힙이나 스레드가 나온 경우입니다. 대조군이나 실행 환경에 문제가 있으면 `INCOMPLETE`입니다. 원본 p95는 [위 방식](#원본-p95-판정)으로 판정하고 p99는 기록만 합니다. 14분으로 줄인 하루는 짝이 모자라므로 다른 항목이 모두 맞아도 `INCOMPLETE`입니다.

## English

This directory tests the published Spring Shadow in a separate application with a real PostgreSQL and Redis. It is not part of the root build and does not use the library source. All data is synthetic, computed from row numbers. The results do not cover real production traffic.

`control` and `app` are the same application without and with the published starter. The driver compares the status, headers and body of every response, byte for byte, with the answer of `control`. The original of the quote operation writes one row, so a second run of an original is visible. The application under test has two cores to itself. Measurements alternate between both applications in ABBA order, and latency counts from the time a request was due.

Run the [Pilot verification](../.github/workflows/pilot.yml) workflow with the commands above. `selftest` damages responses on purpose and passes only if the tool reports the exact number.

The trial of 0.10.2 is running. `pilot.yml` is scheduled every day at 01:23 UTC, and only the first day, 2026-12-25 UTC, is started by hand. That day starts without a history and does not read the history of earlier rehearsals. To stop the trial, comment out the two `schedule` lines. Results accumulate on the `verify/1.0-ledger` branch. The trial needs 14 consecutive `PASS` days. A date without a record is `MISSED`, and `FAIL`, `INCOMPLETE` and `MISSED` all end the streak. A new library version restarts the count. Each day also records, for LOCAL and REMOTE, the share of valid comparisons, the share of `TIMED_OUT`, how many of those have `candidateStarted=false`, and the matches and mismatches. Failed originals are left out. In REMOTE, `candidateStarted` says that the source began to send, not that the candidate of the target ran. The application knows the right answers, so it also checks every verdict of the configured comparator. None of this decides a day. The p99 is recorded only.

### Verdict on the original p95

The owner's limit is 5 ms. The method was fixed before the five-hour result of 0.10.1 and any result of 0.10.2 were read. The limit is not raised, no condition is dropped, and a day above the limit is not repeated to make it pass.

- A day is judged by the median of all paired differences of that day, and by a second median over its busiest rounds only, because a peak lasts a quarter of the day and would be hidden otherwise. LOCAL and REMOTE are judged separately. Each median needs 12 pairs. Days are never averaged.
- An overload scenario is judged by the median of each machine. All of at least three machines must stay within the limit, with 12 pairs each. Machines really differ, so a pooled median would hide a slow one.
- A pair is the application and its control on the same machine, one after the other, with the same rate and mix. The order alternates.
- The control restarts and warms up together with the application, because a new JVM is slow. This was corrected after a result was seen: a shortened day of 0.10.1 (run 51541961329) failed with +8.3 ms for REMOTE while the control had been running from the beginning, and the p95 was 14 to 17 ms higher even with `shadow.enabled=false`. The judged values, the pairs and the limit did not change then.
- More than 5 ms is `FAIL`, however few the pairs. Too few pairs within the limit are `INCOMPLETE`, never a pass. A shortened day of 14 minutes always has too few.

Two copies without Spring Shadow differed by -0.55 to +0.68 ms in a single pair. Resampled from these, 99.9% of medians lie within -0.46 to +0.43 ms for 6 pairs, -0.33 to +0.36 ms for 8, -0.18 to +0.24 ms for 12 and -0.18 to +0.16 ms for 17. At 24 and 180 requests/s, the lowest and highest load of the daily plans, 12 pairs give -0.14 to +0.26 ms and -0.26 to +0.29 ms. At 180 requests/s, 8 pairs gave up to +0.86 ms, so the busiest rounds were raised from 8 to 12 pairs before the five-hour result was opened. More than 12 pairs help little.

At 30 requests/s in bursts of 20, 12 pairs still give -1.4 to +1.2 ms. This was measured with 0.10.2 after the method was fixed (run 51574479180), and the method did not change. A full day has more than 45 such rounds, which narrows it. The same run shows that the tool is fair: in bursts of 20 at 180 and 30 requests/s, the difference by machine was -0.4 to +0.5 ms with `shadow.enabled=false` and -0.3 to +0.9 ms between two copies without Spring Shadow. Comparing every request added 1.9 to 2.6 ms in LOCAL and 2.8 to 3.4 ms in REMOTE.

A full day has about 65 rounds, 16 of them at the peak.

With `cpu-4`, the increase was +2.8, +4.8 and +3.8 ms on three machines (0.10.1, 6 pairs). Pairs also differ more there, so a median of 12 may move by -0.4 to +1.3 ms. This scenario may therefore fail although the real increase is below 5 ms. It stays in the overload verdict with the same limit. The daily plans do not contain it: their CPU candidate needs 10 ms and runs on [one worker](#workers-of-plans-3-8-and-12).

### Workers of plans 3, 8 and 12

Plans 3, 8 and 12, counted from 0, have a candidate that needs CPU. They run with `shadow.workers=1` in LOCAL, SOURCE and TARGET, and in 0.9.1 after the rollback. The other 11 plans keep the default of two.

**This setting was changed after results were seen.** With two workers, these plans exceeded the 5 ms limit. A five-hour rehearsal of plan 8 with 0.10.2 (run 51589419565) was a `FAIL` with +7.15 ms for REMOTE. At the busiest load alone, with 12 pairs on each of at least three machines, the p95 increase by machine in ms was:

| Plan | LOCAL, 2 | LOCAL, 1 | REMOTE, 2 | REMOTE, 1 |
| --- | --- | --- | --- | --- |
| 3 | +2.8 to +4.8 | +1.1 to +2.3 | **+5.4 to +8.4** | +2.8 to +4.1 |
| 8 | +2.7 to +3.3 | +1.3 to +2.4 | **+6.3 to +7.9** | +4.0 to +4.7 |
| 12 | **+13.1 to +15.3** | +2.5 to +4.5 | **+7.4 to +10.1** | +3.4 to +4.2 |

The owner saw these results and made one worker the recommended setting. The load, sampling, Boot and JDK versions, the 5 ms limit, the pairs needed and the method did not change. A pass of these three plans therefore holds for one worker only. It is no evidence that the default of two is safe. After every start, the tool reads the number of workers that the application really received. If it differs from the plan, the day stops as `INCOMPLETE`. The number is kept in the result and in the ledger.

Rehearsals, which do not count, keep a history of their own, and different plans can run at the same time. If they end together, the later one adds its entry to the newest ledger.
