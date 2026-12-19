# Spring Boot 주문 견적에 Shadow 적용하기

`POST /orders/quote`는 합성 주문의 원화 결제 예정 금액을 계산합니다. HTTP 응답에는 기존 서비스(AS-IS)의 결과만 담깁니다. 후보(TO-BE)의 계산 결과는 최종 결제액과 할인·배송비 구간의 일치 여부로 기록합니다.

## 프로젝트에 적용하는 위치

- [pom.xml](pom.xml)에서 `local.shadow:shadow-spring-boot-starter`, Spring MVC와 Bean Validation 스타터를 가져옵니다. 이 예제는 Maven 루트 프로젝트의 스타터와 같은 버전을 쓰며 JDK 17을 대상으로 빌드합니다. 기본 Boot 버전은 4.2.0이며 단일 명령 검증에서는 Boot 3.5.16을 사용합니다. 다른 프로젝트에서 적용할 때는 먼저 같은 소스의 Maven 루트에서 `mvn -pl shadow-spring-boot-starter -am install`을 실행한 뒤 의존성 버전 `0.4.0-SNAPSHOT`을 지정합니다.
- [OrderQuoteController](src/main/java/local/shadow/orderrest/OrderQuoteController.java)는 `@Valid @RequestBody`로 가격(1~1,000,000원), 수량(1~100), 회원 구분(`STANDARD` 또는 `MEMBER`)을 검증합니다. 누락·범위 오류 등은 HTTP 400이고 계산에 진입하지 않습니다. 정상 요청 한 건당 컨트롤러에서 `quote-served`를 한 번 남깁니다.
- [OrderPricing](src/main/java/local/shadow/orderrest/OrderPricing.java)은 원본과 후보의 할인 및 배송비를 `Trace.step`으로 측정합니다. 후보는 불변 DTO만 읽으며 데이터 저장, 외부 호출, 이벤트 발행 없이 금액을 계산합니다. 실제 서비스에 적용할 때도 기존 쓰기 작업은 원본 요청 경로에 두고 비교할 후보는 계산만 수행하도록 분리합니다.
- [OrderRestApplication](src/main/java/local/shadow/orderrest/OrderRestApplication.java)은 LOCAL에서 `Shadow.compare`를 호출합니다. REMOTE SOURCE에서는 `RemoteSource.register`로 시작 시 원본을 등록하고 같은 HTTP 경로에서 반환된 계산의 `compare`를 호출합니다. TARGET은 `RemoteTargetOperation`으로 후보를 등록하고 수신 필드를 같은 입력 DTO로 변환해 다시 검증합니다.
- [공유 계약](src/main/resources/order-quote-shadow.yml)은 LOCAL과 두 REMOTE JVM에서 같이 읽습니다. 전송 필드는 단가·수량·회원 코드 세 정수이며, 최종 결제액과 필수 구간 두 개의 값만 비교합니다. [예제 설정](src/main/resources/application.yml)은 표집 100%를 사용하고 [SOURCE](src/main/resources/application-remote-source.yml)와 [TARGET](src/main/resources/application-remote-target.yml)은 프로필로 지정합니다. HTTP는 loopback으로만 열립니다.

기존 규칙은 회원에게 상품 합계의 10%(소수점 버림)를 할인하고 **할인 전** 50,000원 이상이면 배송비 3,000원을 면제합니다. 후보는 배송비 면제 기준에 할인 후 금액을 쓰는 실수를 재현합니다.

| 단가 × 수량 | 회원 구분 | 원본 응답 금액 | 후보 계산 금액 | 예상 비교 |
| --- | --- | ---: | ---: | --- |
| 49,999 × 1 | STANDARD | 52,999 | 52,999 | 최종값·할인·배송비 일치 |
| 25,000 × 2 | MEMBER | 45,000 | 48,000 | 최종값·배송비 불일치, 할인 일치 |
| 55,555 × 1 | MEMBER | 50,000 | 50,000 | 최종값·할인·배송비 일치 |

## LOCAL에서 실행하고 HTTP 확인하기

압축을 푼 `spring-shadow/` 루트에서 빌드하고 실행합니다.

```sh
mvn -pl order-rest-sample -am package
java -jar order-rest-sample/target/order-rest-sample-0.4.0-SNAPSHOT.jar
```

다른 터미널에서 호출합니다. 비교 로그는 비동기 작업이 끝난 뒤 실행 터미널에 표시됩니다.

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

첫 응답은 HTTP 200과 `{"payable":52999,"currency":"KRW"}`입니다. 두 번째도 HTTP 200이며 응답 본문은 `{"payable":45000,"currency":"KRW"}`입니다. 세 번째는 HTTP 400이며 `quote-served`와 비교 보고가 생기지 않습니다. 첫 두 호출의 로그에서 다음 내용을 확인합니다.

```text
quote-shadow operation=order-quote status=COMPARED final=MATCH steps=[member-discount=MATCH, shipping=MATCH] remote=false
quote-shadow operation=order-quote status=COMPARED final=MISMATCH steps=[member-discount=MATCH, shipping=MISMATCH] remote=false
```

`COMPARED`는 비교 완료 상태이며 일치 판정은 `final`과 `steps`에서 봅니다. `quote-shadow` 로그의 스레드 이름은 `shadow-report-1`입니다. 요청 로그와 보고 로그의 순서는 스케줄링에 따라 달라질 수 있습니다. 한 번에 한 주문을 호출하고 비교 보고를 확인하면 어떤 주문의 결과인지 쉽게 대조할 수 있습니다.

실행 터미널에서 Ctrl+C로 종료합니다. 비활성 상태는 아래 명령으로 새로 실행하고 회원 주문을 다시 호출합니다. `payable`은 45,000원이며 비교 보고는 생성되지 않습니다.

```sh
java -jar order-rest-sample/target/order-rest-sample-0.4.0-SNAPSHOT.jar --shadow.enabled=false
```

0.4.0 스냅샷에서 이 예제의 LOCAL 차단기를 사용하려면 `shadow.circuit-breaker.enabled=true`와 `shadow.circuit-breaker.local-operations[0]=order-quote`를 함께 지정합니다. 위의 배송비 차이는 비교 결과이며, 후보 실행 실패와 후보 시작 후 시간초과를 차단 조건으로 집계합니다. [런타임 제어와 차단기 설정](../docs/guide.ko.md#런타임-제어)

## 별도 JVM으로 REMOTE 실행하기

먼저 LOCAL을 종료합니다. 아래 명령은 POSIX 셸에서 TARGET을 먼저 띄우고 `Started OrderRestApplication` 로그를 확인한 뒤 SOURCE를 시작합니다. 두 JVM에는 같은 토큰을 환경변수로 전달합니다.

```sh
(
  set -e
  jar=order-rest-sample/target/order-rest-sample-0.4.0-SNAPSHOT.jar
  SHADOW_TARGET_TOKEN=$(openssl rand -hex 32)
  export SHADOW_TARGET_TOKEN

  target_log=$(mktemp "${TMPDIR:-/tmp}/order-rest-target.XXXXXX")
  java -jar "$jar" --spring.profiles.active=remote-target >"$target_log" 2>&1 &
  target_pid=$!
  trap 'kill "$target_pid" 2>/dev/null || true; wait "$target_pid" 2>/dev/null || true; rm -f "$target_log"' EXIT
  printf 'TARGET PID %s\n' "$target_pid"

  elapsed=0
  until grep -F 'Started OrderRestApplication' "$target_log"; do
    if ! kill -0 "$target_pid" 2>/dev/null || [ "$elapsed" -ge 30 ]; then
      printf '%s\n' 'TARGET 기동을 확인하지 못했습니다.' >&2
      cat "$target_log" >&2
      exit 1
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  printf '%s\n' 'TARGET 기동 확인. SOURCE를 시작합니다.'
  java -jar "$jar" --spring.profiles.active=remote-source
)
```

실행 터미널에서 TARGET의 `Started OrderRestApplication` 뒤에 `TARGET 기동 확인. SOURCE를 시작합니다.`가 표시됩니다. 그 뒤 SOURCE의 `Tomcat started on port 18841`과 `Started OrderRestApplication`이 모두 나온 것을 확인한 다음, 다른 터미널에서 위의 curl 명령을 실행합니다. TARGET 기동에 실패하거나 30초 안에 확인되지 않으면 로그를 출력하고 종료합니다.

TARGET은 18842번의 내부 비교 요청을 받고 SOURCE는 18841번에서 주문 응답을 반환합니다. SOURCE 비교 로그의 판정과 HTTP 본문은 LOCAL과 같으며 보고에 `remote=true`가 표시됩니다. TARGET 중단을 재현하려면 다른 터미널에서 출력된 TARGET PID를 넣어 `kill <TARGET_PID>`를 실행한 뒤 회원 주문을 호출합니다. SOURCE는 계속 HTTP 200과 45,000원을 반환하고 `status=REMOTE_TRANSPORT_FAILED final=- steps=[]`를 보고합니다. SOURCE 실행 터미널에서 Ctrl+C로 종료하면 남아 있는 TARGET도 내려갑니다.

## 전체 빌드와 자동 HTTP 검증

Java 21, Maven 3.9 이상, POSIX 환경의 Python 3.10 이상이 필요합니다. 수동 예제에는 curl과 REMOTE 토큰 생성용 OpenSSL도 사용합니다.

```sh
mvn clean verify
python3 order-rest-sample/scripts/verify-http.py
```

스크립트는 빈 loopback 포트를 사용하고 LOCAL 및 REMOTE의 HTTP 200/400, 값 판정, 비활성, TARGET 종료 후 원본 보존을 확인합니다. TARGET을 잠시 정지한 상태에서 SOURCE가 응답하는지 먼저 확인하고 TARGET을 재개해 보고를 확인합니다. 종료 시 자식 JVM과 임시 로그를 정리합니다. 로그가 필요하면 `--logs`에 별도 디렉터리를 지정합니다. 데이터는 합성이며 비교 검증 범위는 금액과 배송 정책입니다.
