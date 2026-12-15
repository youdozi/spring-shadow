# Spring Shadow

[English](README.en.md) · [사용 가이드](docs/guide.ko.md)

Spring Shadow는 기존 구현(AS-IS)과 교체하려는 후보(TO-BE)를 같은 입력으로 실행해 결과와 실행 시간을 비교합니다. 호출자는 기존 구현의 결과나 예외를 받습니다. 표집된 요청의 후보 실행과 비교 보고는 별도 스레드에서 처리합니다. **LOCAL**은 같은 JVM에서 후보를 실행하고, **REMOTE**는 별도 JVM의 TARGET에서 후보를 실행합니다.

## 준비

JDK 21과 Maven 3.9 이상을 준비합니다. 이 소스의 Spring Boot 버전은 4.2.0입니다. 아래 HTTP 예제에는 curl, REMOTE 예제에는 OpenSSL, 자동 HTTP 검증에는 POSIX 환경과 Python 3.10 이상을 사용합니다.

이 소스의 개발 버전은 `0.1.0-SNAPSHOT`입니다. 별도 앱에서 Starter를 쓰려면 프로젝트 루트에서 로컬 Maven 저장소에 설치합니다. 함께 제공하는 예제는 아래의 Maven 멀티 모듈 빌드로 실행할 수 있습니다.

```sh
mvn -pl shadow-spring-boot-starter -am install
```

별도 Spring Boot 앱의 `pom.xml`에 이 소스의 좌표를 추가합니다.

```xml
<dependency>
    <groupId>local.shadow</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## 최소 LOCAL 호출

앱의 `application.yml`에서 비교를 켭니다. Starter 기본값은 `shadow.enabled=false`이며, 모드 기본값은 `LOCAL`입니다.

```yaml
shadow:
  enabled: true
```

Spring 빈에 `local.shadow.Shadow`를 주입한 뒤 불변 입력을 캡처하는 두 계산을 전달합니다.

```java
int amount = 100;
int payable = shadow.compare("price", () -> amount - 10, () -> amount - 11);
```

`payable`은 90입니다. 기본 수집기는 비동기 보고에서 `shadow status=COMPARED`와 `mismatches=1`을 남깁니다. 비교를 끄면 앞의 계산만 실행합니다.

## 주문 REST 예제

프로젝트 루트에서 빌드한 뒤 예제를 실행합니다. 예제는 LOCAL 비교를 켜고 loopback의 18841번 포트를 사용합니다.

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.1.0-SNAPSHOT.jar
```

`Started OrderRestApplication` 로그가 나온 뒤 다른 터미널에서 주문을 요청합니다.

```sh
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":2,"membership":"MEMBER"}'
```

응답은 **HTTP 200**이며 본문은 다음과 같습니다.

```json
{"payable":45000,"currency":"KRW"}
```

원본은 할인 전 50,000원을 기준으로 배송비를 면제합니다. 후보는 할인 후 금액을 기준으로 삼도록 예제에서 의도적으로 작성했으므로 48,000원을 계산합니다. 실행 터미널의 비동기 보고에서 최종값과 배송비의 차이를 확인합니다.

```text
quote-shadow operation=order-quote status=COMPARED final=MISMATCH steps=[member-discount=MATCH, shipping=MISMATCH] remote=false
```

Ctrl+C로 서버를 종료합니다.

## 다음 단계

- [일치 주문과 잘못된 요청](docs/guide.ko.md#주문-rest-예제로-확인하기), [TARGET부터 실행하는 REMOTE 예제](docs/guide.ko.md#remote를-별도-jvm에서-실행하기), [HTML과 Grafana 설정](docs/guide.ko.md#html과-grafana)을 사용 가이드에서 확인할 수 있습니다.
- [주문 REST 예제의 코드 구조와 테스트](order-rest-sample/README.md), [전체 프로젝트의 Maven 모듈](pom.xml), [상세 레퍼런스](README.reference.ko.md)를 참고하세요. `shadow-core`는 Spring 없이도 사용할 수 있습니다.
- [버전 정책](docs/versioning.md), [릴리스 절차](docs/releasing.md), [변경 이력](CHANGELOG.md), [기여 안내](CONTRIBUTING.md), [보안 문제 신고 안내](SECURITY.md)를 참고하세요.

## 회귀 테스트

[GitHub Actions CI](https://github.com/youdozi/spring-shadow/actions/workflows/ci.yml)는 `main`에 푸시하거나 `main` 대상 PR을 열고 갱신할 때 실행됩니다. Actions 화면에서 수동으로도 실행할 수 있습니다.

Linux에서 전체 Maven 빌드와 테스트, 주문 REST의 LOCAL·별도 JVM REMOTE 흐름(HTTP 200/400, 비교 비활성, TARGET 일시 정지·종료)을 검증합니다. 기존 주문 예제의 비교, 계약, 메서드·빈 바인딩과 검증 예제의 HTML 보고서 및 지표도 확인합니다.

CI는 의존성을 Google Cloud의 Maven Central 미러에서 받습니다. 로컬에서 재현하려면 JDK 21, Maven 3.9 이상, Python 3.13을 준비하고 POSIX 셸의 프로젝트 루트에서 실행합니다.

```sh
mvn --batch-mode --no-transfer-progress --strict-checksums --settings .github/maven-settings.xml clean verify
python3 order-rest-sample/scripts/verify-http.py
python3 scripts/verify-local-shadow.py
python3 scripts/verify-remote.py --warmup 2 --runs 5
python3 scripts/verify-shadow-contract.py
python3 scripts/verify-shadow-bindings.py
python3 scripts/verify-shadow-beans.py
python3 scripts/verify-validation-report.py --out "$(mktemp -d)/reports"
```

이전 버전 TARGET의 클래스패스(`shadow.replay.baseline.classpath`)가 필요한 호환성 테스트 3건은 공개 저장소에서 해당 기준 버전을 빌드할 수 없어 건너뜁니다. 장기 부하 테스트와 Prometheus 서버·Grafana·브라우저 연동 검증은 CI 범위에서 제외됩니다.

## 라이선스

이 프로젝트는 [MIT 라이선스](LICENSE)를 따릅니다.
