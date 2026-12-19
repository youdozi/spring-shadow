---
name: spring-shadow
description: Run the Spring Shadow order REST demo and verify LOCAL or REMOTE results, or review an existing Spring Boot app and apply Shadow within approved scope. 주문 데모 검증, 기존 앱 분석과 승인 범위 내 적용에 사용한다.
---

# Spring Shadow

For a request to run the order REST example, run this once from the checkout root.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --json
```

For a prerequisite-only request, run this once instead.

```sh
python3 order-rest-sample/scripts/verify-http.py --demo --check --json
```

The demo checks its own prerequisites, builds with Maven and runs synthetic HTTP
requests on loopback. If the shell tool accepts a timeout, allow 270 seconds
(270000 ms) for the demo's 240-second deadline and shutdown. Use the command
directly, without redirects, pipelines, separate checks or log reads.

After the command returns, answer immediately in the user's language. The single
stdout JSON contains the verifier's exit code, status, stage and checks. Only
exit 0 with `passed / complete` verifies the demo. A check-only success is
`passed / preflight`. On demo success, summarize LOCAL and REMOTE from `checks`,
including the expected shipping differences and the REMOTE transport failure
after TARGET stops while the original response is preserved.

On failure, report the exit code, stage and `next_action` if present. If the tool
blocked or timed out before returning JSON, report that the result is unverified.
Stop after the first attempt. Leave follow-up runs to a new request.

실행 요청은 첫 명령, 사전 점검만 요청하면 둘째 명령을 한 번 사용한다. 명령이
끝나면 JSON의 종료 코드·상태·단계와 확인된 비교 결과를 한국어 요청에는
한국어로 바로 답한다. 실패하면 `next_action`을 전달하고, JSON이 없으면
확인할 수 없었다고 답한다. 자동으로 다시 실행하거나 권한을 바꾸지 않는다.

## Apply Spring Shadow in an existing project

Use this workflow when the user asks where or how to apply Spring Shadow in their
own app. Demo and preflight requests keep the one-command workflow above.

1. Inspect the target app's Boot, Java and build versions, existing Shadow
   dependency and YAML profiles, and the tests around one current request path.
   Follow calls from Spring Bean entry points to both implementations.
2. Recommend a specific externally invoked public Bean method and a candidate
   with the same immutable input and a synchronous return value. Cite the files
   and method names. Inspect transitive calls for data writes, database reads,
   network calls, messages, filesystem access and dependence on transaction or
   request context. When candidate behavior is uncertain, propose extracting
   a pure calculation and preserving the existing caller and side-effect path.
3. Identify the approved files and behavior before editing. Keep the established
   Boot and Java versions when supported. Use version `0.3.0` from group `io.github.youdozi` once it appears on
   Maven Central, or use group `local.shadow` after building this checkout. Projects
   pinned to Maven Central 0.2.3 can use `Shadow.compare` with the existing
   configuration. Preserve user comparators, collectors and explicit settings.
4. Run the project's existing focused tests and a local synthetic call through
   the real Bean proxy. Check the original response, at least one actual
   comparison report, and opt-out. Exercise a known mismatch when safe. Leave
   field values withheld unless the user has approved safe paths. Report the
   commands, results, affected methods and anything that could not be verified.

Use the app's existing test environment and synthetic data. Avoid running a
production profile or replaying production requests. The annotation setup and
configuration remedies are in the project guides.
