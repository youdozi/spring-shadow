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

### Install and roll back

Use `io.github.youdozi:shadow-spring-boot-starter:0.10.1` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.10.1`. If you upgrade straight from 0.9.1, also read what to check in the [0.10.0 notes](release-0.10.0.md#english). To roll back, return both libraries to `0.9.1` rather than 0.10.0 and recheck LOCAL and REMOTE. 0.9.1 can read FILE and Redis history written by 0.10.1, except for default `@Shadow` operation IDs, which 0.9.1 rejects.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.1).
