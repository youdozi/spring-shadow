# Spring Shadow 0.10.1

## 한국어

0.10.0에서 워커가 비어 있어도 LOCAL 후보를 건너뛰던 문제를 고친 버전입니다. 공개 API, 설정 키, REMOTE 전송 형식, FILE·Redis 저장 형식은 0.10.0과 같습니다. 0.10.0을 쓰고 있다면 올리세요.

### 고친 문제

0.10.0은 후보 실행 시간의 중앙값에 1/8을 더한 값이 남은 기한보다 길면, 기다리는 다른 후보가 없어도 후보를 실행하지 않았습니다. 중앙값이 `shadow.timeout`의 약 88%를 넘는 업무는 과부하가 아니어도 비교가 `TIMED_OUT`이 됐고, 후보가 계속 성공해도 회복하지 않았습니다. 원본 응답은 바뀌지 않았습니다.

### 0.10.1의 동작

- 기다리지 않은 후보는 실행합니다. 다만 그 업무의 최근 실행이 모두 기한을 넘겼고 다른 후보가 워커를 기다리면 건너뜁니다.
- 오래 기다려 평소 실행 시간이 남은 기한에 들어가지 않는 후보는, 다른 후보에 워커가 필요할 때 건너뜁니다. 기한 안에 끝난 최근 실행이 있어도 남은 시간 안에 끝날 만큼 빠른 것이 하나도 없으면, 다른 후보가 없어도 건너뜁니다.
- 계속 건너뛰는 업무도 `shadow.timeout`마다 한 번은 실행합니다. 실행이 끝나 기한 안에 들어오면 회복합니다.
- 건너뛴 후보는 0.10.0처럼 `TIMED_OUT`으로 집계하고 리포트의 `candidateStarted`는 false입니다. 후보가 큐에 쌓이면 실행 횟수가 줄 수 있으므로 실행 횟수에 기대지 마세요.
- 차단기를 둔 업무와 REMOTE에는 적용하지 않습니다.

### 측정 결과

GitHub의 Linux 러너에서 공개된 0.9.1, 0.10.0과 0.10.1을 비교한 유효 비교율입니다. 0.10.1과 버전 번호만 다른 라이브러리 소스로 실행했습니다([51440682657](https://github.com/youdozi/spring-shadow/actions/runs/51440682657)). LOCAL, 워커 2개, 큐 32이며 후보는 CPU를 쓰지 않고 정한 시간만큼 기다립니다.

기한 250ms, 40초 실행 5회의 평균입니다.

| 조건 | 고정 0.9.1 → 0.10.0 → 0.10.1 | 적응형 0.9.1 → 0.10.0 → 0.10.1 |
| --- | --- | --- |
| 후보 225ms, 200ms마다 1건 | 99.9% → 50.4% → 99.9% | 99.3% → 20.1% → 99.3% |
| 후보 230ms, 200ms마다 1건 | 99.9% → 50.5% → 99.9% | 98.4% → 18.0% → 99.6% |
| 후보 230ms, 1초마다 2건 동시 | 99.8% → 51.0% → 99.8% | 16.2% → 24.8% → 25.0% |
| 후보 200ms, 200ms마다 1건 | 100% → 100% → 100% | 100% → 100% → 100% |
| 후보 230ms, 333ms마다 1건 | 99.8% → 99.8% → 99.8% | 99.0% → 99.7% → 99.0% |
| 60%는 300ms, 40%는 10ms, 200ms마다 1건 | 37.3% → 30.3% → 37.3% | 5.9% → 4.3% → 5.4% |
| 과부하: 후보 230ms, 100ms마다 1건 | 0.5% → 33.5% → 65.8% | 24.5% → 10.8% → 29.2% |
| 과부하: 후보 100ms, 45ms마다 1건 | 3.1% → 90.2% → 90.2% | 83.8% → 85.9% → 85.5% |

일부 후보만 기한을 넘기거나 거의 다 쓰는 네 조건은 20회씩 더 실행했습니다([51442795536](https://github.com/youdozi/spring-shadow/actions/runs/51442795536)). 고정과 적응형 모두 0.9.1보다 최대 0.6%포인트 낮았습니다.

### 알려진 한계

기한이 100ms로 짧고 버스트가 처리량을 넘으면 적응형의 유효 비교율은 여전히 0.9.1보다 낮습니다. 이 버전은 적응형 비율 조절을 바꾸지 않았습니다. 0.10.0에서 나빠진 8개 조건을 다시 쟀고 7개가 여전히 낮았습니다. 초당 120건, 30초 실행 3회의 평균입니다.

| 버스트 | 후보 | 적응형 0.9.1 | 적응형 0.10.1 |
| --- | --- | --- | --- |
| 24 | 10ms | 59.11% | 57.01% |
| 24 | 20ms | 25.53% | 22.22% |
| 12 | 30ms | 39.41% | 28.49% |
| 24 | 30ms | 17.29% | 15.75% |
| 12 | 40ms | 29.26% | 18.39% |
| 24 | 평균 10ms(4ms와 34ms) | 52.23% | 42.55% |
| 1 | 평균 20ms(8ms와 68ms) | 34.67% | 37.10% |
| 24 | 평균 20ms(8ms와 68ms) | 22.27% | 17.60% |
| 12 | 20ms(0.10.0 노트에 없던 조건) | 50.72% | 40.31% |

마지막 조건에서 0.9.1은 실행마다 약 16%에서 51%까지 달라집니다. 0.10.0을 잴 때는 평균에 가려 드러나지 않았습니다. 유효 비교를 가장 많이 얻는 것이 목적이면 고정 표집을 사용하세요. [0.10.0의 나머지 한계](release-0.10.0.md#알려진-한계)도 그대로입니다.

### 설치와 롤백

Maven과 Gradle에서 `io.github.youdozi:shadow-spring-boot-starter:0.10.1`을 사용합니다. Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.10.1`로 맞추세요. 0.9.1에서 바로 올린다면 [0.10.0 안내](release-0.10.0.md#한국어)의 이전할 때 확인할 것도 읽으세요. 롤백할 때는 0.10.0 대신 `0.9.1`로 두 라이브러리를 함께 되돌리고 LOCAL과 REMOTE를 다시 확인하세요. 0.9.1은 0.10.1이 FILE과 Redis에 저장한 기록을 읽을 수 있습니다. 단, 0.9.1이 거부하는 `@Shadow` 기본 작업 ID를 쓴 경우는 제외합니다.

부하 시험 수치와 태그 커밋의 CI 링크는 [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.1)에 기록합니다.

## English

This version fixes 0.10.0 skipping LOCAL candidates even with a free worker. The public API, setting keys, REMOTE wire formats, and FILE and Redis storage formats are the same as in 0.10.0. Upgrade if you use 0.10.0.

### The problem

0.10.0 did not run a candidate when its median run time plus an eighth exceeded the time left, even if no other candidate was waiting. Operations whose median is above about 88% of `shadow.timeout` got `TIMED_OUT` without any overload, and did not recover even though every candidate that ran succeeded. Original responses were not affected.

### How 0.10.1 behaves

- A candidate that did not wait runs. The one exception is an operation whose recent runs all exceeded the deadline, which is skipped while another candidate waits for a worker.
- A candidate that waited so long that its usual run time no longer fits is skipped when another candidate needs the worker. If recent runs met the deadline but none was fast enough for the time left, it is skipped even when no other candidate waits.
- An operation that is always skipped still runs once per `shadow.timeout`, and recovers when a run finishes in time.
- As in 0.10.0, a skipped candidate counts as `TIMED_OUT` and its report has `candidateStarted` set to false. Candidates may run less often when they queue up, so do not rely on the number of runs.
- REMOTE and operations behind a circuit breaker are unaffected.

### Measurements

These are valid-comparison rates of the published 0.9.1 and 0.10.0 and of 0.10.1 on GitHub's Linux runners. The 0.10.1 build used the same library source apart from the version number ([51440682657](https://github.com/youdozi/spring-shadow/actions/runs/51440682657)). All runs use LOCAL, two workers and a queue of 32, and candidates wait for a set time without using CPU.

With a 250 ms deadline, each value is the mean of five 40-second runs.

| Conditions | Fixed 0.9.1 → 0.10.0 → 0.10.1 | Adaptive 0.9.1 → 0.10.0 → 0.10.1 |
| --- | --- | --- |
| 225 ms candidate, one every 200 ms | 99.9% → 50.4% → 99.9% | 99.3% → 20.1% → 99.3% |
| 230 ms candidate, one every 200 ms | 99.9% → 50.5% → 99.9% | 98.4% → 18.0% → 99.6% |
| 230 ms candidate, two at once every second | 99.8% → 51.0% → 99.8% | 16.2% → 24.8% → 25.0% |
| 200 ms candidate, one every 200 ms | 100% → 100% → 100% | 100% → 100% → 100% |
| 230 ms candidate, one every 333 ms | 99.8% → 99.8% → 99.8% | 99.0% → 99.7% → 99.0% |
| 300 ms for 60% and 10 ms for 40%, one every 200 ms | 37.3% → 30.3% → 37.3% | 5.9% → 4.3% → 5.4% |
| Overload: 230 ms candidate, one every 100 ms | 0.5% → 33.5% → 65.8% | 24.5% → 10.8% → 29.2% |
| Overload: 100 ms candidate, one every 45 ms | 3.1% → 90.2% → 90.2% | 83.8% → 85.9% → 85.5% |

Four conditions where only some candidates exceed or nearly fill the deadline were run 20 more times each ([51442795536](https://github.com/youdozi/spring-shadow/actions/runs/51442795536)). Both samplers were at most 0.6 percentage points below 0.9.1.

### Known limits

With a deadline as short as 100 ms and bursts beyond capacity, adaptive sampling still completes fewer valid comparisons than 0.9.1. This version does not change how the adaptive rate is set. We measured the eight conditions that were worse in 0.10.0 again, and seven are still lower. Each value is the mean of three 30-second runs at 120 calls per second.

| Burst | Candidate | Adaptive 0.9.1 | Adaptive 0.10.1 |
| --- | --- | --- | --- |
| 24 | 10 ms | 59.11% | 57.01% |
| 24 | 20 ms | 25.53% | 22.22% |
| 12 | 30 ms | 39.41% | 28.49% |
| 24 | 30 ms | 17.29% | 15.75% |
| 12 | 40 ms | 29.26% | 18.39% |
| 24 | 10 ms average (4 and 34 ms) | 52.23% | 42.55% |
| 1 | 20 ms average (8 and 68 ms) | 34.67% | 37.10% |
| 24 | 20 ms average (8 and 68 ms) | 22.27% | 17.60% |
| 12 | 20 ms (not in the 0.10.0 notes) | 50.72% | 40.31% |

In the last condition 0.9.1 varies from about 16% to 51% between runs, which the averages hid when 0.10.0 was measured. Use fixed sampling to get the most valid comparisons. The [other limits of 0.10.0](release-0.10.0.md#known-limits) still apply.

### Install and roll back

Use `io.github.youdozi:shadow-spring-boot-starter:0.10.1` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.10.1`. If you upgrade straight from 0.9.1, also read what to check in the [0.10.0 notes](release-0.10.0.md#english). To roll back, return both libraries to `0.9.1` rather than 0.10.0 and recheck LOCAL and REMOTE. 0.9.1 can read FILE and Redis history written by 0.10.1, except for default `@Shadow` operation IDs, which 0.9.1 rejects.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.1).
