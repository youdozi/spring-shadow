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

과부하 측정의 판정 기준도 같습니다. 모든 서버에서 원본 변경과 오류가 0건이고 p95 증가가 5ms 이내여야 `PASS`입니다. 공유 풀의 연결을 후보가 모두 차지할 수 있는 시나리오는 권장 설정이 아니므로 재기만 합니다.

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
- `FAIL`은 Spring Shadow가 있는 앱에서 응답 차이, 오류, 중복 실행, 이력 차이, 계속 늘어나는 힙이나 스레드가 나온 경우입니다. 대조군이나 실행 환경에 문제가 있으면 `INCOMPLETE`입니다. 원본 p95가 대조군보다 5ms 넘게 늘어도 `FAIL`입니다. 같은 차례에 같은 요청 구성으로 잰 대조군과 짝지어 차이를 구하고 그 중앙값으로 판정합니다. p99는 기록만 합니다.

## English

This directory tests the published Spring Shadow in a separate application with a real PostgreSQL and Redis. It is not part of the root build and does not use the library source. All data is synthetic, computed from row numbers. The results do not cover real production traffic.

`control` and `app` are the same application without and with the published starter. The driver compares the status, headers and body of every response, byte for byte, with the answer of `control`. The original of the quote operation writes one row, so a second run of an original is visible. The application under test has two cores to itself. Measurements alternate between both applications in ABBA order, and latency counts from the time a request was due.

Run the [Pilot verification](../.github/workflows/pilot.yml) workflow with the commands above. `selftest` damages responses on purpose and passes only if the tool reports the exact number.

The 14-day schedule is off. To start it, check the default of `PILOT_VERSION` in `pilot.yml` and uncomment the two `schedule` lines. Results accumulate on the `verify/1.0-ledger` branch. The trial needs 14 consecutive `PASS` days. A date without a record is `MISSED`, and `FAIL`, `INCOMPLETE` and `MISSED` all end the streak. A new library version restarts the count. A day also fails if the p95 of originals rises by more than 5 ms. The increase is the median difference to the control block of the same round and traffic mix. The p99 is recorded only.
