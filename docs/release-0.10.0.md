# Spring Shadow 0.10.0

## 한국어

0.9.1의 공개 API, 설정 키, REMOTE 전송 형식, FILE·Redis 저장 형식을 유지합니다. 코드는 고치지 않아도 되지만 아래 동작이 바뀌었습니다.

### 이전할 때 확인할 것

- **과부하에서 후보를 덜 실행할 수 있습니다.** LOCAL은 업무의 최근 실행 시간(중앙값에 1/8을 더한 값)이 남은 기한보다 길면 대기 중인 후보를 실행하지 않습니다. 이 후보도 `TIMED_OUT`으로 집계하며 리포트의 `candidateStarted`는 false입니다. 후보 실행 횟수나 `TIMED_OUT`의 의미에 기대는 테스트와 경보를 확인하세요. 차단기를 둔 업무와 REMOTE에는 적용하지 않습니다.
- **비율 없이 켠 적응형 표집이 피드백 방식으로 바뀝니다.** 0.9.1까지는 `shadow.adaptive-sampling.enabled=true`만 지정하면 큐가 거의 찼을 때만 후보를 생략했습니다. 이제 `min-rate` 0.01, `max-rate` 1.0, `target-error-rate` 0.01로 비율을 조절합니다. Core 생성자를 직접 쓰는 코드의 동작은 그대로입니다.
- **적응형 표집이 짧은 버스트에서 비율을 유지합니다.** 처리량을 넘는 일부 버스트에서는 유효 비교율이 0.9.1보다 낮습니다. 아래 [알려진 한계](#알려진-한계)를 확인하세요.
- **HTML·JSON 리포트의 기본 버전 이름이 `미지정`에서 `unspecified`로 바뀝니다.** `shadow.html-report.baseline-version`과 `candidate-version`을 지정하거나 이 글자를 찾는 스크립트를 고치세요.
- **`Shadow` 빈 교체는 사용 중단 예고 대상입니다.** 계속 동작하지만 시작할 때 경고를 남깁니다. 직접 만든 엔진에는 메트릭, HTML 리포트, LOCAL 계약, 차단기가 연결되지 않습니다. `shadow.*` 설정과 `ValueComparator`, `ReportCollector` 빈을 사용하세요.
- **배선용 타입 40개와 일부 멤버에 `@Internal`을 표시했습니다.** 옮기거나 없앤 것은 없습니다. 이 타입을 직접 사용한다면 `Shadow.compare`, `RemoteSource`, `ExternalHttp`, `ReadinessWindows`로 바꾸세요.

### 더해진 것

- 준비도 시간창에서 `@Shadow`의 기본 작업 ID(`com.shop.Pricing#quote`)를 쓸 수 있습니다. 0.9.1은 이 ID를 거부하므로 되돌릴 가능성이 있으면 `operation`을 직접 지정하세요.
- JSON 리포트에 `hold_reason_codes`와 `insufficient_reason_codes`가 추가됩니다. 바뀔 수 있는 문장 대신 코드를 읽으세요.
- 편집기에서 `shadow.*` 설정의 이름, 기본값, 설명을 볼 수 있습니다. 잘못된 설정의 오류에는 키와 값이 표시됩니다. 철자가 틀린 키는 앱의 키와 구분할 수 없어 지금도 경고하지 않습니다.
- [1.0.0 호환성 정책 초안](compatibility-1.0-draft.md)과 [파일럿 순서](guide.ko.md#적응형-표집과-전환-준비-판정)를 공개합니다. 초안은 아직 적용되지 않습니다.

### 설치와 롤백

Maven과 Gradle에서 `io.github.youdozi:shadow-spring-boot-starter:0.10.0`을 사용합니다. Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.10.0`으로 맞추세요. 롤백할 때는 두 라이브러리를 `0.9.1`로 함께 되돌리고 LOCAL과 REMOTE를 다시 확인합니다. 0.10.0이 FILE과 Redis에 저장한 기록은 0.9.1에서도 읽을 수 있습니다. 단, 0.9.1이 거부하는 새 작업 ID를 쓴 경우는 제외합니다.

@@KO@@
