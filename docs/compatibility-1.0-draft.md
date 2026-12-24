# Compatibility policy for 1.0.0 (draft)

**초안입니다.** 1.0.0을 낼 때 확정하며 그전에는 바뀔 수 있습니다. 0.10.x에는 [현재 버전 정책](versioning.md)이 적용됩니다.

**This is a draft.** It becomes final with 1.0.0 and may change before then. The [current versioning policy](versioning.md) applies to 0.10.x.

## 한국어

### 버전

- 1.0.0부터 유의적 버전을 따릅니다. PATCH는 호환되는 수정, MINOR는 호환되는 기능 추가와 사용 중단 예고, MAJOR는 호환되지 않는 변경입니다.
- `shadow-core`와 `shadow-spring-boot-starter`는 같은 버전으로 맞춰 사용합니다. 서로 다른 버전의 조합은 보장하지 않습니다.

### 보장하는 것

- `@Internal` 표시가 없는 public 타입과 멤버의 소스 및 바이너리 호환성
- `@Shadow`와 `@ShadowStep`의 속성과 기본값
- 문서에 적힌 `shadow.*` 설정 키, 의미, 기본값
- `ValueComparator`, `ReportCollector`, `RemoteContract` 빈 교체와 `ExternalHttp.Registration`, `RemoteTargetOperation` 빈 등록
- `Shadow`, `RemoteSource`, `ExternalHttp`, `HtmlReportObserver`, `ReadinessWindows`의 타입 주입
- [안정 메트릭](#stable-metrics)의 이름, 태그 키, 단위
- 버전이 붙은 JSON의 필드 이름, 의미, 단위, 판정 값, 사유 코드와 판독기 종료 코드
- 원본 결과와 예외를 그대로 전달하고, 원본이 성공한 뒤에만 후보를 실행하는 동작

### 보장하지 않는 것

- `@Internal`로 표시한 타입과 멤버, public이 아닌 타입, 자동 구성 클래스의 멤버, 빈 이름
- 로그와 오류 문구, HTML 모양, JSON 안의 사람이 읽는 문장, `toString()` 결과
- 진단용 메트릭, 스레드 이름, 처리량, 지연 시간, 적응형 표집이 고르는 비율
- 예제 앱, 대시보드, 저장소의 개발용 스크립트. 문서에 적힌 데모와 판독 명령은 예외입니다.
- 전이 의존성의 버전

### 추가될 수 있는 것

- MINOR에서 enum 상수와 레코드 구성 요소가 늘어날 수 있습니다. `switch`에는 `default`를 두고 레코드 패턴 분해는 피하세요. 기존 생성자와 접근자는 유지합니다.
- `ValueComparator`와 `ReportCollector`처럼 사용자가 구현하는 인터페이스에는 기본 구현이 없는 메서드를 추가하지 않습니다.
- JSON에 선택 필드가 추가될 수 있습니다. 기존 필드의 의미가 바뀌거나 이전 판독기가 거부할 값이 추가되면 `schema_version`을 올립니다.
- `schema_version`이 올라가도 1.x에서는 기존 형식을 계속 기본으로 출력합니다. 새 형식은 설정으로 선택하며, 기존 형식은 다음 MAJOR에서만 없앨 수 있습니다. 판독기는 1.x에서 나온 모든 `schema_version`을 읽습니다.
- 메트릭과 메트릭 태그 값이 추가될 수 있습니다.

### 사용 중단 절차

1. MINOR에서 `@Deprecated` 또는 시작 경고, 변경 기록, 대체 방법, 가장 이른 제거 버전을 함께 알립니다.
2. 제거는 다음 MAJOR에서만 합니다. 그전에 예고가 담긴 MINOR를 적어도 한 번 배포합니다. Spring Boot 3 지원 종료는 날짜를 미리 정한 예외이며 [JDK와 Spring Boot](#jdk와-spring-boot)의 규칙을 따릅니다.
3. 심각한 보안 문제를 막을 다른 방법이 없으면 예외로 할 수 있습니다. 릴리스 노트에 이유와 이전 방법을 적습니다.

### JDK와 Spring Boot

- 1.0.0의 최소 기준은 JDK 17과 Spring Boot 3입니다. 1.x에서 최소 JDK를 올리는 것은 MAJOR 변경입니다.
- Spring Boot 3은 2027년 12월 31일까지 지원합니다. 늦어도 2027년 6월 30일까지 릴리스 노트, 변경 기록, README에 종료를 안내합니다. 안내가 늦어지면 지원 종료일도 안내한 날부터 6개월 뒤로 미룹니다.
- 지원이 끝나기 전에 나온 모든 1.x는 Boot 3에서 동작합니다. 종료 뒤 처음 나오는 MINOR부터 Boot 3 지원을 뺄 수 있고, PATCH에서는 빼지 않습니다. 빼는 버전의 릴리스 노트에 필요한 최소 Boot 버전과 Boot 3에서 쓸 수 있는 마지막 버전을 적습니다.
- 이 MINOR에서도 공개 API, 설정, 저장 형식과 최소 JDK 17은 위의 약속대로 유지합니다. Boot 3을 계속 쓰는 앱은 마지막 지원 버전에 머물 수 있지만, 종료 뒤 그 버전의 수정은 약속하지 않습니다.
- 검증한 조합은 릴리스마다 표로 밝힙니다. 표에 없는 조합은 보장하지 않습니다.
- 새 JDK와 Boot 지원은 MINOR나 PATCH에서 추가할 수 있습니다.

### REMOTE와 저장 형식

- SOURCE와 TARGET은 같은 버전으로 운영하는 것이 기본입니다. 순차 배포를 위해 같은 메이저의 직전 마이너 마지막 버전과 양방향 비교를 보장합니다.
- 1.0.0은 마지막 0.10.x와도 양방향 REMOTE 비교를 보장하고, 마지막 0.10.x가 저장한 FILE과 Redis 시간창을 읽습니다.
- 그 밖의 조합은 릴리스 노트에 적은 것만 지원합니다.
- 양쪽의 작업 ID, 계약, 재생 등록은 같아야 합니다. 맞지 않으면 비교를 거부하고 원본 결과를 유지합니다.
- 형식이 바뀌면 새 버전 번호를 쓰고, 읽는 쪽을 먼저 배포할 수 있게 합니다.
- 1.x는 같은 메이저의 이전 버전이 쓴 FILE과 Redis 시간창을 읽습니다. 작업, 인스턴스, 시간창, 정산 시간, 판정 기준이 바뀌면 새 이력으로 시작합니다. 이전 버전으로 내렸을 때 새 형식을 읽는 것은 보장하지 않습니다.
- 저장 데이터는 보관 기간이 짧은 판정 근거입니다. 다른 프로그램이 파일과 키를 직접 읽는 용도로는 보장하지 않습니다.

### 유지 보수

- 최신 메이저의 최신 마이너를 유지 보수합니다. 이전 메이저의 마지막 마이너에는 새 메이저가 나온 뒤 6개월 동안 치명적 보안 수정을 제공합니다. 응답 시간은 약속하지 않습니다.

## English

### Versions

- From 1.0.0, releases follow Semantic Versioning. PATCH contains compatible fixes, MINOR adds compatible features and deprecations, and MAJOR contains incompatible changes.
- Use the same version of `shadow-core` and `shadow-spring-boot-starter`. Mixed library versions are not supported.

### Covered

- Source and binary compatibility of public types and members without `@Internal`
- Attributes and defaults of `@Shadow` and `@ShadowStep`
- Documented `shadow.*` property names, meanings and defaults
- Replacing the `ValueComparator`, `ReportCollector` and `RemoteContract` beans, and registering `ExternalHttp.Registration` and `RemoteTargetOperation` beans
- Injecting `Shadow`, `RemoteSource`, `ExternalHttp`, `HtmlReportObserver` and `ReadinessWindows` by type
- Names, tag keys and units of the [stable metrics](#stable-metrics)
- Field names, meanings, units, decision values and reason codes in versioned JSON, and the report reader's exit codes
- The original result or exception is passed through unchanged, and a candidate runs only after the original succeeds

### Not covered

- Types and members marked `@Internal`, non-public types, members of auto-configuration classes, and bean names
- Log and error wording, HTML layout, human-readable sentences in JSON, and `toString()` output
- Diagnostic metrics, thread names, throughput, latency, and the rate chosen by adaptive sampling
- Sample apps, dashboards and development scripts, except the documented demo and report reader commands
- Versions of transitive dependencies

### What may be added

- A MINOR release may add enum constants and record components. Keep a `default` branch in `switch` and avoid record deconstruction patterns. Existing constructors and accessors remain.
- Interfaces that applications implement, such as `ValueComparator` and `ReportCollector`, never gain a method without a default implementation.
- JSON may gain optional fields. `schema_version` increases when an existing field changes meaning or when a new value would be rejected by earlier readers.
- When `schema_version` increases, 1.x keeps writing the existing format by default. The new format is chosen with a setting, and the existing one can be removed only in the next MAJOR release. The report reader accepts every `schema_version` published in 1.x.
- Metrics and metric tag values may be added.

### Deprecation

1. A MINOR release announces the deprecation with `@Deprecated` or a startup warning, a changelog entry, the replacement and the earliest removal version.
2. Removal happens only in a MAJOR release, after at least one published MINOR release carrying the deprecation. The end of Spring Boot 3 support is an exception with a date set in advance and follows the rules under [JDK and Spring Boot](#jdk-and-spring-boot).
3. A serious security issue with no other mitigation may require an exception. The release notes explain the reason and the migration.

### JDK and Spring Boot

- The minimum for 1.0.0 is JDK 17 and Spring Boot 3. Raising the minimum JDK in 1.x is a MAJOR change.
- Spring Boot 3 is supported until December 31, 2027. The end of support is announced in the release notes, changelog and README by June 30, 2027. If the announcement is late, support ends six months after it instead.
- Every 1.x version released before support ends works on Boot 3. The first MINOR release after that date may drop Boot 3, but a PATCH release never does. The release notes of the version that drops it name the new minimum Boot version and the last version that works on Boot 3.
- That MINOR release still keeps the public API, settings, stored formats and the JDK 17 minimum as promised above. Applications on Boot 3 can stay on the last supporting version, but no fixes are promised for it after support ends.
- Each release lists its tested combinations. Other combinations are not guaranteed.
- MINOR and PATCH releases may add newer JDK and Boot versions.

### REMOTE and stored formats

- Run the same version on SOURCE and TARGET by default. For rolling upgrades, comparison works in both directions with the last patch of the previous minor in the same major line.
- 1.0.0 also compares in both directions with the last 0.10.x release, and reads FILE and Redis windows stored by it.
- Other pairs are supported only when the release notes list them.
- Operation IDs, contracts and replay registrations must match on both sides. A mismatch rejects the comparison and keeps the original result.
- A format change gets a new version number, and readers can be deployed first.
- 1.x reads FILE and Redis windows written by earlier versions in the same major line. Changing operations, instances, window, settlement or criteria starts a new history. Reading a newer format after a downgrade is not guaranteed.
- Stored windows are short-lived evidence. Their files and keys are not an interface for other programs.

### Maintenance

- The latest minor of the current major is maintained. The last minor of the previous major receives critical security fixes for six months after a new major release. No response time is promised.

## Stable metrics

안정 메트릭입니다. 괄호 안은 태그입니다. / These metrics are stable. Tags are in parentheses.

| Area | Metrics |
| --- | --- |
| Results | `shadow.outcomes` (status), `shadow.checks` (scope, axis, verdict), `shadow.structure` (scope, verdict), `shadow.execution` and `shadow.execution.distribution` (scope, side), `shadow.queue` (started) |
| Sampling | `shadow.comparison.targets`, `shadow.comparison.valid`, `shadow.sampling.rate`, `shadow.sampling.decisions` (decision), `shadow.sampling.adjustments` (direction), `shadow.sampling.adaptive.rate.exclusions`, `shadow.sampling.invalid.rates`, `shadow.sampling.baseline.failures` |
| Candidates | `shadow.candidates.submitted`, `shadow.candidates.queue.depth`, `shadow.candidates.active` |
| Report delivery, under `shadow.collection` | `.delivered`, `.lost`, `.failures`, `.failures.by_cause` (cause), `.outstanding`, `.queue.depth`, `.capacity.skips` (stage), `.drain.timeouts`, `.drain.undelivered`, `.delivery.end_to_end`, `.delivery.end_to_end.max` |
| Steps and replay | `shadow.required.missing` (scope, side), `shadow.binding.mismatch` (scope, side), `shadow.binding.mismatch.reason` (scope, side, reason), `shadow.external.replay.comparisons` |
| REMOTE and circuits | `shadow.remote.http`, `shadow.remote.http.attempts` (operation), and under both `shadow.remote.circuit` and `shadow.local.circuit`: `.state` (operation), `.blocked` (operation), `.transitions` (operation, from, to) |
| TARGET, under `shadow.remote.target` | `.captures`, `.external.replay.captures`, `.execution` (scope), `.candidate.blocked` (boundary), `.replay.entries`, `.replay.capacity`, `.replay.peak`, `.replay.expired`, `.replay.rejected` (reason) |
| Readiness, under `shadow.readiness.window` | `.coverage.percent` (shadow_instance), `.instance` (shadow_instance, state), `.deployment` (state) |

진단용이며 바뀔 수 있습니다. / These are diagnostic and may change: `shadow.collection.allocation.*`, `shadow.collection.baseline`, `.candidates`, `.delivery` and their `.high_water`, `.delivery.wait.max`, `.duration.max`.
