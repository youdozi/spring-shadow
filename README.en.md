# Spring Shadow

[한국어](README.md) · [User guide](docs/guide.en.md)

Spring Shadow compares an existing implementation (AS-IS) with a candidate (TO-BE) using the same input. The caller receives the existing implementation’s result or exception. After an existing call succeeds and is sampled, Shadow runs the candidate and delivers a comparison report asynchronously. The example below returns an order quote of **45,000 KRW** while reporting a shipping discrepancy that would have raised the candidate’s quote to **48,000 KRW**.

Under overload, Spring Shadow 0.10.2 skips candidates that waited too long to finish in time, so workers go to comparisons that still can. Adaptive sampling keeps its rate through short bursts and follows load even when no rate is set. [Adaptive sampling](docs/guide.en.md#adaptive-sampling-and-cutover-readiness) · [Operations profile and metrics](docs/guide.en.md#operations-profile-and-metrics) · [0.10.2 release notes](docs/release-0.10.2.md#english)

## First comparison in five minutes

Use a Boot 3 application with JDK 17 or later and Maven 3.9+. This example uses the 0.10.2 Starter from Maven Central. To try this checkout, [build from source](#build-from-a-local-checkout) and use `local.shadow:shadow-spring-boot-starter:0.10.2`. [Maven Central 0.10.2](https://central.sonatype.com/artifact/io.github.youdozi/shadow-spring-boot-starter/0.10.2)

```xml
<dependency>
    <groupId>io.github.youdozi</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.10.2</version>
</dependency>
```

Add this Bean in a package scanned by your application and call `calculate(450)` from another Bean. To run the same calculation right away, copy the [complete example](docs/guide.en.md#try-the-annotation-in-a-separate-app) for Maven and Gradle.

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

The caller gets `Quote[totalCents=450]`. The default log reports `status=COMPARED`, `mismatches=1` and the changed `totalCents` field with values withheld. To show `450` and `480`, set `shadow.differences.value-paths[0]=totalCents` for this synthetic example. [Field differences and troubleshooting](docs/guide.en.md#field-differences-and-troubleshooting)

- **More than one comparison**: The default log has no operation or method name. Register a [collector that logs the name](docs/guide.en.md#tell-comparisons-apart).
- **Turn it off**: Set `shadow.enabled=false` and restart. To turn it off without a restart, the app must already contain code that calls `configureRuntime`.
- **Check that it is off**: Set `shadow.diagnostics.enabled=true` and look for `annotationComparisons=false` in the startup log. `enabled=false annotationComparisons=true` means `shadow.enabled` is omitted, and `@Shadow` methods compare. [Turn off and check](docs/guide.en.md#turn-comparison-off-and-check-it)
- **Go back or take it out**: [Roll back to 0.9.1](docs/guide.en.md#roll-back-to-091) · [Remove](#remove)

![LOCAL comparison with @Shadow. The caller receives the original result, and sampled calls run the candidate with the same arguments and generate a comparison report.](docs/images/local-comparison.en.png)

## Choose a setup

| Goal | Setup |
| --- | --- |
| Try the bundled REST sample | Run it from a [local checkout](#build-from-a-local-checkout). |
| Compare two Java implementations in one app | Use `@Shadow` on a Spring Bean method or pass both calculations to `Shadow.compare`. |
| Compare in a separate JVM | Use **REMOTE SOURCE** for the existing request path and **REMOTE TARGET** for the candidate. The built-in transport uses loopback. |
| Measure a method or an item in a loop | Use `@ShadowStep` for a Spring-proxied method called once per side, or `Trace.step` with a repeat key for each item. |

[Install](#install) · [Connect the order services](#connect-the-order-services) · [Run LOCAL and REMOTE](#run-local-and-remote) · [Annotations and contracts](#annotations-and-contracts) · [Spring beans](#spring-beans) · [Troubleshooting](#troubleshooting) · [Regression tests](#regression-tests)

## Install

Spring Shadow 0.10.2 has a minimum of JDK 17 and, for the Starter, Spring Boot 3. The 0.2.0 release on Maven Central was tested with Boot 4.2.0 and OpenJDK 25.0.2 on macOS arm64, using Maven 3.9.12 and Gradle 9.9.4 independently. [0.2.0 JDK 25 release verification](docs/guide.en.md#jdk-25-release-verification) · [Compatibility matrix](docs/guide.en.md#compatibility) · [Automated Central verification](docs/releasing.md#verify-published-consumers)

The complete example below uses Boot 4.2.0 and JDK 21. If something goes wrong, you can [roll back to 0.9.1](docs/guide.en.md#roll-back-to-091) or [remove it](#remove). See [upgrade and rollback](docs/guide.en.md#upgrade-and-rollback) when moving from another version.

With Maven 3.9 or later, add this dependency inside `<dependencies>` in `pom.xml`. Maven uses Central by default.

```xml
<dependency>
    <groupId>io.github.youdozi</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.10.2</version>
</dependency>
```

In Gradle, add `mavenCentral()` to your repositories and add the dependency to the application module.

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

The starter brings in `shadow-core`, and also `jackson-core` from Jackson 3 and the OpenTelemetry API. Their versions are 3.1.8 and 1.49.0 on Boot 3.5.16, and 3.1.8 and 1.68.0 on Boot 4.2.0. The [install section of the guide](docs/guide.en.md#install) has the full list. For a Java app without Spring, use `io.github.youdozi:shadow-core:0.10.2` on its own. Java imports still use `local.shadow` and `local.shadow.boot`. [Starter POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.10.2/shadow-spring-boot-starter-0.10.2.pom) · [Core POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.10.2/shadow-core-0.10.2.pom)

To build a separate app from Central and send its first request, follow [Connect the order services](#connect-the-order-services) and [LOCAL](#local).

### Remove

Delete all three of the following and rebuild from scratch with `mvn clean package` or `gradle clean bootJar`. If you delete only the dependency, you get the error `package local.shadow.boot.annotation does not exist`. Without `clean`, Maven can reuse the old classes and hide this error.

1. **Dependency**: `shadow-spring-boot-starter`, and `shadow-core` if you declared it
2. **Code**: Imports that start with `local.shadow`, `@Shadow` and `@ShadowStep`. Replace `Shadow.compare` with a direct call to the existing calculation, and delete beans that use Shadow types, such as collectors. The candidate method stays as an ordinary method, so delete it if you no longer need it.
3. **Settings**: `shadow.*` settings, environment variables that start with `SHADOW_`, `--shadow.*` arguments and the contract YAML file

The library is gone when `jar tf <app>.jar | grep BOOT-INF/lib/shadow-` prints nothing. If your app uses the Jackson 3 or OpenTelemetry libraries that came along, declare those dependencies yourself.

### Build from a local checkout

Run the following from the checkout root to verify LOCAL and REMOTE in one command. Use Linux, macOS or WSL with Python 3.9+, Maven 3.9+ and JDK 17. Set `JAVA_HOME` to JDK 17 if several JDKs are installed.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

`status=passed`, `stage=complete` and exit code 0 mean the demo observed the expected results, including a deliberate shipping mismatch and a transport failure after TARGET stops. An agent can invoke the [checkout skill](.agents/skills/spring-shadow/SKILL.md) with `$spring-shadow`. [Result fields and exit codes](docs/guide.en.md#verify-in-one-command)

To use locally modified starter code in another Maven app, run `mvn -pl shadow-spring-boot-starter -am install` from the repository root and use `local.shadow:shadow-spring-boot-starter:0.10.2`.

You can also build and run the bundled REST sample directly from the checkout root. It listens on `127.0.0.1:18841`. Its curl request uses `{"unitPrice":25000,"quantity":2,"membership":"MEMBER"}` and its report includes the discount and shipping checks. Stop it before starting the separate app below. [Bundled example and verification](order-rest-sample/README.md) · [Example source](order-rest-sample/src/main/java/local/shadow/orderrest/OrderRestApplication.java) · [Matching and invalid requests](docs/guide.en.md#verify-with-the-order-rest-sample)

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar
```

## Connect the order services

Create a separate directory named `shadow-quote` with the files below. When a member buys two items at 25,000 KRW each, both calculations apply a discount of 5,000 KRW. The existing service checks the 50,000 KRW free-shipping threshold before the discount. The candidate checks it after the discount and charges 3,000 KRW. Both services only calculate values. Keep writes, messages and other side effects on the existing request path.

<details>
<summary>pom.xml and complete Spring Boot application</summary>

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

`src/main/resources/application.yml` enables LOCAL with a 100% sample rate for this example. When `shadow.enabled` is not set, `@Shadow` methods compare and `Shadow.compare` does not. This example calls `Shadow.compare`, so it needs `true`. The other defaults are LOCAL, a sample rate of `1.0`, and a comparison timeout of `250ms`.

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

`src/main/resources/order-quote-shadow.yml` declares the operation ID, contract version, input schema version, comparison modes and required shipping step. Both JVMs use this same file in REMOTE. Copy it into the app’s resources. `classpath:` reads bundled resources, while relative `file:` paths resolve from the JVM’s working directory.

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

LOCAL compares Java values and uses the configured comparator. The YAML’s `INT64` and units do not validate or convert LOCAL inputs. In REMOTE, the SOURCE encoder sends only the listed fields as signed 64-bit integers. The TARGET decoder reconstructs and validates the immutable record. The default REMOTE value conversion accepts `Integer` or `Long` and normalizes to `Long`. The shared contract sets the modes and tolerances.

## Run LOCAL and REMOTE

### LOCAL

From the separate app’s directory, build the JAR and start it.

```sh
mvn package
java -jar target/shadow-quote-0.0.1-SNAPSHOT.jar
```

Wait for `Started QuoteApplication` and send a request from another terminal.

```sh
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":2,"member":true}'
```

HTTP 200 contains the existing quote.

```json
{"payable":45000,"currency":"KRW"}
```

The `quoteReports` collector logs the final and shipping verdicts on a report worker.

```text
quote-shadow operation=order-quote status=COMPARED final=MISMATCH steps=[shipping=MISMATCH] remote=false
```

For a match, send `{"unitPrice":49999,"quantity":1,"member":false}` and check for `52999` and `final=MATCH`. A quantity of `0` yields HTTP 400. Stop LOCAL with Ctrl+C before starting REMOTE.

### REMOTE

The SOURCE profile enables the request app and sets the destination port. The TARGET profile starts Shadow’s loopback listener and disables the Spring web server. `RemoteSource.register` runs once when the SOURCE bean is created. On TARGET, the starter discovers the `RemoteTargetOperation` bean and uses its decoder and candidate callback. With a YAML contract, a registered operation must match its ID, schema version, input fields and step IDs.

<details>
<summary>REMOTE profile YAML files</summary>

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

Build again after adding the profile files. The commands generate a token for the two loopback JVMs. TARGET defaults to port `0` (an ephemeral port). The profiles use the same fixed port so SOURCE can find TARGET. For this example an explicit `shadow.target.url` takes precedence over the port and uses `http://127.0.0.1:<port>/_shadow/v1/compare`. The token must contain 32–128 ASCII letters, digits, underscores or hyphens.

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

SOURCE starts only after `Started QuoteApplication` appears in the new TARGET’s temporary log and its PID is still alive. If TARGET exits first or startup cannot be confirmed within 30 seconds, the command prints the TARGET log and exits.

Wait for SOURCE to log `Started QuoteApplication` and send the same curl request. The body still shows 45,000 KRW, and the SOURCE report ends in `remote=true`. To observe candidate unavailability, stop the printed TARGET PID with `kill <TARGET_PID>` from another terminal and repeat the request. The SOURCE still returns HTTP 200 and the original quote.

```text
quote-shadow operation=order-quote status=REMOTE_TRANSPORT_FAILED final=- steps=[] remote=true
```

Ctrl+C stops SOURCE and any remaining TARGET process and removes the temporary log. To try disabled mode, start the app again as shown below. The same request returns the original quote without a comparison report.

```sh
java -jar target/shadow-quote-0.0.1-SNAPSHOT.jar --shadow.enabled=false
```

[Bundled REMOTE guide](docs/guide.en.md#run-remote-in-separate-jvms)

## Distributed example

From this checkout, start Boot 3 SOURCE and TARGET, Prometheus, and Grafana.

```sh
docker compose -f distributed-sample/compose.yml up --build -d
python3 distributed-sample/verify.py
```

The sample uses HTTPS and a generated REMOTE API key. It verifies an intentional quote mismatch while the SOURCE still returns the original total of 105. Open the Spring Shadow dashboard at [local Grafana](http://127.0.0.1:13000/d/spring-shadow). [Distributed setup and diagnostics](docs/guide.en.md#distributed-boot-3-example)

## Annotations and contracts

| Item | Behavior |
| --- | --- |
| Import and placement | Import `local.shadow.ShadowStep` and place `@ShadowStep` on a public instance method of a Spring-managed bean. With a JDK proxy, call through the interface. With a class-based proxy, use an overridable method. |
| `name` | Required. Use the same fixed step ID on both sides, such as `shipping`. Use identifiers without business data. |
| `mode` | Optional. Import `local.shadow.Mode`. The default is `VALUE`. `TIME` records elapsed time, `BOTH` records both axes, and `OFF` suppresses the observation when selected by the effective policy. |
| Required steps | The annotation has no required flag. Set `required: true` on the contract step. An optional step omitted on both sides produces no verdict for that step. |
| Repeated steps | The annotation uses the fixed repeat key `@ShadowStep`. Multiple calls with the same name on one side produce a duplicate. Use `Trace.step(stepId, repeatKey, supplier)` with a stable, distinct key for each item on both sides. |
| Recording scope | Only a synchronous invocation through a Spring proxy within an active comparison is observed. Self-invocation, directly constructed instances and work on separately created threads bypass recording. Asynchronous return types do not measure the eventual result or completion time. |

Without a YAML contract, `shadow.steps.<name>` takes precedence over the annotation’s mode in LOCAL. An unconfigured annotation falls back to its mode with a 1 ms absolute and 20% relative tolerance. When a contract supplies a step policy, that policy takes precedence over both. Contract-free `Trace.step` calls use the per-step configuration and run the supplier without measuring when its ID has no configured policy.

<details>
<summary>Explicit steps, per-step YAML and method bindings</summary>

For the same app without Shadow annotations, remove both `@ShadowStep(name = "shipping")` lines and their import. Replace the fee assignment in `priceWith` with the following line. Keep the contract as originally shown. For loops, use an item key instead of the fixed `"order"` and generate the same key for the corresponding item on each side. Record each step through one mechanism.

```java
long fee = trace.step("shipping", "order", () -> shipping.fee(subtotal, discount));
```

To try LOCAL without the contract file, remove `shadow.contract-location` and add the following step settings. In contract-free YAML, `shadow.final-check` separately controls the final comparison.

```yaml
shadow:
  enabled: true
  steps:
    shipping:
      mode: BOTH
      absolute-tolerance: 1ms
      relative-tolerance: 0.20
```

To check implementation identity in the annotated app, append the following to the original contract YAML. Include every step under both roles. The optional `beanName` adds a check for the named Spring singleton proxy. Omitting it checks only the class and method. LOCAL resolves both roles at startup. In REMOTE each JVM resolves its own role. A direct `Trace.step` capture for a bound step is a binding mismatch.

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

[Contract details and limits](README.reference.ko.md)

## Spring beans

The starter uses Spring Boot auto-configuration. Add the dependency and inject the beans you need.

| Mode | Starter beans and activation | Application registration |
| --- | --- | --- |
| All modes | `Shadow`, a logging `ReportCollector` and a deep-equality `ValueComparator` are supplied when missing. The starter also provides `ExternalHttp`, which uses its own replay settings. | Provide a collector or comparator bean to replace its default. The quote app provides its own collector in LOCAL and SOURCE. |
| LOCAL | The `Shadow` engine runs both callbacks. The LOCAL contract is loaded when enabled and a path is configured. The `@Shadow` advisor is installed when `shadow.enabled` is omitted or `true`, and the `@ShadowStep` advisor only when it is `true`. | Inject `Shadow` and call `compare` with the existing and candidate service beans. |
| REMOTE SOURCE | `RemoteSource` is created when enabled with mode `REMOTE` and role `SOURCE`. When a contract file is configured, the starter supplies `RemoteContract` unless an application bean provides it. The advisor records the SOURCE methods. | Call `RemoteSource.register` once per operation with a contract, input encoder and existing callback. Use the returned calculation to handle requests. |
| REMOTE TARGET | `RemoteTarget` starts a loopback listener when enabled with mode `REMOTE` and role `TARGET`. The same conditional `RemoteContract` bean is available, and the advisor records TARGET methods. | Provide at least one `RemoteTargetOperation` bean with a contract, decoder and candidate callback. Use a distinct operation ID for each bean. |
| Optional reporting | A single or primary Micrometer `MeterRegistry` enables metrics when Micrometer is present. `shadow.html-report.enabled=true` enables the HTML observer. The auto-configured `Shadow` invokes these alongside the collector. | Supply a registry or enable HTML as needed. A TARGET capture supplies remote-side metrics when configured. Read pairwise comparison reports on SOURCE. |

Use one collector, comparator or custom contract per injection point, or select a primary bean with `@Primary` when that type has multiple candidates. Duplicate operation IDs fail registration on SOURCE and fail startup on TARGET. In the example, the shipping beans share an interface, so `@Qualifier` identifies the two implementations. Keep the starter’s `Shadow` for contract, metrics and observer wiring. Supplying a custom `Shadow` replaces this wiring and must satisfy the configured candidate-protection and replay settings.

When `shadow.enabled=false`, the starter still provides its fallback `Shadow` bean. It skips the comparison and runs the original callback. The starter does not install its annotation advisor or create REMOTE SOURCE/TARGET infrastructure, and skips loading the LOCAL contract file. Adding `shadow.runtime-control.enabled=true` prepares all of these except TARGET for [runtime controls](docs/guide.en.md#runtime-controls). The example applies the same enabled condition to the application’s TARGET operation bean so it does not require a contract while disabled.

<details>
<summary>Register a contract directly or customize report handling</summary>

Add this method inside `QuoteConfiguration` to provide the REMOTE contract explicitly. With the shared YAML still configured, the declaration must satisfy that YAML. Without the YAML, supply matching contracts and comparison settings on both JVMs. Use the `RemoteContract` overload with a value converter if the application returns a type other than the supported numeric values, and project only the intended value.

```java
@Bean
@Profile({"remote-source", "remote-target"})
RemoteContract quoteContract() {
    return new RemoteContract("order-quote", 1,
            java.util.Set.of("unit-price", "quantity", "member"), java.util.Set.of("shipping"));
}
```

The `quoteReports` bean replaces the starter’s logging collector. `ReportCollector.collect(Report)` receives the operation, status, nullable final check and step results on the report worker. Keep the handler bounded and avoid logging original payloads, credentials or user data. Slow delivery can cause report-capacity skips. Exceptions from the collector count as delivery failures without changing the original response.

</details>

## Operational controls and reports

- Reuse `shadow.sample-rate`, `shadow.timeout`, `shadow.workers` and `shadow.queue-capacity` for sampling and bounded background comparisons. Enable per-operation LOCAL circuit breakers through `shadow.circuit-breaker.local-operations`.
- Turn comparison on or off and change the sample rate without a restart through the `Shadow.configureRuntime` API. The app must already contain code that calls it. See the [runtime controls](docs/guide.en.md#runtime-controls).
- Export aggregate HTML and JSON. The [report guide](docs/guide.en.md#html-and-grafana) explains denominators, withheld values and timing coverage.
- Version 0.6.0 adds [comparison rules](docs/guide.en.md#comparison-rules) and an opt-in [CI quality gate](docs/guide.en.md#quality-gate-for-ci) that checks coverage as well as matches.

## Troubleshooting

| What you see | What to check |
| --- | --- |
| `COMPARED` with `MISMATCH` | Comparison completed, and values differ. Check the final value and each step independently. In this example only the shipping step changes the final value. |
| No report | Check `shadow.enabled`, sampling, report capacity, and whether the original call returned successfully. Reports arrive asynchronously. |
| `REQUIRED_STEPS_MISSING` or `STEP_BINDING_MISMATCH` | Check the missing or mismatched side, the step ID, Spring proxy call and declared method or bean. Check repeat keys separately when diagnosing duplicate observations. |
| `COLLECTION_FAILED` | Check whether the LOCAL operation and step IDs match the contract, and whether measurement stayed on the callback thread and within the configured step limit. |
| `REMOTE_CONTRACT_MISMATCH` | Compare YAML versions, fields, modes and bindings across both JVMs. Confirm that the registered operations match the local contract. |
| `REMOTE_TRANSPORT_FAILED` or `REMOTE_PROTOCOL_FAILED` | Check TARGET startup, loopback port, shared token and compatible request/response format. SOURCE still serves the original result. |
| `CANDIDATE_FAILED`, `TIMED_OUT` or `SATURATED` | Check the candidate exception, timeout or queue capacity. Timeouts request cancellation. A candidate that ignores interruption can continue to occupy a worker. |

[HTML and Grafana reporting](docs/guide.en.md#html-and-grafana) · [Maven modules](pom.xml) · [Detailed reference in Korean](README.reference.ko.md)

`shadow-core` can also be used without Spring. [Core module](shadow-core/pom.xml)

## Project links

[Versioning policy](docs/versioning.md) · [Compatibility policy draft for 1.0.0](docs/compatibility-1.0-draft.md) · [Release procedure](docs/releasing.md) · [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Reporting security issues](SECURITY.md)

[Maven Central publishing and dry runs](docs/releasing.md#maven-central-publishing)

## Regression tests

[GitHub Actions CI](https://github.com/youdozi/spring-shadow/actions/workflows/ci.yml) runs on pushes to `main` and when pull requests targeting `main` are opened or updated. You can also run it manually from the Actions tab.

CI runs the full Maven build and tests on Linux. It checks the order REST flow in LOCAL and in separate REMOTE JVMs, including HTTP 200 and 400, disabled comparisons, and TARGET pause and shutdown. It also verifies the existing order samples’ comparisons, contracts, method and bean bindings, and the validation sample’s HTML reports and metrics.

CI uses Google Cloud’s Maven Central mirror for Maven. It builds the Central libraries on JDK 17 and tests Maven consumers on Boot 3.0.0 and 3.5.16 with JDK 17, and Boot 4.2.0 with JDK 21. It also runs standalone Gradle consumers from the same build bundle, including Boot 4.2.0 with Gradle 9.9.4 on JDK 25. The regression tests run as four parallel jobs, and the required Regression tests check passes only when all four succeed. [Gradle compatibility matrix and reproduction commands](docs/guide.en.md#reproduce-the-gradle-ci-checks)

To reproduce the Boot 4.2.0 reactor and sample checks locally, use JDK 21, Maven 3.9 or later, and Python 3.13 in a POSIX shell at the project root.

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

Three compatibility tests that require a prior TARGET classpath (`shadow.replay.baseline.classpath`) are skipped because the public repository has no revision from which to build that baseline. CI also excludes long-running load tests and integration with a Prometheus server, Grafana, and a browser.

## License

This project is licensed under the [MIT License](LICENSE).
