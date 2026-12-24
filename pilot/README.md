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
| 하루 시험 | 그날 짝지은 차이 전체의 중앙값, 그리고 요청이 가장 많은 차례만 모은 중앙값. LOCAL과 REMOTE를 따로 봅니다. | 전체 12, 가장 많은 차례 8 |
| 과부하 측정 | 서버마다 구한 중앙값. 서버 3대가 모두 한도 안이어야 합니다. | 서버마다 12 |

- 짝은 같은 서버에서 같은 요청량과 구성으로 이어서 잰 대조군과 시험 앱입니다. 앱을 부르는 순서는 번갈아 바꿉니다.
- 값이 5ms를 넘으면 짝 수와 관계없이 `FAIL`입니다. 넘지 않았어도 짝이 모자라면 `INCOMPLETE`이고 통과가 아닙니다. 같은 날짜의 `FAIL`은 나중 실행으로 지워지지 않습니다.
- 하루 시험은 서버 한 대에서 돌므로 서버별 값과 하루 값이 같습니다. 여러 날을 합쳐 평균 내지 않습니다.
- 과부하 측정에서 서버를 합친 중앙값을 쓰지 않는 이유는 서버 차이가 실제로 크기 때문입니다. 합치면 느린 서버의 결과가 가려집니다.
- 부하가 몰리는 차례는 하루의 1/4뿐이라 전체 중앙값만으로는 그때의 증가가 보이지 않습니다. 그래서 따로 판정합니다.

짝 수의 근거는 Shadow 없는 같은 앱 두 개를 비교한 편차입니다. 서버 3대에서 6짝씩 잰 p95 차이는 짝 하나로는 -0.55~+0.68ms였습니다. 이 편차를 다시 뽑아 계산하면 중앙값의 99.9%가 다음 범위에 듭니다.

| 짝 수 | 3 | 6 | 8 | 12 | 17 |
| --- | --- | --- | --- | --- | --- |
| 측정 편차(ms) | -0.73~+0.48 | -0.46~+0.43 | -0.33~+0.36 | -0.18~+0.24 | -0.18~+0.16 |

12짝이면 편차가 한도의 약 5%이고 그 뒤로는 거의 줄지 않습니다. 가장 많은 차례는 5시간에 10번 안팎이라 8짝으로 정했습니다.

이 방식이 막지 못하는 것도 있습니다. CPU를 50ms 쓰는 후보를 워커 4개로 돌린 `cpu-4`의 서버별 증가는 +2.8, +4.8, +3.8ms였습니다(0.10.1, 6짝). CPU 후보에서는 짝끼리의 편차도 커서 12짝의 중앙값이 -0.4~+1.3ms 움직입니다. 따라서 이 조건은 실제 증가가 5ms보다 작아도 `FAIL`이 될 수 있습니다. 그래도 조건과 한도는 그대로 둡니다. `cpu-4`는 과부하 측정에만 있고, 하루 계획의 CPU 후보는 10ms를 쓰며 워커는 기본값 2개입니다.

공유 풀의 연결을 후보가 모두 차지할 수 있는 시나리오는 권장 설정이 아니므로 재기만 합니다.

## 실행

GitHub Actions의 [Pilot verification](../.github/workflows/pilot.yml)을 수동으로 실행합니다.

```sh
gh workflow run pilot.yml -f mode=selftest                       # 일부러 낸 문제를 잡는지 확인
gh workflow run pilot.yml -f mode=measure -f version=0.10.1       # DB, CPU, REMOTE 측정
gh workflow run pilot.yml -f mode=day -f minutes=14 -f window=1   # 줄인 하루
gh workflow run pilot.yml -f mode=day                             # 5시간 하루
gh workflow run pilot.yml -f mode=measure -f candidate=<커밋 SHA 40자>  # 배포 전 후보. 14일에 세지 않음
python3 pilot/report.py <받은 결과 폴더>
```

## 14일 시험

예약은 꺼져 있습니다. 소유자가 시작을 정하면 `pilot.yml`의 `PILOT_VERSION` 기본값을 확인하고 `schedule` 두 줄의 주석을 풉니다. 예약 실행과 `trial=true`로 실행한 결과만 14일에 셉니다.

- 하루는 공개 버전, 재시작, 강제 종료, 실행 중 끄기와 켜기, `shadow.enabled=false`, 0.9.1로 되돌리기, 다시 올리기 순서입니다. 요청량, 버스트, 표집, 후보 비용, Boot와 JDK는 14가지 계획이 날마다 바뀝니다.
- 전날의 FILE 폴더와 Redis 덤프를 복원하고, 남아 있어야 할 시간창이 전날 읽은 값과 같은지 확인합니다. 시간창은 30분이고 60개를 보관하므로 이력은 30시간 동안 유효합니다.
- 결과는 `verify/1.0-ledger` 브랜치에 쌓입니다. `PASS`가 14일 연속이어야 끝납니다. 기록이 없는 날은 `MISSED`이고, `FAIL`, `INCOMPLETE`, `MISSED`는 연속 일수를 0으로 되돌립니다. 라이브러리 버전이 바뀌면 처음부터 셉니다.
- `FAIL`은 Spring Shadow가 있는 앱에서 응답 차이, 오류, 중복 실행, 이력 차이, 계속 늘어나는 힙이나 스레드가 나온 경우입니다. 대조군이나 실행 환경에 문제가 있으면 `INCOMPLETE`입니다. 원본 p95는 [위 방식](#원본-p95-판정)으로 판정하고 p99는 기록만 합니다. 14분으로 줄인 하루는 짝이 모자라므로 다른 항목이 모두 맞아도 `INCOMPLETE`입니다.

## English

This directory tests the published Spring Shadow in a separate application with a real PostgreSQL and Redis. It is not part of the root build and does not use the library source. All data is synthetic, computed from row numbers. The results do not cover real production traffic.

`control` and `app` are the same application without and with the published starter. The driver compares the status, headers and body of every response, byte for byte, with the answer of `control`. The original of the quote operation writes one row, so a second run of an original is visible. The application under test has two cores to itself. Measurements alternate between both applications in ABBA order, and latency counts from the time a request was due.

Run the [Pilot verification](../.github/workflows/pilot.yml) workflow with the commands above. `selftest` damages responses on purpose and passes only if the tool reports the exact number.

The 14-day schedule is off. To start it, check the default of `PILOT_VERSION` in `pilot.yml` and uncomment the two `schedule` lines. Results accumulate on the `verify/1.0-ledger` branch. The trial needs 14 consecutive `PASS` days. A date without a record is `MISSED`, and `FAIL`, `INCOMPLETE` and `MISSED` all end the streak. A new library version restarts the count. The p99 is recorded only.

### Verdict on the original p95

The owner's limit is 5 ms. The method was fixed before the five-hour result of 0.10.1 and any result of 0.10.2 were read. The limit is not raised, no condition is dropped, and a day above the limit is not repeated to make it pass.

- A day is judged by the median of all paired differences of that day, and by a second median over its busiest rounds only, because a peak lasts a quarter of the day and would be hidden otherwise. LOCAL and REMOTE are judged separately. A day needs 12 pairs, and 8 in the busiest rounds. Days are never averaged.
- An overload scenario is judged by the median of each machine. All of at least three machines must stay within the limit, with 12 pairs each. Machines really differ, so a pooled median would hide a slow one.
- A pair is the application and its control on the same machine, one after the other, with the same rate and mix. The order alternates.
- More than 5 ms is `FAIL`, however few the pairs. Too few pairs within the limit are `INCOMPLETE`, never a pass. A shortened day of 14 minutes always has too few.

Two copies without Spring Shadow differed by -0.55 to +0.68 ms in a single pair. Resampled from these, 99.9% of medians lie within -0.46 to +0.43 ms for 6 pairs, -0.33 to +0.36 ms for 8, -0.18 to +0.24 ms for 12 and -0.18 to +0.16 ms for 17. More than 12 pairs hardly help.

With `cpu-4`, the increase was +2.8, +4.8 and +3.8 ms on three machines (0.10.1, 6 pairs). Pairs also differ more there, so a median of 12 may move by -0.4 to +1.3 ms. This scenario may therefore fail although the real increase is below 5 ms. It stays in the overload verdict with the same limit. The daily plans do not contain it: their CPU candidate needs 10 ms and runs on the default of two workers.
