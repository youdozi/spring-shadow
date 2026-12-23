# Spring Shadow 0.9.1

## 한국어

- REDIS 백엔드는 `latestJson()`에서 `READY`를 반환하기 전에 주 서버 세대, 멤버 임대, 시간창 근거를 다시 확인합니다. 저장소 장애나 멤버 변경이 보이면 `INCONCLUSIVE`를 반환합니다.
- 정상 종료한 인스턴스는 자신의 Redis 임대만 해제하므로 같은 instance ID로 바로 다시 시작할 수 있습니다. 해제는 최대 1초만 기다립니다. 강제 종료됐거나 종료 중 Redis에 연결할 수 없으면 이전처럼 임대가 만료될 때까지 기다려야 합니다.
- `Shadow.close()`가 드레인 제한 시간에 도달하거나 인터럽트를 받으면 대기 중인 리포트를 버리고 수집기를 중단합니다. `undeliveredAtShutdown`은 미전달 리포트를 한 번씩 집계하며 손실 건수와 겹치지 않습니다. 0.9.0까지는 `close()`가 반환된 뒤에도 남은 리포트를 전달할 수 있었습니다. 더 오래 걸리는 수집기를 사용한다면 `shadow.report-drain-timeout`을 늘리세요.
- 인터럽트를 무시하는 수집기는 Java에서 강제로 멈출 수 없습니다. `close()`는 반환되지만 데몬 스레드와 처리 중이던 리포트는 수집기가 반환할 때까지 남습니다.
- 과부하 중 짧은 혼잡 구간에서도 최근 요청률을 유지해 적응형 표집이 관측된 처리 능력을 따라갑니다. 메트릭을 수집할 때 리포트 전달 상태를 한 번만 읽습니다.
- 0.9.0의 공개 API, 설정, REMOTE 전송 형식을 유지합니다. Maven과 Gradle에서는 `io.github.youdozi:shadow-spring-boot-starter:0.9.1`을 사용하고, Core를 직접 선언했다면 `io.github.youdozi:shadow-core:0.9.1`로 맞추세요. 롤백할 때는 두 라이브러리를 `0.9.0`으로 함께 되돌리고 LOCAL과 REMOTE를 다시 확인하세요. [설치 및 업그레이드](https://github.com/youdozi/spring-shadow/blob/v0.9.1/docs/guide.ko.md#설치)

**한계:** `latestJson()`은 `READY`를 반환하기 직전에 Redis를 다시 확인합니다. 확인이 끝난 직후 장애가 나거나, 네트워크 분리 중 이전 주 서버가 계속 응답하면 이전 `READY`가 반환될 수 있습니다. 실제 운영 트래픽, 운영 Redis ACL, Redis Cluster는 검증하지 않았습니다.

부하 시험 수치와 태그 커밋의 CI 링크는 [GitHub 릴리스](https://github.com/youdozi/spring-shadow/releases/tag/v0.9.1)에 기록합니다.

## English

- With the REDIS backend, `latestJson()` checks the primary generation, member leases and window evidence again before returning `READY`. It returns `INCONCLUSIVE` when it sees a store failure or membership change.
- A graceful stop releases only the instance's own Redis lease, so the same instance ID can restart immediately. Release waits at most 1 second. After a crash, or when Redis is unreachable during shutdown, the previous lease still has to expire.
- When `Shadow.close()` reaches the drain timeout or is interrupted, it discards queued reports and interrupts the collector. `undeliveredAtShutdown` counts each undelivered report once, separately from lost reports. Through 0.9.0, remaining reports could still be delivered after `close()` returned. Raise `shadow.report-drain-timeout` if your collector needs longer.
- Java cannot stop a collector that ignores interruption. `close()` still returns, and the daemon thread and the report it holds remain until the collector returns.
- Adaptive sampling retains the recent demand rate across short congested intervals and keeps following observed capacity under overload. A metrics scrape reads the report delivery state once.
- The public API, settings and REMOTE wire formats of 0.9.0 are unchanged. Use `io.github.youdozi:shadow-spring-boot-starter:0.9.1` with Maven or Gradle and align a directly declared Core at `io.github.youdozi:shadow-core:0.9.1`. To roll back, return both libraries to `0.9.0` and recheck LOCAL and REMOTE. [Installation and upgrade](https://github.com/youdozi/spring-shadow/blob/v0.9.1/docs/guide.en.md#install)

**Limitations:** `latestJson()` checks Redis again immediately before returning `READY`. An earlier `READY` can still be returned if a failure occurs right after that check, or if the old primary keeps responding during a network partition. Real production traffic, production Redis ACLs and Redis Cluster have not been tested.

Load measurements and the CI run for the tagged commit are recorded in the [GitHub release](https://github.com/youdozi/spring-shadow/releases/tag/v0.9.1).
