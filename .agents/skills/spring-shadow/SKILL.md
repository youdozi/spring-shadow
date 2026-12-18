---
name: spring-shadow
description: Verify the Spring Shadow order REST sample from a checkout and interpret its LOCAL and REMOTE comparison reports. Spring Shadow 저장소의 주문 REST 예제를 실행하고 일치·불일치·전송 실패를 확인할 때 사용한다. 일반 Spring Boot 작업은 범위 밖이다.
---

# Spring Shadow

Confirm the checkout root contains `pom.xml`, `shadow-spring-boot-starter/` and
`order-rest-sample/scripts/verify-http.py`. Run from that root on Linux, macOS
or WSL with Python 3.9+, Maven 3.9+ and a full JDK 17. Set `JAVA_HOME` to JDK 17
when several JDKs are installed.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --check --json
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

The second command builds the Boot 3 sample, runs synthetic orders over loopback
and stops the JVMs it starts. Maven may download build dependencies.

Capture stdout, stderr and the process exit code separately. Parse stdout as a
single JSON object. A complete demo has exit code 0, `status=passed` and
`stage=complete`. A prerequisite-only run ends at `stage=preflight`.

- LOCAL confirms three matches and one expected shipping mismatch. REMOTE
  confirms one match, one expected shipping mismatch and one expected
  `REMOTE_TRANSPORT_FAILED` after the verifier stops TARGET. Both modes check ten
  HTTP 400 responses. The original order response remains available in the
  expected failure scenario.
- For a nonzero exit, report `status`, `stage` and `next_action`. Codes 2, 3, 4,
  5 and 6 mean invalid arguments, prerequisites, Maven build failure, unexpected
  verification results and execution failure respectively. Code 124 means timeout
  and 130 or 143 means interruption. Unfinished check groups are `null`.
- Use the reported stage to check JDK/Maven versions, dependency access or
  loopback startup. Share status fields and sanitized diagnostics. Keep request
  bodies, response dumps and credentials out of the report.
