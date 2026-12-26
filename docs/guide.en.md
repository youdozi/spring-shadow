# Spring Shadow user guide

[English README](../README.en.md) · [한국어 가이드](guide.ko.md)

## Try the annotation in a separate app


This complete example runs on 0.10.2 from Maven Central. You do not need to check out the repository. Use JDK 17 or later, and save the Java file below and either the Maven or the Gradle build file in an empty directory. Tested with Boot 3.5.16, JDK 17, Maven 3.10.0 and Gradle 8.14.6.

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
            Thread.sleep(1000); // Comparison and reporting are asynchronous.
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

**Maven** 3.9 or later: `pom.xml`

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

**Gradle** 8.x from 8.14: `build.gradle`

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

All four runs print `quote=450`. The first run reports `status=COMPARED`, `mismatches=1` and the changed `totalCents` field. The second also shows the values of this synthetic example, `before=450, after=480`. The third logs one line with the settings applied at startup. The fourth turns comparison off, so there is no `status=COMPARED` log.

To try the current checkout, [build it from source](../README.en.md#build-from-a-local-checkout) and change the dependency's `groupId` to `local.shadow`. Gradle also needs the [`mavenLocal` setting](#compatibility).

### Turn comparison off and check it

Set `shadow.enabled=false` and restart the app. The value is read only at startup, so changing it in a running app has no effect. The default log does not say that comparison is off. Set `shadow.diagnostics.enabled=true` as well to see it in the startup log.

```text
Shadow settings mode=LOCAL enabled=false annotationComparisons=false ...
```

| `shadow.enabled` | Startup log | `@Shadow` | `Shadow.compare` |
| --- | --- | --- | --- |
| Omitted | `enabled=false annotationComparisons=true` | Compares | Runs only the original |
| `true` | `enabled=true annotationComparisons=true` | Compares | Compares |
| `false` | `enabled=false annotationComparisons=false` | Runs only the original | Runs only the original |

Read `annotationComparisons` to see whether `@Shadow` methods compare. When the setting is omitted, `enabled=false` applies only to `Shadow.compare`. The table is for LOCAL, and the log shows the state at startup.

To turn comparison off without a restart, the app must already contain code that calls `configureRuntime`. [Runtime controls](#runtime-controls)

### Tell comparisons apart

The default comparison log has no operation or method name. With two or more `@Shadow` methods, the line alone does not tell you which comparison it is. Register a collector bean that logs the operation ID. In the example above, save it as `src/main/java/example/ShadowReports.java`.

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

- This bean replaces the default comparison log. It withholds values the same way as the default log.
- The default operation ID of `@Shadow` is `fully.qualified.ClassName#method`. Overloaded methods with the same name share an ID, so give each a different `operation`, as in `@Shadow(target = "newCalculate", operation = "quote")`.
- The operation ID of `Shadow.compare` is its first argument.
- The `operation` tag on the Micrometer metrics also tells them apart.

### Field differences and troubleshooting

- The Starter compares annotated synchronous methods in LOCAL mode when `shadow.enabled` is omitted. Explicit settings such as `shadow.enabled=false`, `shadow.sample-rate=0` and `shadow.final-check.mode=OFF` take precedence. Existing `Shadow.compare` and `@ShadowStep` use their existing `shadow.enabled=true` requirement. Custom `Shadow`, `ValueComparator` and `ReportCollector` Beans take precedence. A custom comparator can supply sanitized details through `ValueComparator.differences`.
- Use ordinary proxy calls between Spring Beans. Self-invocation bypasses interception. Put `@Shadow(target = "newCalculate")` on a public, non-static, non-final method with a synchronous result and provide a distinct, compatible public candidate on the same Bean with identical parameter types. For an interface-based proxy, expose both methods on the interface. Use an explicit `operation` matching the configured LOCAL contract ID if you use a contract. A missing or invalid target produces an `Invalid @Shadow configuration` message identifying the method and the remedy.
- Pass immutable input and return immutable results. Keep candidates free of database access, external calls, messages, writes and other side effects. If a candidate has to query a database, first apply the [settings that keep connections free](#when-a-candidate-queries-a-database). Both calculations use the same argument objects. The candidate runs asynchronously and can run outside request-thread context.
- The default comparator keeps the existing deep-equality verdict. For a mismatched final result with the same Java record type, `ReportCollector.Detailed` and the default collector show changed scalar component paths and changes to or from `null`. Nested records are supported to four components. The scan visits at most 64 fields and emits up to eight paths. Other return shapes still produce the ordinary verdict.
- Values are withheld by default. Set `shadow.differences.value-paths[0]=totalCents` to allow previews for that exact path across compared records. Allow only fields safe to log in every applicable operation. Supported previews are primitive wrappers, strings, enum names and null. Each preview is single-line and at most 80 UTF-16 code units. Remove an allowlist entry to withhold its value again.
- A rejected `shadow.sample-rate` must be between 0 and 1. Use a positive duration such as `250ms` for `shadow.timeout` and positive worker and queue sizes. Provide exact identifiers such as `totals.shippingCents` for `shadow.differences.value-paths`. To debug a candidate failure, test the candidate directly with the same immutable input in a test environment.

## Install

Use JDK 17 or later and a Spring Boot version from the compatibility matrix below. The complete README example uses Boot 4.2.0 on JDK 21. Add the `0.10.2` dependency below inside `<dependencies>` in `pom.xml`. Maven 3.9 or later uses Central by default.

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

The starter brings in `shadow-core` automatically. For a Java app without Spring, use `io.github.youdozi:shadow-core:0.10.2` on its own. Java imports still use `local.shadow` and `local.shadow.boot`. [Starter POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.10.2/shadow-spring-boot-starter-0.10.2.pom) · [Core POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.10.2/shadow-core-0.10.2.pom)

Jackson and OpenTelemetry libraries come along too. These are the libraries added to the executable JAR when the 0.10.2 Starter was added to an app that already uses Spring MVC.

| Spring Boot | Libraries added besides Shadow |
| --- | --- |
| 3.5.16 | `tools.jackson.core:jackson-core` 3.1.8, and `opentelemetry-api` and `opentelemetry-context` 1.49.0 from `io.opentelemetry` |
| 4.2.0 | `opentelemetry-api`, `opentelemetry-common` and `opentelemetry-context` 1.68.0 from `io.opentelemetry`. Boot's web starter already includes `jackson-core` 3.1.8. |

The Jackson 2 that Boot 3.5.16 uses stays in place. Jackson 3 uses the group and package name `tools.jackson`, so both are included. The result can differ with another Boot version or if your app manages versions itself, so check it with `mvn dependency:tree` or `gradle dependencies --configuration runtimeClasspath`.

For a complete app using Central, follow [Connect the order services](../README.en.md#connect-the-order-services) and [run it in LOCAL mode](../README.en.md#local). To use a modified starter from a checkout, see [Build from a local checkout](../README.en.md#build-from-a-local-checkout).

## Upgrade and rollback

### Roll back to 0.9.1

1. Change the Starter dependency version to `0.9.1`. Core follows it. If you also declare Core explicitly, use the same version.
2. Rebuild the app with `mvn clean package` or `gradle clean bootJar`, and restart it. If you used only APIs and settings that exist in 0.9.1, leave the code and settings as they are.
3. If you use only LOCAL, check that the original responses and the comparison log appear, and you are done. You do not need the REMOTE checks. If you use REMOTE, roll back both SOURCE and TARGET and also check a comparison between them.

The 0.9.1 startup log has no `annotationComparisons`. To take the library out completely, follow [Remove](../README.en.md#remove).

If you use readiness windows, check the names in `shadow.readiness-windows.operations` before you roll back. 0.9.1 accepts only names of up to 80 characters that start with an ASCII letter or digit and contain only ASCII letters, digits, `_`, `.`, `:` and `-`. The app does not start if the list has any other name, such as a default operation ID like `com.shop.Pricing#quote` or a name you wrote in Korean. Change such a name both in the list and in `operation` on `@Shadow`, or wherever your code passes it. After a rename, earlier windows are not continued and a new history starts.

### Other versions and REMOTE

Align the source-built Starter and Core at `0.10.2`. If both APIs appear in one Java file, import `local.shadow.boot.annotation.Shadow` for the annotation and refer to the engine as `local.shadow.Shadow`. Before a REMOTE rollback to 0.4.0, restore the loopback Bearer configuration on both peers. Restore both libraries, rebuild the application, and check the modes you use.

0.10.2 keeps the public API, setting keys, wire formats and storage formats of 0.10.1, 0.10.0 and 0.9.1. Upgrade from 0.10.0 and 0.10.1, which can skip candidates that would finish in time. Compared with 0.9.1, candidate execution under overload and adaptive sampling without rates behave differently, so read the [0.10.0 migration notes](release-0.10.0.md#english) and the [0.10.2 notes](release-0.10.2.md#english). To roll back to 0.9.0, align both libraries at `0.9.0` and rerun the same checks. Instances on 0.9.0 leave their Redis lease to expire at shutdown. To roll back to 0.8.0, restore both libraries and the previous operations and readiness settings, then rerun LOCAL and REMOTE checks and assess a fresh distributed window.

Update the Maven or Gradle Starter dependency to `0.10.2`. If you also declare Core explicitly, use `0.10.2` for both. Keep the application's Boot parent or BOM. A library upgrade does not require a Boot major-version upgrade. Rebuild the app and rerun its LOCAL checks. For REMOTE, check both peers with the same operation IDs, contract version and hash, and replay registrations before rolling out.

To roll back from 0.2.3, restore 0.2.2 for both dependencies and rerun your LOCAL and REMOTE checks. For a rollback to 0.1.3, restore the previous runtime and configuration together. Central 0.1.3 requires Java 21 and was verified with Boot 4.2.0. If you migrated to Java 17 or Boot 3, restore the previous stack before running 0.1.3. For a rolling upgrade or rollback with external HTTP replay, follow [the peer compatibility checks below](#upgrade-and-rollback-across-replay-peers).

## Compatibility

Spring Shadow 0.10.2 targets Java 17 in both `shadow-core` and `shadow-spring-boot-starter`. Core works without Spring. The starter compiles against Boot 3.0.13. A Maven app using the Boot 3.0.0 BOM also passed the consumer checks. The repository samples default to Boot 4.2.0.

| Spring Boot | Tested JDK | Isolated consumer |
| --- | --- | --- |
| 3.0.0 | 17 | Maven |
| 3.0.13 | 17 | Maven, Gradle |
| 3.1.12, 3.2.12, 3.3.13, 3.4.13 | 17 | Maven |
| 3.5.16 | 17, 21, 25 | Maven (17, 21, 25), Gradle (17, 21) |
| 4.0.10, 4.1.3 | 17 | Maven |
| 4.2.0 | 17, 21, 25 | Maven (17, 21, 25), Gradle (17, 21, 25) |

The table includes earlier local checks with Maven 3.9.12 and Gradle 8.14.3. CI uses Gradle 8.14.6 for Boot 3.5.16 on JDK 17 and 21, and Gradle 9.9.4 for Boot 4.2.0 on JDK 17, 21, and 25. Boot 3.5 lists Gradle 7 and 8, and running Gradle on JDK 25 requires Gradle 9.1 or later. [Boot 3.5 requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Boot 4.2 requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Gradle Java compatibility](https://docs.gradle.org/current/userguide/compatibility.html#java) · [Gradle distribution checksums](https://gradle.org/release-checksums/)

Each Gradle CI run verifies the distribution SHA-256 before unpacking it, then packages an independent order REST app using the staged Starter and its transitive Core. The verifier checks both nested JARs byte for byte, checks the packaged and running Boot and JDK versions, and checks original HTTP responses, LOCAL matches and mismatches, disabled Shadow, and REMOTE between separate JVMs on the same pair. The JDK 21 run also checks that a wrong Boot expectation and a JDK 17 process are detected. Mixed-version REMOTE runs separately with Maven-built apps.

Use your application's Spring Boot Maven parent/BOM or Gradle dependency management. For source testing, run `mvn -pl shadow-spring-boot-starter -am install` with JDK 17 or later and select `local.shadow:shadow-spring-boot-starter:0.10.2` in your application. A Gradle app can resolve the source build through `mavenLocal { content { includeGroup("local.shadow") } }`. If the app manages dependencies with native Gradle, keep `implementation(platform("org.springframework.boot:spring-boot-dependencies:<your-boot-version>"))` alongside the starter dependency.

The table lists tested combinations, including earlier source-build checks. Java 16 and earlier and Spring Boot 2 are unsupported. Other JDK, Boot, and build-tool combinations are outside the verified matrix.

Spring Boot 3.x has reached the end of OSS support. For production, use a Spring Boot line still receiving security fixes and a JDK supported by that line. Spring Boot 3.5 has commercial support options. [Spring Boot 3.0 requirements](https://docs.spring.io/spring-boot/docs/3.0.13/reference/htmlsingle/#getting-started.system-requirements) · [3.5 requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [4.2 requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Spring support policy](https://spring.io/support-policy/)

### JDK 25 release verification

On December 18, 2026, the order REST app was built and run on macOS arm64 with OpenJDK 25.0.2 and Spring Boot 4.2.0. The app declared one Maven Central dependency, `io.github.youdozi:shadow-spring-boot-starter:0.2.0`. Maven 3.9.12 started with an empty local repository, and Gradle 9.9.4 started with a separate empty user home. Both resolved the Starter and its transitive Core 0.2.0 from Central. [Starter POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.2.0/shadow-spring-boot-starter-0.2.0.pom) · [Core POM](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.2.0/shadow-core-0.2.0.pom)

The SHA-256 hashes of the Starter and Core POMs and JARs matched between separate Central downloads and both build tools’ caches. The Starter and Core JARs embedded under `BOOT-INF/lib` in both executable JARs also matched the hashes below.

| Maven Central JAR | SHA-256 |
| --- | --- |
| [Starter 0.2.0](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.2.0/shadow-spring-boot-starter-0.2.0.jar) | `4eef4f87f40b380f0348ea7bfe7f20f4bf846fd0d9b5b01f6d1a9b57007aeb5a` |
| [Core 0.2.0](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.2.0/shadow-core-0.2.0.jar) | `6ef5e9a5fd6f07646ae66f66f4a4dc7048edeba51f1abad457147bb935683ca7` |

Each app handled 29 requests to `POST /orders/quote`. All nine valid requests returned HTTP 200 and preserved the original order calculation’s JSON body byte for byte. All 20 invalid requests returned HTTP 400, with 10 requests each in LOCAL and REMOTE SOURCE.

- LOCAL produced both matching and mismatching comparisons.
- With Shadow disabled, LOCAL and REMOTE SOURCE returned the original response and produced zero comparison reports.
- With REMOTE, SOURCE and TARGET ran in separate JVMs and produced a matching comparison. While TARGET was paused, SOURCE returned the original response before receiving a mismatch report after TARGET resumed. After TARGET stopped, SOURCE still returned the original response and logged `REMOTE_TRANSPORT_FAILED`.

The local check covers the combination above and the order app on same-host loopback. The public CI JDK 25 step separately tests the Starter and Core from the CI build bundle using Boot 4.2.0 and Gradle 9.9.4. [CI job for the 0.2.0 source](https://github.com/youdozi/spring-shadow/actions/runs/49999488481/job/154122048601) · [Reproduce the Gradle CI checks](#reproduce-the-gradle-ci-checks)

### Reproduce the Gradle CI checks

From a clean Git checkout, set `JDK17`, `JDK21`, and `JDK25` to the JDK home directories. Use Maven 3.9 or later, Python 3.13, `curl`, and `unzip` in a POSIX shell. Gradle is downloaded by the verifier.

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

## How comparison works

When `shadow.enabled` is not set, `@Shadow` methods compare and `Shadow.compare` runs only the original. Setting `true` or `false` applies to both. When comparison is on, the starter allows sampled, successful AS-IS calls to submit candidate work to a bounded executor and queue. AS-IS runs once on the request thread and returns its result or throws its original exception. Candidate execution, comparison, and report collection run asynchronously. An AS-IS exception stops candidate submission. With `shadow.enabled=false`, Shadow runs only AS-IS and leaves its advisors and auto-proxy creator unregistered. Adding `shadow.runtime-control.enabled=true` registers them.

Pass immutable input to both implementations and keep the comparison results immutable. The candidate cannot assume access to the request scope or transaction of the original call. Shadow measures synchronous execution. The eventual completion time and result of work handed off to another thread or returned asynchronously fall outside that measurement.

## Configure LOCAL

LOCAL keeps both implementations in one application and needs no `shadow.role`, target URL, or token. Configure a policy for each explicit step you measure.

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

Use the same step ID and stable repeat key on both sides of `Trace.step`. Choose explicit keys for repeated items and keep business data and personal information out of those keys. To use `@ShadowStep(name = "discount", mode = Mode.BOTH)`, each callback must make synchronous calls through an injected Spring bean’s proxy. Self-invocation and directly instantiated objects bypass that measurement. The annotation has a fixed repeat key, so repeating the same named step on one side produces duplicates. Wrapping one step both ways records it twice. Without a contract, explicit steps need a step configuration, and a matching `shadow.steps` entry overrides the annotation’s mode and tolerances.

For a shared YAML policy, set `shadow.contract-location`. Relative `file:` paths resolve from the JVM working directory, and `classpath:` paths resolve from the application classpath. Define one operation per contract and pass its ID to `Shadow.compare`. The contract supplies final and step policies and tolerances. LOCAL uses the existing comparator for Java values, so a YAML `INT64` declaration neither converts Java values nor validates the input. To check method identity, add `methodBindings` with signatures for both roles and optionally `beanName` to identify singleton bean proxies. Bound steps require proxy instrumentation. Direct `Trace.step` recording for a bound step is a binding violation. [LOCAL contract example](../config/synthetic-local-order-shadow.yml)

## Verify with the order REST sample

### Verify in one command

Run from the checkout root on Linux, macOS or WSL with Python 3.9+, Maven 3.9+ and JDK 17. The script uses `JAVA_HOME` when set and looks for Java on `PATH` otherwise. Maven may download dependencies on the first build.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --check --json
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

The first command checks tool versions. The second builds the Boot 3 order sample, verifies synthetic orders over loopback and stops the JVMs it started. The demo allows 240 seconds for prerequisites, build and verification combined, plus process cleanup. If a shell tool needs a timeout, allow 270 seconds so the verifier can return its JSON result. Run the demo directly once and use its JSON for your report. Maven recreates the participating modules' `target/` directories. Use a separate checkout for concurrent builds. No external AI service or key is required.

With `--json`, stdout is a single JSON object and progress goes to stderr. Read `schema_version`, `status`, `stage`, `exit_code`, `versions`, `checks` and `next_action`. Unfinished check groups are `null`. The checks confirm three LOCAL matches, one REMOTE match, one deliberate shipping mismatch per mode and ten HTTP 400 responses per mode. REMOTE also confirms that the original order response survives TARGET shutdown and `expected_remote_transport_failed` is one.

Exit code 0 means success with `stage=complete` after the demo or `stage=preflight` after the prerequisite check. Codes 2, 3, 4, 5 and 6 mean invalid arguments, failed prerequisites, Maven build failure, unexpected verification results and execution failure respectively. Code 124 means timeout and 130 or 143 means interruption. On failure, use `stage` and `next_action` to decide what to check.

The skill is included in the source checkout and release source ZIP. From the source root, in an agent that supports checkout skills, try `$spring-shadow Verify the order REST demo`. To load the instructions directly, use the [checkout skill file](../.agents/skills/spring-shadow/SKILL.md).

#### Find the skill in Gemini CLI

From the Git checkout or extracted source ZIP root, run `gemini skills list`. Gemini CLI 0.74.1 discovers `spring-shadow` directly from `.agents/skills/` when workspace trust allows it and skills are enabled. Trust the folder through Gemini CLI only after reviewing the source. [Gemini CLI 0.74.1](https://github.com/google-gemini/gemini-cli/releases/tag/v0.74.1) · [Agent Skills](https://geminicli.com/docs/cli/skills/) · [Trusted folders](https://geminicli.com/docs/cli/trusted-folders/)

Gemini CLI 0.26.0 looks for project skills in `.gemini/skills/`. Upgrade to 0.74.1 to use direct discovery. Gemini sign-in and demo execution were deferred for the Spring Shadow 0.2.3 release. To keep 0.26.0, optionally link the existing skill within this checkout or extracted ZIP on Linux, macOS or WSL. Run the following from its root. The command leaves an existing entry in place.

```sh
test ! -L .gemini && test ! -L .gemini/skills &&
mkdir -p .gemini/skills &&
test ! -e .gemini/skills/spring-shadow &&
test ! -L .gemini/skills/spring-shadow &&
ln -s ../../.agents/skills/spring-shadow .gemini/skills/spring-shadow
```

Rerun `gemini skills list` and check for `spring-shadow [Enabled]`. Listing is a local check. Running the example through Gemini still requires a valid Gemini CLI sign-in and approval of any skill or tool prompts. [Gemini CLI sign-in](https://geminicli.com/docs/get-started/authentication/)

### Send requests manually

From the source checkout root, build the bundled REST sample with the local modules and run it in LOCAL mode. If port 18841 is in use, pass `--server.port=<free port>` and update the curl URLs to match.

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar
```

Run these requests one at a time from another terminal and wait for each report before sending the next request. The existing rule gives members a 10% discount on the item subtotal and waives the 3,000 KRW shipping charge once the subtotal before discount reaches 50,000 KRW. The example intentionally makes the candidate apply that threshold after the discount.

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

| Request | HTTP response | Asynchronous comparison log |
| --- | --- | --- |
| 49,999 × 1, STANDARD | 200, `{"payable":52999,"currency":"KRW"}` | `COMPARED`, final, discount, and shipping all `MATCH` |
| 25,000 × 2, MEMBER | 200, `{"payable":45000,"currency":"KRW"}` | `COMPARED`, final and shipping `MISMATCH`, discount `MATCH`. Candidate amount is 48,000 KRW |
| Quantity 0 | 400, error response | No calculation, so no `quote-served` or comparison log |

`COMPARED` means comparison finished. Read `final` and `steps` for the verdicts. The order of `quote-served` and `quote-shadow` messages depends on scheduling. Stop the app with Ctrl+C and restart it with this command to receive the same original amount without a comparison report. Stop it again before running REMOTE.

```sh
java -jar order-rest-sample/target/order-rest-sample-0.10.2.jar --shadow.enabled=false
```

[Controller](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderQuoteController.java) · [Pricing code](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderPricing.java) · [Profiles and bean registration](../order-rest-sample/src/main/java/local/shadow/orderrest/OrderRestApplication.java)

## Run REMOTE in separate JVMs

| Setting | SOURCE (existing implementation) | TARGET (candidate) |
| --- | --- | --- |
| Shared settings | `shadow.enabled=true`, `shadow.mode=REMOTE` | Same values |
| `shadow.role` | `SOURCE` | `TARGET` |
| `shadow.target.port` | TARGET port to connect to, 1–65535 | Loopback listener port. The default of 0 allocates a free port. Use the same fixed port as SOURCE for this setup |
| `SHADOW_TARGET_TOKEN` | Dedicated comparison token | Same token as SOURCE |
| Registration | At startup, use `RemoteSource.register` to register the integer field projection and AS-IS calculation. Call `compare` on the returned calculation | Register one `RemoteTargetOperation` bean per operation to reconstruct and validate input and run the TO-BE calculation |

The token must be 32–128 ASCII letters, digits, underscores, or hyphens. Pass it through the environment as shown below. SOURCE gives `shadow.target.url` precedence over the port. For plain HTTP the URL uses the literal `127.0.0.1`, an explicit port and the fixed comparison path. TARGET binds `127.0.0.1` by default. Run these two JVMs on the same loopback interface.

Deploy the same contract definition to both roles through `shadow.contract-location`. You can inject the starter’s `RemoteContract` bean. The starter also checks explicitly registered contracts against the YAML when configured. With the original registration API and no YAML, configure the same operation and schema on both sides. With YAML, keep the operation ID, contract and schema versions, fields, units, steps, and policies aligned. A version or normalized SHA-256 mismatch results in `REMOTE_CONTRACT_MISMATCH`. The wire input is limited to named, registered signed 64-bit integer fields. The order sample sends only unit price, quantity, and membership code, and compares the final amount, discount, and shipping values. [Order contract](../order-rest-sample/src/main/resources/order-quote-shadow.yml) · [SOURCE configuration](../order-rest-sample/src/main/resources/application-remote-source.yml) · [TARGET configuration](../order-rest-sample/src/main/resources/application-remote-target.yml)

This shell command uses the JAR built earlier. It waits for TARGET before starting SOURCE. TARGET uses internal port 18842 and SOURCE serves orders on 18841. TARGET runs without the order web app. To change the internal port, pass the same `--shadow.target.port` to both JVMs. To change only the order port, pass `--server.port` to SOURCE.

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

After SOURCE logs both `Tomcat started on port 18841` and `Started OrderRestApplication`, run the three curl requests above in another terminal. The HTTP responses and verdicts are the same as LOCAL, and the comparison log shows `remote=true`.

To reproduce a failure, run `kill <TARGET_PID>` with the printed PID in another terminal and send the member order again. SOURCE still returns HTTP 200 and 45,000 KRW, and reports `status=REMOTE_TRANSPORT_FAILED final=- steps=[]`. To shut down normally, press Ctrl+C in the SOURCE terminal. The shell stops any remaining TARGET process and removes its temporary log.

To check the behavior automatically, run `python3 order-rest-sample/scripts/verify-http.py` from the project root. It checks LOCAL and REMOTE, HTTP 200 and 400, disabled comparison, and TARGET pause, resume, and shutdown on free loopback ports. It cleans up the child JVMs and temporary logs.

## Step and timing verdicts

- `VALUE` checks values, `TIME` checks duration, `BOTH` checks both, and `OFF` disables that observation. Final and step verdicts are independent. The default value comparator checks deep equality. Supply a `ValueComparator` bean to override it. The final-value comparator key is `null`. The default `ReportCollector` logs fixed statuses and aggregate counts. You can replace it with an application bean.
- Shadow compares a `(step ID, repeat key)` pair when it appears exactly once on each side. One-sided and duplicate entries produce structural verdicts such as `MISSING`, `EXTRA`, and `DUPLICATE` and are excluded from the relevant value and time checks. If either side omits a required contract step, the status is `REQUIRED_STEPS_MISSING`. Other valid steps and the final result can still be compared. An optional step omitted by both sides adds neither a sample nor an exclusion. `STEP_BINDING_MISMATCH` skips value and duration aggregation for that comparison.
- Durations come from each JVM’s monotonic clock. A regression occurs when `TO-BE − AS-IS` **exceeds both** the absolute tolerance and `AS-IS × relative tolerance`. Equality falls within tolerance. LOCAL policies default to 1ms and 20%. Whole callbacks, individual steps, queue wait, and REMOTE HTTP round-trip time are distinct measurements. The candidate deadline starts at submission. Candidates that expire while queued never start. Cancellation requests interruption for running candidates, and TARGET work that already started can continue after a SOURCE timeout.
- The denominator for the value match rate is `MATCH + MISMATCH`. The denominator for the timing regression rate is `WITHIN_TOLERANCE + REGRESSION`. Excluded, erroneous, and disabled checks have their own counts, and rates with empty denominators are blank. Comparator errors, excluded steps, and replay durations contribute no valid sample for the affected axis. Track sampling skips and comparisons that could not finish separately.

## Comparison rules

Declare rules on immutable result records, Java arrays, or lists. A dotted path names exact record components, `[]` addresses every element, and `$` addresses the entire result (`$[]` for its elements). The same paths are evaluated relative to each final or step result. Rules are opt-in. Use at most 64 distinct paths.

```yaml
shadow:
  comparison:
    rules:
      - {path: requestId, kind: IGNORE}
      - {path: totals.shippingCents, kind: NUMERIC_TOLERANCE, numeric-tolerance: 1}
      - {path: calculatedAt, kind: TIME_TOLERANCE, time-tolerance: 20ms}
      - {path: items, kind: UNORDERED}
```

For Core, pass `new ComparisonRules(List.of(Rule.ignore("requestId"), Rule.numeric("totals.shippingCents", BigDecimal.ONE), Rule.time("calculatedAt", Duration.ofMillis(20)), Rule.unordered("items")))` as the `ValueComparator` to `Shadow`. Import `local.shadow.ComparisonRules.Rule` for the declarations. A custom starter `ValueComparator` bean takes precedence over the YAML rules.

Numeric and time tolerances are absolute and inclusive. Numeric rules handle the standard finite Java numeric types. Time rules compare the represented instants of `Instant`, `OffsetDateTime`, and `ZonedDateTime`, or two `Duration` values. Unordered comparison pairs each element with one counterpart, preserving duplicate counts even with overlapping tolerances. It supports up to 128 elements per unordered comparison. An exceeded comparison limit or inaccessible record component produces `COMPARATOR_FAILED`. Unsupported operands fall back to normal equality. REMOTE evaluates rules on SOURCE after numeric projection. Use `$` for a numeric projection and keep the same existing projection contract on both peers.

The log and aggregate reports record the evaluated rule kind and declared path even when the final verdict is a match. JSON counts each rule at most once per report in `applied_rules`. These entries contain no result values, repeat keys or tolerance amounts. Check the expected rules appear in a synthetic run before relying on them.

## Quality gate for CI

Enable the existing report observer and opt into its quality gate. Choose thresholds for a single workload. The percentages use 0–100 units, except that a p95 increase ceiling can exceed 100 or be negative down to −100 to require improvement.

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

| Metric | Population and calculation |
| --- | --- |
| Valid samples and match rate | A report with status `COMPARED`, a final `MATCH` or `MISMATCH`, and no one-sided or duplicate measured steps contributes one valid comparison. Match percent is final matches divided by valid comparisons. |
| Error rate | Sampled original failures and comparison error outcomes, including timeout, candidate failures and REMOTE transport or protocol failures, divided by comparison opportunities. Saturation, open circuits, and closed engine reports are blocked outcomes and count toward missing coverage. Collector failures are separately reported and make the window unreconciled. |
| Missing rate | Opportunities minus valid comparisons, divided by opportunities. Opportunities include selected requests and adaptive or report-capacity skips after fixed sampling. They exclude fixed sample skips, disabled calls, and requests the load generator never offered. Errors contribute to missing coverage. `missing_without_error` separates the remaining loss. |
| p95 increase | `100 × (candidate p95 − baseline p95) / baseline p95` over valid final comparisons with paired execution durations. At least the configured minimum and a pair for every valid comparison are required. Replay omits duration pairs. A zero baseline, absent pairs, or histogram bounds spanning the threshold leave the metric inconclusive. Queue wait and HTTP round-trip latency are reported separately. |

Stop the workload, let the originals settle, then wait for zero outstanding reports before calling `observer.writeJson(path, shadow)` from the administrative thread. Each collector measures its own lifetime. The gate uses inclusive limits and emits `FAIL` for a confirmed violation, `INCONCLUSIVE` for insufficient or unavailable evidence in the absence of a confirmed violation, and `PASS` when all criteria are met. A high match rate can still fail the missing rate. The existing HTML decision and API continue to use their original criteria. Gate results do not change runtime settings or route traffic.

```sh
mvn clean verify
python3 scripts/verify-validation-report.py --out ./validation-results
python3 scripts/check-quality-gate.py ./validation-results/local/pass.json
```

CI reads a trusted report from its own completed run. The command emits schema version 1 JSON on stdout and exits with 0 for PASS, 1 for FAIL, 2 for INCONCLUSIVE, or 3 for an unavailable, malformed or unsupported report. The sample produces `empty.json`, `pass.json`, and `hold.json` to exercise the three decisions. A rollout decision also needs representative inputs, candidate isolation and verified rollback behavior.

Run the sample again with `--timing-capacity 4 --out ./validation-histogram-results` to exercise the histogram in LOCAL and REMOTE. Exact percentiles select the sample at the nearest rank. In histogram mode each estimate is the midpoint of a bucket clipped to the observed minimum and maximum. Even when the nearest rank selects the maximum, the bucket midpoint can be lower.

Download `shadow-quality-gates-<run attempt>` from a successful CI run to replay the verdicts. It holds the Java-generated synthetic JSON reports for both modes and both timing settings. From the matching checkout, run `python3 scripts/check-quality-gate.py <downloaded-report.json>` and inspect `$?` immediately. Files ending in `-pass.json`, `-hold.json`, and `-empty.json` should return 0, 1, and 2 respectively.

## Adaptive sampling and cutover readiness

Fixed sampling is the default. On LOCAL and REMOTE SOURCE, set `shadow.adaptive-sampling.enabled: true` to enable feedback. The rate defaults are `min-rate: 0.01`, `max-rate: 1.0` and `target-error-rate: 0.01`. These are fractions. Up to 0.9.1, leaving out every rate selected the 0.6.1 queue-based behavior. Since 0.10.0 this also uses feedback.

The controller starts at the configured maximum, capped by the engine and request rates. It reacts when the queue reaches the amount of work that can finish before the deadline. Demand is averaged over about a second, so a single burst does not lower the rate. It uses successful completions relative to offered work to reduce the rate under pressure. The controller increases the rate after three healthy one-second windows in which the queue stays below that limit. With error-free completions and enough measured capacity above the configured maximum, it can take a larger step after two healthy windows. Empty windows and comparison errors interrupt recovery. Queue limits, report capacity, deadlines and circuit admission still apply at the minimum rate. Circuit probes can bypass adaptive thinning within the fixed sample rate and existing protection limits. A candidate mismatch still counts as throughput and separately affects readiness.

The validation app includes an [adaptive profile](../validation-sample/src/main/resources/application-adaptive.yml) with an explicit rate range, error target and readiness criteria. Start it locally, trigger a synthetic batch with `POST /sample/run`, and use the settled JSON reports generated in the configured output directory. A single batch is useful for exploring the report and falls below the profile’s 100-comparison minimum.

```sh
mvn -pl validation-sample -am package
mkdir -p /tmp/shadow-readiness
java -jar validation-sample/target/validation-sample-0.10.2.jar \
  --spring.profiles.active=adaptive --sample.output=/tmp/shadow-readiness
# Run from a second terminal after the app starts.
curl -fsS -X POST http://127.0.0.1:8080/sample/run
# Wait for /sample/state to return DONE, then run this check.
python3 scripts/check-quality-gate.py --readiness /tmp/shadow-readiness/hold.json
```

For an integrated app, enable `shadow.html-report.enabled` and `shadow.html-report.readiness.enabled`, collect during a representative interval, let the workload settle, then use `HtmlReportObserver.writeJson`. Read `readiness.metrics` with the criteria and reason codes. `shadow.html-report.readiness.minimum-coverage-percent` defaults to 100, while the default in `shadow.readiness-windows` is 95. Set both if you use both. The older `quality_gate` retains its thresholds and denominator.

| Evidence | Definition |
| --- | --- |
| Coverage | Valid comparisons divided by all enabled comparison targets, including fixed and adaptive rate exclusions. Disabled paths and requests never offered to the app are outside the denominator. |
| Match rate | Share of valid comparisons that match on the final value and on observed value-enabled steps. A structural gap or unusable value excludes the request from the valid count. |
| Error rate | Selected original failures and comparison errors divided by total targets. The report counts candidate saturation, circuit blocks, capacity losses and delivery failures separately. Original failures outside selected comparisons are outside this error count. |
| Paired p95 | Execution p95 on both sides from the valid comparison population. The report requires timing pairs for every valid comparison and checks the conservative bound when p95 is approximate. Replay contributes no execution timing pairs. |

The CI checker returns 0 for `READY`, 1 for `NOT_READY` when a limit is breached, 2 for `INCONCLUSIVE` when evidence is insufficient, and 3 for an invalid or contradictory report. A passing verdict requires a reconciled window, coverage and enough valid comparisons and timing pairs. Use the decision as review evidence. Traffic switching remains an operator action.

Use `lost_comparisons` for targets lost after fixed and adaptive rate exclusions. Compare queue skips, timed-out work and report saturation with deliberate circuit blocks or `CANDIDATE_SIDE_EFFECT_BLOCKED` before interpreting losses. The JSON and HTML trend includes the latest 48 observed UTC hours by report collection time. Grafana charts valid delivery throughput relative to target arrivals and shows rate exclusions. A draining backlog can push the live ratio above 100%. Use the settled JSON for reconciled coverage. Reports aggregate bounded record-field paths and status codes. They omit field values. Custom comparators should return schema paths and avoid identifiers or user data in paths.

## Distributed readiness windows

Enable `shadow.readiness-windows` on LOCAL or REMOTE SOURCE instances. Each request is attributed to the UTC window in which it was offered. The system waits for the settlement interval, then freezes the result. Requests still pending at the deadline make the affected operation inconclusive. A process that started partway through a window cannot establish complete coverage for that window.

In 0.9.0 the Redis poll reads the primary generation, member leases, and their evidence together. Include `INFO` and `PTTL` in the Redis ACL along with the existing script and key permissions. When the poll detects lost storage, an unavailable member, or a changed primary or lease owner, the live result becomes `INCONCLUSIVE`. After a successful poll with the full roster, only windows that start at or after `fresh_after_ms` can establish readiness. `assessed_at_ms` records the completed poll, `generated_at_ms` records when the cached response was built, and `expires_at_ms` bounds its validity by the refresh budget, earliest observed lease expiry, and window rollover. `evidence_status` explains why evidence is withheld. On the REDIS backend, `latestJson()` re-verifies the live primary generation, member leases, and window evidence before returning `READY`, and returns `INCONCLUSIVE` immediately on store failure or generation/membership change without adding Redis I/O to the original comparison request path. Responses that completed their Redis check before a failure or against a partitioned primary still reporting `role:master` cannot guarantee a 0ms pre-detection bound; account for that boundary in operational decisions.

On a graceful stop, a REDIS instance deletes its own lease and leaves a lease held by another owner in place, so a process with the same instance ID can join right away. Release happens after the web server drains, before Spring Data Redis closes its connections, and waits at most 1 second. After a crash, or when Redis is unreachable during shutdown, the lease expires after up to three `refresh` intervals. Until then a restart with the same ID reports `store_unavailable`.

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

Use the same deployment name, roster, operation IDs, window, settlement, and decision thresholds across the group. Give each live instance a unique roster entry. List operation IDs under `operations` exactly as the comparisons use them. Since 0.10.0 this includes the default `@Shadow` ID, which is the class name, `#` and the method name, for example `com.shop.Pricing#quote`. An ID can have up to 256 letters, digits or `_ $ . : # -`. 0.9.1 and its report reader accept only 80 characters without `#` or `$`, so set `@Shadow(operation = "quote")` if you may roll back. REMOTE contract names keep their own rule of up to 64 characters from `A-Z a-z 0-9 _ . @ -`. Change the deployment name when a baseline, candidate, or comparison contract changes so the evidence stays isolated. Synchronize instance clocks. The REDIS backend needs Redis 6.2 or later. Add `spring-boot-starter-data-redis` and configure the application's `StringRedisTemplate` with a private Redis, TLS and credentials where needed, and bounded command and connect timeouts. Redis holds count and timing buckets under expiring keys. The instance lease prevents a second process with the same ID from contributing twice. Use a `settlement` long enough for baseline, candidate and report delivery to finish. A Redis outage or an expired instance lease removes that member's current readiness evidence. On restart, a member needs a complete window with fresh evidence.

For one instance, choose `MEMORY` for in-process history without a dependency. Choose `FILE` with `history-directory` for history that survives application restarts. Point FILE at a private local directory on a filesystem that supports hard links. All backends keep a bounded number of accessible windows. FILE prunes expired windows owned by the active instance and REDIS expires its keys. The persisted evidence includes configured operation IDs, counts and timing buckets. Argument and result values, field differences, comparison IDs and credentials stay out of these records.

Inject `ReadinessWindows` into an existing administrative interface or job. `latestJson()` returns the latest closed window and, on the REDIS backend, re-verifies live store, lease, and generation state before returning `READY`; `historyJson(startEpochMillis)` reads a retained window on the calling administrative thread. In CI, read the freshly retrieved report with the following command.

```sh
python3 scripts/check-quality-gate.py --distributed-readiness readiness.json
```

The reader checks the expected instance roster and recomputes pooled counts and p95 from merged timing buckets. Historical and expired reports cannot pass this live gate. The same minimum coverage applies per operation, per instance, and to each quarter of the window with offered requests. An unconfigured operation is counted under `_other` and prevents READY. Rates use their count denominators. Per-instance and per-operation decisions can block deployment readiness even when the pooled decision passes. Coverage within an operation does not establish the mix of request types or downstream paths. Include representative synthetic scenarios and inspect those paths separately.

When coverage falls, compare fixed and adaptive-rate exclusions with queue and report skips, candidate failures and unsettled comparisons. For example, a 50% configured sample ceiling cannot provide 95% coverage. If queue skips or timeouts rise while the original is stable, lower `max-rate` until valid comparisons per second stabilize, then measure recovery over multiple windows. If queue pressure subsides and coverage remains low, examine the rate floor, error target and operation-level failure counts before raising the ceiling. Increasing the floor during sustained overload can increase lost comparisons. Treat a partial or missing instance as an evidence gap, check its lease, version and host health, and rerun the same workload after recovery.

The synthetic Grafana profile starts three apps with Redis. Run the following, then offer sustained requests to all three ports for at least one full window. The dashboard at `http://127.0.0.1:13000/d/spring-shadow` shows coverage and readiness by Shadow instance.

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


### Operations profile and metrics

Start the synthetic validation sample with `--spring.profiles.active=operations` and call `POST /sample/run` to exercise adaptive sampling, local readiness windows, and startup diagnostics. Reports go to `${java.io.tmpdir}/spring-shadow-operations` unless you set `--sample.output`. Set `shadow.diagnostics.enabled=true` to log resolved sampling, worker, queue, and report budgets in your app. `enabled` applies to `Shadow.compare` and `annotationComparisons` shows whether `@Shadow` methods compare. The line excludes endpoints, credentials, and request values.

`shadow.collection.delivery.end_to_end` measures from comparison submission until the collector returns successfully. `shadow.collection.lost` sums capture and report capacity losses and collector failures. `shadow.collection.drain.undelivered` records outstanding reports when shutdown returns. Shutdown first waits up to `shadow.report-drain-timeout`. If reports remain, it discards the queue, interrupts the collector and waits up to another 250 ms. Reports dropped or interrupted this way count as undelivered and stay out of `shadow.collection.lost`. The count also includes a reservation whose original call is still running. That call still returns its own result. Java cannot stop a collector that ignores interruption, so its daemon thread and the report it holds remain until the collector returns. Such a report can still arrive after it was counted as undelivered. Give blocking collectors their own I/O timeouts. A collector that calls `close()` itself returns immediately and its worker drains the remaining reports without a limit. Use queue depth and comparison exclusions to locate other shortfalls. The [operations skill](../.agents/skills/spring-shadow-operations/SKILL.md) describes how to propose a change and verify it under the same load.

## Pilot in a real service

Start with one read or calculation path without side effects. Let the service decide beforehand how much original p95 may increase.

1. Begin with a low rate such as `shadow.sample-rate=0.01` and confirm that errors, responses and p95 of the original do not change.
2. Once that is safe, raise the rate in steps to 100% and go through weekday peak load at that rate. The queue hardly fills at a low rate, so problems that appear at 100% stay hidden.
3. Run for at least two weeks, including deployments and restarts. Turn Shadow off once, and roll back to the previous version once.

Record these values during the pilot.

- Error rate and p95 of the original. Shadow must cause no error and change no response.
- `shadow.comparison.valid` against `shadow.comparison.targets`, with `TIMED_OUT` and `SATURATED` in `shadow.outcomes`. If valid comparisons drop, check candidate run time together with how many requests arrive at once.
- `shadow.candidates.queue.depth`, `shadow.collection.lost`, heap use and thread count

Do not apply the result of one service to another. With different candidate run times and arrival patterns, the same settings can give a very different rate of valid comparisons.

### When a candidate queries a database

**Original requests can fail if a LOCAL candidate shares their connection pool.** `shadow.timeout` only ends the comparison. A connection taken by a candidate returns to the pool when its query ends. If candidates hold every connection, originals wait for one and then fail.

Apply one of these.

- **Separate pool:** create a `DataSource` that only candidates use.
- **Fewer workers:** if the pool is shared, keep `shadow.workers` below the pool size minus the connections that originals use at their busiest.

The default of two workers is not safe in every service. If originals normally use most of the pool, the two connections held by candidates can exhaust it. Each time you raise the sampling rate, check how many connections are in use and how many callers wait (`hikaricp.connections.active` and `hikaricp.connections.pending` with HikariCP).

These results are for LOCAL in the published 0.10.1, with four PostgreSQL connections, 100 requests per second, 100% sampling and a connection timeout of one second. For each row, all 36,000 original responses were checked on three GitHub Linux machines. The p95 increase comes from alternating with the same application without Shadow on the same machine.

| Pool | Workers | Time a candidate holds a connection | Original errors | Original p95 increase |
| --- | --- | --- | --- | --- |
| Separate, 4 connections | 4 | 1.5 s | 0 | 0.1 ms |
| Shared | 2 | 1.5 s | 0 | 0.2 ms |
| Shared | 3 | 1.5 s | 0 | 0.2 ms |
| Shared (unsafe) | 4 | 1.5 s | 17,762 (49%) | 1,386 ms |
| Shared (unsafe) | 4 | 1.5 s, stopped by PostgreSQL after 250 ms | 19 | 501 ms |
| Shared (unsafe) | 4 | 0.1 s | 0 | 189 ms |
| Shared (unsafe), adaptive sampling | 4 | 0.1 s | 0 | 75 ms |

A statement timeout or adaptive sampling alone did not protect the originals. Connections came back earlier, but waiting candidates took them again.

Originals used less than one connection on average in this test. It does not cover originals that use many connections, the CPU and disk load of candidate queries on the database server, or other databases and pools. A separate pool does not reduce the load on the database server. [First measurements](https://github.com/youdozi/spring-shadow/actions/runs/51495128032) · [1.5-second measurements](https://github.com/youdozi/spring-shadow/actions/runs/51519838881) · [Measurements of each remedy](https://github.com/youdozi/spring-shadow/actions/runs/51526297843)

### When a candidate needs much CPU

**Originals can slow down if a candidate needs much CPU and requests arrive in bursts.** A LOCAL candidate runs on the same CPU as the original. For such operations, these settings are recommended.

- **One worker:** start with `shadow.workers=1`. With REMOTE, set it on both SOURCE and TARGET.
- **A separate TARGET:** with REMOTE, place TARGET where it shares no CPU with the original application or with the database that the originals use.

A lower sampling rate alone may not be enough. In LOCAL under plan 12 below, comparing only 10% of the requests with two workers still added 4.9 to 5.9 ms to the original p95.

These are the increases in the original p95 with the published 0.10.2, when each candidate needs an extra 10 ms of CPU. The rate of valid comparisons is in parentheses.

| Test plan and load | LOCAL, 2 workers | LOCAL, 1 worker | REMOTE, 2 workers | REMOTE, 1 worker |
| --- | --- | --- | --- | --- |
| Plan 3: 180 requests/s in bursts of 10, adaptive sampling | 2.8–4.8 ms (96%) | 1.1–2.3 ms (50–51%) | 5.4–8.4 ms (88–97%) | 2.8–4.1 ms (47–51%) |
| Plan 8: 96 requests/s in bursts of 10, 100% sampling | 2.7–3.3 ms (100%) | 1.3–2.4 ms (100%) | 6.3–7.9 ms (100%) | 4.0–4.7 ms (85–92%) |
| Plan 12: 90 requests/s in bursts of 20, adaptive sampling | 13.1–15.3 ms (100%) | 2.5–4.5 ms (90%) | 7.4–10.1 ms (100%) | 3.4–4.2 ms (81–89%) |

**Fewer workers can also mean fewer comparisons.** In plan 3, valid comparisons fell to about half. Adaptive sampling chose fewer requests to compare. In REMOTE under plan 8, where sampling is fixed at 100%, 8 to 15% of the requests became `TIMED_OUT`. Check the rate of valid comparisons together with the original p95.

These causes were confirmed.

- **LOCAL:** under the load of plan 12, the same CPU work without Shadow also added 13.8 to 14.5 ms to the original p95. When the candidate waited 10 ms for the database instead of using CPU, the increase was at most 0.6 ms. With the same number of requests arriving evenly instead of in bursts, it was at most about 0.3 ms.
- **REMOTE:** at 48 requests/s in bursts of 10, the increase was 6.5 to 7.2 ms when TARGET shared two cores with the database and the load generator, and at most 0.3 ms when TARGET had a core of its own. How much of the added time came from the database and how much from the load generator could not be separated.

The tests used Boot 3.5.16, JDK 17 and GitHub Linux machines with four cores. The application had two cores. PostgreSQL, Redis, TARGET and the load generator shared the other two. On each of three machines (six for plan 12 with two workers), 12 alternating pairs with the same application without Shadow gave a median, and the table shows the range of these medians. Every original response checked was correct. One and two workers were not always compared on the same machine.

The REMOTE values come from **one machine whose cores were shared**. SOURCE and TARGET were not measured on separate machines. With other CPU times, core counts or bursts, originals can slow down more even with one worker, so check at the peak load of your own service. If the candidate also queries a database, follow [the rules for connections](#when-a-candidate-queries-a-database) as well. Even one worker can hold one connection of a shared pool. [LOCAL with two workers](https://github.com/youdozi/spring-shadow/actions/runs/51589280339) · [LOCAL on more machines](https://github.com/youdozi/spring-shadow/actions/runs/51594933381) · [Plan 12 and causes in LOCAL](https://github.com/youdozi/spring-shadow/actions/runs/51604265172) · [Causes in REMOTE](https://github.com/youdozi/spring-shadow/actions/runs/51639523595) · [One worker and REMOTE](https://github.com/youdozi/spring-shadow/actions/runs/51639666623)

## HTML and Grafana

Enable `shadow.html-report.enabled=true` on LOCAL or REMOTE SOURCE. Set `shadow.html-report.final-mode` and `shadow.html-report.steps.<id>` to match the active comparison policies. The policy `shadow.final-check.mode` defaults to `VALUE` and the report's `final-mode` to `BOTH`, so with both defaults the report lacks time samples and never passes. Set `final-mode: VALUE` if you compare only values. Choose `minimum-samples`, `minimum-match-percent`, `maximum-regression-percent`, and `minimum-final-p95-improvement-percent` for your operation. In administrative code, inject `HtmlReportObserver` and `Shadow`, wait until `shadow.outstandingReportCount() == 0`, then publish to an existing writable directory on a filesystem that supports atomic file replacement.

```java
var decision = observer.write(Path.of("reports", "shadow.html"), shadow);
```

The report accumulates results from collector startup. It shows PASS when thresholds are met, HOLD for threshold failures, exclusions, errors, lost reports, and similar issues, or INSUFFICIENT when the only issue is a lack of valid samples. The HTML displays `표본부족` for INSUFFICIENT. The duration table shows means and percentiles. If timing pairs exceed `timing-capacity`, the collector switches to a histogram. Decisions based on approximate p95 use the conservative lower bound on improvement. [Offline HTML sample](../validation-sample/src/main/java/local/shadow/validation/ValidationSample.java)

```sh
mvn clean verify
python3 scripts/verify-validation-report.py --out ./validation-results
```

- **The HTML snapshot in Grafana.** After publication, expose the complete `observer.prometheusSnapshot()` response at a management endpoint with `text/plain; version=0.0.4; charset=utf-8`. The validation sample uses `/sample/snapshot`. Configure Prometheus to scrape it and import the [snapshot dashboard](../config/grafana/shadow-validation-snapshot.json). The end of the selected time range selects the latest scraped snapshot at that time. Use the report’s UTC collection interval shown on the dashboard for the actual observation period.
- **Live metrics.** Add Spring Boot Actuator and the Micrometer Prometheus registry, then scrape an authorized `/actuator/prometheus` endpoint. Import the [live dashboard](../config/grafana/shadow-validation.json) and select the data source, service, instance, step, and time range. Select `final` or `step.<id>` for the comparison scope. The p50/p95/p99 panels require `shadow.metrics.execution-histogram=true`. Live windows and bucket interpolation can produce different values from the cumulative HTML report.

Write JSON with `observer.writeJson(output.resolve("comparison.json"), shadow)` on the same administrative thread used for HTML. Both formats summarize status counts, timing pairs, final-value differences and exclusions. `hold_reason_codes` and `insufficient_reason_codes` contain a stable English code for each entry of `hold_reasons` and `insufficient_reasons`, in the same order. Read the codes in scripts, since the sentences may change. JSON uses nanoseconds for p95 values and `null` when a rate or timing cannot be computed. Field counts track the first 128 valid paths and show the ten most frequent among those tracked. The report counts field observations it could not track and final mismatches without field details. HTML and JSON contain field paths and counts only. For detailed logs or collectors, `shadow.differences.masked-paths` masks an exact path and its descendants even if allowed, and common credential component names always have their previews withheld.

Micrometer remains optional. Set `shadow.metrics.enabled=false` to disable automatic binding. The first 64 distinct statically named operations and step IDs are tagged by default, each controlled by `shadow.metrics.max-operation-tags` and `shadow.metrics.max-step-tags` (0–256). Extra operation meters are omitted and extra step meters are aggregated under `scope=other`. Use domain names for these IDs and keep request identifiers and business values out of them.

## Record & Replay and write protection

Set `shadow.external-replay.enabled=true`, register the external HTTP boundary with `ExternalHttp.Registration`, and use the same `ExternalHttp.Endpoint` from both paths. Eligible responses received by sampled AS-IS calls are held in memory for that comparison. The candidate replays each response once by using the same registration ID, work key, repeat key, method, URI, headers, and body, in the same order. A mismatch or unsupported response fails replay without making a real candidate HTTP call through that registered endpoint.

Replay supports a single integer or business fields from JSON that conforms to a registered schema. It omits the original response bytes, arbitrary headers, and cookies. Registered free-text field values are replay data, so omit fields that can contain secrets or personal data. `max-records`, `max-bytes`, and `max-recording-age` default to 16, 4096, and 30s per comparison. The byte limit applies to recordings. The AS-IS HTTP read has its own behavior. Successful replays can compare values and mark final and step times `EXCLUDED`.

For REMOTE replay, set `shadow.external-replay.enabled=true` and `shadow.external-replay.remote-enabled=true` on both sides and register the same rules, limits, and response schema with `remoteAllowed=true`. The registered address must be `http://127.0.0.1` with an explicit port. Business requests can use `Accept` and `Content-Type` headers. For each comparison that requires a replay contract check, SOURCE sends an authenticated HEAD. Only a `204` response with matching contract headers allows SOURCE to send the comparison POST with replay data.

Protection is disabled by default. Configure the needed boundaries on LOCAL or REMOTE TARGET and wire the adapters into the actual execution paths.

```yaml
shadow:
  candidate-protection:
    blocked: [DATABASE, HTTP, MESSAGE]
```

- For database access, use `CandidateDataSource` to prevent connection acquisition, including for reads.
- For business HTTP calls, install `CandidateHttpInterceptor` on `RestClient` or `RestTemplate` to block the request before transmission.
- For messages, use `CandidateMessagePublisher` or call `CandidateExecution.check(Boundary.MESSAGE)` immediately before publishing or submitting work.

A detected side effect is reported as `CANDIDATE_SIDE_EFFECT_BLOCKED` even if the candidate catches the blocking exception. It is excluded from verdict denominators. REMOTE TARGET signals it with internal HTTP 423. Protection covers registered paths on the current candidate thread. Raw data sources, existing connections, direct clients, other publishers, and other threads need separate controls. Keep writes on the AS-IS path. If you require a separate execution environment, configure dedicated credentials and network policy for it.

```sh
mvn -pl shadow-spring-boot-starter -am \
  -Dtest=ExternalReplayIntegrationTest,ExternalJsonReplayTest,NestedJsonReplayTest,ExtendedJsonReplayTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

### Upgrade and rollback across replay peers

Spring Shadow 0.6.0 keeps the replay formats used by 0.1.3. Replay v1 (integer), v2 (flat JSON object), v3 (nested JSON and arrays), and v4 (extended JSON with strings, decimals, or nullability) are wire formats selected from the recorded responses. The published `0.1.3` already supports v4.

From the source checkout, use JDK 21, Maven 3.9 or later, Python 3, and curl to run the compatibility check.

```sh
python3 scripts/verify-replay-compatibility.py
```

The verifier downloads the pinned 0.1.3 [Core JAR](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-core/0.1.3/shadow-core-0.1.3.jar) and [Starter JAR](https://repo.maven.apache.org/maven2/io/github/youdozi/shadow-spring-boot-starter/0.1.3/shadow-spring-boot-starter-0.1.3.jar) from Maven Central and checks their pinned SHA-256, embedded coordinates, and JDK 21 bytecode. It runs the published SOURCE against the current TARGET and the current SOURCE against the published TARGET in separate JVMs with Spring Boot 4.2.0 and a synthetic loopback origin. For each wire format it checks the original return value and deliveries, the replay result and timing exclusion, and zero candidate deliveries. With mismatched JSON versions, fields, or constraints, consent rejects the comparison before a replay POST.

This covers a rolling upgrade or rollback between these two builds when both peers retain the tested common contracts and limits. Keep the operation and response registrations aligned while versions are mixed. Apply a schema change after both peers support it. A refused comparison leaves the original result in place. Recordings are in memory for a comparison, so this check makes no claim about persistence across restarts, other version or JDK pairs, or side effects outside the registered HTTP boundary.

Three additional tests require the historical `spring-shadow-nested-json-source.zip` from the pre-v4 Extended JSON verification bundle (SHA-256 `5a8b557935e0369d540081a49aeb7f9e35d049f24ad586caba95c275e6801aca`). Its reactor reports `0.1.0-SNAPSHOT` and its TARGET reader tops out at replay v3. If you have the archive, pass `--prior-v3-source /path/to/spring-shadow-nested-json-source.zip` to build and run it. These tests cover current v3 replay against that TARGET and rejection of nested or extended contracts against TARGETs with older registrations. The historical archive is separate from the public [v0.1.3 release](https://github.com/youdozi/spring-shadow/releases/tag/v0.1.3).

## Distributed Boot 3 example

Run from the repository root with Docker and Compose. The app containers use Spring Boot 3.5.16 and Java 17. SOURCE and Grafana are exposed on host loopback at ports 18080 and 13000. If a port is in use, export `SHADOW_DEMO_SOURCE_PORT` or `SHADOW_DEMO_GRAFANA_PORT` for both Compose and the verifier. TARGET and Prometheus stay on the Compose network.

```sh
docker compose -f distributed-sample/compose.yml up --build -d
python3 distributed-sample/verify.py --fault-demo
```

The verifier checks an authenticated connection probe, the AS-IS quote, the final value mismatch through Prometheus and the provisioned dashboard. With `--fault-demo`, it also stops TARGET, checks that SOURCE still returns the original quote and records a transport failure or timeout, and starts TARGET again. Inspect `/demo/preflight` on SOURCE for the startup probe and SOURCE/TARGET container logs for OpenTelemetry spans. Remove the demo containers and TLS volumes with `docker compose -f distributed-sample/compose.yml down --volumes`.

The starter accepts one REMOTE credential on each peer. Use identical `shadow.target.token` values for `Authorization: Bearer`, or identical `shadow.target.api-key` values for `X-Shadow-Api-Key`. Configure values through secret-backed properties. SOURCE constructs the Shadow headers from its own configuration and trace span. TARGET checks the credential before reading comparison payloads or running the candidate. Missing, incorrect, duplicate and mixed headers receive HTTP 403. SOURCE reports `REMOTE_AUTHENTICATION_FAILED`. With 0.4.0 peers use the legacy loopback HTTP and Bearer settings until both peers have upgraded.

For a non-loopback TARGET listener set `shadow.target.bind-address`, `shadow.target.port` and `shadow.target.tls=true`. Supply the server key and certificate through the JVM's default JSSE context. SOURCE uses `shadow.target.url=https://<target>:<port>/_shadow/v1/compare` and its JVM trust store, with hostname verification. The URL cannot carry user info, a query or a fragment. The Compose helper generates a short-lived certificate for the hostname `target` and a random key in dedicated local volumes. Use the deployment's own trust material for other environments.

The `HttpServer` of JDK 17 and 21 sends the headers and body of a response separately, and on Linux the body can arrive about 40 ms later ([JDK-6968351](https://bugs.openjdk.org/browse/JDK-6968351)). Since 0.10.2, TARGET sets the system property `sun.net.httpserver.nodelay` to `true` when it starts and logs one line. It does not do so on JDK 23 or later. The JDK has no setting for a single server, so **this also applies to other JDK `HttpServer`s in the same JVM.** Start the JVM with `-Dsun.net.httpserver.nodelay=false` if you do not want it. A value you set yourself is never changed. The JDK reads the property once, when it creates the first `HttpServer`. If other code in the app creates one before TARGET does, the setting has no effect and Shadow cannot detect it, so start the JVM with `-Dsun.net.httpserver.nodelay=true`.

For a preflight, enable `shadow.remote-connection-preparation=true` on both peers. SOURCE's `RemoteSource.connectionPreparation()` reports the authenticated HEAD probe status and attempt count. For `AUTHENTICATION_FAILED`, verify the configured credential type and value on each peer without printing either value. For `INCOMPATIBLE`, verify TARGET supports the probe and has it enabled. For `FAILED` or `TIMED_OUT`, check hostname, port, reachability and trust. A successful probe confirms connectivity and credential acceptance. Exercise a synthetic operation to check matching contracts and actual comparison.

The [isolated protection test](../shadow-spring-boot-starter/src/test/java/local/shadow/boot/CandidateProtectionTest.java) runs LOCAL and REMOTE candidate paths with an H2 file, a loopback payment stub and an in-memory message sink. For each boundary, exactly one AS-IS action reaches the resource. A guarded candidate attempt reports `CANDIDATE_SIDE_EFFECT_BLOCKED` even when business code catches the boundary exception. Guards cover configured adapters on the candidate thread. Arbitrary code can use unwrapped clients, filesystem APIs, caches, or application-created threads. Give REMOTE candidates isolated credentials, databases and network access where code can produce effects.

## Operational settings

| Setting | Default and behavior |
| --- | --- |
| `shadow.sample-rate` | 1.0. When a call supplies a probability through `Shadow.Sampling`, Shadow draws once at the lower of the two rates. Zero always skips. |
| `shadow.timeout`, `workers`, `queue-capacity`, `max-measured-steps` | 250ms, 2, 32, and 1024. The REST sample uses a 2s deadline. A LOCAL candidate that waited and is unlikely to finish in the time left can be counted as `TIMED_OUT` without running. This looks at the operation's recent runs that met the timeout and how many of them would have finished in the time left. If none would, the candidate is skipped. If fewer than a quarter would, it is skipped when another candidate that can still finish needs the worker. If fewer than three quarters would, it is skipped when running it would make a waiting candidate miss its deadline. An operation whose recent runs all outlived the timeout also gives way to a candidate that can finish. Candidates may therefore run less often while they queue. This does not apply to REMOTE or to operations behind a circuit breaker. |
| `shadow.adaptive-sampling.enabled`, `queue-reserve` | Disabled by default, with a reserve of 1. LOCAL and SOURCE skip candidates based on incoming work and available queue space. |
| `shadow.report-capacity`, `report-drain-timeout` | Default to `max(16, queue-capacity) + 65` and 5s. One dedicated worker delivers reports. An exhausted reservation gives `REPORT_CAPACITY_SKIP`. At its default of 0, `report-capture-capacity` shares reservations. Setting it above 0 allows optional `dynamic-report-allocation`. The in-memory buffer ends with the JVM. |
| `shadow.max-payload-bytes`, `shadow.target.replay-capacity` | Default to 65,536 bytes and 32,768 UUIDs. TARGET returns 409 for an active UUID or a repeat within 60 seconds of completion and 503 for a new UUID when the registry is full. |
| `shadow.circuit-breaker.enabled`, `failure-threshold`, `open-duration` | SOURCE defaults to disabled, 3 failures, and 1s. Consecutive transport failures open the circuit and blocked candidates report `REMOTE_CIRCUIT_OPEN`. Once the interval elapses, one subsequent sampled send probes the target. Value mismatches do not count as transport failures. |
| `shadow.remote-head-optimization`, `remote-async-http`, `remote-connection-preparation` | All default to false. With `remote-head-optimization`, SOURCE reuses only the HEAD request object. It sends a HEAD for each comparison that requires a replay contract check and sends the comparison POST only after receiving `204` with matching contract headers. `remote-async-http` gives SOURCE a dedicated HTTP I/O executor. `remote-connection-preparation` enables authenticated connection preparation when set on both peers. `shadow.remote-preparation-connections` defaults to 1 and allows 1–16. |
| `shadow.remote-preparation-timeout` | Optional startup probe budget of 100ms–10s, separate from the candidate timeout. The default is the lesser of `shadow.timeout` and 1s. The Compose sample uses 5s for TLS startup. |
| `shadow.tracing.enabled` | Set to true and provide a unique or primary `OpenTelemetry` bean to record request and comparison spans and propagate W3C `traceparent` in REMOTE. The application manages the SDK, sampler, and exporter. |

## Runtime controls

`shadow.enabled` applies only at startup. To turn comparison off and on without a restart, deploy the app with code that calls `configureRuntime`.

From a trusted application component that already has access to the `Shadow` bean, set both values in one update:

```java
shadow.configureRuntime(new Shadow.RuntimeConfiguration(true, 0.10));
shadow.configureRuntime(new Shadow.RuntimeConfiguration(false, 0.10));
```

The first call allows up to 10% of future requests to be selected. An individual request rate can further lower that probability. The second call stops new admissions, while already admitted jobs continue to their normal outcome. The rate range is 0–1 inclusive. Both calls apply to `@Shadow` and `Shadow.compare`, so in an app that omits `shadow.enabled` the first call also starts comparing `Shadow.compare`. The update is in memory on this instance. If you expose a management action, apply the application's existing access control and auditing. The library provides no network administration endpoint.

An app started with `shadow.enabled=false` does not compare `@Shadow` methods even if `configureRuntime` turns comparison on. To prepare LOCAL advisors, LOCAL contracts, or a REMOTE SOURCE when starting with `shadow.enabled=false`, also set `shadow.runtime-control.enabled=true`. A REMOTE TARGET is enabled at startup through its existing settings. Comparison decisions and report exports are advisory and leave production routing under the application's control.

Enable failure isolation for named LOCAL operations as follows. The name is the exact programmatic or annotation operation ID.

```yaml
shadow:
  circuit-breaker:
    enabled: true
    failure-threshold: 3
    open-duration: 1s
    local-operations: [quote]
```

Candidate execution failures and started timeouts count toward LOCAL opening. After the open interval, one candidate can probe recovery. While open, the original still runs and the report records `LOCAL_CIRCUIT_OPEN`. Value mismatches remain comparison results. For all modes, the deadline includes queue time. If an exchange or candidate ignores a cancellation, its worker or async slot stays occupied until completion. When SOURCE stops waiting, already started work on TARGET can still occupy one of TARGET's bounded workers. The application must supply deeply immutable inputs and result data used by the comparison. Make defensive copies at the application boundary for collections or arrays that can later change.

## Isolated soak test

Run from the checkout root on a development machine with Maven and Java 17 or later. The harness compares a direct synthetic calculation with disabled Shadow, LOCAL async and REMOTE async using a loopback HTTP fixture. It checks every original return value and injects a candidate failure or HTTP 503 every 101 requests in the comparison variants. The default load is four interleaved variants at up to 100 calls per variant per second for one hour, following a 30-second warmup.

```sh
soak_work=$(mktemp -d)
mvn -pl shadow-core -am -DskipTests package dependency:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$soak_work/classpath"
java -Xms64m -Xmx128m -cp "shadow-core/target/classes:$(cat "$soak_work/classpath")" \
  scripts/ShadowSoak.java 3600 100 > "$soak_work/results.jsonl"
```

Record the commit, JDK, machine and concurrent activity with the JSON Lines output. Report the realized sample counts, each variant's p95 and the difference from the direct baseline's p95. The harness uses four candidate workers, a queue of 32, a 100 ms deadline and a no-op report collector. It rounds latencies up to the end of each 100 ns bucket. If the p95 rank reaches the overflow bucket (10 ms and above), the recorded maximum provides an upper bound. The target overheads are 1 ms for disabled Shadow and 5 ms for both background paths. Heap usage is JVM-wide and depends on GC timing. The per-minute thread counts include activity from the fixture and client, and the separate Shadow thread count must reach zero after close. The measurement covers the core method call and a synthetic transport, while the order REST verifier covers behavior through the application. Run an application-specific load separately when evaluating rollout.

The 0.4.0-SNAPSHOT core soak ran for 3,600 seconds on an Apple M2 with 16 GiB RAM, macOS 27.2.1 arm64 and Zulu JDK 21.0.1. Each of the four paths completed 276,500 calls. Direct p95 was 1.799 µs. Disabled, LOCAL async and REMOTE async p95 were 11.199, 52.099 and 46.899 µs respectively, increases of 9.400, 50.300 and 45.100 µs. Every original result was preserved. LOCAL reported 2,737 candidate failures and 1 timeout. REMOTE reported 2,736 transport failures and 18 timeouts. Minute samples showed 18.9–54.0 MiB of used JVM heap and 30–35 total threads. Shadow threads stayed at 12 and reached zero on close. The loopback test excludes application HTTP request handling, production traffic, and native memory measurements. Early local builds and tests shared the machine with the soak.

To exercise feedback-based sampling, use `scripts/ShadowSoak.java 3600 150 adaptive` with the same classpath setup. Fixed and adaptive LOCAL engines receive the same synthetic inputs across normal, overload, recovery and protected phases. The protected phase checks that every selected candidate is blocked before the guarded dependency. The log separates unoffered calls, rate exclusions, capacity skips and terminal statuses. It also reports original request p95 and paired execution p95. A scheduling delay can reduce the realized offer rate. This test measures the library call path in one JVM.

### 0.8.0 capacity and distributed verification

A Linux x86_64 GitHub-hosted runner with Zulu JDK 21.0.1 ran a 90-second pilot and a 61-minute synthetic LOCAL comparison. The runner verified the two benchmark JAR hashes and assigned separate CPU pairs to the JVMs. Each fixed and adaptive path started 439,200 requests over three 1,220-second measurement windows, with 120 starts in every measured second and 12 in every 100 ms bucket. There were no missed or substituted slots, original errors, or original calls finishing after their measurement window. Roughly 250–285 ms of report drainage and setup separated successive windows. [Workflow and raw timing evidence](https://github.com/youdozi/spring-shadow/actions/runs/50628064773)

In overload, fixed sampling completed 18 valid comparisons out of 146,400 requests in each JVM. The 0.7.0 and 0.8.0 candidate adaptive paths completed 52.27% and 55.40%, with 1,745 and 1 comparison timeouts and original call p95 of 9.30 µs and 9.00 µs, respectively. The candidate also skipped 716 queued comparisons at admission. The sampled rate returned to 95% after 30.25 seconds for 0.7.0 and 11.65 seconds for the candidate. These are synthetic LOCAL library-call results for the specified runner and workload.

The earlier 61-minute synthetic LOCAL comparison ran the same three sampling approaches on a macOS arm64 host with Zulu JDK 21.0.1. The driver targeted 120 requests/s per variant and realized about 97–102 requests/s. Each variant preserved every original result and recorded zero original errors. All variants completed every comparison offered during the normal phase.

| Overload metric | Fixed sampling (two controls) | 0.7.0 adaptive | 0.8.0 candidate adaptive |
| --- | --- | --- | --- |
| Valid comparisons / offered | 929 / 118,797 and 934 / 118,764 | 60,907 / 118,764 | 60,089 / 118,797 |
| Valid comparison coverage | 0.78–0.79% | 51.28% | 50.58% |
| Comparison timeouts | 117,830–117,868 | 1,001 | 2 |
| Original call p95 | 20.2–21.0 µs | 24.4 µs | 26.1 µs |
| Time to recover to a 95% sampling rate | — | 30.4 s | 15.6 s |

The candidate recovered faster and timed out fewer comparisons while overload coverage decreased by 0.70 percentage points and original p95 increased by 1.7 µs relative to 0.7.0 adaptive. Paired candidate execution p95 was about 34.5 ms for both adaptive runs. These are library-call measurements on a synthetic LOCAL workload. Evaluate application HTTP latency, workload mix and cutover criteria on representative traffic.

The separate three-application Redis test uses real Boot processes and Redis 7.4. It exercises an application instance stopping and restarting, duplicate instance identity, and a case where an individual mismatch invalidates aggregate READY. It pauses and resumes the same Redis container and verifies that readiness becomes INCONCLUSIVE and then recovers to READY while original responses continue. Redis restart, failover and persistent-state recovery are outside the test scope.

### Public Central load verification

Use Python 3, Maven 3.9+, and JDK 21 for this harness. The libraries and the distributed example still support JDK 17.

```sh
python3 scripts/run-shadow-load.py --central 0.8.0 --quick --out /tmp/spring-shadow-central-0.8.0.json
```

The runner resolves the Starter and its transitive Core directly from public Maven Central in a fresh temporary Maven repository. It records both JAR hashes, Boot 3.5.16, Java, OS, and per-phase counts and latency. Only synthetic inputs exercise the libraries. REMOTE traffic is confined to the harness's own loopback TARGET. Without `--central` the runner uses the built reactor sample. Use `--jar path/to/order-sample.jar` to run the same generator against an independently built baseline. Use `--soak-seconds 60` for a 120 calls/s steady phase per mode followed by the separate stress and recovery workload. Run artifacts sequentially on the same idle host. The caller generator bounds in-flight calls and reports unoffered requests and post-window completions separately.

The public 0.5.0 quick run offered 2,100 original calls. It completed 2,090 with zero unexpected original errors, 2,076 within the offer window. Ten generator drops and 14 after-window completions occurred in LOCAL stress. The 995 lost comparison opportunities were 420 saturations and 70 timeouts in LOCAL stress, 207 saturations, 16 timeouts and 277 transport failures in REMOTE stress, and five REMOTE stress warmup timeouts. These are comparison-side outcomes. SOURCE or TARGET per-request traces would be needed to determine individual transport failure causes. The separate deliberately invalid original probe verified exception propagation before each phase.

On a dedicated Linux runner with Temurin 21, the 0.5.0 and 0.6.0 candidate builds each completed all 30,300 scheduled original calls within the offer window. There were no unexpected original errors, generator drops, or missing reports. In each 60-second steady LOCAL or REMOTE phase, both builds completed all 7,200 comparisons. Steady REMOTE HTTP p95 was 4.597 ms for 0.5.0 and 4.592 ms for the candidate. Across all phases, losses were 4,003 and 4,002 of 20,200 opportunities. Each included 4,000 deliberate stress losses, with the remaining timeouts in REMOTE stress warmup. This single synthetic run describes loopback behavior on that runner. [Isolated load evidence](https://github.com/youdozi/spring-shadow/actions/runs/50505801048)

On macOS arm64 with Boot 3.5.16 and Zulu JDK 21.0.1, the public 0.4.0 quick run completed 2,090 of 2,100 offered AS-IS calls across 18 phases. All completed calls returned the expected result. The generator declined 4 offers and missed the window on 6. In the normal 50 calls/s phase, LOCAL and REMOTE each compared 50 of 50 calls. Under the injected-delay phase at 500 offers/s, LOCAL recorded 429 saturations and 62 timeouts. REMOTE recorded 415 saturations, 54 timeouts and 30 transport failures. The one-second recovery phases compared 25 of 25 and 17 of 25 calls respectively. This run shared a development machine with other activity and exercised synthetic loopback traffic.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| No comparison log | Check `shadow.enabled`, the sample rate, `shadow.sampling.decisions`, and report reservations. HTTP 400 and AS-IS exceptions skip candidate submission. |
| `REQUIRED_STEPS_MISSING` or `STEP_BINDING_MISMATCH` | Check both contracts, the actual step IDs, the Spring proxy path, and the configured methods and bean names. For `COLLECTION_FAILED`, also look for unregistered steps or incorrect comparison settings. |
| `REMOTE_AUTHENTICATION_FAILED` | Confirm both peers use the same dedicated credential type and value. Check that intervening infrastructure forwards the configured credential header once. |
| `REMOTE_TRANSPORT_FAILED`, `REMOTE_PROTOCOL_FAILED`, or `REMOTE_CONTRACT_MISMATCH` | Check TARGET readiness, endpoint and TLS, both YAML definitions and versions, and the registered fields. A stopped TARGET or a 503 can cause a transport failure. |
| `CANDIDATE_FAILED`, `TIMED_OUT`, or `SATURATED` | Check candidate exceptions, the deadline, queue depth, and worker occupancy. `TIMED_OUT` includes candidates that were not run because waiting left them too little time. Their reports have `candidateStarted` set to false. An original HTTP 200 can accompany any of these outcomes. |
| `REPLAY_*` or `CANDIDATE_SIDE_EFFECT_BLOCKED` | Compare the replay schema, call keys, and order. For a blocked side effect, check which registered boundary the candidate reached. |
| HTML HOLD or blank Grafana data | Check modes and step IDs, valid denominators and exclusions, drain and collector errors, Prometheus targets and data sources, and histogram configuration. |

[Detailed configuration examples in Korean](../README.reference.ko.md) · [Original REST example notes in Korean](../order-rest-sample/README.md)
