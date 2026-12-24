# Spring Shadow 0.10.0

## 한국어

> **알려진 한계: 과부하가 아니어도 후보를 건너뛸 수 있습니다.** LOCAL 후보의 실행 시간 중앙값에 1/8을 더한 값이 `shadow.timeout`보다 길면, 기다리는 다른 후보가 없고 워커가 비어 있어도 후보를 건너뜁니다. 끝낼 수 있던 비교가 `TIMED_OUT`이 되고, 후보가 계속 성공해도 회복하지 않습니다. 원본 응답은 바뀌지 않습니다. 차단기를 둔 업무와 REMOTE는 해당하지 않습니다.
>
> | 기한 250ms, 유효 비교율 | 고정 0.9.1 → 0.10.0 | 적응형 0.9.1 → 0.10.0 |
> | --- | --- | --- |
> | 후보 225ms, 200ms마다 1건 | 100% → 50.5% | 98.8% → 20.5% |
> | 후보 230ms, 200ms마다 1건 | 99.8% → 50.3% | 99.8% → 19.3% |
> | 후보 230ms, 1초마다 2건 동시 | 100% → 51.3% | 13.1% → 22.5% |
> | 후보 200ms를 200ms마다 1건, 230ms를 333ms마다 1건 | 100% → 100% | 100% → 100% |
>
> 공개 JAR로 Core만 실행했습니다. macOS(Apple M2), JDK 17, 워커 2개, 큐 32, 40초씩 2회 평균이며 후보는 `Thread.sleep`으로 기다립니다.
>
> **우회:** `shadow.timeout`을 후보 실행 시간 중앙값의 1.3배 이상으로 늘리세요. 230ms 후보는 300ms에서 고정과 적응형 모두 100%로 돌아왔습니다(200ms마다 1건). 1.125배를 겨우 넘긴 260ms에서는 회복하지 않았습니다. 기한을 늘리면 느린 후보가 워커를 더 오래 차지할 수 있습니다. 기한을 늘릴 수 없으면 `0.9.1`을 사용하세요.
>
> [0.10.1](release-0.10.1.md#한국어)과 [0.10.2](release-0.10.2.md#한국어)에서 고쳤습니다. 0.10.0 대신 0.10.2를 사용하세요.

0.9.1의 공개 API, 설정 키, REMOTE 전송 형식, FILE·Redis 저장 형식을 유지합니다. 코드는 고치지 않아도 되지만 아래 동작이 바뀌었습니다.

### 이전할 때 확인할 것

- **후보를 덜 실행할 수 있습니다.** LOCAL은 업무의 최근 실행 시간(중앙값에 1/8을 더한 값)이 남은 기한보다 길면 후보를 실행하지 않습니다. 과부하가 아니거나 워커가 비어 있어도 마찬가지입니다. 이 후보도 `TIMED_OUT`으로 집계하며 리포트의 `candidateStarted`는 false입니다. 후보 실행 횟수나 `TIMED_OUT`의 의미에 기대는 테스트와 경보를 확인하세요. 차단기를 둔 업무와 REMOTE에는 적용하지 않습니다.
- **비율 없이 켠 적응형 표집이 피드백 방식으로 바뀝니다.** 0.9.1까지는 `shadow.adaptive-sampling.enabled=true`만 지정하면 큐가 거의 찼을 때만 후보를 생략했습니다. 이제 `min-rate` 0.01, `max-rate` 1.0, `target-error-rate` 0.01로 비율을 조절합니다. Core 생성자를 직접 쓰는 코드의 동작은 그대로입니다.
- **적응형 표집이 짧은 버스트에서 비율을 유지합니다.** 처리량을 넘는 일부 버스트에서는 유효 비교율이 0.9.1보다 낮습니다. 아래 [알려진 한계](#알려진-한계)를 확인하세요.
- **HTML·JSON 리포트의 기본 버전 이름이 `미지정`에서 `unspecified`로 바뀝니다.** `shadow.html-report.baseline-version`과 `candidate-version`을 지정하거나 이 글자를 찾는 스크립트를 고치세요.
- **`Shadow` 빈 교체는 사용 중단 예고 대상입니다.** 계속 동작하지만 시작할 때 경고를 남깁니다. 직접 만든 엔진에는 메트릭, HTML 리포트, LOCAL 계약, 차단기가 연결되지 않습니다. `shadow.*` 설정과 `ValueComparator`, `ReportCollector` 빈을 사용하세요.
- **배선용 타입 40개와 일부 멤버에 `@Internal`을 표시했습니다.** 옮기거나 없앤 것은 없습니다. 이 타입을 직접 사용한다면 `Shadow.compare`, `RemoteSource`, `ExternalHttp`, `ReadinessWindows`로 바꾸세요.

### 더해진 것

- 준비도 시간창에서 `@Shadow`의 기본 작업 ID(`com.shop.Pricing#quote`)를 쓸 수 있습니다. 0.9.1은 이 ID를 거부하므로 되돌릴 가능성이 있으면 `operation`을 직접 지정하세요.
- JSON 리포트에 `hold_reason_codes`와 `insufficient_reason_codes`가 추가됩니다. 바뀔 수 있는 문장 대신 코드를 읽으세요.
- 편집기에서 `shadow.*` 설정의 이름, 기본값, 설명을 볼 수 있습니다. 잘못된 설정의 오류에는 키와 값이 표시됩니다. 철자가 틀린 키는 앱의 키와 구분할 수 없어 지금도 경고하지 않습니다.
- [1.0.0 호환성 정책 초안](compatibility-1.0-draft.md)과 [파일럿 순서](guide.ko.md#실제-서비스에-시범-적용하기)를 공개합니다. 초안은 아직 적용되지 않습니다.

### 설치와 롤백

Maven과 Gradle에서 `io.github.youdozi:shadow-spring-boot-starter:0.10.0`을 사용합니다. Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.10.0`으로 맞추세요. 롤백할 때는 두 라이브러리를 `0.9.1`로 함께 되돌리고 LOCAL과 REMOTE를 다시 확인합니다. 0.10.0이 FILE과 Redis에 저장한 기록은 0.9.1에서도 읽을 수 있습니다. 단, 0.9.1이 거부하는 새 작업 ID를 쓴 경우는 제외합니다.

### 알려진 한계

같은 Linux 러너에서 0.9.1과 비교한 유효 비교율입니다. 초당 120건, 워커 2개, 큐 32, LOCAL이며 후보는 CPU를 쓰지 않고 정한 시간만큼 기다립니다. 30초 실행 3회의 평균이고, 0.10.0과 같은 라이브러리 소스로 만든 시험 커밋에서 실행했습니다([51341673783](https://github.com/youdozi/spring-shadow/actions/runs/51341673783)). 적응형에서 1%포인트 넘게 나빠진 8개 조건을 모두 적었습니다.

| 표집 | 조건 | 0.9.1 | 0.10.0 |
| --- | --- | --- | --- |
| 고정 | 기한 250ms, 고른 유입, 후보 20ms(과부하) | 3.78% | 83.68% |
| 고정 | 기한 250ms, 30건 버스트, 후보 10ms | 100% | 100% |
| 적응형 | 기한 250ms, 24건 버스트, 후보 10ms | 74.21% | 100% |
| 적응형 | 기한 250ms, 24건 버스트, 후보 평균 10ms(4ms와 34ms를 섞음) | 75.42% | 88.71% |
| 적응형 | 기한 100ms, 24건 버스트, 후보 10ms | 61.44% | 57.17% |
| 적응형 | 기한 100ms, 24건 버스트, 후보 20ms | 27.49% | 22.30% |
| 적응형 | 기한 100ms, 12건 버스트, 후보 30ms | 33.40% | 27.01% |
| 적응형 | 기한 100ms, 24건 버스트, 후보 30ms | 17.04% | 15.25% |
| 적응형 | 기한 100ms, 12건 버스트, 후보 40ms | 22.74% | 17.76% |
| 적응형 | 기한 100ms, 24건 버스트, 후보 평균 10ms(4ms와 34ms를 섞음) | 50.29% | 44.09% |
| 적응형 | 기한 100ms, 고른 유입, 후보 평균 20ms(8ms와 68ms를 섞음) | 37.68% | 36.30% |
| 적응형 | 기한 100ms, 24건 버스트, 후보 평균 20ms(8ms와 68ms를 섞음) | 21.99% | 18.25% |

- 고정 표집은 0.9.1보다 높거나 차이가 0.12%포인트 이내였습니다. 후보가 모두 기한을 넘기다가 정상으로 돌아오는 시험에서는 최대 0.82%포인트 낮았습니다.
- 기한이 짧고 버스트가 처리량을 넘으면 적응형이 고정 표집보다 유효 비교율이 낮습니다. 유효 비교를 가장 많이 얻는 것이 목적이면 고정 표집을 사용하세요. 적응형은 후보 실행량을 줄이는 데 씁니다.
- 후보 실행 시간이 들쭉날쭉하면 여유가 있어도 적응형 비율이 잠시 떨어질 수 있습니다.
- 후보가 모두 기한을 넘겨 적응형 비율이 최소까지 내려가면 후보가 정상으로 돌아와도 비율이 천천히 오릅니다. 0.9.1과 같습니다.
- 고정 표집이 과부하일 때 원본 호출 p95가 0.9.1보다 평균 약 1.2µs 늘었습니다. 6분씩 짝지은 12회에서 모두 더 높았습니다([실행 51301225895](https://github.com/youdozi/spring-shadow/actions/runs/51301225895)).
- 실제 서비스, CPU를 많이 쓰는 후보, REMOTE에서의 과부하는 이 비교에 포함하지 않았습니다.

부하 시험 수치와 태그 커밋의 CI 링크는 [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.0)에 기록합니다.

## English

> **Known limit: candidates can be skipped without overload.** When a LOCAL candidate's median run time plus an eighth is longer than `shadow.timeout`, the candidate is skipped even if nothing else is waiting and a worker is free. Comparisons that could have finished become `TIMED_OUT`, and this does not recover even while candidates keep succeeding. Original responses do not change. REMOTE and operations behind a circuit breaker are unaffected.
>
> | 250 ms deadline, valid comparisons | Fixed 0.9.1 → 0.10.0 | Adaptive 0.9.1 → 0.10.0 |
> | --- | --- | --- |
> | 225 ms candidate, one every 200 ms | 100% → 50.5% | 98.8% → 20.5% |
> | 230 ms candidate, one every 200 ms | 99.8% → 50.3% | 99.8% → 19.3% |
> | 230 ms candidate, two at once every second | 100% → 51.3% | 13.1% → 22.5% |
> | 200 ms candidate every 200 ms, 230 ms candidate every 333 ms | 100% → 100% | 100% → 100% |
>
> Measured with the public JARs and Core only on macOS (Apple M2) and JDK 17, with two workers and a queue of 32. Each value is the mean of two 40-second runs, and candidates wait with `Thread.sleep`.
>
> **Workaround:** set `shadow.timeout` to at least 1.3 times the candidate's median run time. A 230 ms candidate returned to 100% with both samplers at 300 ms (one every 200 ms). It did not recover at 260 ms, just above 1.125 times. A longer deadline can let slow candidates hold a worker longer. If you cannot raise it, use `0.9.1`.
>
> Fixed in [0.10.1](release-0.10.1.md#english) and [0.10.2](release-0.10.2.md#english). Use 0.10.2 instead of 0.10.0.

The public API, setting keys, REMOTE wire formats, and FILE and Redis storage formats of 0.9.1 are unchanged. You do not need to change code, but the following behavior differs.

### Check before upgrading

- **Candidates may run less often.** LOCAL does not run a candidate when the operation's recent run time (median plus an eighth) exceeds the time left, even without overload or with a free worker. It is also counted as `TIMED_OUT`, and its report has `candidateStarted` set to false. Review tests and alerts that depend on the number of candidate runs or on the meaning of `TIMED_OUT`. REMOTE and operations behind a circuit breaker are unaffected.
- **Adaptive sampling without rates now uses feedback.** Up to 0.9.1, setting only `shadow.adaptive-sampling.enabled=true` skipped candidates only when the queue was nearly full. It now adjusts the rate with `min-rate` 0.01, `max-rate` 1.0 and `target-error-rate` 0.01. Code that calls the Core constructors directly behaves as before.
- **Adaptive sampling keeps its rate through short bursts.** Some bursts beyond capacity complete fewer valid comparisons than in 0.9.1. See [known limits](#known-limits).
- **The default version label in HTML and JSON reports changes from `미지정` to `unspecified`.** Set `shadow.html-report.baseline-version` and `candidate-version`, or update scripts that look for the old text.
- **Replacing the `Shadow` bean is deprecated.** It still works but logs a warning at startup. Metrics, HTML reports, the LOCAL contract and circuit breakers are not connected to your own engine. Use `shadow.*` settings with `ValueComparator` and `ReportCollector` beans.
- **40 wiring types and some members are marked `@Internal`.** Nothing moved or was removed. If you use them directly, switch to `Shadow.compare`, `RemoteSource`, `ExternalHttp` or `ReadinessWindows`.

### Added

- Readiness windows accept the default `@Shadow` operation ID, such as `com.shop.Pricing#quote`. 0.9.1 rejects such IDs, so set `operation` explicitly if you may roll back.
- JSON reports include `hold_reason_codes` and `insufficient_reason_codes`. Read the codes instead of the sentences, whose wording may change.
- Editors show the names, defaults and descriptions of `shadow.*` settings. Errors for invalid settings name the key and value. A misspelled key still causes no warning, because it cannot be told apart from an application's own key.
- The [draft compatibility policy for 1.0.0](compatibility-1.0-draft.md) and [pilot steps](guide.en.md#pilot-in-a-real-service) are published. The draft is not in effect yet.

### Install and roll back

Use `io.github.youdozi:shadow-spring-boot-starter:0.10.0` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.10.0`. To roll back, return both libraries to `0.9.1` and recheck LOCAL and REMOTE. 0.9.1 can read FILE and Redis history written by 0.10.0, except for operation IDs that 0.9.1 rejects.

### Known limits

These are valid-comparison rates against 0.9.1 on the same Linux runner, at 120 calls per second with two workers, a queue of 32 and LOCAL. Candidates wait for a set time without using CPU. Each value is the mean of three 30-second runs on a test commit with the same library source as 0.10.0 ([51341673783](https://github.com/youdozi/spring-shadow/actions/runs/51341673783)). The table includes all eight conditions where adaptive sampling fell by more than 1 percentage point.

| Sampling | Conditions | 0.9.1 | 0.10.0 |
| --- | --- | --- | --- |
| Fixed | 250 ms deadline, even arrivals, 20 ms candidate (overload) | 3.78% | 83.68% |
| Fixed | 250 ms deadline, bursts of 30, 10 ms candidate | 100% | 100% |
| Adaptive | 250 ms deadline, bursts of 24, 10 ms candidate | 74.21% | 100% |
| Adaptive | 250 ms deadline, bursts of 24, 10 ms average (4 ms and 34 ms mixed) | 75.42% | 88.71% |
| Adaptive | 100 ms deadline, bursts of 24, 10 ms candidate | 61.44% | 57.17% |
| Adaptive | 100 ms deadline, bursts of 24, 20 ms candidate | 27.49% | 22.30% |
| Adaptive | 100 ms deadline, bursts of 12, 30 ms candidate | 33.40% | 27.01% |
| Adaptive | 100 ms deadline, bursts of 24, 30 ms candidate | 17.04% | 15.25% |
| Adaptive | 100 ms deadline, bursts of 12, 40 ms candidate | 22.74% | 17.76% |
| Adaptive | 100 ms deadline, bursts of 24, 10 ms average (4 ms and 34 ms mixed) | 50.29% | 44.09% |
| Adaptive | 100 ms deadline, even arrivals, 20 ms average (8 ms and 68 ms mixed) | 37.68% | 36.30% |
| Adaptive | 100 ms deadline, bursts of 24, 20 ms average (8 ms and 68 ms mixed) | 21.99% | 18.25% |

- Fixed sampling stayed within 0.12 percentage points of 0.9.1 or beat it. In the test where every candidate expires and then recovers, it was up to 0.82 points lower.
- With short deadlines and bursts beyond capacity, adaptive sampling completes fewer valid comparisons than fixed sampling. Use fixed sampling to get the most valid comparisons, and adaptive sampling to reduce candidate work.
- When candidate run times vary widely, the adaptive rate can dip for a moment even with capacity to spare.
- If every candidate expires and the adaptive rate falls to its minimum, the rate rises slowly after candidates recover, as in 0.9.1.
- Under overload with fixed sampling, the original call's p95 was about 1.2 µs higher than in 0.9.1 on average, and higher in all 12 paired six-minute runs ([run 51301225895](https://github.com/youdozi/spring-shadow/actions/runs/51301225895)).
- Real services, CPU-heavy candidates and REMOTE overload were not part of this comparison.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.10.0).
