# Spring Shadow

[English](README.en.md) · [사용 가이드](docs/guide.ko.md)

Spring Shadow는 같은 입력으로 기존 구현(AS-IS)과 후보 구현(TO-BE)을 비교합니다. 호출자에게는 기존 구현의 결과나 예외를 그대로 전달합니다. 기존 호출이 성공하고 표집된 경우 후보를 실행해 비교 보고를 비동기로 전달합니다. 아래 주문 견적은 **45,000원**을 응답으로 돌려주면서 후보가 배송비를 더해 **48,000원**을 계산한 차이를 보여줍니다.

Spring Shadow 0.10.2는 과부하에서 오래 기다려 기한 안에 끝나기 어려운 후보를 건너뛰고, 끝낼 수 있는 비교에 워커를 씁니다. 적응형 표집은 짧은 버스트에서 비율을 유지하고, 비율을 지정하지 않아도 부하에 맞춰 조절합니다. [적응형 표집](docs/guide.ko.md#적응형-표집과-전환-준비-판정) · [운영 프로파일과 지표](docs/guide.ko.md#운영-프로파일과-지표) · [0.10.2 릴리스 노트](docs/release-0.10.2.md#한국어)

## 5분 안에 첫 비교

JDK 17 이상, Maven 3.9 이상과 Spring Boot 3 앱을 사용합니다. 아래 예제는 Maven Central에 공개된 0.10.2 Starter로 실행할 수 있습니다. 현재 체크아웃을 시험하려면 [소스에서 빌드](#로컬-소스에서-빌드하기)한 뒤 `local.shadow:shadow-spring-boot-starter:0.10.2`를 사용하세요. [Maven Central 0.10.2](https://central.sonatype.com/artifact/io.github.youdozi/shadow-spring-boot-starter/0.10.2)

```xml
<dependency>
    <groupId>io.github.youdozi</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.10.2</version>
</dependency>
```

컴포넌트 스캔 대상 패키지에 빈을 추가하고 다른 빈에서 `calculate(450)`을 호출합니다. 같은 계산을 바로 실행하려면 Maven과 Gradle용 [전체 예제](docs/guide.ko.md#독립-앱에서-애너테이션-실행)를 복사하세요.

```java
import local.shadow.boot.annotation.Shadow;
import org.springframework.stereotype.Service;

@Service
public class Pricing {
    @Shadow(target = "newCalculate")
    public Quote calculate(int cents) {
        return new Quote(cents);
    }

    public Quote newCalculate(int cents) {
        return new Quote(cents + 30);
    }

    public record Quote(int totalCents) {}
}
```

호출자는 `Quote[totalCents=450]`을 받습니다. 기본 로그에는 `status=COMPARED`, `mismatches=1`과 변경된 `totalCents` 필드가 표시됩니다. 이 합성 예제에서 `450`과 `480`도 보려면 `shadow.differences.value-paths[0]=totalCents`를 설정하세요. [필드 차이와 문제 해결](docs/guide.ko.md#필드-차이와-문제-해결)

- **비교가 둘 이상일 때**: 기본 로그에는 업무나 메서드 이름이 없습니다. [이름을 남기는 수집기](docs/guide.ko.md#여러-비교-구분하기)를 등록하세요.
- **끄기**: `shadow.enabled=false`를 설정하고 재시작합니다. 재시작 없이 끄려면 `configureRuntime`을 부르는 코드를 미리 넣어야 합니다.
- **꺼졌는지 확인하기**: `shadow.diagnostics.enabled=true`를 설정하고 시작 로그에서 `annotationComparisons=false`를 찾습니다. `enabled=false annotationComparisons=true`는 `shadow.enabled`를 생략한 상태이며 `@Shadow`를 비교합니다. [끄기와 확인](docs/guide.ko.md#비교-끄기와-확인)
- **되돌리기와 빼기**: [0.9.1로 되돌리기](docs/guide.ko.md#091로-되돌리기) · [제거하기](#제거하기)

![LOCAL 모드의 @Shadow 비교 흐름. 기존 결과를 호출자에게 반환하고, 표집된 호출은 같은 인자로 후보 메서드를 실행해 비교 리포트를 생성합니다.](docs/images/local-comparison.ko.png)

## 구성 선택

| 목표 | 사용 방법 |
| --- | --- |
| 저장소의 REST 예제부터 실행 | [로컬 소스](#로컬-소스에서-빌드하기)에서 주문 REST 예제를 실행합니다. |
| 한 앱에서 두 Java 구현 비교 | Spring 빈 메서드에 `@Shadow`를 붙이거나 두 계산을 `Shadow.compare`에 전달합니다. |
| JVM을 나눠 비교 | 요청은 **REMOTE SOURCE**, 후보 실행은 **REMOTE TARGET**이 맡습니다. 기본 전송 경로는 loopback입니다. |
| 메서드나 반복 항목을 구간으로 측정 | 비교 양쪽에서 한 번씩 Spring 프록시를 거치는 메서드는 `@ShadowStep`, 반복 항목은 키를 지정할 수 있는 `Trace.step`을 사용합니다. |

[설치](#설치) · [주문 서비스 연결](#주문-서비스-연결) · [LOCAL과 REMOTE 실행](#local과-remote-실행) · [어노테이션과 계약](#어노테이션과-계약) · [Spring 빈](#spring-빈) · [문제 해결](#문제-해결) · [회귀 테스트](#회귀-테스트)

## 설치

Spring Shadow 0.10.2의 최소 요구 사항은 Spring Boot 3(Starter)와 JDK 17입니다. Maven Central에 공개된 0.2.0은 macOS arm64에서 Boot 4.2.0과 OpenJDK 25.0.2로 검증했습니다. Maven 3.9.12와 Gradle 9.9.4로 각각 설치하고 실행했습니다. [0.2.0 JDK 25 공개본 검증](docs/guide.ko.md#jdk-25-공개본-검증) · [지원 환경](docs/guide.ko.md#지원-환경) · [Central 공개본 자동 검증](docs/releasing.md#공개본-소비-앱-검증)

아래 전체 예제는 Boot 4.2.0과 JDK 21을 사용합니다. 문제가 생기면 [0.9.1로 되돌리거나](docs/guide.ko.md#091로-되돌리기) [제거](#제거하기)할 수 있습니다. 다른 버전에서 옮길 때는 [업그레이드와 롤백](docs/guide.ko.md#업그레이드와-롤백)을 참고하세요.

Maven 3.9 이상을 사용한다면 `pom.xml`의 `<dependencies>` 안에 아래 의존성을 추가합니다. Maven은 기본으로 Central을 사용합니다.

```xml
<dependency>
    <groupId>io.github.youdozi</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.10.2</version>
</dependency>
```

Gradle에서는 저장소에 `mavenCentral()`을 추가하고 앱 모듈에 의존성을 선언합니다.

Kotlin DSL (`build.gradle.kts`)

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.youdozi:shadow-spring-boot-starter:0.10.2")
}
```

Groovy DSL (`build.gradle`)

```groovy
repositories {
    mavenCentral()
}

dependencies {
    implementation 'io.github.youdozi:shadow-spring-boot-starter:0.10.2'
}
```

스타터를 추가하면 `shadow-core`와 함께 Jackson 3의 `jackson-core`, OpenTelemetry API도 포함됩니다. Boot 3.5.16에서는 각각 3.1.8과 1.49.0, Boot 4.2.0에서는 3.1.8과 1.68.0입니다. 자세한 목록은 [가이드의 설치](docs/guide.ko.md#설치)에 있습니다. Spring을 사용하지 않는 Java 앱에서는 `io.github.youdozi:shadow-core:0.10.2`만 추가할 수 있습니다. Java 코드는 기존대로 `local.shadow`와 `local.shadow.boot`에서 import합니다. [스타터 POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.10.2/shadow-spring-boot-starter-0.10.2.pom) · [코어 POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.10.2/shadow-core-0.10.2.pom)

Central 의존성으로 별도 앱을 만들고 첫 요청을 보내려면 [주문 서비스 연결](#주문-서비스-연결)과 [LOCAL 실행](#local)을 따라가세요.

### 제거하기

아래 세 가지를 모두 지우고 `mvn clean package` 또는 `gradle clean bootJar`로 처음부터 다시 빌드합니다. 의존성만 지우면 `package local.shadow.boot.annotation does not exist` 오류가 납니다. Maven에서 `clean`을 빼면 이전 클래스를 다시 써서 이 오류가 드러나지 않을 수 있습니다.

1. **의존성**: `shadow-spring-boot-starter`와, 직접 선언했다면 `shadow-core`
2. **코드**: `local.shadow`로 시작하는 import와 `@Shadow`, `@ShadowStep`. `Shadow.compare`는 기존 계산을 직접 호출하도록 바꾸고, 수집기처럼 Shadow 타입을 쓰는 빈도 지웁니다. 후보 메서드는 일반 메서드로 남으므로 필요 없으면 지웁니다.
3. **설정**: `shadow.*` 설정, `SHADOW_`로 시작하는 환경 변수, `--shadow.*` 실행 인자, 계약 YAML 파일

`jar tf <앱>.jar | grep BOOT-INF/lib/shadow-`에 아무것도 나오지 않으면 빠진 것입니다. 함께 들어온 Jackson 3이나 OpenTelemetry를 앱에서 직접 쓰고 있었다면 그 의존성을 따로 선언하세요.

### 로컬 소스에서 빌드하기

주문 REST 예제의 LOCAL과 REMOTE를 한 번에 확인하려면 저장소 루트에서 실행하세요. Linux·macOS·WSL, Python 3.9 이상, Maven 3.9 이상, JDK 17이 필요합니다. JDK가 여러 개면 `JAVA_HOME`을 JDK 17로 지정하세요.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

`status=passed`, `stage=complete`, 종료 코드 0이면 예제의 예상 결과와 일치합니다. 배송비 불일치와 TARGET 종료 후 전송 실패를 의도적으로 확인합니다. 에이전트에서는 `$spring-shadow`로 [저장소 스킬](.agents/skills/spring-shadow/SKILL.md)을 호출할 수 있습니다. [실행 결과와 종료 코드](docs/guide.ko.md#한-명령으로-검증하기)

스타터 소스를 수정해 다른 Maven 앱에서 사용하려면 저장소 루트에서 `mvn -pl shadow-spring-boot-starter -am install`을 실행한 뒤 `local.shadow:shadow-spring-boot-starter:0.10.2`를 사용합니다.

저장소에 포함된 REST 예제도 소스 저장소 루트에서 바로 빌드해 실행할 수 있습니다. `127.0.0.1:18841`에서 `{"unitPrice":25000,"quantity":2,"membership":"MEMBER"}` 요청을 받으면 할인과 배송비 판정을 기록합니다. 아래 별도 앱을 띄우기 전에 이 예제를 종료합니다. [기존 예제 코드와 검증](order-rest-sample/README.md) · [예제 소스](order-rest-sample/src/main/java/local/shadow/orderrest/OrderRestApplication.java) · [일치 주문과 잘못된 요청](docs/guide.ko.md#주문-rest-예제로-확인하기)

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar
```

## 주문 서비스 연결

별도 `shadow-quote` 디렉터리를 만들고 아래 파일을 저장합니다. 회원이 단가 25,000원인 상품 두 개를 주문하면 두 계산 모두 5,000원을 할인합니다. 기존 서비스는 할인 전 금액으로 배송비 면제 기준 50,000원을 판단합니다. 후보는 할인 후 금액으로 판단해 3,000원을 추가합니다. 예제의 두 서비스는 금액만 계산합니다. 저장, 메시지 발행과 같은 부수 효과는 기존 요청 경로에 둡니다.

<details>
<summary>pom.xml과 실행 가능한 Spring Boot 앱</summary>

`pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.2.0</version>
        <relativePath/>
    </parent>
    <groupId>example</groupId>
    <artifactId>shadow-quote</artifactId>
    <version>0.0.1-SNAPSHOT</version>
    <properties>
        <java.version>21</java.version>
    </properties>
    <dependencies>
        <dependency>
            <groupId>io.github.youdozi</groupId>
            <artifactId>shadow-spring-boot-starter</artifactId>
            <version>0.10.2</version>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webmvc</artifactId>
        </dependency>
    </dependencies>
    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

`src/main/java/example/quote/QuoteApplication.java`

```java
package example.quote;

import java.util.Map;
import java.util.function.ToLongFunction;

import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
public class QuoteApplication {
    public static void main(String[] args) {
        SpringApplication.run(QuoteApplication.class, args);
    }

    public record Order(int unitPrice, int quantity, boolean member) {
        public Order {
            if (unitPrice < 1 || unitPrice > 1_000_000 || quantity < 1 || quantity > 100) {
                throw new IllegalArgumentException("Order is outside the allowed range");
            }
        }

        Map<String, Long> fields() {
            return Map.of("unit-price", (long) unitPrice, "quantity", (long) quantity,
                    "member", member ? 1L : 0L);
        }

        static Order decode(Map<String, Long> fields) {
            long member = fields.get("member");
            if (member != 0 && member != 1) {
                throw new IllegalArgumentException("Invalid membership flag");
            }
            return new Order(Math.toIntExact(fields.get("unit-price")),
                    Math.toIntExact(fields.get("quantity")), member == 1);
        }
    }

    public record Quote(long payable, String currency) {}

    public interface Shipping {
        long fee(long subtotal, long discount);
    }

    public static class ExistingShipping implements Shipping {
        @Override
        @ShadowStep(name = "shipping")
        public long fee(long subtotal, long discount) {
            return subtotal >= 50_000 ? 0 : 3_000;
        }
    }

    public static class CandidateShipping implements Shipping {
        @Override
        @ShadowStep(name = "shipping")
        public long fee(long subtotal, long discount) {
            return subtotal - discount >= 50_000 ? 0 : 3_000;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class QuoteConfiguration {
        @Bean
        Shipping existingShipping() {
            return new ExistingShipping();
        }

        @Bean
        Shipping candidateShipping() {
            return new CandidateShipping();
        }

        @Bean
        @Profile("!remote-target")
        ToLongFunction<Order> quote(Shadow shadow, ObjectProvider<RemoteSource> sourceProvider,
                                    ObjectProvider<RemoteContract> contracts,
                                    @Qualifier("existingShipping") Shipping existing,
                                    @Qualifier("candidateShipping") Shipping candidate) {
            var baseline = priceWith(existing);
            RemoteSource source = sourceProvider.getIfAvailable();
            if (source != null) {
                var calculation = source.register(contracts.getObject(), Order::fields, baseline);
                return calculation::compare;
            }
            var replacement = priceWith(candidate);
            return order -> shadow.compare("order-quote", order, baseline, replacement);
        }

        @Bean
        @Profile("remote-target")
        @ConditionalOnProperty(prefix = "shadow", name = "enabled", havingValue = "true")
        RemoteTargetOperation<Order, Long> quoteCandidate(RemoteContract contract,
                                                          @Qualifier("candidateShipping") Shipping candidate) {
            return new RemoteTargetOperation<>(contract, Order::decode, priceWith(candidate));
        }

        @Bean
        @Profile("!remote-target")
        ReportCollector quoteReports() {
            var log = LoggerFactory.getLogger("example.quote.report");
            return report -> log.info("quote-shadow operation={} status={} final={} steps={} remote={}",
                    report.operation(), report.status(),
                    report.finalCheck() == null ? "-" : report.finalCheck().value(),
                    report.steps().stream().map(step -> step.key().stepId() + "=" + step.value()).toList(),
                    report.comparisonId() != null);
        }

        private static Shadow.Operation<Order, Long, RuntimeException> priceWith(Shipping shipping) {
            return (order, trace) -> {
                long subtotal = (long) order.unitPrice() * order.quantity();
                long discount = order.member() ? subtotal / 10 : 0;
                long fee = shipping.fee(subtotal, discount);
                return subtotal - discount + fee;
            };
        }
    }

    @RestController
    @Profile("!remote-target")
    static class QuoteController {
        private final ToLongFunction<Order> quote;

        QuoteController(ToLongFunction<Order> quote) {
            this.quote = quote;
        }

        @PostMapping("/orders/quote")
        Quote quote(@RequestBody Order order) {
            return new Quote(quote.applyAsLong(order), "KRW");
        }
    }
}
```

</details>

`src/main/resources/application.yml`에서 LOCAL과 표집률 100%를 설정합니다. `shadow.enabled`를 생략하면 `@Shadow` 메서드는 비교하고 `Shadow.compare`는 비교하지 않습니다. 이 예제는 `Shadow.compare`를 쓰므로 `true`가 필요합니다. 나머지 기본값은 LOCAL, 표집률 `1.0`, 비교 제한시간 `250ms`입니다.

```yaml
server:
  address: 127.0.0.1
  port: 18841
shadow:
  enabled: true
  mode: LOCAL
  sample-rate: 1.0
  timeout: 2s
  contract-location: classpath:order-quote-shadow.yml
```

`src/main/resources/order-quote-shadow.yml`은 업무 ID, 계약 버전, 입력 스키마 버전, 비교 모드와 필수 배송 구간을 정의합니다. REMOTE의 두 JVM도 이 파일을 함께 사용합니다. 앱의 리소스 디렉터리에 넣습니다. `classpath:`는 앱에 포함된 리소스를, 상대 `file:` 경로는 JVM 작업 디렉터리를 기준으로 읽습니다.

```yaml
operation: order-quote
version: 1
schemaVersion: 1
absoluteToleranceNanos: 0
relativeTolerance: 0.0
inputs:
  - {id: unit-price, type: INT64, unit: KRW}
  - {id: quantity, type: INT64, unit: count}
  - {id: member, type: INT64, unit: flag}
final: {mode: VALUE, type: INT64, unit: KRW}
steps:
  - {id: shipping, required: true, mode: VALUE, type: INT64, unit: KRW}
```

LOCAL은 설정된 비교기로 Java 값을 비교합니다. YAML의 `INT64`나 단위는 LOCAL 입력을 검증하거나 변환하지 않습니다. REMOTE에서 SOURCE 인코더는 나열한 필드만 부호 있는 64비트 정수로 전송합니다. TARGET 디코더는 불변 레코드를 다시 만들면서 값을 검증합니다. REMOTE 기본 값 변환기는 `Integer`와 `Long`을 받아 `Long`으로 맞춥니다. 비교 모드와 허용치는 공유 계약이 정합니다.

## LOCAL과 REMOTE 실행

### LOCAL

별도 앱 디렉터리에서 JAR를 빌드하고 실행합니다.

```sh
mvn package
java -jar target/shadow-quote-0.0.1-SNAPSHOT.jar
```

`Started QuoteApplication`이 표시되면 다른 터미널에서 주문을 보냅니다.

```sh
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":2,"member":true}'
```

HTTP 200 응답 본문에 기존 견적이 표시됩니다.

```json
{"payable":45000,"currency":"KRW"}
```

`quoteReports` 수집기는 보고 워커에서 최종값과 배송비 판정을 기록합니다.

```text
quote-shadow operation=order-quote status=COMPARED final=MISMATCH steps=[shipping=MISMATCH] remote=false
```

`{"unitPrice":49999,"quantity":1,"member":false}`로 요청하면 52,999원과 `final=MATCH`를 확인할 수 있습니다. 수량이 `0`이면 HTTP 400을 반환합니다. REMOTE로 전환하기 전에 Ctrl+C로 LOCAL을 종료합니다.

### REMOTE

SOURCE 프로필은 주문 요청을 받을 앱과 통신 대상 포트를 설정합니다. TARGET 프로필은 Shadow의 loopback 수신기를 띄우고 Spring 웹 서버를 끕니다. SOURCE 빈을 만들 때 `RemoteSource.register`를 한 번 호출합니다. TARGET에서는 스타터가 `RemoteTargetOperation` 빈을 찾아 등록한 디코더와 후보 콜백을 실행합니다. YAML 계약을 사용하면 등록한 업무 ID, 스키마 버전, 전송 필드와 구간 ID가 계약과 일치해야 합니다.

<details>
<summary>REMOTE 프로필 YAML 파일</summary>

`src/main/resources/application-remote-source.yml`

```yaml
shadow:
  mode: REMOTE
  role: SOURCE
  target:
    port: 18842
```

`src/main/resources/application-remote-target.yml`

```yaml
spring:
  main:
    web-application-type: none
shadow:
  mode: REMOTE
  role: TARGET
  target:
    port: 18842
```

</details>

프로필을 추가한 뒤 다시 빌드합니다. 아래 명령은 두 loopback JVM에 쓸 토큰을 생성합니다. TARGET의 기본 포트 `0`은 빈 포트를 자동 배정합니다. 예제에서는 두 프로필에 같은 고정 포트를 지정합니다. 이 예제의 `shadow.target.url`은 포트보다 우선하며 `http://127.0.0.1:<port>/_shadow/v1/compare` 형식을 사용합니다. 토큰에는 ASCII 영문, 숫자, 밑줄 또는 하이픈을 32~128자 사용합니다.

```sh
(
  set -e
  SHADOW_TARGET_TOKEN=$(openssl rand -hex 32)
  export SHADOW_TARGET_TOKEN
  jar=target/shadow-quote-0.0.1-SNAPSHOT.jar

  target_log=$(mktemp "${TMPDIR:-/tmp}/shadow-quote-target.XXXXXX")
  java -jar "$jar" --spring.profiles.active=remote-target >"$target_log" 2>&1 &
  target_pid=$!
  trap 'kill "$target_pid" 2>/dev/null || true; wait "$target_pid" 2>/dev/null || true; rm -f "$target_log"' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  printf 'TARGET PID %s\n' "$target_pid"

  elapsed=0
  while kill -0 "$target_pid" 2>/dev/null; do
    if grep -F 'Started QuoteApplication' "$target_log" &&
      kill -0 "$target_pid" 2>/dev/null; then
      java -jar "$jar" --spring.profiles.active=remote-source
      exit "$?"
    fi
    [ "$elapsed" -lt 30 ] || break
    sleep 1
    elapsed=$((elapsed + 1))
  done

  printf '%s\n' 'TARGET startup could not be confirmed within 30 seconds.' >&2
  cat "$target_log" >&2
  exit 1
)
```

새 TARGET의 전용 임시 로그에 `Started QuoteApplication`이 표시되고 해당 PID가 살아 있을 때만 SOURCE를 시작합니다. TARGET이 먼저 종료되거나 30초 안에 기동을 확인하지 못하면 TARGET 로그를 출력하고 종료합니다.

SOURCE에 `Started QuoteApplication`이 표시되면 같은 curl 요청을 보냅니다. 응답은 45,000원이고 SOURCE 보고에는 `remote=true`가 표시됩니다. 후보 연결 실패를 확인하려면 다른 터미널에서 출력된 PID에 `kill <TARGET_PID>`를 실행한 뒤 같은 요청을 보냅니다. SOURCE는 HTTP 200과 기존 견적을 반환합니다.

```text
quote-shadow operation=order-quote status=REMOTE_TRANSPORT_FAILED final=- steps=[] remote=true
```

Ctrl+C로 SOURCE를 종료하면 남아 있는 TARGET도 종료되고 임시 로그가 삭제됩니다. 비교를 끈 상태를 확인하려면 다음 명령으로 새로 실행합니다. 같은 요청에 기존 견적을 반환하며 비교 보고는 생성되지 않습니다.

```sh
java -jar target/shadow-quote-0.0.1-SNAPSHOT.jar --shadow.enabled=false
```

[기존 예제의 별도 JVM 실행](docs/guide.ko.md#remote를-별도-jvm에서-실행하기)

## 분산 예제

현재 체크아웃에서 Boot 3 SOURCE와 TARGET, Prometheus, Grafana를 함께 시작합니다.

```sh
docker compose -f distributed-sample/compose.yml up --build -d
python3 distributed-sample/verify.py
```

예제는 HTTPS와 자동 생성한 REMOTE API Key를 사용합니다. 견적에 의도적인 차이가 있어도 SOURCE는 기존 합계 105를 반환합니다. [로컬 Grafana](http://127.0.0.1:13000/d/spring-shadow)에서 비교 결과를 봅니다. [분산 예제 설정과 연결 진단](docs/guide.ko.md#boot-3-분산-예제)

## 어노테이션과 계약

| 항목 | 동작 |
| --- | --- |
| import와 위치 | `local.shadow.ShadowStep`을 import하고 Spring이 관리하는 빈의 공개 인스턴스 메서드에 붙입니다. JDK 프록시는 인터페이스를 통해 호출하고 클래스 기반 프록시는 재정의할 수 있는 메서드를 사용합니다. |
| `name` | 필수입니다. 양쪽에서 `shipping`처럼 같은 고정 구간 ID를 씁니다. 식별자에 실제 업무 데이터를 넣지 않습니다. |
| `mode` | 선택입니다. `local.shadow.Mode`를 import합니다. 기본값은 `VALUE`입니다. `TIME`은 경과 시간, `BOTH`는 두 축을 판정합니다. 적용 정책이 `OFF`이면 관측을 생략합니다. |
| 필수 구간 | 어노테이션에는 필수 여부를 지정하는 속성이 없습니다. 계약 구간에 `required: true`로 설정합니다. 선택 구간을 양쪽에서 모두 생략하면 해당 구간 판정을 만들지 않습니다. |
| 반복 구간 | 어노테이션의 반복 키는 `@ShadowStep`으로 고정됩니다. 한쪽에서 같은 이름을 여러 번 호출하면 중복입니다. 항목마다 안정적으로 구분되는 키를 양쪽의 `Trace.step(stepId, repeatKey, supplier)`에 전달합니다. |
| 계측 범위 | 활성 비교 중 Spring 프록시를 동기적으로 경유한 호출을 기록합니다. 자기호출, 직접 생성한 인스턴스, 별도로 만든 스레드에서 수행한 작업은 기록되지 않습니다. 비동기 반환형의 완료 값과 시간도 계측 범위 밖입니다. |

YAML 계약이 없는 LOCAL에서는 `shadow.steps.<name>`이 어노테이션 모드보다 우선합니다. 구간 설정이 없으면 어노테이션의 모드와 절대 허용치 1ms, 상대 허용률 20%를 적용합니다. 계약에 구간 정책이 있으면 계약을 따릅니다. 계약 없이 `Trace.step`을 사용할 때는 구간별 설정을 따르며, 해당 ID의 설정이 없으면 계측을 생략하고 계산만 실행합니다.

<details>
<summary>명시적 계측, 구간별 YAML, 메서드와 빈 바인딩</summary>

같은 앱에서 Shadow 어노테이션 없이 실행하려면 두 `@ShadowStep(name = "shipping")`과 import를 제거합니다. `priceWith`의 배송비 계산 줄을 아래와 같이 바꾸고 처음 제시한 계약을 그대로 사용합니다. 반복문에서는 고정 문자열 `"order"` 대신 양쪽에서 같은 항목을 식별하는 키를 사용합니다. 한 구간은 한 방식으로 기록합니다.

```java
long fee = trace.step("shipping", "order", () -> shipping.fee(subtotal, discount));
```

계약 없이 LOCAL을 실행하려면 `shadow.contract-location`을 제거하고 다음 설정을 추가합니다. 계약이 없는 YAML에서 최종 비교는 `shadow.final-check`로 따로 설정합니다.

```yaml
shadow:
  enabled: true
  steps:
    shipping:
      mode: BOTH
      absolute-tolerance: 1ms
      relative-tolerance: 0.20
```

어노테이션을 사용한 앱에서 계측할 구현까지 확인하려면 처음 제시한 계약 YAML에 아래 내용을 추가합니다. 계약의 모든 구간을 두 역할에 등록합니다. `beanName`을 넣으면 해당 이름의 Spring 싱글턴 프록시까지 대조하고, 생략하면 클래스와 메서드만 확인합니다. LOCAL은 시작할 때 두 역할을 모두 해석하고 REMOTE에서는 각 JVM이 자기 역할을 해석합니다. 바인딩된 구간을 `Trace.step`으로 직접 기록하면 바인딩 불일치가 발생합니다.

```yaml
methodBindings:
  SOURCE:
    - id: shipping
      class: 'example.quote.QuoteApplication$ExistingShipping'
      beanName: existingShipping
      method: fee
      parameters: [long, long]
  TARGET:
    - id: shipping
      class: 'example.quote.QuoteApplication$CandidateShipping'
      beanName: candidateShipping
      method: fee
      parameters: [long, long]
```

</details>

[계약 사용법과 제약](README.reference.ko.md)

## Spring 빈

스타터는 Spring Boot 자동 구성을 사용합니다. 의존성을 추가한 뒤 필요한 빈을 주입받습니다.

| 모드 | 스타터가 제공하는 빈과 활성 조건 | 애플리케이션에서 등록할 항목 |
| --- | --- | --- |
| 공통 | 등록된 빈이 없으면 `Shadow`, 로그용 `ReportCollector`, 깊은 동등성 비교용 `ValueComparator`를 제공하며, 별도의 재생 설정으로 동작하는 `ExternalHttp`도 생성합니다. | 수집기나 비교기 빈을 등록하면 해당 기본 빈을 대체합니다. 주문 앱은 LOCAL과 SOURCE에서 자체 수집기를 등록합니다. |
| LOCAL | `Shadow`가 두 콜백을 실행합니다. 활성화됐고 경로를 지정했으면 LOCAL 계약을 읽습니다. `@Shadow` advisor는 `shadow.enabled`를 생략하거나 `true`로 두면 등록하고, `@ShadowStep` advisor는 `true`일 때만 등록합니다. | `Shadow`를 주입해 두 서비스 빈을 사용하는 콜백을 `compare`에 전달합니다. |
| REMOTE SOURCE | 활성화됐고 `REMOTE` 모드와 `SOURCE` 역할이면 `RemoteSource`를 생성합니다. 계약 파일이 설정됐고 사용자 계약 빈이 없으면 `RemoteContract`를 제공합니다. advisor는 SOURCE 메서드를 기록합니다. | 계약, 입력 인코더, 기존 콜백을 `RemoteSource.register`에 업무당 한 번 전달합니다. 반환된 계산 객체로 요청을 처리합니다. |
| REMOTE TARGET | 활성화됐고 `REMOTE` 모드와 `TARGET` 역할이면 `RemoteTarget`이 loopback 수신기를 시작합니다. SOURCE와 같은 조건으로 `RemoteContract`를 제공하며 advisor는 TARGET 메서드를 기록합니다. | 계약, 디코더, 후보 콜백을 담은 `RemoteTargetOperation` 빈을 하나 이상 등록합니다. 각 빈의 업무 ID는 서로 달라야 합니다. |
| 선택 보고 | Micrometer가 있고 단일 또는 우선 `MeterRegistry` 빈을 선택할 수 있으면 지표를 기록합니다. `shadow.html-report.enabled=true`이면 HTML 관찰기를 등록합니다. 자동 구성한 `Shadow`가 수집기와 함께 호출합니다. | 필요에 따라 레지스트리를 제공하거나 HTML을 활성화합니다. 설정된 TARGET에서는 후보 수집 지표를, SOURCE에서는 두 구현의 비교 보고를 봅니다. |

수집기, 비교기, 사용자 계약은 주입 지점에서 한 빈으로 결정돼야 합니다. 같은 타입을 여러 개 등록했다면 `@Primary`로 우선 빈을 지정합니다. 업무 ID를 중복 등록하면 SOURCE 등록 및 TARGET 기동이 실패합니다. 예제에서는 두 배송 서비스가 인터페이스를 공유하므로 `@Qualifier`로 구현을 구분합니다. 계약·지표·관찰기 연결을 사용하려면 스타터의 `Shadow` 빈을 사용합니다. `Shadow`를 직접 등록하면 해당 연결을 대체하며, 설정된 후보 부수 효과 차단과 재생 설정을 충족해야 합니다.

`shadow.enabled=false`여도 기본 `Shadow` 빈은 제공됩니다. 비교를 건너뛰고 원본 콜백만 실행합니다. 스타터는 어노테이션 advisor나 REMOTE SOURCE/TARGET 인프라를 만들지 않고 LOCAL 계약 파일을 읽지 않습니다. `shadow.runtime-control.enabled=true`를 함께 쓰면 TARGET을 뺀 나머지는 [런타임 제어](docs/guide.ko.md#런타임-제어)를 위해 미리 준비합니다. 예제의 TARGET 업무 빈에도 같은 활성 조건을 걸어 비활성 상태에서 계약 빈을 요구하지 않게 했습니다.

<details>
<summary>계약을 직접 등록하거나 보고 수집기 변경하기</summary>

REMOTE 계약을 직접 제공하려면 `QuoteConfiguration` 안에 아래 메서드를 추가합니다. 기존 YAML도 계속 사용한다면 등록 내용이 YAML과 일치해야 합니다. YAML을 생략하면 두 JVM의 계약과 비교 설정을 같은 내용으로 구성합니다. 기본 지원 범위 밖의 반환형은 변환 함수를 받는 `RemoteContract` 생성자를 사용해 비교할 값만 추출합니다.

```java
@Bean
@Profile({"remote-source", "remote-target"})
RemoteContract quoteContract() {
    return new RemoteContract("order-quote", 1,
            java.util.Set.of("unit-price", "quantity", "member"), java.util.Set.of("shipping"));
}
```

예제의 `quoteReports` 빈은 스타터의 기본 로그 수집기를 대체합니다. `ReportCollector.collect(Report)`는 보고 워커에서 업무, 상태, 최종 판정(없을 수 있음), 구간 판정을 받습니다. 처리 시간을 제한하고 원본 페이로드, 인증값, 사용자 데이터를 기록하지 않습니다. 수집이 지연되면 보고 용량에 도달해 표집을 건너뛸 수 있습니다. 수집기 예외는 보고 전달 실패로 집계되며 기존 응답은 유지됩니다.

</details>

## 운영 제어와 리포트

- 기존 `shadow.sample-rate`, `shadow.timeout`, `shadow.workers`, `shadow.queue-capacity`로 샘플링과 백그라운드 실행 한도를 설정합니다. LOCAL 업무별 차단기는 `shadow.circuit-breaker.local-operations`에 등록합니다.
- 앱 내부의 `Shadow.configureRuntime` API로 재시작 없이 비교 활성화와 샘플 비율을 바꿀 수 있습니다. 이 API를 호출하는 코드는 미리 넣어 두어야 합니다. [런타임 제어](docs/guide.ko.md#런타임-제어)
- HTML과 JSON에 누적 결과를 내보냅니다. 비율 분모, 값 비공개, 시간 측정 범위는 [리포트 가이드](docs/guide.ko.md#html과-grafana)를 참고하세요.
- 0.6.0은 [비교 규칙](docs/guide.ko.md#비교-규칙)과 일치율·누락률 등을 확인하는 선택형 [CI 품질 게이트](docs/guide.ko.md#ci-품질-게이트)를 제공합니다.

## 문제 해결

| 증상 | 확인할 항목 |
| --- | --- |
| `COMPARED`와 `MISMATCH` | 비교는 완료됐고 값이 다릅니다. 최종값과 각 구간을 따로 봅니다. 예제에서는 배송비가 최종값 차이를 만듭니다. |
| 보고가 없음 | `shadow.enabled`, 표집률, 보고 용량과 원본 호출 성공 여부를 확인합니다. 보고는 비동기로 전달됩니다. |
| `REQUIRED_STEPS_MISSING` 또는 `STEP_BINDING_MISMATCH` | 누락 또는 불일치 방향, 구간 ID, Spring 프록시 호출, 등록한 메서드나 빈을 확인합니다. 중복 관측이 보이면 반복 키도 확인합니다. |
| `COLLECTION_FAILED` | LOCAL 업무와 구간 ID가 계약과 맞는지, 콜백 스레드에서 측정했고 구간 한도를 지켰는지 확인합니다. |
| `REMOTE_CONTRACT_MISMATCH` | 양쪽 JVM의 YAML 버전, 필드, 모드, 바인딩과 각 등록 내용이 로컬 계약과 일치하는지 확인합니다. |
| `REMOTE_TRANSPORT_FAILED` 또는 `REMOTE_PROTOCOL_FAILED` | TARGET 기동, loopback 포트, 공유 토큰, 요청·응답 형식의 호환성을 확인합니다. SOURCE는 기존 결과를 반환합니다. |
| `CANDIDATE_FAILED`, `TIMED_OUT`, `SATURATED` | 후보 예외, 기한이나 큐 한도를 확인합니다. 타임아웃은 취소를 요청하며, 인터럽트를 무시하는 후보는 워커를 계속 점유할 수 있습니다. |

[HTML과 Grafana](docs/guide.ko.md#html과-grafana) · [Maven 모듈](pom.xml) · [상세 레퍼런스](README.reference.ko.md)

`shadow-core`는 Spring 없이도 사용할 수 있습니다. [코어 모듈](shadow-core/pom.xml)

## 프로젝트 링크

[버전 정책](docs/versioning.md) · [1.0.0 호환성 정책 초안](docs/compatibility-1.0-draft.md) · [릴리스 절차](docs/releasing.md) · [변경 이력](CHANGELOG.md) · [기여 안내](CONTRIBUTING.md) · [보안 문제 신고](SECURITY.md)

[Maven Central 배포와 수동 검증](docs/releasing.md#maven-central-배포)

## 회귀 테스트

[GitHub Actions CI](https://github.com/youdozi/spring-shadow/actions/workflows/ci.yml)는 `main`에 푸시하거나 `main` 대상 PR을 열고 갱신할 때 실행됩니다. Actions 화면에서 수동으로도 실행할 수 있습니다.

Linux에서 전체 Maven 빌드와 테스트, 주문 REST의 LOCAL·별도 JVM REMOTE 흐름(HTTP 200/400, 비교 비활성, TARGET 일시 정지·종료)을 검증합니다. 기존 주문 예제의 비교, 계약, 메서드·빈 바인딩과 검증 예제의 HTML 보고서 및 지표도 확인합니다.

CI의 Maven 빌드는 Google Cloud의 Maven Central 미러를 사용합니다. Central용 JAR를 JDK 17에서 빌드하고 Maven 소비 앱은 Boot 3.0.0·3.5.16과 JDK 17, Boot 4.2.0과 JDK 21에서 검증합니다. 같은 빌드 번들의 JAR를 사용하는 독립 Gradle 앱도 실행하며, Boot 4.2.0과 Gradle 9.9.4에서 JDK 25를 검증합니다. 회귀 시험은 네 작업으로 나뉘어 동시에 실행되고, 필수 검사인 Regression tests는 네 작업이 모두 성공해야 통과합니다. [Gradle 호환표와 재현 방법](docs/guide.ko.md#gradle-ci-검증-재현)

Boot 4.2.0 리액터 및 예제 검증을 로컬에서 재현하려면 JDK 21, Maven 3.9 이상, Python 3.13을 준비하고 POSIX 셸의 프로젝트 루트에서 실행합니다.

```sh
mvn --batch-mode --no-transfer-progress --strict-checksums --settings .github/maven-settings.xml -Dshadow.boot.baseline=4.2.0 clean verify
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
