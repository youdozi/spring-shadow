# Spring Shadow 0.10.2

## 한국어

제시간에 끝날 LOCAL 후보를 0.10.1이 건너뛰던 문제와, JDK 17·21의 REMOTE 응답이 Linux에서 늦어지던 문제를 고친 버전입니다. 공개 API, 설정 키, REMOTE 전송 형식, FILE·Redis 저장 형식은 0.10.1과 같습니다. 0.10.0이나 0.10.1을 쓰거나 REMOTE를 쓰고 있다면 올리세요.

### 고친 문제: 건너뛰던 LOCAL 후보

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

### 측정 결과

GitHub의 Linux 러너에서 공개된 0.9.1, 0.10.1과 0.10.2 후보를 같은 부하로 비교한 고정 표집의 유효 비교율입니다([51492527048](https://github.com/youdozi/spring-shadow/actions/runs/51492527048)). 큐는 32이고 후보는 정한 시간만큼 `Thread.sleep`으로 기다립니다. 40초 실행 8회의 평균입니다.

| 기한, 워커 | 후보 | 0.9.1 → 0.10.1 → 0.10.2 |
| --- | --- | --- |
| 250ms, 2 | 120ms 4건을 500ms마다 | 100% → 91.1% → 100% |
| 250ms, 4 | 120ms 8건을 500ms마다 | 100% → 75.6% → 100% |
| 250ms, 2 | 120ms 3건과 항상 기한을 넘기는 1건을 700ms마다 | 100% → 90.4% → 99.9% |
| 250ms, 2 | 120ms 3건과 10ms 1건을 700ms마다 | 100% → 89.4% → 100% |
| 100ms, 4 | 47ms 9건을 139ms마다 (8건까지만 가능) | 88.9% → 64.5% → 88.9% |
| 250ms, 4 | 120ms 10건을 309ms마다 (8건까지만 가능) | 80.0% → 56.8% → 80.0% |
| 250ms, 2 | 과부하: 230ms를 100ms마다 1건 | 0.5% → 66.8% → 66.8% |
| 250ms, 2 | 과부하: 100ms를 45ms마다 1건 | 3.4% → 90.2% → 90.2% |
| 250ms, 2 | 과부하: 50~150ms를 40ms마다 1건 | 36.7% → 70.7% → 72.4% |
| 100ms, 8 | 과부하: 70ms(56%)와 45ms(44%) 4건을 24ms마다 | 44.4% → 77.7% → **73.6%** |

모든 후보가 제시간에 끝날 수 있는 고정 표집 344개 결과에서 0.10.2는 0.9.1보다 최대 0.21%포인트 낮았습니다. 0.10.1은 17개에서 1%포인트 넘게, 최대 30.78%포인트 낮았습니다. 이 실행은 작업 20개 중 grid 4와 mixed 0이 준비 단계에서 실패해 "실패"로 표시됩니다. 344개 결과는 나머지 18개 작업에서 나왔습니다. 재현 명령은 [측정 안내](../scripts/measure-skipped-candidates.md)에 있습니다.

### 알려진 한계

- **0.10.1보다 낮은 과부하 조건이 있습니다.** 실행 시간이 두 가지로 섞인 표의 마지막 조건은 4.1%포인트 낮습니다. 0.9.1보다는 높습니다.
- **고정 표집에서도 0.9.1보다 낮을 수 있습니다.** 실행 시간 편차가 크고 버스트가 처리량을 넘을 때입니다. 아래 여섯 조건 중 다섯에서 약 3~9%포인트 낮았습니다. 공개된 JAR을 Linux에서 워커 8, 큐 32로 80초씩 시드 1~12로 실행한 평균입니다([51581368423](https://github.com/youdozi/spring-shadow/actions/runs/51581368423), 다섯째 조건은 [51583676327](https://github.com/youdozi/spring-shadow/actions/runs/51583676327)). 실행 시간 분포는 이 측정을 위해 정한 것이며, 비율을 적지 않은 값은 모두 같은 확률로 나옵니다.

  | 기한 | 후보 실행 시간 | 버스트 | 0.9.1 → 0.10.1 → 0.10.2 |
  | --- | --- | --- | --- |
  | 500ms | 40~500ms | 22건을 1645ms마다 | 54.5% → 48.3% → 48.3% |
  | 500ms | 101, 145, 180, 214, 250, 291, 340, 405, 503, 724ms | 22건을 1645ms마다 | 43.6% → 41.0% → 40.9% |
  | 500ms | 80~500ms | 14건을 1066ms마다 | 76.1% → 70.0% → 67.2% |
  | 500ms | 108, 156, 193, 230, 269, 313, 365, 435, 540, 778ms | 14건을 1066ms마다 | 63.3% → 60.5% → 58.9% |
  | 250ms | 118, 122, 126, 130, 134ms가 16%씩, 189ms가 20% | 25건을 858ms마다 | 40.4% → 35.8% → 36.7% |
  | 250ms | 126ms가 80%, 189ms가 20% | 25건을 858ms마다 | 32.0% → 32.0% → 32.0% |

- **워커가 감당하지 못하는 부하에서는 모든 후보를 끝낼 수 없습니다.** 어떤 후보를 살릴지는 최근 실행 시간으로 추정하므로 최선의 선택이 아닐 수 있습니다.
- 기다리는 후보는 앞에서부터 32개까지만 살펴봅니다.
- **0.9.1에서 올리면 과부하 뒤 원본 호출 p95가 약 2µs 늘 수 있습니다.** 확정된 증가는 아닙니다. [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2)의 검증 결과를 확인하세요.

**짧은 기한의 적응형 표집:** 적응형 비율 조절은 바꾸지 않았습니다. 버스트가 처리량을 넘으면 적응형의 유효 비교율은 여전히 0.9.1보다 낮습니다. 0.10.1과 비교한 버스트 조건에서는 뚜렷하게 나빠진 것이 없었습니다. 기한 100ms, 워커 2, 초당 120건, 30초 실행 12회의 평균입니다([51494862471](https://github.com/youdozi/spring-shadow/actions/runs/51494862471)).

| 버스트 | 후보 | 적응형 0.9.1 | 적응형 0.10.2 |
| --- | --- | --- | --- |
| 24 | 10ms | 61.88% | 58.40% |
| 24 | 20ms | 27.91% | 23.39% |
| 12 | 30ms | 36.42% | 27.58% |
| 24 | 30ms | 17.08% | 15.59% |
| 12 | 40ms | 21.82% | 18.01% |
| 24 | 평균 10ms(4ms와 34ms) | 51.16% | 40.82% |
| 24 | 평균 20ms(8ms와 68ms) | 24.07% | 17.16% |

버스트와 함께 들어오는 짧은 업무도 적응형에서는 0.9.1보다 덜 비교될 수 있습니다. 기한 250ms에서 120ms 후보 3건과 10ms 업무 1건이 750ms마다 들어오면 10ms 업무의 유효 비교율은 21.6%에서 7.2%로 낮아집니다. 0.10.1은 8.8%입니다. 유효 비교를 가장 많이 얻는 것이 목적이면 고정 표집을 사용하세요.

### 고친 문제: 늦어지던 REMOTE 응답

JDK 17과 21의 `HttpServer`는 응답 헤더와 본문을 따로 보냅니다. Linux에서는 본문이 SOURCE의 확인 응답(ACK)을 기다리느라 약 40ms 늦어졌습니다([JDK-6968351](https://bugs.openjdk.org/browse/JDK-6968351), JDK 23에서 수정). 그동안 SOURCE 워커가 붙잡혀 워커 2개로는 초당 약 50건까지만 비교할 수 있었고, 그보다 많으면 `TIMED_OUT`이 늘었습니다. 처음 공개된 0.1.0부터 있던 문제이며 원본 응답은 바뀌지 않았습니다.

TARGET은 이제 시작할 때 시스템 속성 `sun.net.httpserver.nodelay`를 `true`로 설정하고 로그를 한 줄 남깁니다. **TARGET을 0.10.2로 올려야 나아집니다.** SOURCE만 올리면 비교는 되지만 지연은 그대로입니다.

워커 2, 기한 250ms, 덧셈만 하는 후보를 초당 100건씩 12초 보냈을 때의 유효 비교율입니다. SOURCE와 TARGET은 같은 Linux 러너의 다른 JVM입니다([51500961940](https://github.com/youdozi/spring-shadow/actions/runs/51500961940)).

| TARGET | SOURCE | JDK 17 | JDK 21 | JDK 25 |
| --- | --- | --- | --- | --- |
| 0.10.1 | 0.10.1 | 50.8% | 50.8% | 100% |
| 0.10.2 (3회) | 0.10.2 | 100% | 100% | 100% |
| 0.10.2 | 0.9.1 또는 0.10.1 | 100% | 100% | 100% |
| 0.9.1 또는 0.10.1 | 0.10.2 | 50.8~50.9% | 50.8% | 100% |

- **같은 JVM의 다른 JDK `HttpServer`에도 적용됩니다.** 원하지 않으면 JVM을 `-Dsun.net.httpserver.nodelay=false`로 시작하세요. 직접 지정한 값은 바꾸지 않습니다. TARGET이 아닌 앱과 JDK 23 이상에서는 설정하지 않습니다.
- **앱의 다른 코드가 TARGET보다 먼저 `HttpServer`를 만들면 효과가 없습니다.** JDK가 값을 한 번만 읽기 때문이며 Shadow는 이를 알아낼 수 없습니다. JVM을 `-Dsun.net.httpserver.nodelay=true`로 시작하세요.
- **0.10.2로 올릴 수 없다면** TARGET JVM을 `-Dsun.net.httpserver.nodelay=true`로 시작하세요. 0.10.1에서 이 옵션을 주면 JDK 17과 21 모두 100%였습니다([51495115172](https://github.com/youdozi/spring-shadow/actions/runs/51495115172)). TARGET을 JDK 23 이상으로 실행해도 됩니다. 측정한 것은 JDK 25입니다.

### 설치와 롤백

Maven과 Gradle에서 `io.github.youdozi:shadow-spring-boot-starter:0.10.2`를 사용합니다. Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.10.2`로 맞추세요. 0.9.1에서 바로 올린다면 [0.10.0 안내](release-0.10.0.md#한국어)의 이전할 때 확인할 것도 읽으세요. 롤백할 때는 0.10.0이나 0.10.1 대신 `0.9.1`로 두 라이브러리를 함께 되돌리고 LOCAL과 REMOTE를 다시 확인하세요. 0.9.1은 0.10.2가 FILE과 Redis에 저장한 기록을 읽을 수 있습니다. 단, 0.9.1이 거부하는 `@Shadow` 기본 작업 ID를 쓴 경우는 제외합니다.

부하 시험 수치와 태그 커밋의 CI 링크는 [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2)에 기록합니다.

## English

This version fixes 0.10.1 skipping LOCAL candidates that would finish in time, and slow REMOTE responses on Linux with JDK 17 and 21. The public API, setting keys, REMOTE wire formats, and FILE and Redis storage formats are the same as in 0.10.1. Upgrade if you use 0.10.0, 0.10.1 or REMOTE.

### Fixed: skipped LOCAL candidates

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

### Measurements

Share of valid comparisons with fixed sampling on GitHub Linux runners, for published 0.9.1, published 0.10.1 and the 0.10.2 candidate under the same load ([51492527048](https://github.com/youdozi/spring-shadow/actions/runs/51492527048)). The queue holds 32 and candidates wait in `Thread.sleep`. Means of eight 40-second runs.

| Deadline, workers | Candidates | 0.9.1 → 0.10.1 → 0.10.2 |
| --- | --- | --- |
| 250 ms, 2 | four of 120 ms every 500 ms | 100% → 91.1% → 100% |
| 250 ms, 4 | eight of 120 ms every 500 ms | 100% → 75.6% → 100% |
| 250 ms, 2 | three of 120 ms and one that never finishes in time, every 700 ms | 100% → 90.4% → 99.9% |
| 250 ms, 2 | three of 120 ms and one of 10 ms, every 700 ms | 100% → 89.4% → 100% |
| 100 ms, 4 | nine of 47 ms every 139 ms (only eight fit) | 88.9% → 64.5% → 88.9% |
| 250 ms, 4 | ten of 120 ms every 309 ms (only eight fit) | 80.0% → 56.8% → 80.0% |
| 250 ms, 2 | overload: 230 ms, one every 100 ms | 0.5% → 66.8% → 66.8% |
| 250 ms, 2 | overload: 100 ms, one every 45 ms | 3.4% → 90.2% → 90.2% |
| 250 ms, 2 | overload: 50 to 150 ms, one every 40 ms | 36.7% → 70.7% → 72.4% |
| 100 ms, 8 | overload: 70 ms (56%) and 45 ms (44%), four every 24 ms | 44.4% → 77.7% → **73.6%** |

Across the 344 fixed-sampling results where every candidate can finish in time, 0.10.2 is at most 0.21 points below 0.9.1. 0.10.1 was more than 1 point below in 17 of them, and up to 30.78. GitHub marks this run as failed because 2 of its 20 jobs, grid 4 and mixed 0, failed during setup. The 344 results come from the other 18 jobs. The [measurement guide](../scripts/measure-skipped-candidates.md) has the commands.

### Known limits

- **Some overload conditions complete fewer comparisons than in 0.10.1.** The last row, which mixes two run times, is 4.1 points lower. It is still above 0.9.1.
- **Fixed sampling can also complete fewer comparisons than 0.9.1.** This happens when run times vary widely and bursts exceed capacity. Five of the six conditions below were about 3 to 9 points lower. Means of 80-second runs with seeds 1 to 12, using the published JARs on Linux with eight workers and a queue of 32 ([51581368423](https://github.com/youdozi/spring-shadow/actions/runs/51581368423), fifth condition [51583676327](https://github.com/youdozi/spring-shadow/actions/runs/51583676327)). We chose these run times for this measurement. Values without a percentage are equally likely.

  | Deadline | Candidate run time | Burst | 0.9.1 → 0.10.1 → 0.10.2 |
  | --- | --- | --- | --- |
  | 500 ms | 40 to 500 ms | 22 every 1645 ms | 54.5% → 48.3% → 48.3% |
  | 500 ms | 101, 145, 180, 214, 250, 291, 340, 405, 503 or 724 ms | 22 every 1645 ms | 43.6% → 41.0% → 40.9% |
  | 500 ms | 80 to 500 ms | 14 every 1066 ms | 76.1% → 70.0% → 67.2% |
  | 500 ms | 108, 156, 193, 230, 269, 313, 365, 435, 540 or 778 ms | 14 every 1066 ms | 63.3% → 60.5% → 58.9% |
  | 250 ms | 118, 122, 126, 130 or 134 ms (16% each), 189 ms (20%) | 25 every 858 ms | 40.4% → 35.8% → 36.7% |
  | 250 ms | 126 ms (80%), 189 ms (20%) | 25 every 858 ms | 32.0% → 32.0% → 32.0% |

- **Load beyond what the workers can handle cannot complete every candidate.** Which ones to save is estimated from recent run times, so the choice may not be the best one.
- Only the first 32 waiting candidates are considered.
- **If you upgrade from 0.9.1, the p95 of original calls after an overload may rise by about 2 µs.** The increase is not confirmed. See Verification in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2).

**Adaptive sampling with short deadlines:** the adaptive rate control is unchanged. When bursts exceed capacity, adaptive sampling still completes fewer valid comparisons than 0.9.1. None of the burst conditions compared with 0.10.1 got clearly worse. 100 ms deadline, two workers, 120 calls per second, means of twelve 30-second runs ([51494862471](https://github.com/youdozi/spring-shadow/actions/runs/51494862471)).

| Burst | Candidate | Adaptive 0.9.1 | Adaptive 0.10.2 |
| --- | --- | --- | --- |
| 24 | 10 ms | 61.88% | 58.40% |
| 24 | 20 ms | 27.91% | 23.39% |
| 12 | 30 ms | 36.42% | 27.58% |
| 24 | 30 ms | 17.08% | 15.59% |
| 12 | 40 ms | 21.82% | 18.01% |
| 24 | 10 ms on average (4 ms and 34 ms) | 51.16% | 40.82% |
| 24 | 20 ms on average (8 ms and 68 ms) | 24.07% | 17.16% |

A short operation that arrives with a burst can also complete fewer comparisons than in 0.9.1 with adaptive sampling. With a 250 ms deadline, three 120 ms candidates and one 10 ms operation every 750 ms, the 10 ms operation drops from 21.6% to 7.2%. 0.10.1 completes 8.8%. Use fixed sampling to get as many valid comparisons as possible.

### Fixed: slow REMOTE responses

The `HttpServer` of JDK 17 and 21 sends the headers and body of a response separately. On Linux the body waited about 40 ms for SOURCE to acknowledge the headers ([JDK-6968351](https://bugs.openjdk.org/browse/JDK-6968351), fixed in JDK 23). This held the SOURCE worker, so two workers could compare only about 50 calls per second, and more calls ended as `TIMED_OUT`. Releases since the first one, 0.1.0, have this problem. Original responses were not affected.

TARGET now sets the system property `sun.net.httpserver.nodelay` to `true` when it starts and logs one line. **Upgrade TARGET to 0.10.2 to get the improvement.** If you upgrade only SOURCE, comparisons still work but the delay stays.

Share of valid comparisons with two workers, a 250 ms deadline and a candidate that only adds one, at 100 calls per second for 12 seconds. SOURCE and TARGET ran in separate JVMs on the same Linux runner ([51500961940](https://github.com/youdozi/spring-shadow/actions/runs/51500961940)).

| TARGET | SOURCE | JDK 17 | JDK 21 | JDK 25 |
| --- | --- | --- | --- | --- |
| 0.10.1 | 0.10.1 | 50.8% | 50.8% | 100% |
| 0.10.2 (three runs) | 0.10.2 | 100% | 100% | 100% |
| 0.10.2 | 0.9.1 or 0.10.1 | 100% | 100% | 100% |
| 0.9.1 or 0.10.1 | 0.10.2 | 50.8–50.9% | 50.8% | 100% |

- **The property also applies to other JDK `HttpServer`s in the same JVM.** Start the JVM with `-Dsun.net.httpserver.nodelay=false` if you do not want it. A value you set yourself is never changed. Apps without a TARGET, and JDK 23 or later, are left alone.
- **It has no effect if other code in the app creates an `HttpServer` before TARGET does.** The JDK reads the property only once, and Shadow cannot detect this. Start the JVM with `-Dsun.net.httpserver.nodelay=true`.
- **If you cannot upgrade to 0.10.2,** start the TARGET JVM with `-Dsun.net.httpserver.nodelay=true`. With this option 0.10.1 completed 100% on JDK 17 and 21 ([51495115172](https://github.com/youdozi/spring-shadow/actions/runs/51495115172)). Running TARGET on JDK 23 or later also helps. JDK 25 is the one measured.

### Install and roll back

Use `io.github.youdozi:shadow-spring-boot-starter:0.10.2` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.10.2`. If you upgrade straight from 0.9.1, also read what to check in the [0.10.0 notes](release-0.10.0.md#english). To roll back, return both libraries to `0.9.1` rather than 0.10.0 or 0.10.1 and recheck LOCAL and REMOTE. 0.9.1 can read FILE and Redis history written by 0.10.2, except for default `@Shadow` operation IDs, which 0.9.1 rejects.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.2).
