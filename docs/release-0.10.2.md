# Spring Shadow 0.10.2

## 한국어

제시간에 끝날 LOCAL 후보를 0.10.1이 건너뛰던 문제를 고친 버전입니다. 공개 API, 설정 키, REMOTE 전송 형식, FILE·Redis 저장 형식은 0.10.1과 같습니다. 0.10.0이나 0.10.1을 쓰고 있다면 올리세요.

### 고친 문제

- **1/8 여유:** 0.10.1은 평소 실행 시간에 최대 1/8을 더해 남은 기한과 비교했습니다. 그래서 후보가 한꺼번에 들어오면, 앞 후보를 기다린 뒤에도 제시간에 끝날 후보를 건너뛰었습니다.
- **양보할 필요가 없는 상대:** 어차피 기한을 넘길 후보나 곧 다른 워커가 맡을 후보가 기다려도 자리를 내줬습니다.

건너뛴 후보는 `TIMED_OUT`으로 집계됐고 원본 응답은 바뀌지 않았습니다.

### 0.10.2의 동작

건너뛰기는 다른 후보를 살릴 때만 이득입니다. 워커를 받은 후보가 기다린 적이 있으면, 그 업무의 최근 실행 31개 중 기한을 지킨 것을 기준으로 남은 시간 안에도 끝났을 비율을 봅니다.

| 남은 시간 안에 끝났을 비율 | 동작 |
| --- | --- |
| 3/4 이상 | 실행합니다. |
| 1/4 이상 3/4 미만 | 이 후보를 실행하면 기다리는 다른 후보가 기한을 놓칠 때 건너뜁니다. |
| 1/4 미만 | 아직 끝날 수 있는 다른 후보에 워커가 필요할 때 건너뜁니다. |
| 없음 | 건너뜁니다. |

- 최근 실행이 모두 기한을 넘긴 업무는 끝날 수 있는 다른 후보에 자리를 내주고, 그런 후보가 없으면 실행합니다.
- 계속 건너뛰는 업무도 `shadow.timeout`마다 한 번은 실행합니다. 실행이 끝나 기한 안에 들어오면 회복합니다.
- 건너뛴 후보는 `TIMED_OUT`으로 집계하고 리포트의 `candidateStarted`는 false입니다. 실행 횟수에 기대지 마세요.
- 차단기를 둔 업무와 REMOTE에는 적용하지 않습니다.

### 설치와 롤백

Maven과 Gradle에서 `io.github.youdozi:shadow-spring-boot-starter:0.10.2`를 사용합니다. Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.10.2`로 맞추세요. 0.9.1에서 바로 올린다면 [0.10.0 안내](release-0.10.0.md#한국어)의 이전할 때 확인할 것도 읽으세요. 롤백할 때는 0.10.0이나 0.10.1 대신 `0.9.1`로 두 라이브러리를 함께 되돌리고 LOCAL과 REMOTE를 다시 확인하세요. 0.9.1은 0.10.2가 FILE과 Redis에 저장한 기록을 읽을 수 있습니다. 단, 0.9.1이 거부하는 `@Shadow` 기본 작업 ID를 쓴 경우는 제외합니다.

부하 시험 수치와 태그 커밋의 CI 링크는 [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2)에 기록합니다.

## English

This version fixes 0.10.1 skipping LOCAL candidates that would finish in time. The public API, setting keys, REMOTE wire formats, and FILE and Redis storage formats are the same as in 0.10.1. Upgrade if you use 0.10.0 or 0.10.1.

### The problem

- **The margin:** 0.10.1 added up to an eighth to the usual run time before comparing it with the time left. When candidates arrived together, it skipped some that would still have finished after waiting for an earlier one.
- **Yielding for nothing:** a candidate also gave way to one that would miss its deadline anyway, or that another worker was about to take.

Skipped candidates counted as `TIMED_OUT`. Original responses were not affected.

### How 0.10.2 behaves

Skipping only helps when it saves another candidate. When a candidate that waited gets a worker, Shadow looks at the operation's last 31 runs. Of those that met the timeout, it checks how many would also have finished in the time left.

| Runs that would have finished in the time left | Behavior |
| --- | --- |
| Three quarters or more | The candidate runs. |
| A quarter to three quarters | It is skipped when running it would make a waiting candidate miss its deadline. |
| Fewer than a quarter | It is skipped when another candidate that can still finish needs the worker. |
| None | It is skipped. |

- An operation whose recent runs all exceeded the timeout gives way to a candidate that can finish, and runs when there is none.
- An operation that is always skipped still runs once per `shadow.timeout`, and recovers when a run finishes in time.
- A skipped candidate counts as `TIMED_OUT` and its report has `candidateStarted` set to false. Do not rely on the number of runs.
- REMOTE and operations behind a circuit breaker are unaffected.

### Install and roll back

Use `io.github.youdozi:shadow-spring-boot-starter:0.10.2` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.10.2`. If you upgrade straight from 0.9.1, also read what to check in the [0.10.0 notes](release-0.10.0.md#english). To roll back, return both libraries to `0.9.1` rather than 0.10.0 or 0.10.1 and recheck LOCAL and REMOTE. 0.9.1 can read FILE and Redis history written by 0.10.2, except for default `@Shadow` operation IDs, which 0.9.1 rejects.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2).
