---
name: spring-shadow
description: Run and verify the Spring Shadow order REST sample from a checkout. Use for prerequisites or LOCAL and REMOTE comparison results. 이 프로젝트의 주문 REST 예제 실행 준비나 실제 일치·불일치·전송 실패를 확인할 때 사용한다.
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
