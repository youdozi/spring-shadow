# Spring Shadow

[한국어](README.md) · [User guide](docs/guide.en.md)

Spring Shadow runs an existing implementation (AS-IS) and its proposed replacement (TO-BE) with the same input so you can compare results and execution times. The caller receives the existing implementation’s result or exception. For sampled requests, separate threads handle candidate execution and comparison reporting. **LOCAL** runs the candidate in the same JVM. **REMOTE** runs it in a separate TARGET JVM.

## Requirements

Use JDK 21 and Maven 3.9 or later. This source tree uses Spring Boot 4.2.0. The HTTP example uses curl, the REMOTE example uses OpenSSL, and the automated HTTP checks need a POSIX environment with Python 3.10 or later.

The development version in this tree is `0.1.0-SNAPSHOT`. To use the starter in another app, install it into your local Maven repository from the project root. The bundled examples can run directly from the Maven multi-module build below.

```sh
mvn -pl shadow-spring-boot-starter -am install
```

Add the coordinates from this source tree to the other Spring Boot app’s `pom.xml`.

```xml
<dependency>
    <groupId>local.shadow</groupId>
    <artifactId>shadow-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## Minimal LOCAL call

Enable comparison in your app’s `application.yml`. The starter defaults to `shadow.enabled=false` and `LOCAL` mode.

```yaml
shadow:
  enabled: true
```

Inject `local.shadow.Shadow` into a Spring bean and pass two calculations that capture immutable input.

```java
int amount = 100;
int payable = shadow.compare("price", () -> amount - 10, () -> amount - 11);
```

`payable` is 90. The default collector logs `shadow status=COMPARED` and `mismatches=1` asynchronously. When disabled, Shadow runs only the first calculation.

## Order REST example

Build and run the example from the project root. The example enables LOCAL comparison and listens on loopback port 18841.

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.1.0-SNAPSHOT.jar
```

Once the log shows `Started OrderRestApplication`, send a quote request from another terminal.

```sh
curl -sS -i http://127.0.0.1:18841/orders/quote \
  -H 'Content-Type: application/json' \
  -d '{"unitPrice":25000,"quantity":2,"membership":"MEMBER"}'
```

The server returns **HTTP 200** with this body.

```json
{"payable":45000,"currency":"KRW"}
```

The existing rule waives shipping because the price before discount reaches 50,000 KRW. The example deliberately makes the candidate apply the threshold after the discount, so it calculates 48,000 KRW. Check the server terminal for the asynchronous report showing the difference in the final amount and shipping.

```text
quote-shadow operation=order-quote status=COMPARED final=MISMATCH steps=[member-discount=MATCH, shipping=MISMATCH] remote=false
```

Stop the server with Ctrl+C.

## Next steps

- The guide covers [matching orders and invalid requests](docs/guide.en.md#verify-with-the-order-rest-sample), [running TARGET before SOURCE](docs/guide.en.md#run-remote-in-separate-jvms), and [HTML and Grafana reporting](docs/guide.en.md#html-and-grafana).
- Explore the [order REST sample source](order-rest-sample/src/main/java/local/shadow/orderrest/OrderRestApplication.java), the [Maven modules](pom.xml), or the [detailed reference in Korean](README.reference.ko.md). You can use `shadow-core` without Spring.
- See the [versioning policy](docs/versioning.md), [release procedure](docs/releasing.md), [changelog](CHANGELOG.md), [contribution guide](CONTRIBUTING.md), and [security reporting guide](SECURITY.md).

## Regression tests

[GitHub Actions CI](https://github.com/youdozi/spring-shadow/actions/workflows/ci.yml) runs on pushes to `main` and when pull requests targeting `main` are opened or updated. You can also run it manually from the Actions tab.

CI runs the full Maven build and tests on Linux. It checks the order REST flow in LOCAL and in separate REMOTE JVMs, including HTTP 200 and 400, disabled comparisons, and TARGET pause and shutdown. It also verifies the existing order samples’ comparisons, contracts, method and bean bindings, and the validation sample’s HTML reports and metrics.

CI resolves dependencies through Google Cloud’s Maven Central mirror. To reproduce the checks locally, use JDK 21, Maven 3.9 or later, and Python 3.13 in a POSIX shell at the project root.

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

Three compatibility tests that require a prior TARGET classpath (`shadow.replay.baseline.classpath`) are skipped because the public repository has no revision from which to build that baseline. CI also excludes long-running load tests and integration with a Prometheus server, Grafana, and a browser.

## License

This project is licensed under the [MIT License](LICENSE).
