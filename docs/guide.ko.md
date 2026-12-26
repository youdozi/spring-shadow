# Spring Shadow 사용 가이드

[한국어 README](../README.md) · [English guide](guide.en.md)

## 독립 앱에서 애너테이션 실행


Maven Central의 0.10.2로 실행하는 전체 예제입니다. 저장소를 체크아웃하지 않아도 됩니다. JDK 17 이상을 사용하고, 빈 디렉터리에 아래 Java 파일과 Maven 또는 Gradle 빌드 파일을 저장합니다. Boot 3.5.16, JDK 17, Maven 3.10.0, Gradle 8.14.6에서 확인했습니다.

`src/main/java/example/PricingApplication.java`

```java
package example;

import local.shadow.boot.annotation.Shadow;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.stereotype.Service;

@SpringBootApplication
public class PricingApplication {
    public static void main(String[] args) throws InterruptedException {
        try (var context = SpringApplication.run(PricingApplication.class, args)) {
            Quote quote = context.getBean(Pricing.class).calculate(450);
            System.out.println("quote=" + quote.totalCents());
            Thread.sleep(1000); // 비교와 보고는 비동기입니다.
        }
    }
}

@Service
class Pricing {
    @Shadow(target = "newCalculate")
    public Quote calculate(int cents) {
        return new Quote(cents);
    }

    public Quote newCalculate(int cents) {
        return new Quote(cents + 30);
    }
}

record Quote(int totalCents) {
}
```

**Maven** 3.9 이상: `pom.xml`

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>3.5.16</version>
        <relativePath/>
    </parent>
    <groupId>example</groupId>
    <artifactId>shadow-annotation</artifactId>
    <version>1</version>
    <properties><java.version>17</java.version></properties>
    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>io.github.youdozi</groupId>
            <artifactId>shadow-spring-boot-starter</artifactId>
            <version>0.10.2</version>
        </dependency>
    </dependencies>
    <build><plugins><plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
    </plugin></plugins></build>
</project>
```

```sh
mvn package
java -jar target/shadow-annotation-1.jar
java -jar target/shadow-annotation-1.jar '--shadow.differences.value-paths[0]=totalCents'
java -jar target/shadow-annotation-1.jar --shadow.diagnostics.enabled=true
java -jar target/shadow-annotation-1.jar --shadow.diagnostics.enabled=true --shadow.enabled=false
```

**Gradle** 8.14 이상의 8.x: `build.gradle`

```groovy
plugins {
    id 'java'
    id 'org.springframework.boot' version '3.5.16'
    id 'io.spring.dependency-management' version '1.1.7'
}

version = '1'

java {
    sourceCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

dependencies {
    implementation 'org.springframework.boot:spring-boot-starter'
    implementation 'io.github.youdozi:shadow-spring-boot-starter:0.10.2'
}
```

```sh
echo "rootProject.name = 'shadow-annotation'" > settings.gradle
gradle bootJar
java -jar build/libs/shadow-annotation-1.jar
java -jar build/libs/shadow-annotation-1.jar '--shadow.differences.value-paths[0]=totalCents'
java -jar build/libs/shadow-annotation-1.jar --shadow.diagnostics.enabled=true
java -jar build/libs/shadow-annotation-1.jar --shadow.diagnostics.enabled=true --shadow.enabled=false
```

네 실행 모두 `quote=450`을 출력합니다. 첫 실행은 `status=COMPARED`, `mismatches=1`과 변경된 `totalCents` 필드를 표시합니다. 두 번째는 이 합성 예제의 값 `before=450, after=480`도 표시합니다. 세 번째는 시작할 때 적용된 설정을 한 줄로 남깁니다. 네 번째는 비교를 꺼서 `status=COMPARED` 로그가 없습니다.

현재 체크아웃을 시험하려면 [로컬 소스에서 빌드](../README.md#로컬-소스에서-빌드하기)하고 의존성의 `groupId`를 `local.shadow`로 바꿉니다. Gradle에는 [`mavenLocal` 설정](#지원-환경)도 필요합니다.

### 비교 끄기와 확인

`shadow.enabled=false`를 설정하고 앱을 재시작합니다. 이 값은 시작할 때만 읽으므로 실행 중에 바꿔도 적용되지 않습니다. 기본 로그에는 꺼졌다는 표시가 없습니다. `shadow.diagnostics.enabled=true`도 함께 설정하면 시작 로그에서 확인할 수 있습니다.

```text
Shadow settings mode=LOCAL enabled=false annotationComparisons=false ...
```

| `shadow.enabled` | 시작 로그 | `@Shadow` | `Shadow.compare` |
| --- | --- | --- | --- |
| 생략 | `enabled=false annotationComparisons=true` | 비교함 | 원본만 실행 |
| `true` | `enabled=true annotationComparisons=true` | 비교함 | 비교함 |
| `false` | `enabled=false annotationComparisons=false` | 원본만 실행 | 원본만 실행 |

`@Shadow`를 비교하는지는 `annotationComparisons`로 확인합니다. 설정을 생략했을 때의 `enabled=false`는 `Shadow.compare`에만 해당합니다. 표는 LOCAL 기준이며, 이 로그는 시작할 때의 상태입니다.

재시작 없이 끄려면 `configureRuntime`을 호출하는 코드를 앱에 미리 넣어 배포해야 합니다. [런타임 제어](#런타임-제어)

### 여러 비교 구분하기

기본 비교 로그에는 업무나 메서드 이름이 없습니다. `@Shadow`가 둘 이상이면 이 줄만으로 어느 비교인지 알 수 없습니다. 업무 ID를 남기는 수집기 빈을 등록하세요. 위 예제에서는 `src/main/java/example/ShadowReports.java`로 저장합니다.

```java
package example;

import local.shadow.ReportCollector;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ShadowReports {
    @Bean
    ReportCollector.Detailed namedReports() {
        var log = LoggerFactory.getLogger("shadow-report");
        return (report, differences) -> log.info("operation={} status={} final={} differences={}",
                report.operation(), report.status(),
                report.finalCheck() == null ? "-" : report.finalCheck().value(), differences);
    }
}
```

```text
operation=example.Pricing#calculate status=COMPARED final=MISMATCH differences=[FieldChange[path=totalCents, before=<withheld>, after=<withheld>]]
```

- 이 빈은 기본 비교 로그를 대체합니다. 값은 기본 로그와 똑같이 숨깁니다.
- `@Shadow`의 업무 ID는 기본적으로 `클래스 전체 이름#메서드`입니다. 이름이 같은 오버로드 메서드는 ID도 같으므로 `@Shadow(target = "newCalculate", operation = "quote")`처럼 `operation`을 다르게 지정합니다.
- `Shadow.compare`의 업무 ID는 첫 번째 인자입니다.
- Micrometer 지표의 `operation` 태그로도 구분할 수 있습니다.

### 필드 차이와 문제 해결

- `shadow.enabled`를 생략하면 LOCAL에서 애너테이션으로 지정한 동기 메서드를 비교합니다. `shadow.enabled=false`, `shadow.sample-rate=0`, `shadow.final-check.mode=OFF`처럼 명시한 설정이 우선합니다. 기존 `Shadow.compare`와 `@ShadowStep`에는 종전과 같이 `shadow.enabled=true`가 필요합니다. 사용자가 선언한 `Shadow`, `ValueComparator`, `ReportCollector` 빈이 우선하며, 사용자 비교기는 `ValueComparator.differences`에서 노출 가능한 상세 정보를 제공할 수 있습니다.
- 다른 Spring 빈에서 프록시를 거쳐 메서드를 호출하세요. 같은 빈 안에서 직접 호출하면 비교가 시작되지 않습니다. 동기 값을 반환하는 public 인스턴스 메서드에 `@Shadow(target = "newCalculate")`를 붙이고, 같은 빈에 인자 타입이 같고 반환 타입이 호환되는 별도의 public 후보 메서드를 둡니다. 두 메서드는 final이면 안 됩니다. 인터페이스 프록시에서는 두 메서드를 인터페이스에 선언합니다. LOCAL 계약을 쓰면 애너테이션의 `operation`을 계약의 작업 ID에 맞춥니다. 대상이 잘못되면 `Invalid @Shadow configuration` 메시지에서 문제 메서드와 수정 방법을 확인할 수 있습니다.
- 불변 입력과 반환값을 사용하세요. 후보에는 DB 접근, 외부 호출, 메시지 발행, 쓰기 등 부작용을 두지 않습니다. 후보가 DB를 꼭 조회해야 한다면 [DB 연결 부족을 막는 설정](#후보가-db를-조회할-때)을 먼저 적용하세요. 두 계산은 같은 인자 객체를 사용하며 후보는 요청 스레드 밖에서 비동기로 실행될 수 있습니다.
- 기본 비교기는 기존 동등성 판정을 유지합니다. 최종값이 서로 다른 같은 Java record 타입이면 `ReportCollector.Detailed`와 기본 로그에 값이 바뀐 스칼라 필드와 `null`로 바뀌거나 `null`에서 값이 생긴 필드 경로를 표시합니다. 중첩 경로는 네 구성요소까지, 탐색은 최대 64개 필드, 출력은 최대 8개 경로입니다. 다른 반환 타입에는 기존 비교 판정이 표시됩니다.
- 기본 로그는 필드 값을 숨깁니다. `shadow.differences.value-paths[0]=totalCents`는 비교하는 모든 record에서 해당 경로의 값 표시를 허용합니다. 적용되는 모든 작업에서 기록해도 되는 필드만 지정하세요. 기본형 래퍼, 문자열, enum 이름, null을 한 줄에 최대 UTF-16 코드 단위 80개로 표시합니다. 다시 숨기려면 허용 목록에서 해당 경로를 제거합니다.
- `shadow.sample-rate`는 0~1로 설정합니다. `shadow.timeout`은 `250ms`와 같은 양의 기간을 쓰고 작업자 수와 큐 크기는 양의 정수로 설정하세요. `shadow.differences.value-paths`에는 `totals.shippingCents` 같은 정확한 경로를 지정합니다. 후보 실행에 실패하면 테스트 환경에서 같은 불변 입력으로 후보 메서드를 직접 실행해 확인하세요.

## 설치

JDK 17 이상과 아래 지원 표의 Spring Boot 버전을 사용하세요. README의 전체 예제는 JDK 21에서 Boot 4.2.0을 사용합니다. Maven 3.9 이상이라면 `pom.xml`의 `<dependencies>` 안에 `0.10.2` 의존성을 추가합니다. Maven은 기본으로 Central을 사용합니다.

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

스타터를 추가하면 `shadow-core`도 자동으로 포함됩니다. Spring을 사용하지 않는 Java 앱에서는 `io.github.youdozi:shadow-core:0.10.2`만 추가할 수 있습니다. Java 코드는 기존대로 `local.shadow`와 `local.shadow.boot`에서 import합니다. [스타터 POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.10.2/shadow-spring-boot-starter-0.10.2.pom) · [코어 POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.10.2/shadow-core-0.10.2.pom)

Jackson과 OpenTelemetry 라이브러리도 함께 들어옵니다. 이미 Spring MVC를 쓰는 앱에 0.10.2 Starter를 추가했을 때 실행 JAR에 늘어난 라이브러리입니다.

| Spring Boot | Shadow 외에 추가된 라이브러리 |
| --- | --- |
| 3.5.16 | `tools.jackson.core:jackson-core` 3.1.8, `io.opentelemetry`의 `opentelemetry-api`와 `opentelemetry-context` 1.49.0 |
| 4.2.0 | `io.opentelemetry`의 `opentelemetry-api`, `opentelemetry-common`, `opentelemetry-context` 1.68.0. `jackson-core` 3.1.8은 Boot의 웹 스타터에 이미 있습니다. |

Boot 3.5.16이 쓰는 Jackson 2는 그대로 남습니다. Jackson 3은 그룹과 패키지 이름이 `tools.jackson`이라 함께 들어갑니다. 다른 Boot 버전이나 앱에서 버전을 직접 관리하면 결과가 다를 수 있으므로 `mvn dependency:tree` 또는 `gradle dependencies --configuration runtimeClasspath`로 확인하세요.

Central 의존성으로 실행 가능한 앱을 만들려면 [주문 서비스 연결](../README.md#주문-서비스-연결)과 [LOCAL 실행](../README.md#local)을 따라가세요. 수정한 스타터를 사용하려면 [로컬 소스에서 빌드하기](../README.md#로컬-소스에서-빌드하기)를 참고하세요.

## 업그레이드와 롤백

### 0.9.1로 되돌리기

1. Starter 의존성의 버전을 `0.9.1`로 바꿉니다. Core는 따라 바뀝니다. Core도 직접 선언했다면 같은 버전으로 맞춥니다.
2. `mvn clean package` 또는 `gradle clean bootJar`로 앱을 다시 빌드해 재시작합니다. 0.9.1에 있던 API와 설정만 썼다면 코드와 설정은 그대로 둡니다.
3. LOCAL만 쓴다면 원본 응답과 비교 로그가 나오는지 확인하면 끝입니다. REMOTE 확인은 필요 없습니다. REMOTE를 쓴다면 SOURCE와 TARGET을 모두 되돌리고 둘 사이의 비교도 확인합니다.

0.9.1의 시작 로그에는 `annotationComparisons`가 없습니다. 라이브러리를 완전히 빼려면 [제거하기](../README.md#제거하기)를 따르세요.

준비도 시간창을 쓴다면 되돌리기 전에 `shadow.readiness-windows.operations`의 업무 이름을 확인하세요. 0.9.1은 영문자나 숫자로 시작하고 영문자, 숫자, `_`, `.`, `:`, `-`만 쓴 80자 이하 이름만 받습니다. `com.shop.Pricing#quote` 같은 기본 업무 ID나 직접 정한 한글 이름이 목록에 하나라도 있으면 앱이 시작되지 않습니다. 이런 이름은 `@Shadow`의 `operation`(또는 코드에서 넘기는 이름)과 목록에서 함께 바꾸세요. 이름을 바꾸면 이전 시간창은 이어지지 않고 새로 쌓입니다.

### 다른 버전과 REMOTE

이 체크아웃에서 빌드한 Starter와 Core는 모두 `0.10.2`로 맞춥니다. 한 Java 파일에서 두 API를 쓰면 애너테이션은 `local.shadow.boot.annotation.Shadow`를 import하고 엔진은 `local.shadow.Shadow`로 표기하세요. REMOTE를 0.4.0으로 롤백하기 전에 양쪽 피어에 루프백 Bearer 설정을 적용하세요. 두 라이브러리를 함께 되돌리고 앱을 다시 빌드해 사용하는 모드를 검증하세요.

0.10.2는 0.10.1, 0.10.0, 0.9.1의 공개 API, 설정 키, 전송 형식과 저장 형식을 유지합니다. 0.10.0과 0.10.1은 제시간에 끝날 후보도 건너뛸 수 있으므로 0.10.2로 올리세요. 과부하에서의 후보 실행과 비율 없는 적응형 표집의 동작은 0.9.1과 다르므로 [0.10.0 이전 안내](release-0.10.0.md#한국어)와 [0.10.2 안내](release-0.10.2.md#한국어)를 확인하세요. 0.9.0으로 롤백하려면 두 라이브러리를 `0.9.0`으로 맞추고 같은 항목을 다시 확인하세요. 0.9.0 인스턴스는 종료할 때 Redis 임대를 해제하지 않고 만료될 때까지 남겨 둡니다. 0.8.0으로 롤백하려면 두 라이브러리와 기존 운영·준비도 설정을 복원한 뒤 LOCAL과 REMOTE를 재검증하고 새 분산 시간창을 확인하세요.

Maven 또는 Gradle의 Starter 의존성을 `0.10.2`로 올립니다. Core도 직접 선언했다면 두 버전을 `0.10.2`로 맞춥니다. 앱의 Boot 부모 POM 또는 BOM을 유지하세요. 라이브러리 업그레이드를 위해 Boot 메이저 버전을 바꿀 필요는 없습니다. 앱을 다시 빌드해 LOCAL을 검사하세요. REMOTE를 사용한다면 배포 전에 양쪽의 작업 ID, 계약 버전·해시, 재생 등록을 맞추고 확인하세요.

0.2.3에서 롤백할 때는 두 의존성을 0.2.2로 맞춘 뒤 LOCAL과 REMOTE를 다시 확인하세요. 0.1.3으로 롤백할 때는 이전 실행 환경과 설정도 함께 복원하세요. Central 0.1.3은 Java 21이 필요하며 Boot 4.2.0에서 검증했습니다. Java 17이나 Boot 3으로 옮겼다면 0.1.3을 실행하기 전에 이전 환경을 복원하세요. 외부 HTTP 재생을 쓰면서 순차 업그레이드 또는 롤백을 할 경우 [피어 호환성 검사](#기록재생-피어-업그레이드와-롤백)를 따르세요.

## 지원 환경

Spring Shadow 0.10.2의 `shadow-core`와 `shadow-spring-boot-starter`는 Java 17을 대상으로 합니다. Core는 Spring 없이 사용할 수 있습니다. 스타터는 Boot 3.0.13을 기준으로 컴파일합니다. Boot 3.0.0 BOM을 사용한 Maven 앱에서도 소비 검증을 통과했습니다. 저장소 예제의 기본값은 Boot 4.2.0입니다.

| Spring Boot | 검증한 JDK | 격리 소비 앱 |
| --- | --- | --- |
| 3.0.0 | 17 | Maven |
| 3.0.13 | 17 | Maven, Gradle |
| 3.1.12, 3.2.12, 3.3.13, 3.4.13 | 17 | Maven |
| 3.5.16 | 17, 21, 25 | Maven (17, 21, 25), Gradle (17, 21) |
| 4.0.10, 4.1.3 | 17 | Maven |
| 4.2.0 | 17, 21, 25 | Maven (17, 21, 25), Gradle (17, 21, 25) |

표에는 Maven 3.9.12와 Gradle 8.14.3으로 이전에 실행한 로컬 검증도 포함됩니다. CI는 Boot 3.5.16에 Gradle 8.14.6과 JDK 17·21을, Boot 4.2.0에 Gradle 9.9.4와 JDK 17·21·25를 사용합니다. Boot 3.5가 지원하는 Gradle은 7·8 계열이며, JDK 25로 Gradle을 실행하려면 9.1 이상이 필요합니다. [Boot 3.5 요구 사항](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Boot 4.2 요구 사항](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Gradle Java 호환표](https://docs.gradle.org/current/userguide/compatibility.html#java) · [Gradle 배포본 체크섬](https://gradle.org/release-checksums/)

각 Gradle CI 실행은 배포본의 SHA-256을 확인한 뒤 압축을 풀고, 현재 빌드의 Starter와 전이 의존성인 Core로 독립 주문 REST 앱을 패키징합니다. 앱에 든 두 JAR를 빌드 산출물과 바이트 단위로 대조하고, 패키징에 기록된 Boot·JDK와 실행 중인 Boot·JVM 버전을 확인합니다. 원본 HTTP 응답, LOCAL 일치·불일치, Shadow 비활성화와 같은 조합의 별도 JVM 간 REMOTE를 확인합니다. JDK 21에서는 잘못된 Boot 기대값과 JDK 17로 실행한 경우도 검출합니다. 버전이 다른 REMOTE 양방향 검증은 Maven으로 빌드한 앱을 사용합니다.

애플리케이션의 Spring Boot Maven 부모 POM·BOM 또는 Gradle 의존성 관리를 사용하세요. 소스를 적용하려면 JDK 17 이상에서 `mvn -pl shadow-spring-boot-starter -am install`을 실행하고 앱에 `local.shadow:shadow-spring-boot-starter:0.10.2`를 추가합니다. Gradle에서는 `mavenLocal { content { includeGroup("local.shadow") } }` 저장소를 추가하면 로컬 빌드를 가져올 수 있습니다. Gradle의 기본 의존성 관리를 사용하는 앱은 스타터와 함께 `implementation(platform("org.springframework.boot:spring-boot-dependencies:<사용 중인 Boot 버전>"))`을 선언합니다.

표에 없는 JDK·Boot·빌드 도구 조합은 검증 범위 밖입니다. Java 16 이하와 Spring Boot 2는 지원하지 않습니다.

Boot 3.x의 OSS 지원은 종료됐습니다. 운영에서는 보안 패치가 제공되는 Boot 계열과 해당 계열이 지원하는 JDK를 사용하세요. Boot 3.5는 상용 지원을 선택할 수 있습니다. [Spring Boot 3.0 요구 사항](https://docs.spring.io/spring-boot/docs/3.0.13/reference/htmlsingle/#getting-started.system-requirements) · [3.5 요구 사항](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [4.2 요구 사항](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Spring 지원 정책](https://spring.io/support-policy/)

### JDK 25 공개본 검증

2026년 12월 18일, macOS arm64에서 OpenJDK 25.0.2와 Spring Boot 4.2.0으로 주문 REST 앱을 빌드하고 실행했습니다. 검증 앱에는 Maven Central 좌표 `io.github.youdozi:shadow-spring-boot-starter:0.2.0` 하나를 선언했습니다. Maven 3.9.12는 빈 로컬 저장소에서, Gradle 9.9.4는 별도의 빈 사용자 홈에서 시작해 각각 Central에서 Starter와 전이 의존성인 Core 0.2.0을 받았습니다. [Starter POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.2.0/shadow-spring-boot-starter-0.2.0.pom) · [Core POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.2.0/shadow-core-0.2.0.pom)

Starter와 Core의 POM 및 JAR는 Central에서 별도로 받은 파일과 두 도구의 캐시에서 SHA-256이 일치했습니다. 두 실행 JAR의 `BOOT-INF/lib`에 포함된 Starter와 Core JAR도 아래 해시와 각각 일치했습니다.

| Maven Central JAR | SHA-256 |
| --- | --- |
| [Starter 0.2.0](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.2.0/shadow-spring-boot-starter-0.2.0.jar) | `4eef4f87f40b380f0348ea7bfe7f20f4bf846fd0d9b5b01f6d1a9b57007aeb5a` |
| [Core 0.2.0](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.2.0/shadow-core-0.2.0.jar) | `6ef5e9a5fd6f07646ae66f66f4a4dc7048edeba51f1abad457147bb935683ca7` |

각 앱에서 `POST /orders/quote`를 29회 검증했습니다. 유효 요청 9건은 HTTP 200과 원래 주문 계산의 JSON 본문을 바이트 단위로 보존했습니다. 잘못된 입력 20건은 LOCAL과 REMOTE SOURCE에서 각각 10건 모두 HTTP 400을 반환했습니다.

- LOCAL에서는 일치·불일치 비교를 확인했습니다.
- Shadow를 끈 LOCAL과 REMOTE SOURCE는 원래 응답을 반환했고 비교 보고는 0건이었습니다.
- REMOTE에서는 SOURCE와 TARGET을 별도 JVM에 띄워 일치 결과를 확인했습니다. TARGET이 멈춘 동안에도 SOURCE는 원래 응답을 먼저 반환했고, TARGET 재개 후 불일치 보고를 받았습니다. TARGET 종료 후에도 원래 응답을 보존했고 `REMOTE_TRANSPORT_FAILED`를 기록했습니다.

이 로컬 검증은 위 조합과 같은 호스트의 루프백 주문 앱에 한정됩니다. 공개 CI의 JDK 25 단계는 별도로 Boot 4.2.0과 Gradle 9.9.4를 사용해 CI 빌드 번들의 Starter와 Core를 검증합니다. [0.2.0 소스의 CI 작업 결과](https://github.com/youdozi/spring-shadow/actions/runs/49999488481/job/154122048601) · [Gradle CI 검증 재현](#gradle-ci-검증-재현)

### Gradle CI 검증 재현

깨끗한 Git 체크아웃에서 `JDK17`, `JDK21`, `JDK25`에 각 JDK의 홈 경로를 지정합니다. POSIX 셸에서 Maven 3.9 이상, Python 3.13, `curl`, `unzip`을 사용합니다. Gradle 배포본은 검증기가 내려받습니다.

```sh
work=$(mktemp -d)
mkdir "$work/source"
git archive HEAD | tar -xf - -C "$work/source"
version=$(python3 -c 'import xml.etree.ElementTree as ET; print(ET.parse("pom.xml").findtext("{*}version"))')
(
  cd "$work/source"
  export JAVA_HOME="$JDK17" PATH="$JDK17/bin:$PATH"
  python3 scripts/central/bundle.py prepare "$version"
  mvn -B -ntp -C -s .github/maven-settings.xml -Pcentral-release \
    -pl shadow-core,shadow-spring-boot-starter -am clean verify
  python3 scripts/central/bundle.py stage "$version" "$work/shadow-compatibility.zip"
)
JAVA_HOME="$JDK17" python3 scripts/verify-compatibility.py "$work/shadow-compatibility.zip" \
  --shadow-version "$version" --gradle-only --java-major 17 --boot 3.5.16 --boot 4.2.0
JAVA_HOME="$JDK21" python3 scripts/verify-compatibility.py "$work/shadow-compatibility.zip" \
  --shadow-version "$version" --gradle-only --java-major 21 --boot 3.5.16 --boot 4.2.0 \
  --wrong-java "$JDK17/bin/java"
JAVA_HOME="$JDK25" python3 scripts/verify-compatibility.py "$work/shadow-compatibility.zip" \
  --shadow-version "$version" --gradle-only --java-major 25 --boot 4.2.0
```

## 비교는 어떻게 동작하나요?

`shadow.enabled`를 생략하면 `@Shadow` 메서드는 비교하고 `Shadow.compare`는 원본만 실행합니다. `true`나 `false`를 지정하면 둘 다 그 값을 따릅니다. 비교가 켜지면 성공한 AS-IS 호출 중 표집된 호출의 후보를 유한 실행기와 큐에 제출합니다. AS-IS는 요청 스레드에서 한 번 실행되고 결과나 예외를 그대로 전달합니다. 후보 실행, 비교 판정, 보고 수집은 비동기로 진행됩니다. AS-IS가 예외를 던지면 후보를 제출하지 않습니다. `shadow.enabled=false`이면 AS-IS만 실행하고 Shadow의 advisor와 프록시 생성기를 등록하지 않습니다. `shadow.runtime-control.enabled=true`를 함께 쓰면 등록합니다.

두 계산에 불변 입력을 전달하고 비교할 결과도 불변으로 유지하세요. 요청 범위 빈이나 트랜잭션을 후보에 캡처하면 원본 호출과 같은 문맥을 기대할 수 없습니다. 별도 스레드를 만드는 후보나 비동기 반환형은 실제 비동기 작업의 완료 시간과 결과까지 계측하지 않습니다.

## LOCAL에서 적용하기

LOCAL은 한 앱에 두 구현을 두며 `shadow.role`, 대상 URL과 토큰이 필요 없습니다. 명시적 구간을 쓰려면 아래처럼 정책을 설정합니다.

```yaml
shadow:
  enabled: true
  mode: LOCAL
  final-check:
    mode: VALUE
  steps:
    discount:
      mode: BOTH
      absolute-tolerance: 5ms
      relative-tolerance: 0.20
```

```java
int price = 100;
int payable = shadow.compare("price", price,
        (input, trace) -> input - trace.step("discount", "order", () -> input / 10),
        (input, trace) -> input - trace.step("discount", "order", () -> input / 9));
```

`Trace.step`은 양쪽에 같은 구간 ID와 안정적인 반복 키를 사용합니다. 항목별 반복이 필요하면 명시적으로 키를 붙이고, 업무 데이터나 개인정보를 키로 사용하지 마세요. `@ShadowStep(name = "discount", mode = Mode.BOTH)`를 쓰려면 각 콜백이 컨테이너에서 주입받은 별도 빈의 프록시를 동기적으로 거쳐야 합니다. 자기 호출이나 직접 만든 객체는 계측되지 않습니다. 어노테이션 반복 키는 고정되므로 같은 이름을 한쪽에서 여러 번 호출하면 중복으로 집계됩니다. 같은 구간을 두 방식으로 동시에 감싸면 두 번 기록됩니다. 계약을 사용하지 않을 때 명시적 계측에는 구간 설정이 필요하며, 어노테이션 이름과 일치하는 `shadow.steps` 설정은 어노테이션의 모드와 허용치를 덮어씁니다.

공유 YAML 정책이 필요하면 `shadow.contract-location`을 지정합니다. `file:` 상대경로는 JVM 작업 디렉터리, `classpath:`는 앱 클래스패스를 기준으로 읽습니다. 계약 하나에 업무 하나를 정의하고 `Shadow.compare`에 같은 업무 ID를 전달합니다. 이때 최종·구간 정책과 허용치는 계약에서 가져옵니다. LOCAL은 Java 값에 기존 비교기를 적용하므로 YAML의 `INT64` 선언대로 Java 값을 변환하거나 입력을 검증하지 않습니다. 선택 사항인 `methodBindings`를 쓰면 양쪽 역할의 구간에 메서드 시그니처를 등록하고, `beanName`으로 싱글턴 프록시까지 확인할 수 있습니다. 바인딩 구간은 프록시가 계측해야 하며 직접 `Trace.step`을 사용하면 위반입니다. [LOCAL 계약 예제](../config/synthetic-local-order-shadow.yml)

## 주문 REST 예제로 확인하기

### 한 명령으로 검증하기

저장소 루트에서 실행합니다. Linux·macOS·WSL에서 Python 3.9 이상과 Maven 3.9 이상, JDK 17이 필요합니다. `JAVA_HOME`이 설정되어 있으면 해당 JDK를 사용하고, 비어 있으면 `PATH`에서 Java를 찾습니다. 첫 빌드 때 Maven이 의존성을 내려받을 수 있습니다.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --check --json
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

첫 명령은 도구와 버전만 확인합니다. 둘째 명령은 Boot 3 주문 예제를 빌드하고 loopback에서 합성 주문을 검증한 뒤 실행한 JVM을 종료합니다. 사전 점검부터 빌드와 HTTP 검증까지 240초로 제한하고, 이후 프로세스를 정리합니다. 셸 도구에 제한시간을 설정한다면 JSON 결과를 받을 수 있게 270초를 주세요. 실행 요청에는 데모 명령을 직접 한 번 실행한 뒤 JSON으로 결과를 확인합니다. Maven이 사용하는 모듈의 `target/`이 다시 생성되므로 같은 체크아웃에서 빌드를 동시에 실행할 때는 별도 체크아웃을 사용하세요. 외부 AI 서비스와 키는 필요 없습니다.

`--json`의 stdout은 단일 JSON 객체이며 진행 메시지는 stderr로 나갑니다. `schema_version`, `status`, `stage`, `exit_code`, `versions`, `checks`, `next_action`을 확인합니다. 완료되지 않은 검증 그룹은 `null`입니다. `checks`는 LOCAL 일치 3건, REMOTE 일치 1건, 각 모드에서 의도한 배송비 불일치 1건과 잘못된 요청의 HTTP 400 응답 10건을 확인합니다. REMOTE에서는 TARGET을 종료한 뒤에도 원래 주문 응답을 유지하며 `expected_remote_transport_failed`가 1건입니다.

종료 코드 0은 성공이며 실행이 끝나면 `stage=complete`, 사전 확인만 했다면 `stage=preflight`입니다. 2는 인수 오류, 3은 실행 환경 오류, 4는 Maven 빌드 실패, 5는 예제 검증 실패, 6은 실행 실패입니다. 124는 시간 초과, 130과 143은 중단입니다. 오류가 나면 `stage`와 `next_action`으로 확인할 범위를 좁히세요.

스킬은 소스 체크아웃과 릴리스 소스 ZIP에 포함됩니다. 소스 루트에서 저장소 스킬을 지원하는 에이전트를 열고 `$spring-shadow 주문 REST 예제를 검증해줘`처럼 호출하세요. 직접 불러올 때는 [스킬 파일](../.agents/skills/spring-shadow/SKILL.md)을 사용합니다.

#### Gemini CLI에서 스킬 찾기

Git 체크아웃이나 압축을 푼 소스 ZIP의 루트에서 `gemini skills list`를 실행하세요. Gemini CLI 0.74.1은 작업공간 신뢰 정책이 허용하고 스킬 기능이 활성화된 경우 `.agents/skills/`의 `spring-shadow`를 바로 찾습니다. 소스를 검토한 뒤 Gemini CLI에서 해당 폴더를 신뢰할지 결정하세요. [Gemini CLI 0.74.1](https://github.com/google-gemini/gemini-cli/releases/tag/v0.74.1) · [스킬 안내](https://geminicli.com/docs/cli/skills/) · [폴더 신뢰 설정](https://geminicli.com/docs/cli/trusted-folders/)

Gemini CLI 0.26.0은 `.gemini/skills/`에서 프로젝트 스킬을 찾습니다. 스킬을 바로 검색하려면 0.74.1로 업데이트하세요. Spring Shadow 0.2.3에서는 Gemini 로그인과 예제 실행 검증을 보류했습니다. 0.26.0을 계속 쓴다면 Linux·macOS·WSL에서 아래 명령으로 체크아웃이나 압축을 푼 ZIP 안의 기존 스킬을 연결할 수 있습니다. 해당 루트에서 실행하며 이미 같은 이름의 항목이 있으면 그대로 둡니다.

```sh
test ! -L .gemini && test ! -L .gemini/skills &&
mkdir -p .gemini/skills &&
test ! -e .gemini/skills/spring-shadow &&
test ! -L .gemini/skills/spring-shadow &&
ln -s ../../.agents/skills/spring-shadow .gemini/skills/spring-shadow
```

`gemini skills list`를 다시 실행해 `spring-shadow [Enabled]`를 확인하세요. 목록 조회는 로컬에서 이뤄집니다. Gemini로 예제를 실행하려면 유효한 Gemini CLI 로그인과 스킬 또는 도구가 요청하는 승인이 필요합니다. [Gemini CLI 로그인](https://geminicli.com/docs/get-started/authentication/)

### 수동으로 요청 보내기

소스 저장소 루트에서 로컬 모듈로 주문 REST 예제를 빌드한 뒤 LOCAL로 실행합니다. 기본 포트 18841을 이미 사용 중이면 `--server.port=<빈 포트>`로 바꾸고 curl URL도 맞춥니다.

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar
```

다른 터미널에서 아래 요청을 한 건씩 실행하고 로그가 찍힌 뒤 다음 요청을 보내세요. 원본은 회원에게 상품 금액의 10%를 할인하고 할인 전 50,000원부터 배송비 3,000원을 면제합니다. 후보는 할인 후 금액에 면제 기준을 적용하도록 예제에서 의도적으로 작성했습니다.

```sh
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":49999,"quantity":1,"membership":"STANDARD"}'
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":2,"membership":"MEMBER"}'
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":0,"membership":"MEMBER"}'
```

| 요청 | HTTP 응답 | 비동기 비교 로그 |
| --- | --- | --- |
| 49,999 × 1, STANDARD | 200, `{"payable":52999,"currency":"KRW"}` | `COMPARED`, 최종·할인·배송 `MATCH` |
| 25,000 × 2, MEMBER | 200, `{"payable":45000,"currency":"KRW"}` | `COMPARED`, 최종·배송 `MISMATCH`, 할인 `MATCH`. 후보는 48,000원 |
| 수량 0 | 400, 오류 응답 | 계산에 진입하지 않아 `quote-served`와 비교 로그가 없음 |

`COMPARED`는 비교를 마쳤다는 뜻입니다. 일치 여부는 `final`과 `steps`에서 확인합니다. `quote-served`와 `quote-shadow`의 순서는 스케줄링에 따라 달라질 수 있습니다. Ctrl+C로 종료하고 아래 명령으로 시작하면 같은 원본 금액을 받으며 비교 로그는 나오지 않습니다. 다시 종료한 뒤 REMOTE로 진행하세요.

```sh
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar --shadow.enabled=false
```

[컨트롤러](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderQuoteController.java) · [가격 계산](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderPricing.java) · [프로필과 빈 등록](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderRestApplication.java)

## REMOTE를 별도 JVM에서 실행하기

| 설정 | SOURCE (기존 구현) | TARGET (후보) |
| --- | --- | --- |
| 공통 | `shadow.enabled=true`, `shadow.mode=REMOTE` | 같은 값 |
| `shadow.role` | `SOURCE` | `TARGET` |
| `shadow.target.port` | 접속할 TARGET 포트, 1~65535 | loopback 수신 포트. 기본 0은 빈 포트를 배정하므로 고정 포트로 연결할 때는 SOURCE와 같은 번호 사용 |
| `SHADOW_TARGET_TOKEN` | 업무 비교 전용 토큰 | SOURCE와 같은 토큰 |
| 등록 | 시작 때 `RemoteSource.register`로 정수 필드 투영과 AS-IS 계산을 등록하고 반환된 계산의 `compare`를 호출 | 업무당 `RemoteTargetOperation` 빈 하나로 입력 복원·검증과 TO-BE 계산을 등록 |

토큰은 ASCII 영문, 숫자, 밑줄, 하이픈으로 된 32~128자입니다. 예제처럼 환경변수로 전달하세요. SOURCE의 `shadow.target.url`은 포트 설정보다 우선합니다. 평문 HTTP URL은 `127.0.0.1` 리터럴, 명시 포트와 고정 경로를 사용합니다. TARGET의 기본 바인딩은 `127.0.0.1`입니다. 이 예제의 두 JVM은 같은 호스트의 루프백에서 실행하세요.

두 역할이 동일한 `shadow.contract-location`의 계약 정의를 사용하도록 배치합니다. Starter가 만든 `RemoteContract` 빈을 사용할 수 있으며, 직접 등록한 계약도 YAML을 지정하면 검증합니다. 계약을 생략하는 기존 등록 방식은 양쪽에서 같은 업무와 스키마를 구성해야 합니다. YAML의 업무명, 명세 버전, 스키마 버전, 필드·단위·구간과 정책은 양쪽에 맞춰 배포합니다. 정규화한 명세의 버전과 SHA-256이 다르면 `REMOTE_CONTRACT_MISMATCH`입니다. 필드 전송은 등록한 이름의 부호 있는 64비트 정수로 제한됩니다. 주문 예제에서는 단가·수량·회원 코드만 보내며, 값 비교 정책은 최종 결제액, 할인, 배송비에 적용됩니다. [주문 계약](../order-rest-sample/src/main/resources/order-quote-shadow.yml) · [SOURCE 설정](../order-rest-sample/src/main/resources/application-remote-source.yml) · [TARGET 설정](../order-rest-sample/src/main/resources/application-remote-target.yml)

다음 셸 명령은 앞에서 빌드한 JAR로 TARGET의 기동을 확인한 뒤 SOURCE를 실행합니다. TARGET의 내부 포트는 18842, SOURCE의 주문 포트는 18841입니다. TARGET은 주문용 웹 앱을 실행하지 않습니다. 포트를 바꿀 때는 양쪽 `--shadow.target.port`를 같은 값으로 주고, SOURCE 주문 포트만 바꿀 때는 `--server.port`를 SOURCE에 추가합니다.

```sh
(
  set -e
  jar=order-rest-sample/target/order-rest-sample-0.10.2.jar
  SHADOW_TARGET_TOKEN=$(openssl rand -hex 32)
  export SHADOW_TARGET_TOKEN
  target_log=$(mktemp)
  java -jar "$jar" --spring.profiles.active=remote-target >"$target_log" 2>&1 &
  target_pid=$!
  trap 'kill "$target_pid" 2>/dev/null || true; wait "$target_pid" 2>/dev/null || true; rm -f "$target_log"' EXIT
  trap 'exit 130' INT
  printf 'TARGET PID %s\n' "$target_pid"

  elapsed=0
  until grep -F 'Started OrderRestApplication' "$target_log"; do
    if ! kill -0 "$target_pid" 2>/dev/null || [ "$elapsed" -ge 30 ]; then
      cat "$target_log" >&2
      exit 1
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  java -jar "$jar" --spring.profiles.active=remote-source
)
```

SOURCE의 `Tomcat started on port 18841`과 `Started OrderRestApplication`이 나온 뒤 위의 curl 세 건을 다른 터미널에서 실행합니다. 같은 HTTP 결과와 비교 판정이 나오고 비교 로그에는 `remote=true`가 붙습니다.

장애를 재현하려면 별도 터미널에서 출력된 숫자 PID를 사용해 `kill <TARGET_PID>`로 TARGET을 종료한 뒤 회원 주문을 다시 호출합니다. SOURCE는 HTTP 200과 45,000원을 반환하며 `status=REMOTE_TRANSPORT_FAILED final=- steps=[]`를 보고합니다. 정상 종료는 SOURCE 터미널에서 Ctrl+C를 누르면 됩니다. 셸이 남은 TARGET을 종료하고 임시 로그를 지웁니다.

자동 확인은 프로젝트 루트에서 `python3 order-rest-sample/scripts/verify-http.py`를 실행합니다. 빈 loopback 포트에서 LOCAL·REMOTE, HTTP 200/400, 비활성, TARGET 일시정지·재개와 종료를 확인하고 자식 JVM과 임시 로그를 정리합니다.

## 구간·시간 판정과 분모

- `VALUE`는 값, `TIME`은 시간, `BOTH`는 두 축, `OFF`는 해당 관측을 끕니다. 최종과 각 구간의 판정은 독립적입니다. 기본 값 비교는 깊은 동등성을 사용하고 `ValueComparator` 빈으로 바꿀 수 있습니다. 최종값의 비교기 키는 `null`입니다. 기본 `ReportCollector`는 고정 상태와 집계를 로그에 남기며 앱에서 교체할 수 있습니다.
- `(구간 ID, 반복 키)`가 양쪽에 정확히 하나씩 있으면 그 쌍을 비교합니다. 한쪽에만 있거나 중복이면 `MISSING`, `EXTRA`, `DUPLICATE` 같은 구조 판정으로 남기고 해당 축의 판정에서 제외합니다. 명세의 필수 구간에 한쪽이라도 관측이 없으면 `REQUIRED_STEPS_MISSING`이며, 유효한 다른 구간과 최종값은 비교할 수 있습니다. 선택 구간을 양쪽에서 생략한 요청은 그 구간의 분모나 제외 수를 늘리지 않습니다. 메서드 바인딩 위반은 `STEP_BINDING_MISMATCH`이며 해당 비교의 값·시간 집계를 건너뜁니다.
- 시간은 각 JVM의 단조 시계로 잰 경과 시간입니다. `TO-BE − AS-IS`가 절대 허용치와 `AS-IS × 상대 허용률`을 **모두 초과**할 때 퇴행입니다. 같은 값은 허용합니다. LOCAL 정책의 기본 허용치는 1ms와 20%입니다. 전체 콜백, 구간, 큐 대기 및 REMOTE HTTP 왕복은 서로 다른 측정입니다. 후보 제출부터 기한을 재고, 대기 중 만료된 후보는 시작하지 않습니다. 이미 실행 중인 후보에 대한 취소는 인터럽트 요청이며, SOURCE가 타임아웃돼도 TARGET 작업이 이미 시작됐다면 계속 실행될 수 있습니다.
- 값 일치율의 분모는 `MATCH + MISMATCH`, 시간 퇴행률의 분모는 `WITHIN_TOLERANCE + REGRESSION`입니다. 제외·오류·비활성은 별도 집계하며 빈 분모는 공란입니다. 비교기 오류, 제외된 구간, 재생 요청의 시간은 유효한 해당 축의 표본으로 사용하지 않습니다. 표집에서 생략된 건과 비교를 마치지 못한 건도 별도로 봅니다.

## 비교 규칙

불변 결과 레코드, Java 배열, 리스트에 규칙을 선언할 수 있습니다. 점으로 이은 경로는 레코드 컴포넌트, `[]`는 모든 요소, `$`는 결과 전체를 가리킵니다. 결과 자체가 배열이면 요소는 `$[]`입니다. 같은 경로는 최종값과 구간값 각각의 루트를 기준으로 평가합니다. 서로 다른 경로를 최대 64개 설정할 수 있습니다.

```yaml
shadow:
  comparison:
    rules:
      - {path: requestId, kind: IGNORE}
      - {path: totals.shippingCents, kind: NUMERIC_TOLERANCE, numeric-tolerance: 1}
      - {path: calculatedAt, kind: TIME_TOLERANCE, time-tolerance: 20ms}
      - {path: items, kind: UNORDERED}
```

Core에서는 `new ComparisonRules(List.of(Rule.ignore("requestId"), Rule.numeric("totals.shippingCents", BigDecimal.ONE), Rule.time("calculatedAt", Duration.ofMillis(20)), Rule.unordered("items")))`를 `Shadow`의 `ValueComparator`로 넘깁니다. 선언에는 `local.shadow.ComparisonRules.Rule`을 가져옵니다. Starter에 앱의 `ValueComparator` 빈이 있으면 해당 빈을 우선합니다.

숫자와 시간 허용치는 절대 차이에 적용하며 경계값을 포함합니다. 숫자는 표준 Java의 유한 숫자 타입을 지원합니다. 시간은 `Instant`, `OffsetDateTime`, `ZonedDateTime`이 나타내는 시점 또는 두 `Duration`의 차이를 비교합니다. 순서 무시는 요소를 일대일로 짝지어 허용 범위가 겹칠 때도 중복 수를 보존합니다. 순서를 무시할 배열과 리스트는 한 비교에 최대 128개 요소를 허용합니다. 평가 한도를 넘거나 레코드 컴포넌트에 접근하지 못하면 `COMPARATOR_FAILED`로 집계합니다. 지원 범위 밖의 값 형식은 기본 비교를 적용합니다. REMOTE는 SOURCE의 기존 숫자 투영 결과에 규칙을 적용합니다. 이 경우 `$` 경로의 숫자 허용치를 사용하고 양쪽 투영 계약을 맞춥니다.

로그와 집계 리포트에는 일치한 경우에도 실제 평가한 규칙 종류와 선언 경로를 남깁니다. JSON의 `applied_rules`는 리포트 한 건에 같은 규칙을 한 번만 셉니다. 결과값, 반복 키, 허용치 값은 규칙 목록에 담지 않습니다. 합성 호출을 한 뒤 예상 경로가 기록되는지 확인하세요.

## CI 품질 게이트

기존 리포트와 선택형 품질 게이트를 켜고 한 업무에 맞는 기준을 설정합니다. 비율은 0~100 단위입니다. p95 증가율 상한은 100보다 클 수 있고 개선을 요구할 때는 −100까지 음수를 사용할 수 있습니다.

```yaml
shadow:
  html-report:
    enabled: true
    quality-gate:
      enabled: true
      minimum-valid-comparisons: 30
      minimum-match-percent: 99
      maximum-error-percent: 1
      maximum-p95-increase-percent: 5
      maximum-missing-percent: 2
```

| 지표 | 포함 범위와 계산 |
| --- | --- |
| 유효 건수와 일치율 | `COMPARED` 상태, 최종 `MATCH` 또는 `MISMATCH`, 한쪽 누락이나 중복으로 제외된 구간 없음의 세 조건을 만족한 리포트를 한 건으로 셉니다. 일치율의 분모는 유효 비교입니다. |
| 오류율 | 표집된 원본의 예외와 후보 실패, 시간 초과, REMOTE 전송·프로토콜 오류 등 비교 오류를 합해 비교 기회로 나눕니다. 포화, 열린 차단기와 종료 상태로 막힌 건은 누락에 반영합니다. 수집기 실패는 별도 표시하고 그 구간은 판정 근거가 불충분합니다. |
| 비교 누락률 | 비교 기회에서 유효 비교를 뺀 건수를 비교 기회로 나눕니다. 기회에는 선택된 건과 고정 표집 뒤 적응형 표집·리포트 용량으로 제외된 건을 포함합니다. 고정 표집 제외, 비활성 호출과 생성기가 보내지 못한 요청은 분모에서 뺍니다. 오류 건도 유효 비교가 없으므로 누락률에 포함되며, 오류를 뺀 나머지는 `missing_without_error`로 표시합니다. |
| p95 증가율 | 유효한 최종 비교의 짝지은 실행 시간으로 `100 × (후보 p95 − 원본 p95) / 원본 p95`를 계산합니다. 최소 표본 기준을 충족하고 유효 비교마다 시간 쌍이 있어야 합니다. 재생 요청에는 시간 쌍이 없습니다. 원본 p95가 0이거나 쌍이 없거나 히스토그램 오차 범위가 기준을 걸치면 미확인으로 남깁니다. 큐 대기와 HTTP 왕복은 별도 지표입니다. |

부하를 중단해 원본 호출이 끝나고 미처리 리포트가 0건이 된 뒤 관리 스레드에서 `observer.writeJson(path, shadow)`를 호출합니다. 수집기 가동 시점부터 누적한 자료로 판정합니다. 기준에 닿으면 충족입니다. 확인된 위반이 있으면 `FAIL`, 확인된 위반 없이 표본이나 자료가 부족하면 `INCONCLUSIVE`, 모두 충족하면 `PASS`입니다. 일치율이 높아도 누락률을 넘으면 실패합니다. 기존 HTML 결정과 API는 기존 기준을 유지하며 품질 게이트가 실행 설정이나 트래픽을 자동 변경하지 않습니다.

```sh
mvn clean verify
python3 scripts/verify-validation-report.py --out ./validation-results
python3 scripts/check-quality-gate.py ./validation-results/local/pass.json
```

CI에는 동일한 실행에서 생성한 신뢰할 수 있는 리포트를 넘깁니다. 명령은 표준 출력에 스키마 1 JSON을 쓰고 PASS는 0, FAIL은 1, INCONCLUSIVE는 2, 리포트 누락·형식 오류·미지원 버전은 3으로 종료합니다. 샘플은 세 판정을 확인할 `empty.json`, `pass.json`, `hold.json`을 만듭니다. 전환 판단에는 입력 대표성, 후보 격리와 롤백 검증도 필요합니다.

`--timing-capacity 4 --out ./validation-histogram-results` 옵션으로 샘플을 다시 실행하면 LOCAL과 REMOTE에서 히스토그램을 확인할 수 있습니다. 정확 모드는 nearest-rank 방식으로 실제 표본을 고릅니다. 히스토그램에서는 관측 최솟값과 최댓값으로 자른 버킷의 중간값을 사용합니다. 해당 순위가 최댓값을 가리켜도 버킷 중간값은 더 작을 수 있습니다.

성공한 CI 실행에서 `shadow-quality-gates-<실행 시도 번호>`를 내려받으면 LOCAL·REMOTE와 두 시간 설정에서 Java가 만든 합성 JSON의 판정을 다시 확인할 수 있습니다. 해당 커밋의 체크아웃에서 `python3 scripts/check-quality-gate.py <다운로드한-리포트.json>`를 실행하고 바로 `$?`를 확인합니다. 파일명이 `-pass.json`, `-hold.json`, `-empty.json`으로 끝날 때 종료 코드는 각각 0, 1, 2입니다.

## 적응형 표집과 전환 준비 판정

기본 동작은 고정 표집입니다. LOCAL 또는 REMOTE SOURCE에서 `shadow.adaptive-sampling.enabled: true`를 지정하면 피드백 제어를 사용합니다. 지정하지 않은 비율은 `min-rate: 0.01`, `max-rate: 1.0`, `target-error-rate: 0.01`을 사용합니다. 모두 0~1 단위이며 `min-rate`는 0보다 커야 합니다. 0.9.1까지는 비율을 하나도 지정하지 않으면 큐 여유만 보는 0.6.1 방식을 사용했습니다. 0.10.0부터는 이때도 피드백 제어를 사용합니다.

초기 적용률은 설정한 최대 비율을 사용하며 엔진과 요청의 고정 표집 상한을 지킵니다. 대기 건수가 기한 안에 처리할 수 있는 한도에 이르면 반응하며, 최근 약 1초의 평균 유입을 기준으로 삼아 한 번의 버스트로는 비율을 내리지 않습니다. 압력이 생기면 표집으로 유입될 예상 건수와 오류 없이 처리한 실제 건수를 비교해 비율을 내립니다. 큐가 한도에 이르지 않은 상태에서 1초짜리 정상 관측 구간 세 개를 확인하면 비율을 올립니다. 오류 없이 처리하고 설정한 최대 비율보다 충분히 여유 있는 처리량을 관측하면 정상 구간 두 개 뒤에 더 큰 폭으로 회복합니다. 관측이 없거나 비교 오류율이 목표를 넘으면 회복 근거를 다시 모읍니다. 값 불일치도 처리량에는 포함되며 전환 준비도에서는 별도로 평가합니다. 최소 비율에서도 큐 한도, 리포트 용량, 기한과 차단기 승인 조건을 적용합니다. 차단기 복구 탐색은 고정 표집 상한과 보호 한도 안에서 적응형 감속을 우회할 수 있습니다.

검증 앱에는 비율 범위, 오류 목표, 판정 기준을 지정한 [adaptive 프로필](../validation-sample/src/main/resources/application-adaptive.yml)이 있습니다. 로컬로 실행한 뒤 `POST /sample/run`을 호출하면 처리가 끝난 리포트를 확인할 수 있습니다. 한 배치는 프로필의 유효 비교 100건 기준보다 적습니다.

```sh
mvn -pl validation-sample -am package
mkdir -p /tmp/shadow-readiness
java -jar validation-sample/target/validation-sample-0.10.2.jar \
  --spring.profiles.active=adaptive --sample.output=/tmp/shadow-readiness
# 앱이 시작되면 다른 터미널에서 실행합니다.
curl -fsS -X POST http://127.0.0.1:8080/sample/run
# /sample/state가 DONE을 반환하면 확인합니다.
python3 scripts/check-quality-gate.py --readiness /tmp/shadow-readiness/hold.json
```

실제 앱에서는 `shadow.html-report.enabled`와 `shadow.html-report.readiness.enabled`를 켭니다. 대표 입력이 포함된 구간을 수집한 뒤 작업을 드레인하고 `HtmlReportObserver.writeJson`으로 JSON을 저장합니다. `readiness.metrics`의 분모와 설정 기준, 사유를 함께 읽으세요. `shadow.html-report.readiness.minimum-coverage-percent`의 기본값은 100이고 `shadow.readiness-windows`의 기본값은 95이므로, 둘 다 쓴다면 값을 직접 맞추세요. 기존 `quality_gate`의 기준과 분모는 유지됩니다.

| 근거 | 계산 방법 |
| --- | --- |
| 커버리지 | 유효 비교를 전체 활성 비교 대상으로 나눕니다. 고정·적응형 비율 제외가 분모에 포함됩니다. 비활성 경로와 앱에 도달하지 않은 생성기 요청은 분모 밖입니다. |
| 일치율 | 유효 비교 중 최종값과 관측된 값 비교 구간이 모두 일치한 비율입니다. 구간 구조가 어긋나거나 쓸 수 없는 값은 유효 비교에서 빠집니다. |
| 오류율 | 선택된 원본 오류와 비교 오류를 전체 대상으로 나눕니다. 포화, 차단기, 보고 용량과 전달 실패는 각각 집계합니다. 표집되지 않은 원본 오류는 이 지표에서 관측하지 않습니다. |
| 짝지은 p95 | 같은 유효 비교 요청의 양쪽 실행 시간에서 계산합니다. 모든 유효 비교에 시간 쌍이 필요하며 근사 p95의 보수적 상한을 사용합니다. 외부 응답 재생 건에서는 실행 시간 쌍을 수집하지 않습니다. |

CI 종료 코드는 `READY` 0, 기준 위반 `NOT_READY` 1, 근거 부족 `INCONCLUSIVE` 2, 문서 오류·모순 3입니다. `READY`를 받으려면 대상과 종결 건수가 맞고, 커버리지와 유효 비교·시간 쌍 수가 기준을 충족해야 합니다. 운영자가 이 결과를 검토하고 전환을 결정합니다.

`lost_comparisons`는 고정·적응형 비율 제외를 뺀 뒤의 비교 손실입니다. 큐 생략, 시간초과, 리포트 포화와 의도적 차단기 또는 `CANDIDATE_SIDE_EFFECT_BLOCKED`를 구분해 해석하세요. HTML·JSON은 수집 시각 기준 최근 48개 UTC 시간 구간을 표시합니다. Grafana는 대상 유입 대비 유효 비교 전달률과 표집 제외 추세를 표시합니다. 이전 구간의 대기 작업이 전달되면 실시간 비율이 100%를 넘을 수 있습니다. 정산한 커버리지는 드레인 후 JSON에서 확인합니다. 리포트는 제한된 필드 경로와 상태 코드만 집계합니다. 사용자 값은 싣지 않으며, 사용자 정의 비교기도 경로에 식별자나 사용자 데이터를 담지 않습니다.

## 분산 전환 준비 시간창

LOCAL 또는 REMOTE SOURCE에서 `shadow.readiness-windows`를 활성화합니다. 비교 요청을 받은 UTC 시간창에 기회를 기록합니다. 시간창이 끝나고 정산 시간이 지나면 증거를 확정합니다. 그때까지 남은 요청은 해당 작업의 판정을 보류하게 합니다. 시간창 도중 시작한 프로세스는 그 시간창의 전체 커버리지를 증명할 수 없습니다.

0.9.0은 Redis 주 서버 세대, 멤버 임대, 시간창 근거를 한 번에 조회합니다. 기존 스크립트·키 권한에 더해 Redis ACL에서 `INFO`와 `PTTL`을 허용합니다. 저장소 장애, 멤버 이탈, 주 서버 또는 임대 소유자 변경을 감지하면 최신 응답은 `INCONCLUSIVE`가 됩니다. 전체 멤버를 다시 확인한 뒤에는 `fresh_after_ms` 이후에 시작한 완전한 창으로 판정합니다. `assessed_at_ms`는 조회 완료 시각, `generated_at_ms`는 응답 생성 시각입니다. `expires_at_ms`는 갱신 허용 시간, 가장 먼저 만료되는 임대, 다음 시간창 전환 중 앞선 시각입니다. `evidence_status`에서 근거를 사용할 수 없는 이유를 확인할 수 있습니다. REDIS 백엔드에서 `latestJson()`은 외부에 `READY`를 반환하기 전에 현재 주 서버 세대·멤버 임대·시간창 근거를 직접 재확인하며, 실패나 세대·멤버 변경 시 즉시 `INCONCLUSIVE`로 전환합니다. 원본 비교 요청 경로에는 Redis I/O를 추가하지 않습니다. 다만 장애가 발생하기 직전에 이미 조회를 마친 응답이나, 파티션 중 구 주 서버가 아직 `role:master`로 응답하는 구간에는 감지 전 0ms를 보장할 수 없으므로 전환 판단에 이 경계를 반영하세요.

정상 종료하는 REDIS 인스턴스는 자신의 임대만 삭제하고 다른 소유자의 임대는 그대로 둡니다. 따라서 같은 instance ID로 바로 다시 시작할 수 있습니다. 해제는 웹 서버가 요청을 마무리한 뒤, Spring Data Redis가 연결을 닫기 전에 진행하며 최대 1초만 기다립니다. 프로세스가 강제 종료됐거나 종료 중 Redis에 연결할 수 없으면 임대는 최대 `refresh`의 세 배가 지나 만료됩니다. 그전까지 같은 ID로 시작한 프로세스는 `store_unavailable`을 반환합니다.

```yaml
shadow:
  final-check:
    mode: BOTH
  readiness-windows:
    enabled: true
    backend: REDIS
    deployment: quote-baseline-v1-candidate-v2
    instance: shop-a
    expected-instances: [shop-a, shop-b, shop-c]
    operations: [quote]
    window: 1m
    settlement: 5s
    refresh: 1s
    history-windows: 10
    minimum-valid-comparisons: 100
    minimum-coverage-percent: 95
    minimum-match-percent: 100
    maximum-error-percent: 0
    maximum-p95-increase-percent: 5
```

그룹 안에서는 배포 이름, 인스턴스 목록, 작업 ID, 시간창, 정산 시간, 판정 기준을 맞춥니다. 실행 중인 프로세스마다 고유한 인스턴스 ID를 할당하고 시계를 동기화합니다. 원본·후보 버전이나 비교 계약을 바꾸면 배포 이름도 바꿉니다. `operations`에는 비교에 쓰는 작업 ID를 그대로 적습니다. 0.10.0부터 `@Shadow`의 기본 ID인 `클래스 이름#메서드`도 쓸 수 있습니다(예: `com.shop.Pricing#quote`). ID는 문자, 숫자, `_ $ . : # -`로 256자까지 가능합니다. 0.9.1과 그 판독기는 `#`과 `$`가 없는 80자까지만 받으므로, 되돌릴 가능성이 있으면 `@Shadow(operation = "quote")`처럼 직접 지정하세요. REMOTE 계약 이름의 규칙은 그대로이며 `A-Z a-z 0-9 _ . @ -`로 64자까지입니다. REDIS 백엔드에는 Redis 6.2 이상이 필요합니다. `spring-boot-starter-data-redis`를 추가하고 앱의 `StringRedisTemplate`을 사용합니다. 비공개 Redis에 연결하고 필요한 TLS와 인증, 명령과 연결 제한 시간을 설정합니다. Redis는 만료 키에 건수와 시간 분포를 저장합니다. 인스턴스 임대가 같은 ID의 중복 집계를 막습니다. `settlement`에는 원본·후보 실행과 리포트 전달 시간을 반영합니다. Redis 장애나 인스턴스 임대 만료 시 해당 인스턴스의 최신 판정 증거를 사용할 수 없습니다. 재시작한 인스턴스는 다시 전체 시간창을 관측해야 합니다.

단일 인스턴스는 추가 의존성 없이 `MEMORY`를 사용합니다. 재시작 후 이력이 필요하면 `FILE`과 `history-directory`를 설정합니다. 하드 링크를 지원하는 로컬 파일시스템의 비공개 디렉터리를 사용합니다. 모든 백엔드의 조회 범위는 제한됩니다. FILE은 실행 중인 인스턴스가 소유한 만료 파일을 정리하고 REDIS는 키를 만료시킵니다. 저장 항목에는 설정한 작업 ID와 건수·시간 분포가 포함됩니다. 입력·반환값, 필드 차이, 비교 ID와 인증 정보는 저장하지 않습니다.

기존 관리 경로나 배치 작업에 `ReadinessWindows`를 주입합니다. `latestJson()`은 최신 시간창을 제공하며 REDIS 백엔드에서 `READY`를 반환할 때는 현재 저장소·임대·세대 상태를 직접 재확인합니다. `historyJson(startEpochMillis)`는 호출한 관리 스레드에서 이력을 읽습니다. CI에서는 최신 응답을 받은 직후 다음 명령으로 판독합니다.

```sh
python3 scripts/check-quality-gate.py --distributed-readiness readiness.json
```

판독기는 예상 인스턴스 목록을 대조하고 건수를 합산합니다. p95는 시간 분포 버킷을 합쳐 다시 계산합니다. 이력과 만료된 응답으로는 최신 게이트를 통과할 수 없습니다. 작업별·인스턴스별로 커버리지를 확인하고, 요청이 있었던 시간창의 각 4분의 1에도 같은 커버리지 기준을 적용합니다. 미등록 작업은 `_other`로 계수되어 READY를 차단합니다. 전체 판정이 통과하더라도 개별 작업이나 인스턴스의 불일치는 통합 READY를 막습니다. 작업 내부의 세부 입력군과 외부 의존성 분기까지 대표하는지는 별도 합성 시나리오로 확인합니다.

커버리지가 낮으면 고정·적응형 비율 제외 건과 큐·리포트 용량 탈락, 후보 실패, 미정산을 비교합니다. 예를 들어 표집 상한이 50%이면 95% 커버리지 기준을 달성할 수 없습니다. 원본이 안정적인데 큐 탈락이나 타임아웃이 증가하면 `max-rate`를 낮춰 초당 유효 비교 건수가 안정되는지 확인하고 여러 시간창에 걸쳐 회복을 측정합니다. 큐가 비어 있는데 커버리지가 낮다면 상한을 올리기 전에 표집 하한·오류 목표·작업별 실패 분포를 확인합니다. 지속 과부하에서 하한을 올리면 탈락이 증가할 수 있습니다. 일부 인스턴스 증거가 없으면 임대, 버전, 호스트 상태를 점검하고 복구 후 같은 부하를 재검증합니다.

합성 Grafana 예제는 Redis와 앱 3개를 실행합니다. 한 시간창 이상 세 포트에 지속해서 요청을 보내면 `http://127.0.0.1:13000/d/spring-shadow`에서 인스턴스별 커버리지와 전환 준비도를 볼 수 있습니다.

```sh
docker compose -f distributed-sample/compose.yml --profile readiness up --build -d readiness-a readiness-b readiness-c prometheus grafana
for tick in $(seq 1 130); do
  for port in 18181 18182 18183; do
    curl -fsS "http://127.0.0.1:${port}/demo/comparison?amount=100"
  done
  sleep 1
done
curl -fsS http://127.0.0.1:18181/demo/readiness > readiness.json
```


### 운영 프로파일과 지표

합성 검증 앱을 `--spring.profiles.active=operations`로 실행하고 `POST /sample/run`을 호출하면 적응형 표집, 로컬 준비도 창, 시작 진단을 함께 확인할 수 있습니다. 리포트는 기본적으로 `${java.io.tmpdir}/spring-shadow-operations`에 저장되며 `--sample.output`으로 경로를 정할 수 있습니다. 실제 앱에서 `shadow.diagnostics.enabled=true`를 설정하면 적용된 표집 상한, 워커, 큐, 리포트 한도를 시작 로그에서 확인할 수 있습니다. `enabled`는 `Shadow.compare`에 적용되는 값이고, `annotationComparisons`는 `@Shadow` 메서드를 비교하는지 나타냅니다. 로그에는 엔드포인트, 자격 증명과 요청 값을 포함하지 않습니다.

`shadow.collection.delivery.end_to_end`는 비교 제출부터 수집기가 성공적으로 반환하기까지의 시간입니다. `shadow.collection.lost`는 캡처·리포트 용량 부족과 수집기 실패를 합산합니다. `shadow.collection.drain.undelivered`는 종료 메서드가 반환할 때 남아 있는 건수입니다. 종료할 때는 먼저 `shadow.report-drain-timeout`까지 기다립니다. 리포트가 남아 있으면 대기열을 버리고 수집기에 인터럽트를 보낸 뒤 최대 250ms를 더 기다립니다. 이렇게 버리거나 중단한 리포트는 미전달로만 집계하고 `shadow.collection.lost`에는 더하지 않습니다. 원본 호출이 아직 실행 중인 예약도 미전달에 포함되며, 그 호출은 자신의 결과를 그대로 반환합니다. Java는 인터럽트를 무시하는 수집기를 강제로 멈출 수 없습니다. 이 경우 수집기가 반환할 때까지 데몬 스레드와 처리 중이던 리포트가 남고, 미전달로 집계한 리포트가 나중에 전달될 수도 있습니다. 블로킹 수집기에는 자체 I/O 타임아웃을 설정하세요. 수집기 안에서 `close()`를 호출하면 바로 반환되며, 워커는 남은 리포트를 시간 제한 없이 처리합니다. 비교 제외와 큐 깊이를 함께 보면 다른 누락 원인을 찾을 수 있습니다. [운영 분석 스킬](../.agents/skills/spring-shadow-operations/SKILL.md)의 절차에 따라 설정 하나를 바꾸고 동일한 부하에서 확인하세요.

## 실제 서비스에 시범 적용하기

부작용이 없는 읽기나 계산 경로 한 곳에서 시작합니다. 원본 p95 증가를 어디까지 허용할지는 서비스가 미리 정합니다.

1. `shadow.sample-rate=0.01`처럼 낮은 표집률로 시작해 원본의 오류, 응답, p95가 그대로인지 확인합니다.
2. 안전을 확인하면 표집률을 단계적으로 100%까지 올리고, 그 상태로 평일 최대 부하를 겪게 합니다. 낮은 표집률에서는 큐가 거의 차지 않으므로 100%에서 생기는 문제를 볼 수 없습니다.
3. 최소 2주 동안 배포와 재시작까지 포함해 운영합니다. 끄기와 이전 버전으로 되돌리기도 실제로 한 번씩 해 봅니다.

운영하는 동안 다음 값을 기록합니다.

- 원본의 오류율과 p95. Shadow 때문에 생긴 오류나 응답 변경은 0건이어야 합니다.
- `shadow.comparison.targets` 대비 `shadow.comparison.valid`, 그리고 `shadow.outcomes`의 `TIMED_OUT`과 `SATURATED`. 유효 비교가 줄면 후보 실행 시간과 한꺼번에 들어오는 요청 수를 함께 확인합니다.
- `shadow.candidates.queue.depth`, `shadow.collection.lost`, 힙 사용량, 스레드 수

서비스 하나의 결과를 다른 서비스에 그대로 적용하지 마세요. 후보 실행 시간과 요청이 몰리는 방식이 다르면 같은 설정에서도 유효 비교율이 크게 달라집니다.

### 후보가 DB를 조회할 때

**LOCAL 후보가 원본과 같은 연결 풀을 쓰면 원본 요청이 실패할 수 있습니다.** `shadow.timeout`은 비교를 끝낼 뿐이고, 후보가 잡은 DB 연결은 조회가 끝나야 풀로 돌아갑니다. 후보가 연결을 모두 차지하면 원본은 연결을 기다리다 오류를 냅니다.

둘 중 하나를 적용하세요.

- **별도 풀:** 후보에만 쓰는 `DataSource`를 따로 만듭니다.
- **워커 수 제한:** 풀을 공유한다면 `shadow.workers`를 풀 크기에서 원본이 가장 바쁠 때 쓰는 연결 수를 뺀 값보다 작게 둡니다.

기본값인 워커 2개도 안전하다고 단정할 수 없습니다. 원본이 평소에 연결을 많이 쓰면 후보가 잡은 2개 때문에 부족해질 수 있습니다. 표집률을 올릴 때마다 풀의 사용 중인 연결 수와 대기 수(HikariCP라면 `hikaricp.connections.active`, `hikaricp.connections.pending`)를 확인하세요.

공개된 0.10.1의 LOCAL로 측정한 결과입니다. PostgreSQL 연결 4개, 초당 100건, 표집 100%, 연결 대기 제한 1초이며 조건마다 GitHub의 Linux 서버 3대에서 원본 응답 36,000건을 모두 확인했습니다. p95 증가는 같은 서버에서 Shadow 없는 앱과 번갈아 재서 구했습니다.

| 풀 | 워커 | 후보가 연결을 잡는 시간 | 원본 오류 | 원본 p95 증가 |
| --- | --- | --- | --- | --- |
| 별도 4개 | 4 | 1.5초 | 0건 | 0.1ms |
| 공유 | 2 | 1.5초 | 0건 | 0.2ms |
| 공유 | 3 | 1.5초 | 0건 | 0.2ms |
| 공유 (위험) | 4 | 1.5초 | 17,762건(49%) | 1,386ms |
| 공유 (위험) | 4 | 1.5초, PostgreSQL이 250ms에 중단 | 19건 | 501ms |
| 공유 (위험) | 4 | 0.1초 | 0건 | 189ms |
| 공유 (위험), 적응형 표집 | 4 | 0.1초 | 0건 | 75ms |

DB의 조회 시간 제한이나 적응형 표집만으로는 원본을 지키지 못했습니다. 연결이 일찍 돌아와도 대기하던 후보가 다시 차지하기 때문입니다.

이 시험에서 원본이 쓴 연결은 평균 1개 미만이었습니다. 원본이 연결을 많이 쓰는 경우, 후보 조회가 DB 서버의 CPU나 디스크에 주는 부담, 다른 DB와 연결 풀은 확인하지 않았습니다. 별도 풀을 써도 DB 서버의 부담은 줄지 않습니다. [기본 측정](https://github.com/youdozi/spring-shadow/actions/runs/51495128032) · [1.5초 측정](https://github.com/youdozi/spring-shadow/actions/runs/51519838881) · [대책별 측정](https://github.com/youdozi/spring-shadow/actions/runs/51526297843)

### 후보가 CPU를 많이 쓸 때

**후보가 CPU를 많이 쓰고 요청이 한꺼번에 몰리면 원본이 느려질 수 있습니다.** LOCAL 후보는 원본과 같은 CPU에서 실행됩니다. 이런 업무에는 다음 설정을 권장합니다.

- **워커 1개:** `shadow.workers=1`로 시작합니다. REMOTE라면 SOURCE와 TARGET에 모두 적용합니다.
- **TARGET 분리:** REMOTE의 TARGET은 원본 앱은 물론 원본이 쓰는 DB와도 CPU를 나눠 쓰지 않는 곳에 둡니다.

표집률을 낮추는 것만으로는 부족할 수 있습니다. 아래 계획 12의 LOCAL에서 워커 2개로 요청의 10%만 비교해도 원본 p95가 4.9~5.9ms 늘었습니다.

공개된 0.10.2로 후보마다 CPU를 10ms 더 쓰게 하고 측정한 원본 p95 증가입니다. 괄호 안은 유효 비교율입니다.

| 시험 계획과 부하 | LOCAL 워커 2개 | LOCAL 워커 1개 | REMOTE 워커 2개 | REMOTE 워커 1개 |
| --- | --- | --- | --- | --- |
| 계획 3: 초당 180건, 10건씩 몰림, 적응형 표집 | 2.8~4.8ms (96%) | 1.1~2.3ms (50~51%) | 5.4~8.4ms (88~97%) | 2.8~4.1ms (47~51%) |
| 계획 8: 초당 96건, 10건씩 몰림, 표집 100% | 2.7~3.3ms (100%) | 1.3~2.4ms (100%) | 6.3~7.9ms (100%) | 4.0~4.7ms (85~92%) |
| 계획 12: 초당 90건, 20건씩 몰림, 적응형 표집 | 13.1~15.3ms (100%) | 2.5~4.5ms (90%) | 7.4~10.1ms (100%) | 3.4~4.2ms (81~89%) |

**워커를 줄이면 비교도 줄 수 있습니다.** 계획 3에서는 유효 비교가 약 절반이 됐습니다. 적응형 표집은 비교할 요청을 줄였고, 표집을 100%로 고정한 계획 8의 REMOTE에서는 요청의 8~15%가 `TIMED_OUT`이 됐습니다. 원본 p95와 함께 유효 비교율도 확인하세요.

확인한 원인은 다음과 같습니다.

- **LOCAL:** 계획 12의 부하에서 Shadow 없이 같은 CPU 작업만 더해도 원본 p95가 13.8~14.5ms 늘었습니다. 후보가 CPU를 쓰는 대신 DB를 10ms 기다리면 0.6ms 이하, 같은 요청 수가 몰리지 않고 고르게 오면 약 0.3ms 이하였습니다.
- **REMOTE:** 초당 48건이 10건씩 몰릴 때 TARGET이 DB, 부하 도구와 코어 2개를 나눠 쓰면 6.5~7.2ms, TARGET에 코어 하나를 따로 주면 0.3ms 이하 늘었습니다. 늘어난 시간 중 DB와 부하 도구가 각각 얼마나 차지하는지는 나누지 못했습니다.

Boot 3.5.16, JDK 17과 GitHub의 코어 4개짜리 Linux 서버로 쟀습니다. 앱이 코어 2개를 쓰고 PostgreSQL, Redis, TARGET, 부하 도구가 나머지 2개를 나눠 썼습니다. 서버 3대에서(계획 12의 워커 2개는 6대) 서버마다 Shadow 없는 앱과 번갈아 12번씩 재서 중앙값을 구했고, 표는 서버별 중앙값의 범위입니다. 확인한 원본 응답은 모두 정확했습니다. 워커 1개와 2개를 항상 같은 서버에서 비교한 것은 아닙니다.

REMOTE 값은 **한 서버에서 코어를 나눠 쓴 결과**이며, SOURCE와 TARGET을 서로 다른 서버에 두고 재지는 않았습니다. 후보의 CPU 시간, 코어 수, 요청이 몰리는 정도가 다르면 워커 1개에서도 원본이 더 느려질 수 있으므로 서비스의 최대 부하에서 직접 확인하세요. 후보가 DB도 조회한다면 [DB 연결 기준](#후보가-db를-조회할-때)도 함께 지켜야 합니다. 워커 1개도 공유 풀의 연결 하나를 차지할 수 있습니다. [LOCAL 워커 2개](https://github.com/youdozi/spring-shadow/actions/runs/51589280339) · [LOCAL 추가 서버](https://github.com/youdozi/spring-shadow/actions/runs/51594933381) · [계획 12와 LOCAL 원인](https://github.com/youdozi/spring-shadow/actions/runs/51604265172) · [REMOTE 원인](https://github.com/youdozi/spring-shadow/actions/runs/51639523595) · [워커 1개와 REMOTE](https://github.com/youdozi/spring-shadow/actions/runs/51639666623)

## HTML과 Grafana

LOCAL 또는 REMOTE SOURCE에서 `shadow.html-report.enabled=true`를 설정합니다. `shadow.html-report.final-mode`와 `shadow.html-report.steps.<id>`를 실제 정책에 맞춥니다. 정책인 `shadow.final-check.mode`의 기본값은 `VALUE`이고 리포트의 `final-mode` 기본값은 `BOTH`입니다. 둘 다 기본값이면 시간 표본이 없어 통과할 수 없으므로, 값만 비교한다면 `final-mode: VALUE`로 설정하세요. `minimum-samples`, `minimum-match-percent`, `maximum-regression-percent`, `minimum-final-p95-improvement-percent`를 업무 기준에 맞춥니다. `HtmlReportObserver`와 `Shadow`를 주입받은 관리 코드에서 `shadow.outstandingReportCount() == 0`을 확인한 뒤, 쓰기 가능한 기존 디렉터리에 보고서를 만듭니다. 파일시스템은 원자적 파일 교체를 지원해야 합니다.

```java
var decision = observer.write(Path.of("reports", "shadow.html"), shadow);
```

보고서는 수집기 시작 이후 누계를 표시합니다. 기준을 충족하면 PASS, 기준 위반·제외·오류·전달 손실 등은 HOLD, 해당 문제가 없고 유효 표본만 부족하면 `INSUFFICIENT`(표본부족)입니다. 시간 표는 평균과 백분위를 보여 줍니다. 시간 쌍이 `timing-capacity`를 넘으면 히스토그램으로 전환하며, 근사 p95의 판정에는 보수적인 개선율 하한을 사용합니다. [오프라인 HTML 검증 예제](../validation-sample/src/main/java/local/shadow/validation/ValidationSample.java)

```sh
mvn clean verify
python3 scripts/verify-validation-report.py --out ./validation-results
```

- **HTML과 같은 스냅샷**은 발행 후 `observer.prometheusSnapshot()`이 반환하는 텍스트 전체를 관리 엔드포인트에서 `text/plain; version=0.0.4; charset=utf-8`로 제공합니다. 검증 샘플의 경로는 `/sample/snapshot`입니다. Prometheus에 이 경로를 스크레이프하도록 설정하고 [스냅샷 대시보드](../config/grafana/shadow-validation-snapshot.json)를 가져옵니다. 시간 선택의 종료 시점에 수집된 최신 스냅샷을 조회하며, 실제 수집 기간은 대시보드의 UTC 리포트 기간입니다.
- **실시간 지표**는 앱에 Spring Boot Actuator와 Micrometer Prometheus 레지스트리를 연결하고 허용된 `/actuator/prometheus`를 스크레이프합니다. [실시간 대시보드](../config/grafana/shadow-validation.json)를 가져와 데이터 소스, 서비스, 인스턴스, 구간, 기간을 고릅니다. 구간은 `final` 또는 `step.<id>`입니다. p50/p95/p99 패널에는 `shadow.metrics.execution-histogram=true`가 필요합니다. 실시간 조회창과 버킷 보간 때문에 HTML 누계와 값이 달라질 수 있습니다.

HTML을 내보내는 관리 스레드에서 `observer.writeJson(output.resolve("comparison.json"), shadow)`로 JSON도 저장할 수 있습니다. 두 형식은 종료 상태, 시간 측정 쌍, 최종 값 차이와 제외 표본을 집계합니다. `hold_reason_codes`와 `insufficient_reason_codes`에는 `hold_reasons`와 `insufficient_reasons`의 각 문장에 대응하는 영어 코드가 같은 순서로 들어 있습니다. 문장은 바뀔 수 있으므로 스크립트에서는 코드를 읽으세요. JSON의 p95 단위는 나노초이고, 계산할 분모나 시간이 없으면 `null`입니다. 유효한 경로 중 먼저 관측한 128개를 집계하고 그중 상위 10개를 표시합니다. 집계 한도를 넘은 필드 관측과 상세 필드가 없는 최종 불일치를 따로 셉니다. HTML과 JSON에는 경로와 건수만 담습니다. 상세 로그와 수집기에서 `shadow.differences.masked-paths`로 지정한 경로와 하위 경로는 허용 목록에 있어도 값을 가립니다. 자격 증명에 흔히 쓰이는 필드명도 값을 가립니다.

Micrometer는 선택 사항입니다. `shadow.metrics.enabled=false`로 자동 연동을 끌 수 있습니다. 업무 ID와 구간 ID는 각각 먼저 등록되거나 관측된 64개까지 태그로 사용하며, `shadow.metrics.max-operation-tags`와 `shadow.metrics.max-step-tags`(0–256)로 한도를 지정합니다. 한도를 넘는 업무별 메트릭은 생략하고 구간은 `scope=other`로 집계합니다. ID에는 고정된 업무 이름을 사용하고 요청 식별자나 실제 값을 넣지 마세요.

## Record & Replay와 쓰기 보호

`shadow.external-replay.enabled=true`를 켜고 외부 HTTP를 `ExternalHttp.Registration`으로 등록한 뒤, 원본과 후보가 같은 `ExternalHttp.Endpoint`를 호출하게 구성합니다. 표집된 AS-IS의 허용 응답은 비교 단위로 메모리에 기록됩니다. 후보는 같은 등록 ID·업무 키·반복 키·메서드·URI·헤더·본문을 같은 순서로 요청해 각 응답을 한 번씩 소비합니다. 일치하지 않거나 응답이 지원 범위를 벗어나면 재생이 실패하고 등록 경계에서 실제 외부 호출은 일어나지 않습니다.

정수 한 개 또는 등록 스키마에 맞는 JSON의 업무 필드를 재생할 수 있습니다. 이때 원문 바이트·헤더 전체·쿠키는 전달되지 않습니다. 스키마에 등록한 자유 문자열 값은 재생 데이터에 포함되므로 비밀이나 개인정보가 들어갈 수 있는 필드는 등록 대상에서 제외하세요. `max-records`, `max-bytes`, `max-recording-age`의 기본값은 각각 16, 4096, 30s이며 비교별 기록에 적용됩니다. `max-bytes`는 AS-IS의 HTTP 읽기 한도가 아닙니다. 재생 성공 시 값 판정은 가능하고 최종·구간 시간은 `EXCLUDED`입니다.

REMOTE 재생은 양쪽에서 `shadow.external-replay.enabled=true`와 `shadow.external-replay.remote-enabled=true`를 설정하고, 동일한 규칙·한도·응답 스키마와 `remoteAllowed=true`를 등록합니다. 이 등록은 명시 포트가 있는 `http://127.0.0.1` 주소와 업무 요청 헤더 `Accept`, `Content-Type`만 허용합니다. SOURCE는 재생 계약 확인이 필요한 비교마다 인증된 HEAD를 보냅니다. 응답이 `204`이고 계약 헤더가 일치할 때만 재생 데이터를 담은 비교 POST를 보냅니다.

다음 보호는 기본적으로 꺼져 있습니다. LOCAL 또는 REMOTE TARGET에서 필요한 경계를 설정하고 실제 연결 경로에 어댑터를 배치합니다.

```yaml
shadow:
  candidate-protection:
    blocked: [DATABASE, HTTP, MESSAGE]
```

- DB는 `CandidateDataSource`로 연결 획득을 막습니다. 조회용 연결도 차단됩니다.
- 업무 HTTP는 `CandidateHttpInterceptor`를 `RestClient` 또는 `RestTemplate`에 연결해 전송을 차단합니다.
- 메시지는 `CandidateMessagePublisher`를 쓰거나 실제 발행·제출 직전에 `CandidateExecution.check(Boundary.MESSAGE)`를 호출합니다.

후보가 차단 예외를 잡아도 감지된 차단은 `CANDIDATE_SIDE_EFFECT_BLOCKED`로 보고되며 판정 분모에서 빠집니다. REMOTE TARGET은 내부 HTTP 423으로 전달합니다. 보호는 현재 후보 스레드의 등록 경로만 적용합니다. 원본 풀, 이미 얻은 연결, 직접 만든 클라이언트, 별도 발행기와 다른 스레드에는 별도 제약이 필요합니다. 쓰기 경로는 AS-IS에 두고, 별도 실행 환경이 필요하면 전용 자격증명과 네트워크 정책을 함께 구성하세요.

```sh
mvn -pl shadow-spring-boot-starter -am \
  -Dtest=ExternalReplayIntegrationTest,ExternalJsonReplayTest,NestedJsonReplayTest,ExtendedJsonReplayTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

### 기록·재생 피어 업그레이드와 롤백

Spring Shadow 0.6.0은 0.1.3에서 사용한 재생 형식을 유지합니다. 기록된 응답에 따라 전송 형식은 v1(정수), v2(평면 JSON 객체), v3(중첩 JSON과 배열), v4(문자열·소수·null 허용 규칙이 있는 확장 JSON)로 달라집니다. 공개 `0.1.3`은 이미 v4를 지원합니다.

JDK 21, Maven 3.9 이상, Python 3, curl을 준비하고 소스 저장소 루트에서 실행합니다.

```sh
python3 scripts/verify-replay-compatibility.py
```

검증기는 Maven Central의 고정 버전 0.1.3에서 [Core JAR](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.1.3/shadow-core-0.1.3.jar)와 [Starter JAR](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.1.3/shadow-spring-boot-starter-0.1.3.jar)를 받아 고정 SHA-256, 내장 Maven 좌표, JDK 21 바이트코드를 확인합니다. Spring Boot 4.2.0과 합성 루프백 서버를 사용해 공개 SOURCE → 현재 TARGET, 현재 SOURCE → 공개 TARGET을 별도 JVM으로 실행합니다. 각 전송 형식에서 원본 반환값과 HTTP 수신 내역, 재생 결과와 시간 비교 제외, 후보 HTTP 수신 0건을 확인합니다. JSON 버전·필드·제약이 다르면 동의 단계에서 비교를 거부하고 재생 POST를 보내지 않습니다.

이 결과는 검증한 공통 계약과 한도를 유지하는 두 빌드 사이의 순차 업그레이드와 롤백에 적용됩니다. 버전이 섞여 있는 동안 작업과 응답 등록을 양쪽에서 맞추세요. 스키마 변경은 양쪽이 지원한 뒤 적용합니다. 비교가 거부되어도 원본 결과는 유지됩니다. 기록은 비교 단위로 메모리에 보관됩니다. 재시작 후 기록 복원, 다른 버전이나 JDK 조합, 등록한 HTTP 경계 밖의 부작용은 검증 범위 밖입니다.

추가 시험 3건에는 확장 JSON 검증 묶음에 사용한 v4 이전의 `spring-shadow-nested-json-source.zip`이 필요합니다(SHA-256 `5a8b557935e0369d540081a49aeb7f9e35d049f24ad586caba95c275e6801aca`). 이 소스의 Maven 버전은 `0.1.0-SNAPSHOT`이고 TARGET의 재생 판독기는 v3까지 지원합니다. 보관본이 있다면 `--prior-v3-source /path/to/spring-shadow-nested-json-source.zip`을 추가해 빌드하고 실행하세요. 현재 SOURCE의 v3 기록을 당시 TARGET에서 재생하고, 이전 등록을 가진 TARGET에서 중첩·확장 계약을 거부하는지 검사합니다. 이 보관본은 공개 [v0.1.3 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.1.3)와 별개입니다.

## Boot 3 분산 예제

Docker와 Compose가 있는 환경에서 저장소 루트 기준으로 실행합니다. 앱 컨테이너는 Boot 3.5.16과 Java 17을 사용합니다. SOURCE는 호스트 루프백 18080번, Grafana는 13000번 포트에 연결합니다. 포트가 사용 중이면 `SHADOW_DEMO_SOURCE_PORT` 또는 `SHADOW_DEMO_GRAFANA_PORT`를 내보낸 뒤 Compose와 검증기를 실행하세요. TARGET과 Prometheus는 Compose 네트워크에 있습니다.

```sh
docker compose -f distributed-sample/compose.yml up --build -d
python3 distributed-sample/verify.py --fault-demo
```

검증기는 인증된 연결 진단, AS-IS 견적, Prometheus에 수집된 최종값 불일치, Grafana 대시보드를 확인합니다. `--fault-demo`는 TARGET을 중지한 뒤 SOURCE가 기존 견적을 반환하고 전송 실패나 시간 초과를 기록하는지 확인한 후 TARGET을 다시 시작합니다. SOURCE의 `/demo/preflight`로 시작 시 연결 결과를 보고, 두 컨테이너의 로그에서 OpenTelemetry 스팬을 확인하세요. `docker compose -f distributed-sample/compose.yml down --volumes`로 예제 컨테이너와 TLS 볼륨을 정리합니다.

두 피어에 REMOTE 전용 자격 증명을 한 종류씩 동일하게 설정합니다. `shadow.target.token`은 `Authorization: Bearer`, `shadow.target.api-key`는 `X-Shadow-Api-Key`를 사용합니다. 비밀 저장소가 제공하는 설정값을 사용하세요. SOURCE는 자체 설정과 트레이스 스팬으로 Shadow 헤더를 생성합니다. TARGET은 비교 본문을 읽거나 후보를 실행하기 전에 인증합니다. 헤더 누락, 불일치, 중복, 두 종류 혼용은 HTTP 403으로 거부되며 SOURCE는 `REMOTE_AUTHENTICATION_FAILED`를 기록합니다. 0.4.0 피어와 섞어 배포할 때는 양쪽 업그레이드가 끝날 때까지 기존 루프백 HTTP와 Bearer 설정을 사용하세요.

TARGET이 루프백 밖에서 연결을 받으려면 `shadow.target.bind-address`와 `shadow.target.port`, `shadow.target.tls=true`를 설정합니다. JVM 기본 JSSE 컨텍스트에 서버 키와 인증서를 설정하세요. SOURCE는 `shadow.target.url=https://<target>:<port>/_shadow/v1/compare`와 JVM 신뢰 저장소를 사용해 인증서와 호스트 이름을 확인합니다. URL은 사용자 정보, 쿼리, fragment를 허용하지 않습니다. Compose는 `target` 이름의 단기 인증서와 임의 API Key를 전용 로컬 볼륨에 생성합니다. 다른 배포 환경에서는 해당 환경의 인증서와 신뢰 저장소를 사용하세요.

JDK 17과 21의 `HttpServer`는 응답 헤더와 본문을 따로 보내며, Linux에서는 본문이 약 40ms 늦어질 수 있습니다([JDK-6968351](https://bugs.openjdk.org/browse/JDK-6968351)). 0.10.2부터 TARGET은 시작할 때 시스템 속성 `sun.net.httpserver.nodelay`를 `true`로 설정하고 로그를 한 줄 남깁니다. JDK 23 이상에서는 설정하지 않습니다. 서버별로 켜는 방법이 없어 **같은 JVM의 다른 JDK `HttpServer`에도 적용됩니다.** 원하지 않으면 JVM을 `-Dsun.net.httpserver.nodelay=false`로 시작하세요. 직접 지정한 값은 바꾸지 않습니다. JDK는 첫 `HttpServer`를 만들 때 이 값을 한 번만 읽습니다. 앱의 다른 코드가 TARGET보다 먼저 `HttpServer`를 만들면 효과가 없고 Shadow가 이를 알아낼 수도 없으니, JVM을 `-Dsun.net.httpserver.nodelay=true`로 시작하세요.

양쪽에 `shadow.remote-connection-preparation=true`를 설정하면 SOURCE의 `RemoteSource.connectionPreparation()`에서 인증된 HEAD 연결의 결과와 시도 횟수를 볼 수 있습니다. `AUTHENTICATION_FAILED`면 자격 증명을 출력하지 않고 설정 종류와 값이 일치하는지 확인하세요. `INCOMPATIBLE`이면 TARGET에서 기능 지원과 설정을 확인하고, `FAILED`나 `TIMED_OUT`이면 호스트명·포트·연결·인증서 신뢰를 점검합니다. 연결이 성공하면 합성 요청을 보내 양쪽 계약과 실제 비교도 확인하세요.

[격리 보호 테스트](../shadow-spring-boot-starter/src/test/java/local/shadow/boot/CandidateProtectionTest.java)는 H2 파일, 루프백 결제 스텁, 메모리 메시지 수신처로 LOCAL·REMOTE 후보 실행을 확인합니다. 각 자원에는 AS-IS 동작 한 건만 도달합니다. 업무 코드가 보호 예외를 잡아도 시도는 `CANDIDATE_SIDE_EFFECT_BLOCKED`로 보고됩니다. 후보 스레드에서 보호 어댑터를 사용하는 호출이 적용 범위입니다. 래핑하지 않은 클라이언트, 파일·캐시 접근, 업무 코드가 만든 스레드는 별도 격리가 필요합니다. 쓰기가 가능한 REMOTE 후보에는 전용 자격 증명, 격리된 데이터베이스와 네트워크 접근 범위를 적용하세요.

## 주요 운영 설정

| 설정 | 기본값과 확인할 점 |
| --- | --- |
| `shadow.sample-rate` | 1.0. 요청별 `Shadow.Sampling` 확률을 주면 두 값 중 작은 확률로 한 번 추첨합니다. 0은 생략합니다. |
| `shadow.timeout`, `workers`, `queue-capacity`, `max-measured-steps` | 각각 250ms, 2, 32, 1024. REST 예제의 기한은 2s입니다. 기다린 LOCAL 후보가 남은 시간 안에 끝나기 어려우면 실행하지 않고 `TIMED_OUT`으로 집계할 수 있습니다. 그 업무의 최근 실행 중 기한을 지킨 것을 기준으로, 남은 시간 안에 끝났을 실행이 하나도 없으면 건너뜁니다. 1/4보다 적으면 아직 끝날 수 있는 다른 후보에 워커가 필요할 때, 3/4보다 적으면 이 후보를 실행하느라 기다리는 후보가 기한을 놓칠 때 건너뜁니다. 최근 실행이 모두 기한을 넘긴 업무도 끝날 수 있는 다른 후보에 자리를 내줍니다. 그래서 후보가 큐에 쌓이면 실행 횟수가 줄 수 있습니다. 차단기를 둔 업무와 REMOTE에는 적용하지 않습니다. |
| `shadow.adaptive-sampling.enabled`, `queue-reserve` | 기본 false, 대기 여유 1. LOCAL·SOURCE에서 유입과 큐 상태에 따라 후보를 생략합니다. |
| `shadow.report-capacity`, `report-drain-timeout` | 기본 `max(16, queue-capacity) + 65`, 5s. 보고는 전용 워커 하나가 전달합니다. 예약 부족은 `REPORT_CAPACITY_SKIP`입니다. `report-capture-capacity` 기본 0은 예약을 공유하며, 별도 양수 용량을 설정하면 `dynamic-report-allocation`을 선택할 수 있습니다. 메모리 버퍼는 JVM 종료 후 남지 않습니다. |
| `shadow.max-payload-bytes`, `shadow.target.replay-capacity` | 기본 65,536바이트, 32,768 UUID. TARGET은 실행 중이거나 완료 후 60초 이내에 같은 UUID를 409로 거부하고, 한도가 차면 새 요청에 503을 반환합니다. |
| `shadow.circuit-breaker.enabled`, `failure-threshold`, `open-duration` | SOURCE에서 기본 false, 3회, 1s. 연속 전송 실패로 열리면 `REMOTE_CIRCUIT_OPEN`으로 보고하고, 개방 시간이 지나면 실제 다음 표집 송신의 한 건으로 탐색합니다. 값 불일치는 전송 실패가 아닙니다. |
| `shadow.remote-head-optimization`, `remote-async-http`, `remote-connection-preparation` | 모두 기본 false. `remote-head-optimization`을 켜면 SOURCE는 HEAD 요청 객체만 재사용합니다. 재생 계약 확인이 필요한 비교마다 HEAD를 보내고, 응답이 `204`이며 계약 헤더가 일치할 때만 비교 POST를 보냅니다. `remote-async-http`는 SOURCE에 전용 HTTP I/O 실행기를 둡니다. `remote-connection-preparation`은 양쪽에서 켰을 때 인증된 연결 준비를 수행합니다. `shadow.remote-preparation-connections` 기본값은 1이고 범위는 1~16입니다. |
| `shadow.remote-preparation-timeout` | 후보 실행 제한과 별개인 시작 시 연결 진단 제한입니다. 100ms~10s를 설정할 수 있고 기본값은 `shadow.timeout`과 1s 중 작은 값입니다. Compose 예제는 TLS 시작을 위해 5s를 사용합니다. |
| `shadow.tracing.enabled` | `true`로 켜고 앱에 단일 또는 우선 `OpenTelemetry` 빈을 제공하면 요청과 비교 스팬을 생성하며 REMOTE에서 W3C `traceparent`를 전달합니다. SDK·샘플러·내보내기는 앱에서 관리합니다. |

## 런타임 제어

`shadow.enabled`는 시작할 때만 적용됩니다. 재시작 없이 비교를 끄고 켜려면 `configureRuntime`을 호출하는 코드를 미리 넣어 배포하세요.

`Shadow` 빈에 접근할 수 있는 앱 내부의 신뢰된 관리 컴포넌트에서 두 설정을 한 번에 바꿉니다.

```java
shadow.configureRuntime(new Shadow.RuntimeConfiguration(true, 0.10));
shadow.configureRuntime(new Shadow.RuntimeConfiguration(false, 0.10));
```

첫 호출은 이후 요청을 최대 10%까지 비교 대상으로 선택합니다. 요청별 비율이 더 낮으면 그 비율을 적용합니다. 둘째 호출은 신규 비교 선택을 중단하며, 이미 선택된 작업은 정상적으로 결과를 수집합니다. 비율은 0부터 1까지입니다. 두 호출은 `@Shadow`와 `Shadow.compare`에 모두 적용되므로, `shadow.enabled`를 생략한 앱에서 첫 호출을 하면 `Shadow.compare`도 비교를 시작합니다. 변경은 현재 인스턴스의 메모리에 적용됩니다. 앱에서 관리 기능을 노출한다면 기존 접근 제어와 감사를 적용하세요. 라이브러리는 네트워크 관리 엔드포인트를 제공하지 않습니다.

`shadow.enabled=false`로 시작한 앱은 `configureRuntime`으로 켜도 `@Shadow`를 비교하지 않습니다. `shadow.enabled=false`로 시작하면서 LOCAL advisor와 계약 또는 REMOTE SOURCE를 미리 구성하려면 `shadow.runtime-control.enabled=true`를 함께 설정하세요. REMOTE TARGET은 기존 시작 설정에 따라 활성화합니다. 비교와 리포트의 판정은 운영 경로를 바꾸지 않습니다.

LOCAL 업무별 차단기를 사용하려면 아래와 같이 비교 호출이나 애너테이션에 지정한 업무 ID를 정확히 적습니다.

```yaml
shadow:
  circuit-breaker:
    enabled: true
    failure-threshold: 3
    open-duration: 1s
    local-operations: [quote]
```

후보 실행 실패와 시작한 후보의 시간초과를 LOCAL 차단기 실패로 집계합니다. 차단 시간이 지나면 후보 한 건으로 회복을 확인합니다. 차단 중에도 원본을 실행하고 `LOCAL_CIRCUIT_OPEN`을 기록합니다. 값 불일치는 비교 결과로 집계합니다. 비교 기한에는 대기열 시간이 포함됩니다. 후보나 REMOTE 전송이 취소를 무시하면 실제로 끝날 때까지 스레드나 비동기 실행 슬롯을 유지합니다. SOURCE가 대기를 중단한 뒤에도 이미 시작된 후보는 TARGET의 제한된 워커를 점유할 수 있습니다. 비교에 사용하는 입력과 결과 데이터는 내부 요소까지 불변이어야 합니다. 이후 바뀔 수 있는 컬렉션이나 배열은 앱 경계에서 복사하세요.

## 격리 부하 시험

Maven과 Java 17 이상을 사용하는 개발 머신에서 체크아웃 루트를 기준으로 실행합니다. 직접 실행하는 합성 계산을 기준선으로 두고 Shadow 비활성, LOCAL 비동기, 루프백 HTTP를 사용하는 REMOTE 비동기를 비교합니다. 모든 원본 반환값을 확인하고 비교 경로는 101건마다 후보 예외나 HTTP 503을 주입합니다. 30초 예열 후 네 경로를 번갈아 부르며 1시간 동안 경로별 초당 최대 100건을 목표로 합니다.

```sh
soak_work=$(mktemp -d)
mvn -pl shadow-core -am -DskipTests package dependency:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$soak_work/classpath"
java -Xms64m -Xmx128m -cp "shadow-core/target/classes:$(cat "$soak_work/classpath")" \
  scripts/ShadowSoak.java 3600 100 > "$soak_work/results.jsonl"
```

JSON Lines 결과와 함께 커밋, JDK, 실행 머신과 동시 작업을 기록합니다. 실제 표본 수, 각 경로의 p95, 직접 실행 기준선과의 p95 차이를 확인합니다. 워커 4개, 대기열 32개, 기한 100ms를 사용하고 개별 보고서는 따로 저장하지 않습니다. 지연은 100ns 구간의 상한으로 올림하며 p95가 10ms 이상인 구간에 속하면 실측 최댓값을 상한으로 기록합니다. 추가 지연 목표는 비활성 상태 1ms, 두 비동기 경로 5ms입니다. 힙 사용량은 JVM 전체를 집계하며 GC 시점의 영향을 받습니다. 분 단위 스레드 수에는 HTTP 서버와 클라이언트도 포함되며, 별도 집계하는 Shadow 스레드는 종료 후 0이어야 합니다. 이 부하는 코어 호출 경로와 합성 전송을 측정합니다. 실제 주문 앱의 동작은 주문 REST 검증기를 사용해 확인하고, 운영 적용 여부는 해당 앱의 부하로 별도 평가하세요.

0.4.0-SNAPSHOT의 코어를 Apple M2, RAM 16GiB, macOS 27.2.1 arm64, Zulu JDK 21.0.1에서 3,600초 동안 측정했습니다. 네 경로가 각각 276,500건을 처리했습니다. 직접 실행 p95는 1.799µs였습니다. 비활성·LOCAL 비동기·REMOTE 비동기 p95는 각각 11.199µs, 52.099µs, 46.899µs였고, 기준선 대비 9.400µs, 50.300µs, 45.100µs가 추가됐습니다. 모든 원본 반환값을 보존했습니다. LOCAL은 후보 실패 2,737건과 시간초과 1건, REMOTE는 전송 실패 2,736건과 시간초과 18건을 기록했습니다. 분 단위 표본에서 JVM 사용 힙은 18.9~54.0MiB, 전체 스레드는 30~35개였습니다. Shadow 스레드는 12개를 유지했고 종료 후 0개였습니다. 이 루프백 시험의 측정 범위에서 실제 앱의 HTTP 요청 처리, 운영 트래픽, 네이티브 메모리는 빠집니다. 초반에는 로컬 빌드와 검증을 같은 머신에서 수행했습니다.

피드백 기반 표집을 검증하려면 같은 클래스패스로 `scripts/ShadowSoak.java 3600 150 adaptive`를 실행합니다. 고정·적응형 LOCAL 엔진에 동일한 합성 입력을 주고 정상, 과부하, 회복, 보호 단계를 측정합니다. 보호 단계에서는 선택한 후보가 모두 보호 대상 호출 전에 차단되는지 확인합니다. 로그에서 생성기가 보내지 못한 건, 비율 제외, 용량 생략과 종결 상태를 구분합니다. 원본 호출 p95와 짝지은 실행 p95도 기록합니다. 스케줄링 지연에 따라 실제 제공 속도는 목표보다 낮을 수 있습니다. 이 시험은 한 JVM의 라이브러리 호출 경로를 측정합니다.

### 0.8.0 부하 및 분산 검증

Linux x86_64 GitHub 호스팅 러너에서 Zulu JDK 21.0.1로 90초 사전시험과 61분 합성 LOCAL 시험을 실행했습니다. 두 비교용 JAR의 해시를 확인하고 JVM마다 별도의 CPU 두 개를 할당했습니다. 각 고정·적응형 경로는 1,220초짜리 측정 창 세 개에서 총 439,200건을 시작했습니다. 모든 측정 초에 120건, 100ms 구간마다 12건이 실제로 유입됐습니다. 슬롯 누락이나 보충, 원본 오류, 측정 창 밖에서 완료된 원본 호출은 없었습니다. 창 사이의 리포트 정산과 다음 단계 준비에는 약 250~285ms가 걸렸습니다. [워크플로와 원시 시각 기록](https://github.com/youdozi/spring-shadow/actions/runs/50628064773)

과부하에서 고정 표집은 두 JVM 모두 146,400건 중 18건을 유효 비교했습니다. 기존 0.7.0 적응형과 0.8.0 후보 적응형의 유효 비교율은 각각 52.27%, 55.40%였고 비교 시간초과는 1,745건, 1건이었습니다. 원본 호출 p95는 각각 9.30µs, 9.00µs였으며 후보는 큐 승인 단계에서 비교 716건을 건너뛰었습니다. 표집률이 95%로 돌아오는 데는 기존형 30.25초, 후보 11.65초가 걸렸습니다. 이 수치는 해당 러너의 합성 LOCAL 라이브러리 호출에서 측정했습니다.

앞서 macOS arm64에서 Zulu JDK 21.0.1로 61분 동안 같은 세 가지 표집 방식을 비교했습니다. 합성 LOCAL 부하의 목표는 모드별 초당 120건이었고 실제 유입은 약 97~102건이었습니다. 모든 원본 응답이 예상값과 일치했고 원본 오류는 0건이었습니다. 정상 구간에서는 세 방식 모두 유입된 요청을 전부 비교했습니다.

| 과부하 지표 | 고정 표집 두 대조군 | 0.7.0 적응형 | 0.8.0 후보 적응형 |
| --- | --- | --- | --- |
| 유효 비교 / 유입 | 929 / 118,797 및 934 / 118,764 | 60,907 / 118,764 | 60,089 / 118,797 |
| 유효 비교 커버리지 | 0.78~0.79% | 51.28% | 50.58% |
| 비교 시간초과 | 117,830~117,868건 | 1,001건 | 2건 |
| 원본 호출 p95 | 20.2~21.0µs | 24.4µs | 26.1µs |
| 표집률 95%까지 회복 | — | 30.4초 | 15.6초 |

후보는 0.7.0 적응형보다 빨리 회복했고 비교 시간초과가 줄었습니다. 과부하 유효 비교 커버리지는 0.70%p 낮아졌고 원본 p95는 1.7µs 늘었습니다. 짝지은 후보 실행 p95는 두 적응형 모두 약 34.5ms였습니다. 이 수치는 합성 LOCAL 라이브러리 호출에서 측정했습니다. 실제 앱의 HTTP 지연, 트래픽 구성과 전환 기준은 대표 부하로 확인하세요.

별도의 분산 시험에서는 실제 Boot 앱 3개와 Redis 7.4를 사용했습니다. 앱 인스턴스의 중단·재시작과 중복 인스턴스 ID를 검증하고, 개별 불일치가 전체 READY 판정을 무효화하는지 확인했습니다. 같은 Redis 컨테이너를 일시정지했다가 재개했을 때 원본 응답이 유지되며 준비 상태가 INCONCLUSIVE를 거쳐 READY로 회복했습니다. Redis 프로세스 재시작, 장애 조치, 영속 상태 복원은 이번 시험 범위 밖입니다.

### 공개 Central 부하 검증

검증기는 Python 3, Maven 3.9 이상, JDK 21을 사용합니다. 라이브러리와 분산 예제는 JDK 17을 지원합니다.

```sh
python3 scripts/run-shadow-load.py --central 0.8.0 --quick --out /tmp/spring-shadow-central-0.8.0.json
```

새 임시 Maven 저장소에 공개 Central의 Starter와 전이 의존성 Core를 내려받습니다. 출력은 두 JAR의 SHA-256, Boot 3.5.16, Java, OS, 단계별 건수와 지연 시간을 기록합니다. 입력은 합성 데이터이며 REMOTE는 검증기가 띄운 루프백 TARGET만 호출합니다. `--central` 없이 빌드한 예제를 사용하거나 `--jar path/to/order-sample.jar`로 따로 빌드한 기준본을 지정할 수 있습니다. `--soak-seconds 60`은 각 모드에서 초당 120건의 지속 구간을 실행한 뒤 별도의 부하·회복 구간을 측정합니다. 같은 머신에서 다른 작업을 멈추고 산출물을 차례로 검증하세요. 생성기는 동시 호출 수에 상한을 두고 요청을 보내지 못한 건과 창이 닫힌 뒤 완료한 건을 나누어 기록합니다.

공개 0.5.0의 짧은 검증에서 원본 호출 2,100건을 예정했고 2,090건을 완료했습니다. 예기치 않은 원본 오류는 0건이고, 요청 창 안에 2,076건이 끝났습니다. LOCAL 부하 구간에서 생성기가 10건을 보내지 못했고 14건은 창이 닫힌 뒤 끝났습니다. 비교 기회 손실 995건은 LOCAL 부하의 포화 420건·시간 초과 70건, REMOTE 부하의 포화 207건·시간 초과 16건·전송 실패 277건, REMOTE 부하 예열의 시간 초과 5건입니다. 개별 전송 실패의 원인을 좁히려면 SOURCE와 TARGET의 요청별 추적이 필요합니다. 각 구간 전 의도한 잘못된 원본 호출로 예외 전달도 따로 확인했습니다.

Temurin 21을 사용한 전용 Linux 러너에서 0.5.0과 0.6.0 후보는 각각 예정된 원본 호출 30,300건을 모두 요청 창 안에 완료했습니다. 예기치 않은 원본 오류, 생성기 탈락, 리포트 누락은 0건이었습니다. 모드별 60초 정상 구간에서 두 빌드 모두 LOCAL과 REMOTE 각각 7,200건을 비교했습니다. 정상 REMOTE HTTP p95는 0.5.0에서 4.597ms, 후보에서 4.592ms였습니다. 전체 비교 기회 20,200건 중 손실은 각각 4,003건과 4,002건입니다. 양쪽 모두 의도한 과부하 손실 4,000건을 포함하며, 나머지는 REMOTE 과부하 예열 중 시간 초과였습니다. 이 결과는 해당 러너에서 합성 루프백 부하를 한 번 실행한 값입니다. [격리 부하 검증](https://github.com/youdozi/spring-shadow/actions/runs/50505801048)

macOS arm64, Boot 3.5.16, Zulu JDK 21.0.1에서 공개 0.4.0의 짧은 시험은 18개 단계에서 예정한 원본 호출 2,100건 중 2,090건을 완료했고, 모두 예상값을 반환했습니다. 생성기가 4건을 건너뛰고 6건은 요청 시간 창을 놓쳤습니다. 정상 초당 50건 단계에서 LOCAL·REMOTE 각각 50건을 모두 비교했습니다. 후보 지연을 주입한 초당 500건 단계에서는 LOCAL 포화 429건·시간 초과 62건, REMOTE 포화 415건·시간 초과 54건·전송 실패 30건을 기록했습니다. 1초 회복 단계의 비교 건수는 각각 25/25건과 17/25건입니다. 다른 작업이 실행 중인 개발 머신에서 합성 루프백 트래픽을 사용한 결과입니다.

## 문제 해결

| 증상 | 확인할 곳 |
| --- | --- |
| 비교 로그가 없음 | `shadow.enabled`, 표집률, `shadow.sampling.decisions`, 보고 예약을 확인합니다. HTTP 400이나 AS-IS 예외에는 후보를 제출하지 않습니다. |
| `REQUIRED_STEPS_MISSING` 또는 `STEP_BINDING_MISMATCH` | 양쪽 계약과 실제 구간 ID, Spring 프록시 경유 여부, 메서드 및 빈 이름을 확인합니다. `COLLECTION_FAILED`라면 미등록 구간과 비교 설정도 확인합니다. |
| `REMOTE_TRANSPORT_FAILED`, `REMOTE_PROTOCOL_FAILED` 또는 `REMOTE_CONTRACT_MISMATCH` | TARGET 준비·포트·동일 토큰·loopback URL을 확인하고 양쪽 YAML 버전/정의와 등록 필드를 대조합니다. 전송 실패에는 TARGET 중단과 503도 포함됩니다. |
| `CANDIDATE_FAILED`, `TIMED_OUT`, `SATURATED` | 후보 예외, 기한, 큐 깊이와 워커 점유를 확인합니다. `TIMED_OUT`에는 기다리느라 시간이 모자라 실행하지 않은 후보도 포함되며, 리포트의 `candidateStarted`가 false입니다. 원본 HTTP 200만으로 후보 성공을 판단할 수 없습니다. |
| `REPLAY_*` 또는 `CANDIDATE_SIDE_EFFECT_BLOCKED` | 재생 스키마와 호출 키·순서를 대조합니다. 쓰기 차단이면 후보가 어느 등록 경계를 통과하는지 확인합니다. |
| HTML HOLD 또는 Grafana 공란 | 모드와 구간 ID, 유효 분모와 제외 수, 드레인과 수집기 오류, Prometheus 대상과 데이터 소스, 히스토그램 설정을 확인합니다. |

[전체 설정 예제와 세부 제약](../README.reference.ko.md) · [원본 주문 REST 예제 설명](../order-rest-sample/README.md)
