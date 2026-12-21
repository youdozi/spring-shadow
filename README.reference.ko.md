# Spring Boot Shadow 비교

소스 예제의 기본 구성은 Java 17 이상, Maven 3.9 이상, Spring Boot 4.2.0입니다. 라이브러리와 예제의 지원 범위는 [지원 환경](docs/guide.ko.md#지원-환경)에서 확인하세요. `shadow-core`는 Spring 없이 사용할 수 있고, `shadow-spring-boot-starter`는 Spring 설정, 프록시를 통한 구간 기록, 기본 수집기를 제공합니다. `order-sample`은 동일, 할인·포인트 상쇄, 배송 지연, 최종 금액 불일치 사례를 두 구간 기록 방식으로 각각 실행합니다.

```sh
mvn clean verify
java -jar order-sample/target/order-sample-0.9.0-SNAPSHOT.jar
java -jar order-sample/target/order-sample-0.9.0-SNAPSHOT.jar --shadow.enabled=false
```

## LOCAL 빠른 시작

애플리케이션에 Maven Central의 `io.github.youdozi:shadow-spring-boot-starter:0.8.0`을 추가하고 `shadow.enabled=true`를 설정합니다. 기본 모드는 LOCAL이며 최종값을 비교합니다. `Shadow`를 주입받아 원본과 후보를 넘기면 원본 반환값은 즉시 호출자에게 전달되고, 후보와 보고 수집은 비동기로 진행됩니다. 기본 로그에서 `shadow status=COMPARED`와 `mismatches`를 확인할 수 있습니다. 별도 비교기나 수집기 빈은 필요하지 않습니다.

프로젝트 루트에서 `mvn clean verify` 후 아래 코드를 `LocalQuickstart.java`로 저장해 실행할 수 있습니다.

```java
import local.shadow.Shadow;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
class LocalQuickstart {
    public static void main(String[] args) throws InterruptedException {
        SpringApplication.run(LocalQuickstart.class, args);
        Thread.currentThread().join();
    }

    @Bean
    ApplicationRunner order(Shadow shadow) {
        return args -> {
            int amount = 100;
            int payable = shadow.compare("price", () -> amount - 10, () -> amount - 11);
            System.out.println("AS-IS payable=" + payable);
        };
    }
}
```

```sh
quickstart_libs=$(mktemp -d)
unzip -q order-sample/target/order-sample-0.9.0-SNAPSHOT.jar 'BOOT-INF/lib/*' -d "$quickstart_libs"
java -cp "$quickstart_libs/BOOT-INF/lib/*" LocalQuickstart.java --shadow.enabled=true
```

출력은 `AS-IS payable=90`과 `shadow status=COMPARED ... mismatches=1`입니다. 보고가 찍히면 Ctrl+C로 종료합니다. 실행 옵션을 생략하거나 `--shadow.enabled=false`를 주면 90만 반환하고 후보와 비교 보고는 실행되지 않습니다. 예제는 비동기 로그를 볼 수 있도록 프로세스를 유지합니다. 실제 요청에서는 `shadow.compare`의 반환값을 그대로 사용합니다.

콜백에 불변 입력을 캡처하고 비교할 반환값도 불변으로 유지합니다. 두 구현은 읽기 전용 순수 계산으로 작성하고 요청 범위의 Spring 빈, 트랜잭션, 쓰기 작업을 콜백에 전달하지 않습니다. 명시적 `Trace.step` 또는 요청별 표집이 필요하면 기존 입력·트레이스 인자를 받는 오버로드를 사용합니다.

```java
return shadow.compare("order", immutableOrder, this::calculateAsIs, this::calculateToBe);

// 두 계산에서 같은 업무 구간과 반복 키를 사용합니다.
var discount = trace.step("discount", "order", () -> discountFor(order));
```

어노테이션 방식은 계산을 별도 Spring 빈의 프록시 가능한 메서드에 둡니다. `shadow.enabled=true`에서 AS-IS와 TO-BE 콜백 양쪽에서 주입받은 빈을 호출하면 별도 구간 설정 없이 해당 구간이 기록됩니다.

```java
import local.shadow.Mode;
import local.shadow.ShadowStep;
import org.springframework.stereotype.Component;

@Component
public class OrderDiscount {
    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int discountFor(int price) {
        return price / 10;
    }
}
```

Starter 기본값은 `enabled=false`, `sample-rate=1.0`, `timeout=250ms`, `workers=2`, `queue-capacity=32`, `max-measured-steps=1024`입니다. 최종 정책의 기본 모드는 `VALUE`입니다. 명시적 API에는 구간별 설정이 필요합니다. 어노테이션은 같은 이름의 `shadow.steps.<name>` 설정이 있으면 그 모드와 시간 허용치를 모두 사용하며 설정의 `OFF`는 측정을 끕니다. 구간 설정이 없으면 어노테이션 모드와 절대 허용치 1ms, 상대 허용률 20%를 사용합니다. 어노테이션의 기본 모드는 `VALUE`입니다. 구간 설정에도 필드 기본값이 적용되므로 시간 허용치만 설정한 구간의 모드는 `VALUE`입니다.

`shadow.enabled`를 생략하거나 `false`로 설정하면 Starter는 `@ShadowStep` advisor와 자동 프록시 생성기를 등록하지 않습니다. 다른 Spring AOP 설정은 계속 적용되며, `Shadow.compare`는 AS-IS를 한 번 호출합니다. 주문 샘플의 비활성 실행은 주문 계산 빈이 원래 타입으로 제공되고 두 방식의 AS-IS 결제액이 같은지 확인합니다.

```yaml
shadow:
  enabled: true
  sample-rate: 0.10
  timeout: 250ms
  final-check:
    mode: VALUE
  steps:
    discount:
      mode: BOTH
      absolute-tolerance: 5ms
      relative-tolerance: 0.20
```

AS-IS는 호출 스레드에서 한 번 실행됩니다. 표집된 성공 호출의 TO-BE는 유한 풀과 큐를 사용합니다. 후보 실행·비교 기한은 제출 시점부터 재며, 큐에서 만료된 후보는 입장하지 않습니다. 시간 판정은 단조 시계로 측정하고, 증가량이 절대 허용치와 AS-IS 시간에 대한 상대 허용치를 모두 초과할 때 퇴행입니다. 경계값은 허용합니다. 전체 시간은 콜백 외곽에서 측정하며 큐 대기와 구간 시간은 각각 기록합니다.

구간은 `(업무 ID, 반복 키)`가 양쪽에 각각 하나 있을 때 비교합니다. 구조상 누락·추가·중복과 값 불일치는 각각 표시합니다. 실행이 실패한 구간이나 비교기 오류처럼 판정하지 못한 항목은 해당 축의 제외 수로 집계합니다. 최종 범위와 구간의 값·시간 판정은 독립적입니다. `TIME`은 비교 값을 수집하지 않고 `VALUE`는 시간 판정을 하지 않습니다. `ValueComparator` 빈으로 기본 깊은 동등성 비교를 바꾸고, `ReportCollector` 빈으로 수집을 바꿀 수 있습니다. 최종 값 비교에서 비교기의 구간 키는 `null`입니다.

어노테이션의 `name`에는 공백만으로 이루어지지 않은 고정 업무 ID를 사용합니다. 반복 키는 `@ShadowStep`으로 고정되므로 한쪽 콜백에서 같은 이름을 여러 번 호출하면 중복입니다. 반복 호출을 항목별로 비교하려면 명시적 API에서 반복 키를 지정합니다. 양쪽에 한 건씩 기록된 같은 이름에서 설정 없이 서로 다른 모드를 사용하면 `COLLECTION_FAILED`로 보고합니다. 한 호출을 명시적으로도 감싸면 양쪽 방식이 각각 기록하므로 한 구간에는 한 방식만 사용합니다.

어노테이션은 표집된 `compare`의 AS-IS 콜백과 별도 스레드의 TO-BE 콜백에서 각각 동기적으로 프록시를 경유한 공개 인스턴스 메서드 호출을 기록합니다. 콜백 밖, 비활성, 표집 제외에서는 호출 결과와 예외가 그대로 전달됩니다. 중첩 비교는 각자의 구간을 기록하고, 중첩된 비활성·표집 제외 비교는 바깥 구간에 기록되지 않습니다. 일반 Spring 프록시 제약이 적용됩니다. 같은 객체 내부에서 직접 부르는 메서드, 직접 생성한 객체, CGLIB에서 재정의할 수 없는 메서드는 이 방식으로 측정할 수 없습니다. JDK 프록시에서는 인터페이스를 통해 호출합니다. 비교 문맥은 콜백이 별도로 생성한 스레드로 전파되지 않으며, 비동기 반환형의 실제 완료 시간과 값은 측정 범위 밖입니다.

기본 로그에는 고정 상태와 집계만 남습니다. 보고서에 포함될 수 있는 업무 ID와 반복 키에는 개인정보나 원본 업무 값을 넣지 않습니다. Micrometer와 단일 또는 우선 `MeterRegistry`가 있으면 `shadow.outcomes`, `shadow.collection.failures`, `shadow.checks`, `shadow.execution`, `shadow.queue`를 기록합니다. 주문 샘플은 별도 빈의 Spring 프록시를 확인하고 합성 결제액을 출력합니다. 각 방식과 사례별로 워밍업 5건과 실측 50건을 실행합니다. 평균과 p50/p95/p99, 구간별 시간 퇴행 횟수는 실측 표본만 사용하고, Micrometer에는 워밍업도 포함됩니다. 실제 시간과 퇴행 횟수는 JVM과 OS 스케줄링의 영향을 받습니다.

타임아웃과 종료는 인터럽트로 취소를 요청합니다. 인터럽트를 무시하는 후보는 실제로 반환할 때까지 실행 슬롯을 점유합니다. LOCAL과 REMOTE SOURCE는 승인 전에 수집 용량을 예약하고 별도 워커에서 보고를 전달합니다. 같은 JVM에서 실행하는 프로토타입이므로 운영 부하와 CPU·메모리 간섭은 별도로 검증해야 합니다.

## LOCAL 모드에서 Shadow Contract 사용

한 Spring 앱에서 AS-IS와 TO-BE를 비교할 때 `shadow.contract-location`에 YAML 경로를 지정하면 계약 검증이 켜집니다. `shadow.mode`의 기본값은 `LOCAL`이며 `shadow.role`, 대상 URL, 토큰은 필요하지 않습니다. 경로를 생략하면 기존 LOCAL의 구간 설정과 비교 방식을 사용합니다.

```yaml
shadow:
  enabled: true
  mode: LOCAL
  contract-location: file:config/synthetic-local-order-shadow.yml
```

`file:`의 상대 경로는 JVM 작업 디렉터리를 기준으로 읽습니다. JAR에 포함한 파일은 `classpath:/synthetic-local-order-shadow.yml`로 지정할 수 있습니다. 계약 파일 하나에 한 업무를 정의하고 `Shadow.compare`에 같은 `operation` ID를 넘깁니다. 첫 콜백은 `SOURCE`(AS-IS), 두 번째 콜백은 `TARGET`(TO-BE)입니다. 주입받은 각 구현 빈을 해당 콜백에서 호출합니다.

```java
return shadow.compare("local-order", immutableOrder,
        (input, trace) -> asIsOrders.calculate(input),
        (input, trace) -> toBeOrders.calculate(input));
```

계약 YAML의 필드, 모드, 허용치는 REMOTE와 같습니다. LOCAL의 입력과 결과는 같은 JVM에서 기존 `ValueComparator`로 비교하므로 스키마 버전, 입력 필드, `INT64` 타입 및 단위 선언을 실제 Java 객체에 대조하거나 숫자로 변환하지 않습니다. 최종·구간 모드와 허용치는 계약을 따릅니다. 측정 중 등록하지 않은 구간 ID를 사용하거나 `compare`의 업무 ID가 다르면 `COLLECTION_FAILED`로 보고합니다. 비활성일 때는 계약 파일을 읽지 않으며 비활성 또는 표집 제외 호출은 AS-IS만 실행합니다.

메서드 검증을 하려면 `methodBindings`의 두 역할에 모든 구간의 구현 클래스, 메서드, 파라미터 타입을 등록합니다. 인스턴스까지 확인할 구간에는 각 역할의 `beanName`을 추가합니다. 다음은 두 역할이 같은 구현 클래스의 별개 빈을 쓰는 주문 샘플 중 할인 구간입니다. [전체 샘플 계약](config/synthetic-local-order-shadow.yml)

```yaml
methodBindings:
  SOURCE:
    - {id: discount, class: local.shadow.sample.OrderSteps, beanName: orderSteps, method: discount, parameters: ['local.shadow.sample.OrderSample$Scenario']}
  TARGET:
    - {id: discount, class: local.shadow.sample.OrderSteps, beanName: targetOrderSteps, method: discount, parameters: ['local.shadow.sample.OrderSample$Scenario']}
```

앱은 시작할 때 두 역할의 바인딩을 검증합니다. `beanName`이 있으면 해당 컨테이너의 Spring 싱글턴 JDK 또는 CGLIB 프록시를 해석해 호출을 처리한 프록시와 참조를 비교합니다. 같은 프록시의 별칭을 쓸 수 있습니다. 클래스와 시그니처, `equals`, 반환값이 같아도 별개 프록시는 각각 다른 빈입니다. 이름을 빼면 클래스와 메서드만 확인합니다. `methodBindings` 전체를 빼면 구간 ID 기준 검증이 적용되므로 `Trace.step`도 사용할 수 있습니다.

| 상황 | 보고 결과 |
| --- | --- |
| 필수 구간이 누락됨 | `REQUIRED_STEPS_MISSING`과 빠진 방향을 기록합니다. 최종값과 다른 정상 구간은 비교하고, 빠진 구간의 활성 비교 축은 제외합니다. |
| 선택 구간이 양쪽 모두 생략됨 | 해당 구간의 판정과 누락 지표를 생성하지 않습니다. |
| 등록한 메서드와 다르거나 `Trace.step`·`Shadow.recordStep`으로 직접 계측함 | `STEP_BINDING_MISMATCH` / `METHOD` |
| 같은 메서드를 다른 빈 프록시로 호출함 | `STEP_BINDING_MISMATCH` / `BEAN_INSTANCE` |
| 메서드는 확인되지만 호출에서 싱글턴 프록시 신원을 얻을 수 없음 | `STEP_BINDING_MISMATCH` / `BEAN_IDENTITY_UNAVAILABLE` |

누락과 위반 방향은 `SOURCE`, `TARGET`, `BOTH`입니다. 바인딩 위반이 있으면 그 비교의 최종·구간 값과 실행 시간 집계를 건너뛰고, 위반 구간의 활성 축을 `EXCLUDED`로 집계합니다. Micrometer의 `shadow.required.missing`, `shadow.binding.mismatch`, `shadow.binding.mismatch.reason`에 구간·방향·원인을 기록합니다. AS-IS의 반환과 예외는 그대로 전달하며 TO-BE는 기존 비동기 실행 경로를 사용합니다.

이 설정은 Starter가 자동 구성한 `Shadow` 빈을 사용합니다. 비교 콜백 안에서 동기적으로 Spring 프록시를 거치는 호출을 검증합니다. JDK 프록시는 인터페이스에 노출된 메서드, CGLIB는 재정의할 수 있는 메서드를 사용합니다. 직접 생성한 객체나 같은 객체 안에서 부른 메서드는 계측되지 않으므로 필수 구간이면 누락으로 판정됩니다. 별도 스레드나 비동기 반환의 완료, 프로토타입·스코프 프록시·동적 타깃·중첩 프록시의 빈 신원은 검증 범위 밖입니다. 업무상 필요한 호출 횟수와 계산 의미는 별도의 기대값 테스트로 확인합니다.

```sh
mvn clean verify
java -jar order-sample/target/order-sample-0.9.0-SNAPSHOT.jar \
  --shadow.contract-location=file:config/synthetic-local-order-shadow.yml
python3 scripts/verify-local-shadow.py
```

스크립트는 단일 앱 주문에서 정상, 잘못된 빈 호출 세 방향, 필수 할인 구간 누락 세 방향을 확인합니다. 모든 사례에서 양쪽 할인은 1,000원, 최종액은 8,500원입니다. 선택 배송 구간 생략, 방향별 지표와 실행 시간 집계, 빈 이름을 뺀 메서드 전용 계약, 잘못된 YAML의 빈 이름에 대한 시작 실패, 계약을 뺀 LOCAL 및 비활성 실행도 확인합니다.

## REMOTE 모드

`shadow.enabled=true`와 `shadow.mode=REMOTE`를 양쪽에 설정합니다. 역할별 입력은 아래와 같습니다.

| 입력 | SOURCE | TARGET |
| --- | --- | --- |
| `shadow.role` | `SOURCE` | `TARGET` |
| `shadow.target.port` | 대상 포트 (1~65535). 이 포트로 고정 loopback URL을 구성합니다. | 수신 포트. 기본값 0은 빈 포트를 배정합니다. 두 JVM을 고정 포트로 연결할 때는 SOURCE와 같은 번호를 지정합니다. |
| `SHADOW_TARGET_TOKEN` | 통신 전용 토큰 | SOURCE와 같은 토큰 |
| 등록 | 시작 시 `RemoteSource.register` 한 번 | 업무당 `RemoteTargetOperation` 빈 하나 |

토큰은 ASCII 영문·숫자·밑줄·하이픈 32~128자입니다. SOURCE에는 기존의 `shadow.target.url=http://127.0.0.1:18732/_shadow/v1/compare`도 사용할 수 있습니다. 포트와 URL을 둘 다 지정하면 SOURCE는 명시한 URL을 검증하고 사용합니다. `shadow.contract-location`을 양쪽에 지정하면 파일의 업무명, 버전, 필드, 구간 목록으로 자동 구성된 `RemoteContract`를 주입받을 수 있습니다. 직접 생성한 계약을 전달하는 기존 등록 방식과 숫자 변환을 바꾼 사용자 `RemoteContract` 빈도 계속 사용할 수 있습니다. 사용자 빈이 있으면 자동 구성이 물러나며, 실제 등록 값은 YAML과 대조합니다.

`shadow.max-payload-bytes` 기본값은 65,536바이트이며 요청과 응답에 적용됩니다. `shadow.sample-rate`, `shadow.timeout`, `shadow.workers`, `shadow.queue-capacity`, `shadow.max-measured-steps`는 선택 튜닝 값입니다. 수신 용량, 회로 차단기 및 계약 파일 항목은 아래 해당 절을 참고합니다.

SOURCE는 `RemoteSource.register(contract, inputFields, baseline)`로 불변 입력 DTO에서 옮길 필드와 AS-IS 계산을 등록하고, 반환된 계산의 `compare(immutableInput)`을 호출합니다. TARGET은 같은 업무명, 스키마 버전, 허용 필드와 구간 목록으로 `RemoteTargetOperation` 빈을 등록합니다. 이 빈에는 수신 필드를 검증해 불변 DTO를 만드는 함수와 TO-BE 계산이 들어갑니다. 등록 예시는 `SourceSample.orderCalculation`과 `TargetSample.orderCalculation`에 있습니다. 전송 필드는 명시한 이름의 64비트 정수로 제한됩니다. 값 비교 기본 변환은 `Integer`와 `Long`을 `Long`으로 정규화하며, 다른 불변 반환 타입은 비교하려는 필드를 명시적으로 선택하는 숫자 변환 함수를 등록할 수 있습니다. 변환 함수는 원본 DTO를 통째로 넘기거나 정보를 숨기는 해시로 대체하는 용도가 아닙니다. 구간 반복 키에는 업무 데이터 없이 범위가 제한된 식별자만 사용합니다. 값과 시간의 모드와 허용치는 양쪽에 동일하게 배포합니다.

SOURCE의 AS-IS는 호출 스레드에서 한 번 실행됩니다. 성공하고 표집된 호출만 유한 비동기 큐에 제출됩니다. TARGET은 명시적으로 등록된 업무만 실행하고 다른 곳으로 복제하지 않습니다. 각 전송의 난수 UUID, 업무명, 메시지 버전, 업무 스키마 버전이 요청과 응답에서 일치해야 최종·구간 비교로 넘어갑니다. 잘못된 응답은 `REMOTE_PROTOCOL_FAILED`, 연결 불가 등은 `REMOTE_TRANSPORT_FAILED`, TO-BE 실패는 `CANDIDATE_FAILED`, 기한 초과는 `TIMED_OUT`입니다. 큐 초과는 `SATURATED`이고, 비교 결과나 실패는 AS-IS 응답과 예외에 영향을 주지 않습니다. 기한을 넘겨 응답이 도착해도 추가 판정을 수집하지 않습니다.

| 선택 설정 | 기본값 | 적용 |
| --- | --- | --- |
| `shadow.remote-head-optimization` | `false` | SOURCE에서 Record & Replay 계약 확인용 HEAD 요청을 재사용합니다. 계약은 요청마다 TARGET에서 확인합니다. |
| `shadow.remote-async-http` | `false` | SOURCE의 후보 워커가 HTTP 교환을 수행하고 전용 I/O 실행기가 HttpClient 내부 작업을 처리합니다. |
| `shadow.remote-connection-preparation` | `false` | 양쪽에 켜면 SOURCE가 시작 시 인증된 준비 HEAD를 보냅니다. 실행 및 비교 집계는 업무 요청부터 시작합니다. |
| `shadow.remote-preparation-connections` | `1` | SOURCE가 시도하는 연결 준비 요청 수입니다. 허용 범위는 1~16입니다. |

같은 업무 요청 안에서 `(구간 ID, 반복 키)`가 양쪽에 정확히 한 건씩 있어야 `MATCHED`입니다. 호출 순서는 달라도 됩니다. 반복 키만 바뀌면 기존 키가 `MISSING`, 새 키가 `EXTRA`이고, 한쪽에 같은 키가 두 번 있으면 `DUPLICATE`입니다. 이 구조 판정의 값·시간은 비교에서 제외됩니다. `TIME` 구간은 응답에 값 필드가 없고, `VALUE` 구간은 시간을 전송하지 않으며, `OFF`는 관측 자체를 생략합니다. ID가 일치한다는 사실만으로 업무 의미까지 입증되지는 않습니다. 같은 이름을 붙인 양쪽 코드가 어떤 입력으로 무엇을 반환하는지 검토하고 독립 기대값을 검증해야 합니다.

SOURCE의 `shadow.checks`와 `shadow.structure`는 판정을, `shadow.execution`은 측면별 최종·구간 내부 시간을 기록합니다. 두 JVM은 각자의 단조 시계로 경과 시간만 잽니다. `shadow.remote.http`는 SOURCE HTTP 요청 시작부터 응답 본문 수신까지이며 TARGET 계산 시간이 포함됩니다. `shadow.queue`는 SOURCE에서 실행 시작까지 기다린 시간입니다. TARGET의 `shadow.remote.target.captures`와 `shadow.remote.target.execution`은 자체 수집 건수와 내부 시간을 기록합니다. SOURCE 기한으로 HTTP가 중단된 건은 완결된 왕복 시간이 없을 수 있습니다. 기본 로그와 메트릭에 비교 UUID, 반복 키, 값, 비밀은 기록하지 않습니다.

### REMOTE TARGET 재전송 방지와 용량

TARGET은 인증과 계약·요청 형식 검증을 통과한 비교 UUID를 실행 전에 원자적으로 등록합니다. 실행 중인 UUID와 응답 처리 완료 후 60초가 지나지 않은 UUID는 HTTP 409로 거부합니다. 저장 공간이 꽉 차도 이 UUID들은 유지합니다. 이미 등록된 UUID는 포화 중에도 409이고 새 UUID는 실행하지 않고 HTTP 503을 반환합니다. 만료된 자리가 생기면 다음 요청에서 자동으로 다시 등록할 수 있습니다. SOURCE는 503을 `REMOTE_TRANSPORT_FAILED`로 집계하며 차단기가 활성화돼 있으면 실패 횟수에 반영합니다.

TARGET의 `shadow.target.replay-capacity` 기본값은 `32768`개이며 허용 범위는 `1..262144`입니다. 실행 중인 UUID와 완료 후 보호 중인 UUID를 합쳐 JVM당 하나의 한도를 적용합니다. 초당 성공적으로 등록되는 서로 다른 UUID 250개가 60초 유지되면 약 15,000개가 필요합니다. 기본값은 여기에 17,768개를 더 확보합니다. 설정할 때는 TARGET으로 들어오는 모든 업무와 SOURCE의 합산 부하를 기준으로 최대 60초 유입량, 동시에 응답 처리 중인 건수, 버스트를 함께 계산합니다. 예를 들어 60초간 400건/s와 순간 추가 유입 4,000건, 미완료 500건을 가정하면 약 28,500개가 필요합니다.

UUID 조회는 해시 테이블에서 수행하고, 만료 정리는 완료 순서대로 쌓인 큐의 앞에서 끝난 항목만 제거합니다. 정리는 유효한 요청의 등록 시점과 잔여 개수 지표를 읽을 때 수행합니다. 유휴 상태에 요청과 지표 조회가 모두 없으면 다음 정리까지 만료 항목의 슬롯이 메모리에 남을 수 있습니다. 한도는 UUID 개수이며 JVM 전체 힙 바이트를 제한하지 않습니다. 해시 테이블과 큐가 늘린 내부 배열은 이후 재사용할 수 있습니다. 기록은 단일 TARGET JVM 메모리에 있으므로 재시작 시 사라지고 다른 TARGET 인스턴스에는 전달되지 않습니다. 보존 기간이 지난 UUID는 다시 실행할 수 있으므로 별도의 지속적 업무 멱등성이 필요하면 업무 저장소에서 관리합니다.

Micrometer의 `shadow.remote.target.replay.entries`는 현재 등록 개수, `capacity`는 설정 한도, `peak`는 시작 후 최고 개수입니다. 같은 접두사의 `expired`는 정리한 UUID 누계, `rejected`는 사유별 거부 누계입니다. `reason=duplicate`는 HTTP 409, `reason=capacity`는 HTTP 503 결정에 해당합니다. 거부 지표는 TARGET에서 거부를 결정한 횟수이며 응답이 SOURCE에 도달했는지는 SOURCE 전송·실패 지표로 대조합니다.

### REMOTE SOURCE 회로 차단기

REMOTE SOURCE에서만 활성화할 수 있습니다. 기본값은 `enabled=false`, `failure-threshold=3`, `open-duration=1s`입니다. 실패 임계치는 1 이상, 개방 기간은 양수이며 나노초로 표현할 수 있는 기간이어야 합니다. SOURCE 앱 설정 예시는 다음과 같습니다.

```yaml
shadow:
  enabled: true
  mode: REMOTE
  role: SOURCE
  target:
    url: http://127.0.0.1:18732/_shadow/v1/compare
  circuit-breaker:
    enabled: true
    failure-threshold: 3
    open-duration: 1s
```

상태는 한 SOURCE 인스턴스 안에서 대상 URL과 등록 업무마다 독립적으로 관리하며 JVM 재시작 시 `CLOSED`에서 시작합니다. `CLOSED`에서 연속 전송 실패가 임계치에 도달하면 `OPEN`으로 전환됩니다. 유효한 원격 응답은 연속 실패 수를 0으로 초기화합니다. 개방 기간은 단조 시계로 재며, 기간이 지나면 다음 표집 요청 중 송신 직전에 승인된 한 건이 `HALF_OPEN` 탐색을 수행합니다. 탐색 성공은 `CLOSED`로, 탐색 실패는 새 개방 기간의 `OPEN`으로 전환합니다. 중립 결과는 탐색 슬롯을 반환하고 다음 표집 요청에 슬롯을 넘깁니다. 표집 요청이 없으면 상태를 관측하거나 시간이 경과하는 것만으로 탐색을 시작하지 않습니다. 애플리케이션은 차단된 후보를 보관하거나 다시 전송하지 않습니다.

| 분류 | 판정 |
| --- | --- |
| 실패 | 송신의 I/O 오류(연결 거절·연결 끊김 등), HTTP 503, 송신 시작 후 원격 응답을 기다리는 동안의 HTTP 또는 SOURCE 기한 초과 |
| 성공 | 유효하게 해석된 원격 응답. 값 불일치, 구간 퇴행, 필수 구간 누락, 바인딩 불일치 또는 로컬 비교기 오류는 이후 비교 단계에서 별도로 판정 |
| 중립 | 송신 전 만료, 큐 포화, 종료 취소, 로컬 입력 검증 실패, 계약·프로토콜 오류(인증 거절·잘못된 응답·본문 크기 초과 등), HTTP 500 후보 계산 실패, HTTP 423 후보 외부 호출 차단 |

큐에 들어가기 전과 이미 대기한 작업의 송신 직전에 상태를 확인합니다. 차단은 `REMOTE_CIRCUIT_OPEN`으로 보고하며 비교나 전송 실패 수에는 포함하지 않습니다. AS-IS는 그대로 한 번 실행되어 결과 또는 예외를 반환하고, 원격 응답은 후보 워커가 비동기로 기다립니다. 먼저 송신한 요청은 회로가 열려도 완료될 수 있으며, 이전 상태에서 송신한 건의 완료가 새 상태를 변경하지 않습니다. SOURCE 취소 이후에도 TARGET에서 이미 시작한 계산은 남을 수 있습니다.

Micrometer의 `shadow.remote.circuit.state`는 `0=CLOSED`, `1=OPEN`, `2=HALF_OPEN`을 표시합니다. `shadow.remote.circuit.transitions`는 `from`, `to` 태그별 전이 수이고 `shadow.remote.circuit.blocked`는 실제 건너뛴 후보 수입니다. 세 메트릭에는 등록 업무를 나타내는 `operation` 태그가 있습니다. `shadow.remote.http.attempts`는 차단기 설정과 무관하게 SOURCE가 HTTP 클라이언트에 송신을 넘긴 횟수를 업무별로 기록합니다. 연결 거절도 포함되며, 이 값과 TARGET 계산 진입 수는 전송 성공 여부에 따라 다를 수 있습니다.

```sh
mvn clean verify
python3 scripts/run-shadow-load.py --breaker --repeats 2 --out /tmp/shadow-breaker-load.json
```

부하 검증기는 차단기 OFF와 ON 모두 Shadow 표집을 100%로 고정합니다. 각 실행에서 같은 SOURCE와 새 loopback 포트의 TARGET을 유지하면서 워밍업, 정상(300건/s), 후보 지연(500건/s, 4초, 지연 160ms), 복구와 안정 구간(각 25건/s)을 순서대로 실행합니다. 양쪽의 워커는 2개, 큐는 4건, SOURCE 기한은 80ms이며 차단기를 켠 실행은 임계치 3건과 개방 기간 600ms를 사용합니다. 마지막에는 검증기가 시작한 TARGET만 종료해 연결 거절을 별도로 확인합니다. JSON은 각 단계의 제공·응답·드레인 시점, 처리량·p50/p95/p99, SOURCE 송신과 TARGET 진입 수, 비교·실패·차단 수, 최초 비교 수집 및 전이 관측 시점을 포함합니다. 전이 시간은 메트릭을 읽은 시점입니다. 합성 벤치마크이므로 실제 업무 트래픽의 처리량은 별도 측정이 필요합니다.

### LOCAL과 REMOTE SOURCE의 적응형 표집

기본값은 `enabled: false`입니다. 켜면 LOCAL과 REMOTE SOURCE가 각각 자기 JVM의 후보 실행기 상태에 맞춰 최종 결과와 구간을 요청 단위로 함께 표집합니다. REMOTE TARGET의 수집 방식과 전송 형식은 그대로입니다.

```yaml
shadow:
  enabled: true
  sample-rate: 1.0
  adaptive-sampling:
    enabled: true
    queue-reserve: 1
```

`sample-rate`는 표집 상한이고 `0`이면 후보를 실행하지 않습니다. `queue-reserve`는 큐에 비워둘 칸 수로 1 이상이어야 합니다. 설정에 관계없이 후보를 한 건 이상 대기시킬 수 있으며, 큐가 한 칸이면 그 한 칸을 씁니다.

고정 상한을 통과한 새 요청은 실제 큐 깊이와 동시에 AS-IS를 실행 중인 표집 요청의 예약 수를 확인합니다. 여유가 없으면 비교 자료를 수집하기 전에 생략하고, 후보가 큐에서 빠져 여유가 생기면 다음 요청을 즉시 받아들입니다. AS-IS 실행이나 원격 응답을 기다리는 동안 다른 요청의 표집 판단을 잠그지 않습니다. 비교 불일치는 표집 판단에 영향을 주지 않습니다. 등록 업무는 같은 실행기를 공유하므로 유입이 특정 시간이나 입력 유형에 몰리면 비교 표본의 분포가 전체 입력과 달라질 수 있습니다.

REMOTE 차단기가 열려 있거나 탐색 중일 때 고정 상한을 통과한 요청은 적응형 감속을 건너뜁니다. 개방 대기 중 차단된 경우 `REMOTE_CIRCUIT_OPEN`으로 기록하며, 대기가 끝난 뒤 실제 송신 직전 한 건만 탐색 승인을 받습니다. 큐에서 기한이 지나기 전 실제로 송신할 수 있어야 탐색을 시작합니다.

`shadow.sampling.rate`는 최근 64건의 적응형 승인 비율에 고정 상한을 곱한 관측값입니다. 시작 시에는 상한으로 표시합니다. 고정 추첨이나 보고 용량에서 생략됐거나 차단기가 적응형 판단을 우회한 요청은 이 계산에서 제외합니다. `shadow.sampling.adjustments`는 표시 비율이 오르거나 내린 횟수입니다. 실제 승인 여부는 각 요청 시점의 실행기 여유로 결정합니다. `shadow.candidates.submitted`, `shadow.candidates.queue.depth`, `shadow.candidates.active`는 성공적으로 실행기에 제출된 누적 건수, 현재 큐 깊이, 현재 활성 워커 수입니다.

`shadow.sampling.decisions`의 `decision=FIXED_SKIP|ADAPTIVE_SKIP|REPORT_CAPACITY_SKIP|SELECTED`는 요청별로 한 번 집계합니다. `SELECTED`에는 이후 AS-IS가 예외를 던진 요청과 차단기에 막힌 요청도 포함됩니다. `shadow.sampling.baseline.failures`는 그중 AS-IS 예외로 비교 결과가 없는 수입니다. AS-IS 예외분을 뺀 `SELECTED`는 드레인 후 `shadow.outcomes` 합계와 대응합니다. `SATURATED`, `TIMED_OUT`, `REMOTE_CIRCUIT_OPEN`, `REMOTE_TRANSPORT_FAILED`, `COMPARED` 등은 건별 종결 상태입니다. `COLLECTION_FAILED`는 비교를 위한 자료 수집 실패입니다. `shadow.remote.circuit.blocked`는 차단 종결 수와 대응하며, `shadow.remote.http.attempts`는 실제 HTTP 송신 시도를 따로 셉니다.

```sh
mvn clean verify
python3 scripts/run-shadow-load.py --adaptive --repeats 3 --out /tmp/shadow-adaptive-load.json
```

검증기는 LOCAL 한 JVM과 REMOTE 두 JVM의 loopback HTTP에서 각각 고정 100%와 적응형 상한 100%를 비교합니다. 두 실행 모두 계약과 빈 바인딩, 워커 2개, 큐 4건, SOURCE 기한 120ms를 사용합니다. 같은 합성 주문 순서로 워밍업 4초, 정상 4초, 과부하 8초, 회복 12초, 안정 4초를 한 번에 실행하고 단계별로 드레인합니다. 과부하 구간은 초당 500건, 후보 지연 12ms이고 나머지는 초당 25건입니다. 주 대조에서는 차단기를 끕니다. 별도 REMOTE 실행은 적응형과 차단기를 함께 켜고 과부하 구간의 후보 지연을 160ms로 늘려 차단, 탐색 실패, 정상 요청의 탐색 성공을 관측합니다.

JSON에는 단계별 유입과 완료 처리량, AS-IS 기대값·예외 확인, 응답 및 큐 대기의 p50/p95/p99, 표집·종결·누락 수, REMOTE HTTP와 TARGET 진입 수가 들어갑니다. 250ms 간격의 `sampling_timeline`에는 단계 시작 기준 오프셋, 관측 적용률(ppm), 큐 깊이와 활성 워커, 누적 표집·생략·제출·비교·포화·시간초과·차단·송신 수를 남깁니다. `full_rate_from_ns`는 이후 관측이 모두 100%인 첫 시점입니다. `stress_comparison`은 고정 대비 실제 비교 완료 건수의 유지율과 포화 감소율을 모드별로 합산합니다. 후보 실행에 들어간 가격·시나리오 분포를 기록하고 전체 유입 분포와의 총변동거리도 제공합니다. 운영 결과는 실제 후보 비용과 유입 패턴에 따라 달라집니다.

### 느린 보고 수집기와 종료 드레인

```yaml
shadow:
  queue-capacity: 4
  report-capacity: 81
  report-drain-timeout: 5s
```

LOCAL과 REMOTE SOURCE에서는 고정 표집을 통과한 요청이 AS-IS의 비교 자료를 수집하기 전에 용량을 확보합니다. 기본 설정에서는 AS-IS 비교 자료 수집, 후보 대기·실행, 종결 후 큐 대기와 수집기 호출이 하나의 예약을 사용합니다. 수집기는 전용 워커 하나에서 직렬 호출됩니다. AS-IS는 결과와 예외를 그대로 반환하며 수집기 처리나 원격 응답을 기다리지 않습니다. AS-IS 예외로 종결 보고가 없는 경우 즉시 예약을 반환합니다.

`report-capacity`의 기본값은 `max(16, queue-capacity) + 65`입니다. 기본 경로에서 후보 큐가 4칸이면 미완료 예약 전체가 81건으로 제한됩니다. 예약 여유가 생기면 이후 요청에서 다시 비교할 수 있습니다. 차단기가 적응형 표집을 우회하는 동안에도 보고 예약은 필요합니다.

`report-capture-capacity`의 기본값은 `0`입니다. 양수로 설정하면 AS-IS 비교 자료 수집에 별도 슬롯을 쓰고, AS-IS가 성공한 뒤 `report-capacity`에서 후보 대기부터 수집기 반환까지의 슬롯을 확보합니다. 두 단계 중 하나에서 용량이 부족하면 후보를 실행하지 않고 `REPORT_CAPACITY_SKIP`을 기록합니다. `dynamic-report-allocation`은 기본 `false`이며 별도 수집 슬롯이 있을 때 켤 수 있습니다. 활성화하면 AS-IS 수집 압력과 수집기 처리·대기 시간에 따라 두 한도를 조정합니다. 전체 한도는 두 설정값의 합입니다.

| Micrometer 메트릭 | 집계 대상 |
| --- | --- |
| `shadow.collection.outstanding` | 실행 전 예약부터 수집기 반환까지 아직 반환하지 않은 현재 예약 |
| `shadow.collection.queue.depth` | 종결 후 수집 호출을 기다리는 실제 보고 큐 깊이 |
| `shadow.collection.delivered` | 수집기 호출이 정상 반환한 누적 건수 |
| `shadow.sampling.decisions{decision=REPORT_CAPACITY_SKIP}` | AS-IS 수집 또는 후보·보고 예약에서 여유가 없어 후보를 생략한 누적 건수 |
| `shadow.collection.failures` 및 `shadow.collection.failures.by_cause{cause=collector_failed}` | 수집 호출에서 예외가 발생한 누적 건수 |
| `shadow.collection.drain.timeouts` | `close()`가 드레인 기한 안에 완료되지 않은 횟수 |

기존 `submission_rejected` 태그는 이전 버전과 대시보드 호환성을 위해 유지되며, 예약 경로에서는 0입니다. 드레인 뒤 종결 합계와 정상 반환 및 수집 오류 합계를 대조합니다. 수집기가 일부 부수 효과를 적용한 뒤 예외를 던질 수 있으므로 예외가 발생한 호출은 재시도하지 않습니다. 수집기 구현에서 추가로 비동기 작업을 시작한다면 `delivered`는 해당 수집기 메서드의 반환까지만 확인합니다.

정상 종료는 새 비교 요청의 승인을 멈추고, 이미 대기·실행 중인 후보를 취소해 `CLOSED`를 종결한 다음 수집을 기다립니다. 종료 전에 승인되어 AS-IS 실행 중인 요청도 반환 시 종결할 수 있습니다. 기본 5초의 대기가 끝나면 `close()`가 반환하며, JVM이 살아 있는 동안 워커는 이어서 보고를 전달합니다. 0은 종료 시 대기하지 않는 설정입니다. 이 버퍼는 메모리에만 유지됩니다. 수집기가 계속 반환하지 않거나 JVM이 종료되면 남은 결과의 전달은 보장할 수 없습니다. OTel SDK에는 독립적인 스팬 내보내기 큐와 수명 주기가 있으며 여기의 보고 예약에 포함되지 않습니다.

```sh
mvn clean verify
python3 scripts/run-shadow-load.py --delivery --repeats 2 --out /tmp/shadow-report-delivery.json
# 같은 조건에서 이전판과 대조하려면 별도 위치에 해제·빌드한 이전판을 지정합니다.
python3 scripts/run-shadow-load.py --delivery --delivery-baseline /tmp/previous/spring-shadow \
  --repeats 2 --out /tmp/shadow-report-delivery-paired.json
```

재현은 워밍업을 분리하고 전체 AS-IS 값과 예외, 표집 결정, 상태별 실제 수집 건수, 전달 오류와 중복을 대조합니다. REMOTE는 검증기가 시작한 별도 loopback TARGET JVM을 사용합니다. 수집기 100ms 지연, 첫 보고 보류 중 32개 동시 호출, 정상 비교, 건당 12ms로 느려진 수집기와 회복을 각각 실행합니다. OTel SDK는 이 부하 테스트에서 꺼둡니다.

### 별도 JVM 두 개로 검증

다음은 공유 계약을 주입받아 최종값만 확인하는 예제입니다. 아래 내용을 각각 `RemoteQuickstart.java`, `price-shadow.yml`로 저장합니다.

```java
import java.util.Map;

import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
class RemoteQuickstart {
    public static void main(String[] args) throws InterruptedException {
        SpringApplication.run(RemoteQuickstart.class, args);
        Thread.currentThread().join();
    }

    @Bean
    @ConditionalOnProperty(name = "shadow.role", havingValue = "SOURCE")
    ApplicationRunner order(RemoteSource source, RemoteContract contract) {
        var compare = source.<Long, Long, RuntimeException>register(contract,
                amount -> Map.of("amount", amount), (amount, trace) -> amount - 10);
        return args -> System.out.println("AS-IS payable=" + compare.compare(100L));
    }

    @Bean
    @ConditionalOnProperty(name = "shadow.role", havingValue = "TARGET")
    RemoteTargetOperation<Long, Long> candidate(RemoteContract contract) {
        return new RemoteTargetOperation<>(contract, fields -> fields.get("amount"),
                (amount, trace) -> amount - 11);
    }
}
```

```yaml
operation: price
version: 1
schemaVersion: 1
absoluteToleranceNanos: 1000000
relativeTolerance: 0.20
inputs:
  - {id: amount, type: INT64, unit: KRW}
final: {mode: VALUE, type: INT64, unit: KRW}
steps: []
```

LOCAL 예제에서 풀어 둔 의존성 경로를 사용합니다. 아래 토큰은 합성 예제 전용이며 각 실행에서 새로 만듭니다. 먼저 TARGET을 실행합니다.

```sh
export SHADOW_TARGET_TOKEN=$(openssl rand -hex 32)
export SHADOW_ENABLED=true SHADOW_MODE=REMOTE SHADOW_TARGET_PORT=18732
export SHADOW_CONTRACT_LOCATION=file:price-shadow.yml
SHADOW_ROLE=TARGET java -cp "$quickstart_libs/BOOT-INF/lib/*" RemoteQuickstart.java &
target_pid=$!
```

TARGET의 `Started RemoteQuickstart` 로그가 나오면 같은 셸에서 SOURCE를 실행합니다.

```sh
SHADOW_ROLE=SOURCE java -cp "$quickstart_libs/BOOT-INF/lib/*" RemoteQuickstart.java
```

SOURCE에서 Ctrl+C를 누른 뒤 TARGET을 종료합니다.

```sh
kill "$target_pid"
unset SHADOW_TARGET_TOKEN SHADOW_ENABLED SHADOW_MODE SHADOW_TARGET_PORT SHADOW_CONTRACT_LOCATION
```

SOURCE에서 `AS-IS payable=90`과 `shadow status=COMPARED ... mismatches=1`을 확인합니다. 이 예제는 계약을 사용하므로 경로를 설정합니다. 단순히 두 앱에서 `new RemoteContract(...)`를 직접 쓰는 방식은 계약 파일 경로가 선택 사항입니다.

기존의 구간·샘플링·지표 예제는 다음 명령으로 검증합니다.

JDK 21, Maven, Python 3가 필요합니다. 스크립트는 두 Boot JAR를 다른 JVM과 loopback 포트로 띄우고, 임시 토큰을 환경 변수로 전달하며 종료 시 두 프로세스를 정리합니다.

```sh
mvn clean verify
python3 scripts/verify-remote.py --warmup 5 --runs 25 --source-port 18731 --target-port 18732
```

배송 지연 사례에서는 TO-BE 배송 메서드에만 15ms 대기를 넣었습니다. 최종 경과 시간에도 영향이 있을 수 있습니다. 스크립트는 워밍업과 실측의 퇴행 건수를 각각 출력하고 실측에서 내부 시간, HTTP 왕복, 큐 대기를 별도로 요약합니다. Micrometer 집계에는 워밍업이 포함됩니다. 짧은 구간의 퇴행 횟수와 HTTP 왕복 시간은 JVM 워밍업과 스케줄링에 따라 달라집니다. 고정 시계 자동 테스트는 별도로 허용치 경계의 정확한 판정을 검증합니다. 순차 데모는 실제 JVM 분리와 구간별 업무 기대값을 검증하고, 동시 요청 24건과 응답 순서 강제 역전, 구간 키 변경·중복·누락 및 잘못된 응답 ID는 별도 Spring 컨텍스트 두 개가 실제 loopback HTTP로 통신하는 통합 테스트에서 검증합니다.

배송 경계의 의미는 별도 9,999원 입력으로도 확인합니다. 양쪽 배송은 2,500원, 최종액은 10,999원이며 이 요청은 실측 표본에 포함하지 않습니다.

이 전송은 로컬 검증용입니다. 대상 URL은 고정된 IPv4 loopback과 지정 경로만 허용하고, 리다이렉트·프록시·원본 요청의 인증 헤더나 쿠키 전달을 사용하지 않습니다. TARGET은 loopback에만 바인딩하고 전용 토큰을 검증합니다. 중복 ID는 실행 중과 완료 후 1분 동안 차단하며 최대 8,192건에서 입장을 제한합니다. 이 기록은 메모리에 있으므로 재시작을 넘는 재처리 방지는 보장하지 않습니다. SOURCE의 타임아웃은 TARGET에서 이미 시작한 계산을 취소하지 않습니다. 연결과 실행 풀이 제한되어도 지연된 입력이나 오래 걸리는 대상 계산은 슬롯을 점유할 수 있습니다. 운영에서는 별도로 TLS와 서비스 인증, 네트워크 정책, 요청 읽기 기한, 부하·장애·데이터 거버넌스 검증이 필요합니다. 테스트는 합성 주문만 사용하며 실제 주문, 개인정보나 인증 문맥, 쓰기 부작용이 있는 업무는 연결하지 마세요.

### 공통 Shadow Contract

계약 검증을 켜려면 두 REMOTE 앱에 각각 `shadow.contract-location=file:/절대/경로/synthetic-order-shadow.yml`을 설정합니다. 상대 경로는 JVM의 작업 디렉터리를 기준으로 읽습니다. JAR에 명세를 포함했다면 `classpath:/synthetic-order-shadow.yml`도 사용할 수 있습니다. 이 설정을 생략하면 기존 REMOTE 등록과 전송 방식을 사용합니다. 비활성 상태에서는 명세를 읽지 않습니다.

각 앱은 시작할 때 YAML 한 문서를 읽고 로컬에 등록한 업무명, 스키마 버전, 입력 필드 ID, 구간 ID 목록과 대조합니다. YAML에서 자동 구성한 `RemoteContract` 빈을 쓰면 이 목록을 Java 코드에 다시 선언할 필요가 없습니다. SOURCE는 시작 과정에서 `RemoteSource.register`를 한 번 호출하고 TARGET은 `RemoteTargetOperation` 빈을 하나 등록합니다. 계약 파일 하나가 업무 하나를 정의합니다. 누락되거나 알 수 없는 필드, 중복 ID, 지원하지 않는 타입·모드와 잘못된 허용치는 시작 오류입니다. 시작 검증은 해당 구간이 실제 요청에서 호출되었는지 검사하지 않습니다.

재현에 사용하는 [공유 명세](config/synthetic-order-shadow.yml)의 일부 필드는 아래 예와 같습니다.

```yaml
operation: synthetic-order
version: 1
schemaVersion: 1
absoluteToleranceNanos: 1000000
relativeTolerance: 0.20
inputs:
  - {id: price, type: INT64, unit: KRW}
  - {id: scenario, type: INT64, unit: code}
final: {mode: BOTH, type: INT64, unit: KRW}
steps:
  - {id: discount, required: true, mode: BOTH, type: INT64, unit: KRW}
  - {id: points, required: true, mode: BOTH, type: INT64, unit: KRW}
  - {id: shipping, required: true, mode: BOTH, type: INT64, unit: KRW}
  - {id: scenario, required: false, mode: TIME, type: NONE, unit: ns}
```

- `version`은 명세의 버전이며 `schemaVersion`은 기존 REMOTE 입력 스키마 버전입니다. 모두 양의 32비트 정수입니다.
- `VALUE`와 `BOTH`의 비교 값 및 입력 필드는 부호 있는 64비트 정수(`INT64`)입니다. 기존 숫자 변환 API는 값 비교에 계속 사용할 수 있습니다. `TIME`은 `type: NONE, unit: ns`를 요구하며 업무 값을 전송하거나 비교하지 않습니다. 지정한 업무 단위는 그대로 대조하며 자동 환산은 하지 않습니다.
- 계약을 켜면 `@ShadowStep`과 명시적 `Trace.step`의 모드는 구간 ID로 명세에서 결정합니다. 최종 모드와 공통 시간 허용치도 명세를 따릅니다. 이때 `shadow.steps`, `shadow.final-check`, 애너테이션의 모드 기본값은 계약의 측정 정책에 쓰이지 않습니다. 측정 중 미등록 구간을 호출하면 해당 비교는 수집 오류로 종료됩니다. AS-IS 계산은 계속 실행됩니다.
- 업무명, 두 버전, 허용치, 정렬한 입력·구간 ID, 타입, 단위, 필수 여부, 최종·구간 모드를 정규화해 SHA-256을 구합니다. 같은 정의의 YAML 키 순서, 목록 순서, 주석과 서식은 해시를 바꾸지 않습니다. 각 요청과 성공 응답의 `Shadow-Contract` 헤더에 `version:sha256`을 전달합니다. 계약 누락, 버전 불일치, 같은 버전에서 해시 불일치는 `REMOTE_CONTRACT_MISMATCH`로 종료되고 값·시간 판정이 생성되지 않습니다.

필수 ID는 각 측에 관측된 반복 키가 하나 이상 있는지 확인합니다. 빠진 측은 `requiredStepGaps`에 `SOURCE`, `TARGET`, `BOTH`로 기록되며 `shadow.required.missing`에 구간과 방향별로 집계됩니다. 필수 구간이 빠진 요청은 최종 결제액 판정이 `MATCH`여도 `REQUIRED_STEPS_MISSING`입니다. 한쪽에 관측이 있으면 종전대로 반복 키와 `MISSING`·`EXTRA`·`DUPLICATE`를 기록합니다. 양쪽에 관측이 없으면 반복 키를 만들지 않고 해당 필수 구간의 활성 비교 축을 제외 건으로 집계합니다. 선택 구간에 양쪽 관측이 없으면 비교와 누락 집계에 포함하지 않습니다.

```sh
mvn clean verify
python3 scripts/verify-shadow-contract.py --source-port 18751 --target-port 18752
```

이 스크립트는 각 JVM에 공유 명세 경로를 설정하고 실제 loopback HTTP로 요청합니다. 할인 계측을 SOURCE만, TARGET만, 양쪽에서 건너뛰는 경우에도 1,000원 할인 계산은 동일하게 적용되어 AS-IS·TO-BE가 각각 8,500원입니다. 스크립트는 최종값, 빠진 구간과 방향, 집계, 선택 구간 생략을 단언합니다. YAML의 동등한 순서 변경, 동일 버전의 단위 변경, 계약 버전 변경, 상대의 계약 누락, 각 앱의 잘못된 명세 시작 실패, TARGET 계산 실패·타임아웃·중단에서도 실제 판정과 AS-IS 응답을 확인합니다. URL과 포트는 로컬 재현용입니다.

계약 일치는 양쪽의 선언이 같다는 뜻입니다. 이름과 단위가 같은 코드가 업무상 같은 의미로 계산되는지는 코드 검토와 독립 기대값 테스트로 확인해야 합니다. 필수 여부는 요청마다 적어도 한 관측이 있다는 조건이며, 업무상 필요한 반복 키 목록과 호출 횟수 및 실제 값의 정합성에는 각각 별도의 기대값이 필요합니다.

### 업무 구간과 구현 메서드 연결

활성 REMOTE 비교에서 업무 구간의 구현 메서드와 Spring 빈을 확인하려면 공통 계약에 `methodBindings`를 추가합니다. 두 앱의 `shadow.contract-location`에 같은 계약 파일을 지정합니다. `file:config/synthetic-order-bean-shadow.yml`은 할인 구간의 빈을 지정하고, 나머지 구간에는 메서드만 지정합니다.

```yaml
methodBindings:
  SOURCE:
    - id: discount
      class: local.shadow.remote.source.SourceSteps
      beanName: sourceSteps
      method: discount
      parameters: [int, 'local.shadow.remote.source.SourceSample$Scenario']
  TARGET:
    - id: discount
      class: local.shadow.remote.tobe.TargetSteps
      beanName: targetSteps
      method: promotionAmount
      parameters: [long, int]
```

구간의 업무 의미를 검토한 뒤 허용 메서드를 계약에 직접 등록합니다. 각 역할에서 모든 구간 ID에 한 개씩 정의하고, 공개 인스턴스 메서드의 구현 클래스와 선언된 파라미터 타입을 순서대로 적습니다. 파라미터가 없으면 `[]`를 씁니다. 제네릭은 소거된 타입을, 내부 클래스는 `$`가 포함된 바이너리 이름을 씁니다. 같은 메서드 이름의 오버로드는 파라미터 타입으로 구분합니다. 각 앱은 시작 때 자기 역할의 클래스와 시그니처를 확인합니다. 등록 누락, 잘못된 시그니처, 중복 구간 또는 한 메서드를 여러 구간에 등록하면 시작에 실패합니다. 두 역할의 바인딩이 모두 계약 해시에 포함되므로 변경 시 양쪽 파일을 같이 배포합니다.

`beanName`은 구간별 선택 항목입니다. 각 앱은 시작할 때 자기 컨테이너에서 자기 역할에 지정된 이름만 해석하므로 SOURCE와 TARGET의 이름은 서로 달라도 됩니다. 두 역할에 적은 이름 문자열은 모두 계약 해시에 반영됩니다. 별칭도 문자열 그대로 해시에 포함되므로 계약의 이름을 별칭으로 바꿀 때는 양쪽 파일을 함께 바꿉니다. 이름을 생략한 구간은 구현 클래스와 메서드만 확인합니다. 모든 구간에서 이름을 생략한 계약은 기존 해시와 전송 형식을 사용합니다.

빈 바인딩은 Shadow 어드바이저가 설치된 Spring JDK/CGLIB 싱글턴 프록시를 지원합니다. 호출을 처리한 프록시와 계약에서 해석한 프록시의 참조를 비교합니다. 같은 프록시를 가리키는 별칭이나 복수 등록 이름은 동일한 빈으로 취급하고, 같은 클래스로 만든 별개의 프록시는 `equals`가 같아도 구분합니다. 한 역할의 여러 구간에 동일한 구현 메서드를 등록하면 오류입니다. 지정한 빈이 없거나 타입이 다르거나, 프로토타입·스코프 프록시·동적 타깃·중첩 또는 opaque 프록시 등에서 싱글턴 호출을 확인할 수 없으면 시작이 실패합니다. JDK 프록시에서는 인터페이스에 노출된 메서드, CGLIB에서는 재정의 가능한 메서드를 사용합니다. 지정한 빈은 REMOTE 초기화 중 생성할 수 있어야 합니다.

위반이 있으면 요청의 값·시간 비교를 중단하고 `stepBindingMismatches`에 구간 ID, 방향(`SOURCE`, `TARGET`, `BOTH`), 역할별 원인(`sourceReasons`, `targetReasons`)을 기록합니다. `METHOD`는 구현 시그니처 불일치나 `Trace.step` 등으로 프록시 증거가 없는 호출, `BEAN_INSTANCE`는 같은 메서드를 호출한 별개 프록시, `BEAN_IDENTITY_UNAVAILABLE`은 호출에서 확인 가능한 싱글턴 프록시를 얻을 수 없는 경우입니다. `shadow.binding.mismatch`는 구간과 방향을, `shadow.binding.mismatch.reason`은 구간과 실제 위반 역할 및 원인을 집계합니다. 위반 구간에서 활성화된 비교 축은 `EXCLUDED`로 집계됩니다. 바인딩 실패 응답에는 구간 ID와 제한된 원인 코드만 담으며, 빈 이름과 객체 식별자는 응답·보고서·지표에 기록하지 않습니다. 원격 타임아웃이나 전송 실패 시 원래 실패 상태와 확인된 SOURCE 위반을 보고합니다. AS-IS의 반환과 예외는 그대로 전달됩니다.

양쪽 결과를 비교하는 지표는 SOURCE에서 집계합니다. TARGET의 로컬 실행 타이머는 TARGET 자체에서 검증한 실행을 집계하므로 SOURCE에만 위반이 있는 요청에서도 증가할 수 있습니다.

계약이 있어도 `methodBindings`를 생략하면 기존 이름·값·시간 규칙과 이전 전송 형식을 사용합니다. 비활성 및 표집 제외 호출에는 메서드 바인딩을 적용하지 않습니다. 호출 자체를 계측하지 못한 필수 구간은 `REQUIRED_STEPS_MISSING`, 같은 허용 메서드를 같은 키로 여러 번 기록하면 `DUPLICATE`, 관측 값만 다르면 `MISMATCH`입니다. 선택 구간이 호출되지 않으면 빠져도 됩니다. 실제 확인 범위는 비교 문맥 안에서 동기적으로 Spring 프록시를 통과한 메서드 호출입니다.

```sh
mvn clean verify
python3 scripts/verify-shadow-contract.py
python3 scripts/verify-shadow-bindings.py
python3 scripts/verify-shadow-beans.py
```

바인딩 스크립트는 두 실제 JVM을 loopback에서 실행합니다. SOURCE와 TARGET의 정상 구현이 서로 다른 이름·시그니처로 비교되는지 확인한 뒤, 할인과 같은 타입·금액을 돌려주는 엉뚱한 메서드가 SOURCE만, TARGET만, 양쪽 모두에서 호출되는 사례를 검사합니다. 10,000원 입력에서는 세 사례 모두 바인딩 없는 비교에서 할인 1,000원과 최종 8,500원이 같지만, 바인딩을 켜면 호출한 측의 오류가 보고되고 값·시간이 판정에서 제외됩니다.

빈 재현 스크립트는 앱마다 동일 구현 클래스의 싱글턴 두 개를 등록합니다. 두 앱의 로컬 로그에서 실제 호출된 인스턴스와 호출 횟수, 할인 1,000원과 최종 8,500원을 확인합니다. 정상 호출과 세 위반 방향을 HTTP로 재현하고, 이름을 생략한 메서드 계약을 대조군으로 실행합니다. TARGET의 이름만 바꾼 계약은 `REMOTE_CONTRACT_MISMATCH`를 반환하며, 이름 누락이나 타입 오류는 두 앱에서 각각 시작 실패로 확인합니다.

시그니처로 확인할 수 있는 범위는 등록된 메서드가 호출됐는지까지입니다. 올바른 메서드 안의 계산이 틀리거나 계약에 잘못된 메서드가 등록되면 별도의 테스트가 필요합니다. 스크립트의 `BOUNDARY_EXPECTATIONS`에 업무 규칙에서 직접 정한 입력과 구간별 기대값을 선언하고, `step_errors`로 AS-IS와 TO-BE를 각각 검사합니다. 예를 들어 정가 4,999원은 할인 750원, 포인트 500원, 배송 2,500원, 최종 6,249원이며 5,000원에서는 할인이 1,000원으로 바뀝니다. 스크립트는 양쪽의 정상 메서드 구현을 함께 틀리게 한 사례와, 양쪽 계약에 잘못된 메서드를 등록한 사례를 실행합니다. 두 구현끼리는 최종값까지 일치하지만 독립 기대값 검사에서 두 측의 할인과 최종액이 각각 실패하는지 확인합니다.

## 주문별 비교 확률

호출자가 신뢰할 수 있는 정책으로 주문별 확률을 정합니다. 요청에서 별도 확률을 지정하지 않으면 기존 `shadow.sample-rate`를 사용합니다. 지정하면 두 값 중 작은 값으로 한 번만 추첨합니다. 0은 항상 생략하고, 적용 확률 1은 추첨 없이 통과합니다. 음수, 1 초과, NaN, 무한대는 `INVALID_RATE`로 비교를 생략합니다. 어느 경우에도 AS-IS 결과나 예외는 원래 호출에서 한 번 발생한 그대로 반환됩니다.

```java
var sampling = new Shadow.Sampling(order.comparisonRate(), null);
return shadow.compare("order", order, sampling, this::calculateAsIs, this::calculateToBe);
```

REMOTE SOURCE에서는 등록 시 입력에서 정책을 꺼냅니다. 필드 투영에는 계약이 허용한 값만 포함합니다. 이 예시에서는 주문 정책을 SOURCE 내부에서만 사용하며 TARGET은 수신한 요청을 재추첨하지 않습니다.

```java
return remoteSource.register(contract, this::projectFields,
        order -> new Shadow.Sampling(order.comparisonRate(), this::observeSampling),
        this::calculateAsIs);
```

`new Shadow.Sampling(null, observer)`는 기본 확률을 사용하면서 표집 결정을 관측합니다. 콜백은 AS-IS 직전에 동기 실행되며 요청 확률, 적용된 고정 확률, `admission`을 받습니다. 비활성과 잘못된 값의 적용 확률은 0입니다. `ADAPTIVE_SKIP`은 고정 추첨을 통과한 뒤 후보 실행기 여유가 부족했던 경우이며, `REPORT_CAPACITY_SKIP`은 보고 용량에 여유가 없는 경우입니다. `SELECTED` 뒤에는 비교 완료, 시간 초과, 차단 등이 발생할 수 있어 종결은 `ReportCollector` 또는 `shadow.outcomes`를 확인합니다. 비율과 요청·추적 ID는 메트릭 태그에 사용하지 않습니다.

```sh
java -jar order-sample/target/order-sample-0.9.0-SNAPSHOT.jar --sample.sampling-demo=true
```

위 LOCAL 예제와 기존 REMOTE 검증 스크립트의 `POST /demo/sampling`은 합성 주문에 0.0, 0.1, 0.5, 1.0을 차례대로 넣습니다. 중간 두 확률의 선택 결과는 실행마다 달라질 수 있습니다.

## OpenTelemetry 트레이스

`shadow.tracing.enabled=true`를 켜고 각 앱에 단일 또는 우선 `OpenTelemetry` 빈을 제공합니다. Starter는 API를 사용하고 SDK의 수명, 샘플러와 내보내기 설정은 앱이 관리합니다. 사용할 빈이 없으면 비교는 기존대로 동작합니다. 예를 들어 앱에 같은 BOM 버전의 `opentelemetry-sdk`를 추가한 뒤, 아래 설정처럼 로컬 SDK를 빈으로 제공할 수 있습니다. 종료 스팬을 수집하는 샘플은 아래 검증 명령으로 실행합니다.

```java
@Bean(destroyMethod = "close")
OpenTelemetrySdk shadowOpenTelemetry() {
    var provider = SdkTracerProvider.builder()
            .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(0.20)))
            .build();
    return OpenTelemetrySdk.builder().setTracerProvider(provider).build();
}
```

이미 활성인 OTel span이 있으면 `shadow.request`가 자식으로 시작하고, 없으면 루트가 됩니다. LOCAL은 후보 작업 스레드에 요청 Context를 전파하고 종료 뒤 복원합니다. REMOTE의 HTTP CLIENT는 W3C `traceparent`를 전달하고, TARGET은 인증과 요청 검증을 통과한 요청에서 SERVER span을 엽니다. 아래는 `remote-spans.tsv`에서 확인한 공통 trace ID `00c6e84c4c3134fcbf282e1e0bd94427`의 스팬과 부모 연결입니다. LOCAL에서는 `shadow.to_be`가 `shadow.request` 바로 아래에 놓입니다. 실행할 때마다 ID가 달라집니다.

```text
synthetic.parent                 ee0c59ccb17f9652
└─ shadow.request                71aaa2864802bfdd
   ├─ shadow.as_is                e604d9b4d1255449
   │  ├─ shadow.step.annotated    6a74220a7e29a401
   │  └─ shadow.step.explicit     ebaf0dec0550f053
   └─ shadow.http.client          cfbed8e7dff6c138  SOURCE, CLIENT
      └─ shadow.http.server       c03057ec074e5dc1  TARGET, SERVER, 원격 부모
         └─ shadow.to_be          c2804fff9028beab
            ├─ shadow.step.annotated  ad63290e5aba692e
            └─ shadow.step.explicit   8afccdf45ba47f77
```

계측 이름은 고정되어 있습니다. 비교 UUID, DTO, 예외 메시지, 사용자 식별자, 반복 키, 인증값은 스팬에 기록하지 않으며 baggage와 tracestate는 REMOTE로 보내지 않습니다. Shadow에서 비교를 생략하면 요청과 AS-IS 스팬만 남을 수 있고, SDK에서 기록을 생략한 요청도 Shadow 비교 대상이 될 수 있습니다. `@ShadowStep` 계측에는 `shadow.enabled=true`와 Spring 프록시를 경유한 호출이 필요합니다. SDK 내보내기 지연이나 동기 스팬 처리 비용은 호출 시간에 영향을 줄 수 있습니다. 이미 실행 중인 후보가 인터럽트를 무시하면 실행과 스팬은 콜백이 끝날 때까지 지속될 수 있습니다. 부모 Context의 LOCAL 전파 범위는 Shadow가 관리하는 후보 작업 스레드입니다. [OpenTelemetry Java API](https://opentelemetry.io/docs/languages/java/api/) · [Context propagation](https://opentelemetry.io/docs/concepts/context-propagation/)

```sh
mvn clean verify
python3 scripts/verify-shadow-tracing.py --out /tmp/shadow-trace-evidence
```

검증은 공식 SDK로 완료된 스팬을 로컬에 수집합니다. LOCAL은 한 JVM, REMOTE는 SOURCE JVM과 새 loopback 포트의 별도 TARGET JVM을 사용합니다. 모드당 확률별 80건과 OTel 미기록 대조 20건을 섞어 실행합니다. TSV는 공통 trace ID, 서로 다른 span ID, 전체 부모 연결, 원격 부모 여부를 재확인할 수 있는 최소 필드를 담습니다. CSV는 실제 전체·선택·완료·생략·차단·HTTP 시도, 전체 요청 및 비교 트리의 검증 건수를 구분합니다. 중간 확률 표는 합성 표본의 실측이며 경계값과 전역 상한은 고정 난수 테스트로 검증합니다. 끊어진 트레이스와 같은 trace ID 안의 잘못된 부모는 수집한 트리에 각각 적용해 검증 실패를 확인합니다.

스크립트는 합성 정가 10,000원 입력을 SOURCE에 순차 전송합니다. 양쪽 Spring 빈의 같은 구간이 실제로 계측되는지 `synthetic-order` 업무와 고정 반복 키 `@ShadowStep`으로 확인합니다. 할인 메서드는 할인 차감액, 포인트 메서드는 포인트 차감액, 배송 메서드는 임계값에 따른 배송 가산액을 산출합니다. 검증기는 앱 구현과 별개로 아래 기대값을 갖고 각 측의 실제 구간 값과 최종액을 모두 대조합니다. 산식은 `정가 - 할인 - 포인트 + 배송`입니다. 별도의 `scenario` 구간은 TIME 전용이라 값 비교에서 제외됩니다.

| 합성 사례 | 할인 AS-IS/TO-BE | 포인트 AS-IS/TO-BE | 배송 AS-IS/TO-BE | 최종 AS-IS/TO-BE |
| --- | ---: | ---: | ---: | ---: |
| 동일 | 1000/1000 | 500/500 | 0/0 | 8500/8500 |
| 할인·포인트 상쇄 | 1000/900 | 500/600 | 0/0 | 8500/8500 |
| 배송만 지연 | 1000/1000 | 500/500 | 0/0 | 8500/8500 |
| 최종 불일치 | 1000/900 | 500/500 | 0/0 | 8500/8600 |

## 오프라인 HTML 검증 리포트

LOCAL 또는 REMOTE SOURCE에서 `shadow.html-report.enabled=true`를 설정하면 기존 보고 수집기·Micrometer와 함께 `HtmlReportObserver`가 비교 결과를 집계합니다. 기본값은 꺼짐입니다. 애플리케이션의 작업 종료나 관리용 배치에서 `HtmlReportObserver`와 자동 구성된 `Shadow` 빈을 주입받아 아래처럼 파일을 만듭니다. 비교가 끝나고 `shadow.outstandingReportCount() == 0`이 된 시점에 호출합니다. 출력 디렉터리는 미리 만들고 관리 스레드에서 쓰기 권한을 확보하세요.

```java
var decision = observer.write(Path.of("reports", "shadow.html"), shadow);
```

집계는 기존 보고 수집 스레드에서 수행되며 파일 쓰기와 정렬은 `write`를 호출한 스레드에서 수행됩니다. 같은 디렉터리에 임시 파일을 쓴 뒤 원자적으로 교체하므로 대상 파일시스템이 atomic move를 지원해야 합니다. `Shadow` 빈을 직접 만드는 경우에는 `shadow-core`의 `HtmlValidationReport`를 사용할 수 있습니다. 해당 수집기를 같은 엔진의 기존 수집 경로에 합성한 뒤 `write(path, shadow)`를 호출합니다.

```yaml
shadow:
  html-report:
    enabled: true
    work: 주문 정산
    baseline-version: v1
    candidate-version: v2
    final-mode: BOTH
    steps:
      discount: BOTH
      shipping: BOTH
    timing-capacity: 10000
    minimum-samples: 30
    minimum-match-percent: 100
    maximum-regression-percent: 0
    minimum-final-p95-improvement-percent: 0
```

- `final-mode`와 `steps`의 구간 ID와 모드를 실제 LOCAL 비교 정책 또는 REMOTE 계약과 맞춥니다. 한 엔진의 모든 작업을 함께 집계하므로 서로 다른 정책의 업무를 따로 판정하려면 엔진과 수집기를 구분합니다. 설정하지 않은 구간이 관측되면 보류합니다. 선택 구간을 양쪽에서 생략한 요청은 표본·제외·보류 사유에 추가하지 않습니다. 구간이 한 번이라도 관측되면 활성 축의 표본 기준을 적용합니다. 한쪽만 실행한 호출과 같은 반복 키의 중복 호출은 제외합니다. 계약의 필수 구간을 양쪽에서 생략하면 활성 축의 제외 한 건과 필수 누락으로 기록합니다. 서로 다른 반복 키로 양쪽에서 확인한 호출 쌍은 각각 집계합니다. 보고서에 표시할 업무·버전·구간 ID에는 정적인 업무용 이름만 사용합니다.
- 충분한 표본과 기준을 모든 활성 축에서 충족하면 PASS입니다. 기준 미달, 제외·오류, 비교 차단·실패, 전달 손실, 정책 차이 또는 불완전한 시간 수집은 HOLD입니다. 보류 사유가 없고 활성 축의 최소 표본이 부족하거나 비교 가능한 활성 표본이 없으면 표본부족입니다. 시간 퇴행은 기존 허용 오차와 개별 관측값으로 판정합니다. 최종 시간 축이 활성일 때는 AS-IS p95 하한과 TO-BE p95 상한으로 계산한 개선율이 기준에 도달해야 통과합니다. 오차 범위가 기준을 가로지르면 보류합니다. AS-IS p95가 0이면 개선율 산출 불가로 보류합니다.
- 리포트 기간은 수집기 생성부터 발행까지입니다. 발행을 반복해도 누계는 이어집니다. 원본 업무값, 요청 ID, 반복 키, 원격 비교 ID 및 예외 내용은 저장하지 않습니다. 최종과 설정한 각 구간에서 `timing-capacity`쌍까지는 정렬한 최근접 순위 `ceil(p × 표본수)`를 사용합니다. 기본값은 10,000쌍입니다. 구간은 최대 100개이며 최종을 포함한 설정 용량 합이 100만 쌍을 넘으면 시작 시 설정 오류가 발생합니다. 한도 다음 쌍이 오면 기존 값과 새 값을 각각 한 번씩 히스토그램에 반영합니다. 실제 시간 쌍의 누락이나 유효하지 않은 음수 시간이 있으면 해당 구간의 통계를 숨기고 HOLD로 판정합니다.
- 전환 후 각 측의 고정 3,712개 버킷에 누적합니다. 원시 시간 배열은 해제됩니다. 정수 0–127ns는 단일 값으로 저장하고 그 이후는 2배 구간마다 64칸으로 나눕니다. 백분위 순위가 속한 버킷의 중앙값을 표시하며, 참값은 표시한 하한과 상한 안에 있습니다. 상대 오차는 백분위 참값이 양수일 때 최대 0.782%이며 0은 정확합니다. 평균은 오버플로를 피하는 정수 누계를 표본 수로 나누고, 최대와 표본 수는 전체 관측을 그대로 반영합니다. 표시와 전송에는 소수 반올림이 적용됩니다.
- 개선율은 `(AS-IS − TO-BE) ÷ AS-IS × 100`입니다. 근사 백분위의 개선율 범위는 AS-IS 하한과 TO-BE 상한을 조합한 하한, AS-IS 상한과 TO-BE 하한을 조합한 상한을 표시합니다. 개선율 자체에는 고정 상대 오차가 없으며, 기준값이 0이면 '—'로 표시합니다. 구간당 원시 배열은 최대 `timing-capacity × 16`바이트, 전환 후 버킷 배열은 약 58 KiB입니다. 발행할 때 집계 배열의 복사본을 만들고 잠금 밖에서 정렬 또는 버킷 조회를 수행합니다. 전환 시에는 한 번에 기존 배열을 읽으므로 한도를 늘리면 그 순간의 수집 비용도 커집니다.
- HTML을 브라우저에서 열면 실행 시간 표와 근사 백분위의 범위를 볼 수 있습니다. 좁은 창의 시간 표는 가로로 스크롤할 수 있습니다.

## Grafana에서 HTML과 같은 스냅샷 조회

`observer.write(path, shadow)`가 완료되면 `observer.prometheusSnapshot()`에서 해당 HTML과 같은 판정과 집계를 Prometheus 텍스트로 읽을 수 있습니다. 기존 애플리케이션에 적용할 때는 이 전체 문자열을 한 번에 반환하는 관리용 엔드포인트를 연결하고 콘텐츠 타입을 `text/plain; version=0.0.4; charset=utf-8`로 지정합니다. 샘플은 loopback의 `/sample/snapshot`을 사용합니다. 보고서를 쓰기 전까지 응답 본문은 비어 있습니다. 운영 환경에서는 관리용 스크레이프에 이미 적용 중인 접근 제한을 사용합니다.

```yaml
scrape_configs:
  - job_name: orders-validation-snapshot
    metrics_path: /sample/snapshot
    static_configs:
      - targets: ['127.0.0.1:18080']
        labels:
          service: orders-local
```

`config/grafana/shadow-validation-snapshot.json`을 가져온 뒤 데이터 소스와 서비스·인스턴스·구간을 선택합니다. 시간 선택기의 종료 시점에 마지막으로 스크레이프된 스냅샷이 조회됩니다. 시작 시각을 바꿔도 스냅샷의 표본은 그대로이며, 실제 수집 범위는 대시보드의 **보고서 수집 기간 (UTC)** 에 표시됩니다. 해당 시각이 HTML의 수집 기간과 일치하는지 확인하세요. 배치마다 스냅샷을 남기려면 각 보고서를 쓴 후 Prometheus가 값을 수집한 것을 확인하고 다음 보고서를 생성합니다. 수집하지 못한 중간 보고서의 값은 조회할 수 없습니다.

기록은 서비스와 인스턴스별로 표시합니다. 스냅샷에 값과 시간의 분모·제외·오류·비활성 건수, 비율, 최종·구간 실행 시간 및 개선율, 상태·전달·샘플링 건수가 포함됩니다. **백분위 계산 방식** 표에 0이면 정확한 최근접 순위, 1이면 근사치가 표시됩니다. **백분위 참값 범위**와 **백분위 개선율 범위**는 HTML 발행 시점의 하한·상한을 표시합니다. 비율의 분모는 값의 일치·불일치 합계 또는 시간의 허용·퇴행 합계입니다. 빈 분모의 비율, 짝이 불완전한 실행 시간 통계, 기준 시간이 0인 개선율은 공란입니다. 보고서 생성 시각은 메트릭 값이며 레이블은 구간과 고정 열거값만 사용합니다. 임의의 배치 ID, 버전, 주문 ID, 반복 키, 측정 원자료는 스크레이프에 포함하지 않습니다.

## LOCAL TO-BE와 REMOTE TARGET의 외부 호출 차단

후보 실행 중인 스레드에서 `CandidateExecution.currentMode()`는 `LOCAL` 또는 `REMOTE_TARGET`을 반환합니다. 후보 호출이 끝나면 이전 문맥으로 복원됩니다. AS-IS와 REMOTE SOURCE의 Shadow 전송은 기존 경로로 동작합니다. 보호는 기본적으로 꺼져 있습니다. LOCAL 애플리케이션 또는 REMOTE TARGET에 보호할 경계를 지정합니다.

```yaml
shadow:
  candidate-protection:
    blocked: [DATABASE, HTTP, MESSAGE]
```

- **DB**는 애플리케이션의 JDBC 및 트랜잭션 설정에 `new CandidateDataSource(actualDataSource)`를 사용합니다. 예를 들어 주입되는 기본 `DataSource`를 이 래퍼로 등록하고 실제 풀의 라이프사이클은 애플리케이션에서 관리합니다. 후보는 보호된 `getConnection()` 및 자격증명을 받는 오버로드에서 실제 풀에 접근하기 전에 차단됩니다. 조회까지 차단되므로 DB 조회가 필요한 후보에는 애플리케이션이 별도로 제한된 전용 계정 또는 별도 환경을 준비해야 합니다.
- **업무 HTTP**는 `RestClient.builder().requestInterceptor(new CandidateHttpInterceptor())` 또는 `RestTemplate`의 동일 인터셉터를 업무 클라이언트에 연결합니다. HTTP 메서드와 무관하게 전송 전에 차단합니다. Starter의 `spring-web` 의존성은 선택 사항입니다.
- **메시지 발행**은 업무 코드에 `new CandidateMessagePublisher<T>(brokerPublisher)`를 주입하고 `accept(message)`로 발행합니다. 반환값이나 별도 메시징 API가 필요한 클라이언트는 등록한 발행 어댑터에서 실제 발행 또는 비동기 제출 직전에 `CandidateExecution.check(Boundary.MESSAGE)`를 호출합니다.

잘못된 보호 설정은 시작 시 오류가 됩니다. 직접 만든 `Shadow` 빈을 사용한다면 생성자에 같은 경계 집합을 전달해야 합니다. 등록한 경계에서 차단되면 후보 코드가 예외를 잡고 값을 반환해도 `CANDIDATE_SIDE_EFFECT_BLOCKED`로 보고하며 값·시간 비교의 분모에 넣지 않습니다. REMOTE TARGET은 내부 비교 응답 423으로 차단을 SOURCE에 전달합니다. 이 상태는 HTML에서 HOLD 사유에 반영되며 Micrometer `shadow.outcomes`의 상태와 TARGET의 `shadow.remote.target.candidate.blocked`에 집계됩니다. 타임아웃이 먼저 확정되면 SOURCE는 기존 `TIMED_OUT`을 유지합니다. 실행 중인 후보 문맥은 해당 호출이 실제로 반환할 때까지 적용됩니다. REMOTE SOURCE의 타임아웃은 TARGET 작업 종료를 보장하지 않습니다.

보호 범위는 등록한 어댑터를 현재 후보 스레드에서 통과하는 호출입니다. 원본 풀이나 이미 획득한 JDBC 연결, 직접 만든 클라이언트, 등록하지 않은 발행 경로, 프록시·인터셉터를 거치지 않는 호출과 다른 스레드에는 정책이 자동 적용되지 않습니다. 비동기 클라이언트는 후보 스레드에서 제출 직전에 차단기를 배치하세요. 프로세스 단위 격리가 필요하면 별도 실행 환경과 자격증명 및 네트워크 정책을 사용합니다. 테스트는 H2 임시 DB, loopback HTTP 수신기, 메모리 메시지 대역으로 재현합니다.

## 외부 HTTP 응답 기록과 재생

표집된 비교에서 AS-IS가 `ExternalHttp.Endpoint`로 받은 허용 응답을 해당 비교에만 보관합니다. LOCAL TO-BE 또는 REMOTE TARGET은 같은 업무 키, 반복 키와 HTTP 요청으로 그 응답을 받아 자체 업무 계산을 실행합니다. AS-IS는 원래 호출 스레드에서 HTTP 요청을 보내고 `HttpResponse<byte[]>` 또는 호출 예외를 그대로 돌려받습니다. `shadow.external-replay.enabled`와 `remote-enabled`의 기본값은 모두 `false`입니다. 기존 DB, HTTP, 메시지 차단과 함께 사용할 수 있습니다.

```yaml
shadow:
  enabled: true
  candidate-protection:
    blocked: [DATABASE, HTTP, MESSAGE]
  external-replay:
    enabled: true
    max-records: 16
    max-bytes: 4096
    max-recording-age: 30s
```

외부 서비스를 시작할 때 등록하고 AS-IS와 후보의 동기 계산에서 같은 등록 ID를 연결합니다. 다음 예의 주소와 응답 범위는 합성 견적 서버용입니다.

```java
@Bean
ExternalHttp.Registration quoteApi() {
    return new ExternalHttp.Registration("quote", URI.create("http://127.0.0.1:18820"),
            Duration.ofSeconds(2), 1, 900_000, false);
}

// 애플리케이션에 주입받은 ExternalHttp에서 등록한 경계를 가져옵니다.
ExternalHttp.Endpoint quote = externalHttp.endpoint("quote");
HttpResponse<byte[]> response = quote.send(order.id(), "base-quote", "GET",
        "/quotes?region=" + order.region(), Map.of("Accept", "application/json"), new byte[0]);
long amount = Long.parseLong(new String(response.body(), StandardCharsets.US_ASCII));
```

업무 키는 주문 등 비교 대상의 안정적인 식별자입니다. 반복 키는 한 비교 안에서 호출의 의미를 식별합니다. 동일한 API로 기본 견적과 추가 견적을 조회한다면 `base-quote`와 `extra-quote`처럼 서로 다른 키를 부여하고 순서를 유지하세요. 두 키는 각각 256자까지 허용합니다. 등록 ID, 업무 키와 반복 키, 그리고 실제 요청의 메서드·전체 URI·헤더 이름과 값·본문 바이트를 대조합니다. 쿼리 순서나 인코딩, 본문 바이트를 바꾸면 새 요청으로 판정합니다. 재생은 한 번만 소비할 수 있습니다.

### 여러 필드를 사용하는 JSON 응답

여러 응답 필드로 계산하는 API는 버전과 필드 규칙이 있는 `ExternalJsonSchema`를 등록합니다. 아래 등록은 합성 응답 `{"amount":1200,"currency":"KRW","applied":true}`를 허용합니다. 애플리케이션은 같은 `Endpoint.send`에서 받은 JSON을 업무 코드에서 읽고 금액, 통화, 적용 여부를 계산에 사용합니다.

```java
@Bean
ExternalHttp.Registration orderQuoteApi() {
    var schema = new ExternalJsonSchema(1, List.of(
            new ExternalJsonSchema.IntegerField("amount", 1, 900_000),
            new ExternalJsonSchema.EnumField("currency", List.of("KRW", "USD")),
            new ExternalJsonSchema.BooleanField("applied")));
    return new ExternalHttp.Registration("order-quote", URI.create("http://127.0.0.1:18820"),
            Duration.ofSeconds(2), schema, false);
}
```

중첩 객체와 배열은 `ExternalJsonSchema.Member`에 규칙을 연결합니다. 아래 스키마는 `{"price":{"base":1200},"items":[{"sku":"A"},{"sku":"B"},{"sku":"B"}],"fees":[[2],[]]}`를 허용합니다. 배열의 두 번째 인자는 허용할 최대 원소 수입니다. 루트 배열은 같은 `ArrayValue`를 `ExternalJsonSchema.array`에 전달해 등록합니다.

```java
import local.shadow.boot.ExternalJsonSchema;
import local.shadow.boot.ExternalJsonSchema.*;

var product = new ObjectValue(List.of(new EnumField("sku", List.of("A", "B"))));
var items = new ArrayValue(product, 4);
var quote = new ExternalJsonSchema(1, List.of(
        new Member("price", new ObjectValue(List.of(new IntegerField("base", 1, 900_000)))),
        new Member("items", items),
        new Member("fees", new ArrayValue(new ArrayValue(new IntegerValue(-10, 10), 3), 3))));
var batch = ExternalJsonSchema.array(1, items);
// quote 또는 batch를 ExternalHttp.Registration의 응답 스키마로 등록합니다.
```

자유 문자열은 `StringValue`에 디코딩한 UTF-8 값의 최대 바이트 수를 지정합니다. `DecimalValue`는 정수 형태를 포함한 유한 JSON 숫자를 받으며, `NullableValue`는 감싼 규칙에 JSON `null`을 추가합니다. 아래 등록으로 `{"rounding":null,"amount":-1.20e+2,"notes":[null,"","null","  한글 🧾  "]}`을 기록할 수 있습니다. 같은 규칙을 객체 필드, 배열 원소, `ExternalJsonSchema.root`의 루트에 적용할 수 있습니다.

```java
var pricing = new ExternalJsonSchema(2, List.of(
        new Member("amount", new DecimalValue()),
        new Member("notes", new ArrayValue(new NullableValue(new StringValue(64)), 4)),
        new Member("rounding", new NullableValue(new DecimalValue()))));
var rootAmount = ExternalJsonSchema.root(2, new NullableValue(new DecimalValue()));
// 둘 중 해당 API의 규칙을 ExternalHttp.Registration의 응답 스키마로 등록합니다.
```

스키마 등록은 `200` UTF-8 JSON 응답에 적용되며, `Content-Type`에 UTF-8 charset을 명시할 수 있습니다. 루트 객체는 필드 1~32개, 중첩 객체는 0~32개를 허용합니다. 모든 객체에 등록한 필드가 한 번씩 있어야 합니다. `NullableValue`만 `null`을 허용하고 해당 필드의 존재는 여전히 필수입니다. `null`, 빈 문자열, 문자열 `"null"`, 숫자 `0`, 빈 배열은 별개의 값으로 재생합니다. 배열은 원소의 순서·중복·길이를 보존합니다. 중복·누락·추가 필드, 잘못된 타입·범위, 허용하지 않은 `null`과 미등록 열거값이 있으면 응답 전체가 `REPLAY_UNSUPPORTED_RESPONSE`로 제외됩니다.

- 문자열은 필드나 원소마다 0~2,048 UTF-8 바이트로 등록합니다. 한글, 이모지, 공백, 이스케이프를 해석한 문자를 보존합니다. 잘못된 UTF-8과 짝이 없는 UTF-16 서로게이트 이스케이프는 거부합니다.
- 실수는 최대 48자, `BigDecimal` 정밀도 최대 38자리, 스케일과 표기된 지수 각각 −128~128을 적용합니다. `NaN`과 무한대는 거부합니다. 반올림하거나 이진 부동소수점으로 변환하지 않으며, 후행 0, 음의 0, 지수의 대소문자와 부호를 포함해 검증한 숫자 토큰의 표기를 그대로 재생합니다. 업무 코드에서도 정확한 연산이 필요하면 `BigDecimal`로 읽습니다.
- 배열당 최대 256개, 루트 깊이 1 기준 최대 깊이 8, 선언된 항목과 배열을 최대 길이로 펼친 항목 각각 최대 1,024개를 적용합니다. 객체, 배열, 값, nullable 규칙은 항목 예산에 포함합니다. 응답 파싱과 재구성된 JSON은 각각 16,384바이트 이내입니다. 스키마 등록 시 문자열이 최대로 이스케이프되는 경우까지 계산해 재구성 상한을 넘는 조합을 거부합니다.

업무 코드는 파싱한 값으로 계산해야 합니다. JSON 구분자 주변 공백, 객체 필드 순서, 문자열의 이스케이프 표기는 재구성 과정에서 바뀔 수 있습니다. 원문 서명 검증과 바이트 비교는 재생 범위 밖입니다.

기존 정수 등록은 `200`과 정확히 `Content-Type: application/json`이 있는 정수 한 개를 허용합니다. 예를 들어 `123`은 허용되며 공백이나 `+123`은 거부됩니다. 두 등록 방식 모두 압축 응답, 쿠키, 업무에서 읽는 HTTP 메타데이터는 지원 범위 밖입니다. 등록 경계는 동기 JDK HTTP 클라이언트로 원본 응답을 바이트 배열에 읽습니다. `max-bytes`는 재생 테이프의 한도이며 AS-IS HTTP 읽기나 본문 버퍼에는 적용되지 않습니다.

| 결과 | 조건 |
| --- | --- |
| `REPLAY_MISSING`, `REPLAY_EXTRA_CALL` | 원본 기록이 비어 있거나 후보가 기록에 없는 호출을 추가함 |
| `REPLAY_REQUEST_CHANGED`, `REPLAY_ORDER_CHANGED` | 같은 키의 실제 요청이 달라졌거나 호출 순서가 바뀜 |
| `REPLAY_UNCONSUMED`, `REPLAY_DUPLICATE` | 원본 기록이 남았거나 키가 중복·재소비됨 |
| `REPLAY_INVALID_KEY`, `REPLAY_LIMIT_EXCEEDED`, `REPLAY_EXPIRED` | 키 형식, 기록 용량 또는 수명 제한을 위반함 |
| `REPLAY_UNSUPPORTED_RESPONSE`, `REPLAY_SOURCE_CALL_FAILED` | 지원 밖의 응답이거나 AS-IS 업무 코드가 외부 호출 예외를 처리하고 반환함 |
| `REPLAY_CONTRACT_MISMATCH`, `REMOTE_CONTRACT_MISMATCH` | 재생 허용 범위, 피어 지원 여부 또는 REMOTE 계약이 맞지 않음 |

후보가 재생 예외를 잡아도 비교가 실패 상태로 종료되며 등록 경계에서 실제 네트워크 호출을 시도하지 않습니다. AS-IS 업무 코드가 예외를 그대로 던지면 원래 예외를 호출자에게 반환하고 기존 AS-IS 실패 카운터에 반영합니다. 기록 한도는 비교마다 1~256건, 20~65,536바이트이며 기록 시간은 100ms~5분입니다. 기록 만료는 후보 비교의 입장에만 영향을 주며 AS-IS 계산은 계속됩니다. 후보 대기·실행 시간 제한은 기존 `shadow.timeout`을 사용합니다. 재생 스냅샷은 메모리에서만 유지하고 비교 종료와 만료, 종료 처리에서 비웁니다.

REMOTE에서는 SOURCE와 TARGET 모두 `shadow.external-replay.enabled=true`, `shadow.external-replay.remote-enabled=true`를 설정하고 동일한 규칙·한도를 구성합니다. 외부 API를 등록할 때 마지막 인수 `remoteAllowed`를 양쪽에서 `true`로 지정합니다. 이 등록의 외부 주소는 포트가 명시된 `http://127.0.0.1`이어야 하며 업무 HTTP 요청 헤더는 `Accept`, `Content-Type`만 허용합니다. 기존 `shadow.target.url`을 입력합니다. SOURCE는 재생 전용 경로에서 인증된 `HEAD`로 양쪽의 외부 응답 규칙과 업무 계약을 확인한 뒤에 비교 `POST`를 보냅니다. TARGET은 `POST`에서도 설정, 계약, 제한과 프로토콜을 검사한 뒤 업무 입력을 해석합니다. 재생을 비활성화했거나 해당 형식을 지원하지 않는 피어에는 재생 데이터가 전송되지 않습니다. 기존 양측 비활성 REMOTE 호출은 기존 경로와 포맷을 사용합니다.

두 피어의 스키마 버전, 루트와 중첩 구조, 필드 이름·타입, 배열 원소 규칙과 크기 상한, 정수 범위, 열거값 순서, 문자열 바이트 상한, 실수와 nullable 규칙이 일치해야 합니다. 스키마를 바꾸면 버전을 올리고 양쪽에 함께 적용합니다. REMOTE는 등록 숫자 입력, 비교별 지문, 등록 식별자와 검증한 응답 스냅샷을 제한된 바이너리 포맷으로 전달합니다. 기존 정수 응답만 있는 기록은 v1, 기존 평면 객체가 포함된 기록은 v2, 기존 중첩 객체나 루트 배열이 포함된 기록은 v3을 사용합니다. 자유 문자열·실수·nullable 규칙을 사용하는 기록은 v4에서 등록 스키마에 따라 재구성한 UTF-8 JSON으로 전송합니다. TARGET은 후보 실행 전에 해당 스냅샷을 같은 한도와 규칙으로 다시 검증합니다.

등록한 자유 문자열의 실제 값이 양쪽 프로세스의 재생 메모리와 REMOTE 전송에 포함됩니다. 양쪽이 서로 신뢰하는 로컬 프로세스에서 합성 응답의 필드만 등록하세요. 개인정보, 자격 증명, 고객 데이터, 비밀값이 들어갈 수 있는 자유 문자열 필드는 등록하지 마세요. URL·요청 본문·업무 키·인증 헤더·쿠키·미등록 필드나 응답 원문은 재생 데이터에 넣지 않습니다. 이 경계는 등록한 동기 HTTP 호출과 현재 비교 스레드에 적용됩니다. 비동기 작업, 다른 스레드, 등록하지 않은 HTTP 클라이언트와 주입된 원본 DB·메시지 접근 경로에는 프로세스·네트워크 수준의 별도 격리가 필요합니다.

재생에 성공한 비교는 `Report.externalReplay`로 표시하고 값은 정상 대조합니다. 해당 비교의 최종·구간 실행 시간은 `EXCLUDED`로 표시해 성능 집계와 판정에서 제외합니다. HTML에서 시간 축을 활성화하면 재생의 시간 제외가 HOLD 사유에 포함될 수 있습니다. HTML과 `shadow.external.replay.comparisons`에서 재생 비교를 확인할 수 있고, TARGET은 `shadow.remote.target.external.replay.captures`로 집계합니다. REMOTE 왕복 시간에는 사전 확인과 비교 전송 비용이 포함됩니다. OTel의 `shadow.external.replay.comparison`은 재생 비교에 해당하는 실행 스팬을 표시합니다.

아래 테스트는 각 전송에 다른 값을 반환하는 독립 loopback 서버를 쓰며 LOCAL, 별도 SOURCE/TARGET JVM, 응답 재사용, 의도된 값 차이와 차단 결과를 확인합니다.

```sh
mvn -pl shadow-spring-boot-starter -am -Dtest=ExternalReplayIntegrationTest,ExternalJsonReplayTest,NestedJsonReplayTest,ExtendedJsonReplayTest -Dsurefire.failIfNoSpecifiedTests=false test
```

## Grafana 실시간 운영 지표

1. 애플리케이션에 Spring Boot Actuator, Boot Micrometer 메트릭 및 Micrometer Prometheus 레지스트리를 연결하고 허용된 Prometheus에 `/actuator/prometheus` 스크레이프를 설정합니다. 서비스마다 서로 다른 `job_name`을 사용합니다. 같은 `job`의 여러 인스턴스는 합산되므로 한 서비스에서 서로 다른 판정 정책이나 히스토그램 경계를 섞으면 해석이 달라집니다.
2. Grafana에 Prometheus 데이터 소스를 추가하고 실제 scrape 간격을 지정합니다. **Dashboards → New → Import**에서 `config/grafana/shadow-validation.json`을 업로드합니다. 상단에서 데이터 소스, 서비스, 인스턴스, 구간과 기간을 고릅니다. 최종은 `final`, 업무 구간은 `step.<설정 ID>`입니다. 판정 상태는 LOCAL/SOURCE에 있고 TARGET은 SOURCE를 대신해 비교 결과를 생성하지 않습니다.
3. p50/p95/p99 패널이 필요하면 `shadow.metrics.execution-histogram=true`를 설정합니다. 기본값은 꺼짐이고, `shadow_execution_distribution_seconds_bucket`이 추가되고 기존 `shadow_execution_seconds`의 합계·건수·로컬 백분위는 유지됩니다. 버킷은 각 서비스·인스턴스·구간·측정 측 조합에 추가되므로 필요할 때만 켭니다. 구간 이름에 주문 번호 등 요청별 식별자를 넣지 마세요. 히스토그램이 없을 때도 평균과 판정 건수 패널을 사용할 수 있습니다.

시간은 초 단위 Prometheus 값을 ms로 환산합니다. 평균은 실행 합계 ÷ 측정 표본 수이고, 백분위는 합산 버킷에서 추정합니다. HTML과 보고서 스냅샷은 수집기 시작 이후 완료된 시간 쌍을 누적합니다. 실시간 Grafana 시계열은 각 시점의 `$__rate_interval`을 쓰며 표는 선택 기간의 `increase()`를 사용합니다. 수집 범위, 버킷 보간, 스크레이프 간격, 초기 시계열의 첫 관측 때문에 두 대시보드의 값은 다를 수 있고 실시간 표에 외삽 소수가 나타날 수 있습니다. 분모가 0이거나 관측이 없으면 비율은 공란입니다. 판정별 원시 건수는 값·시간 판정 건수 표에 표시됩니다. [Prometheus 쿼리 함수](https://prometheus.io/docs/prometheus/latest/querying/functions/) · [Grafana 대시보드 가져오기](https://grafana.com/docs/grafana/latest/visualizations/dashboards/build-dashboards/import-dashboards/)

## 합성 주문으로 재현

JDK 21, Maven, Python 3가 필요합니다. 아래 명령은 세 JVM을 loopback에 띄우고 결과를 새 폴더에 생성한 다음 자신이 시작한 프로세스를 정리합니다. 같은 합성 주문을 LOCAL과 REMOTE에 실행합니다. `local/`과 `remote/`에는 빈 표본, 양쪽 선택 구간 생략을 포함한 PASS, 한쪽만 실행한 구간, 양쪽 필수 누락, 값 불일치와 배송 퇴행을 포함한 혼합 HOLD 보고서가 있습니다. `checks.json`에서 실제 HTML 대조 수와 미표시 수를 확인할 수 있습니다. `aggregate-comparison.csv`의 `html` 열은 최종 HOLD 보고서에서 읽은 UTC 시각, 판정명 또는 표시 수치입니다. 해당 지표가 HTML에 별도 표시되지 않으면 `html_status=not_displayed`로 기록하고 값은 비워 둡니다. 직접 스크레이프한 값, Prometheus에서 실행한 대시보드 쿼리 결과, Chrome으로 받은 Grafana 쿼리 응답은 각각 별도 열에 기록합니다. 시각은 외부에서 측정한 JVM 시작·준비 및 배치 실행 구간으로 범위를 검증하고, 같은 스냅샷의 정확한 시각을 Prometheus 값과 대조합니다. 재현 스크립트는 생성 HTML 사본에서 항목을 빼거나 중복·변조했을 때 검증이 실패하는지도 확인합니다.

```sh
mvn clean verify
python3 scripts/verify-validation-report.py --out ./validation-results
```

샘플에 Prometheus 실시간 스크레이프와 Grafana 가져오기 검증을 추가할 수 있습니다. 아래 경로는 임시 디렉터리에 푼 로컬 바이너리의 위치로 바꿉니다. 프로세스마다 새 포트와 임시 데이터 디렉터리를 사용합니다.

```sh
python3 scripts/verify-validation-report.py --out ./validation-stack-results \
  --prometheus /tmp/tools/prometheus/prometheus \
  --grafana-home /tmp/tools/grafana
```

화면까지 검증하려면 Node.js와 Chrome/Chromium을 준비하고 임시 위치에 `npm install --prefix /tmp/shadow-browser playwright-core`을 실행합니다. 같은 명령에 `--chrome /path/to/chrome --playwright /tmp/shadow-browser/node_modules/playwright-core`를 추가하면 데스크톱과 좁은 창 HTML 및 Grafana 스크린샷을 생성합니다. 첫 배치의 단계별 보고서와 두 배치 누적 보고서를 스크레이프합니다. 스냅샷 대시보드는 누적 HTML과 동일한 기간·집계를 보여 줍니다. 실시간 패널 검증은 두 번째 배치의 이동 조회창에서 증분과 백분위 추정을 별도로 확인합니다.
