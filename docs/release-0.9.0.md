# Spring Shadow 0.9.0

## 한국어

- 분산 준비도는 Redis 장애, 주 서버 변경, 인스턴스 임대 소유자 변경을 감지하면 기존 판정을 보류합니다. 전체 멤버가 돌아오면 `fresh_after_ms` 이후에 시작한 완전한 시간창을 사용합니다. Redis ACL에는 기존 권한과 함께 `INFO`, `PTTL`이 필요합니다.
- 후보 제출 경합을 줄이고 대기 중인 비교가 데드라인 알람을 공유합니다. 운영 프로파일에서 리포트 전달 지연, 손실 및 종료 시 미처리 건수를 확인할 수 있습니다.
- Maven과 Gradle에서는 `io.github.youdozi:shadow-spring-boot-starter:0.9.0`을 사용합니다. Core를 직접 선언하면 `io.github.youdozi:shadow-core:0.9.0`으로 맞추세요. 첨부 소스 ZIP의 빌드 그룹은 `local.shadow`입니다. 기존 Boot 버전과 REMOTE 계약을 유지한 채 LOCAL과 양방향 REMOTE를 확인하세요. 롤백할 때는 두 라이브러리와 운영·준비도 설정을 함께 복원하세요. [설치 및 업그레이드](https://github.com/youdozi/spring-shadow/blob/v0.9.0/docs/guide.ko.md#설치)

### 합성 검증 결과

- 격리된 Linux 러너의 61분 LOCAL 라이브러리 시험에서 각 경로는 매초 120건씩 439,200건을 시작했습니다. 0.8.0 대비 과부하 유효 비교율은 55.03%에서 55.45%, 타임아웃은 각각 1건, 회복 구간에서 표집률 95%까지는 11.40초에서 4.05초, 원본 호출 p95는 37.53µs에서 10.49µs였습니다. 3시간 시험에서는 경로당 1,296,000건을 시작했고 원본 오류·오답과 종료 후 남은 Shadow 스레드가 0건이었습니다. 별도의 공식 6분 시험에서 후보의 과부하 커버리지는 53.63%로 55% 목표에 미달했습니다. [61분 원시 기록](https://github.com/youdozi/spring-shadow/actions/runs/50743081243) · [3시간 원시 기록](https://github.com/youdozi/spring-shadow/actions/runs/50744048646) · [공식 CI](https://github.com/youdozi/spring-shadow/actions/runs/50775964012)
- 500·1,000건/초 코어 스트레스에서는 생성기가 20초 경로당 최대 10·305건을 누락했습니다. 과부하 적응형 커버리지는 8.88%·5.64%, 타임아웃은 19·25건으로 55% 및 최대 1건 목표에 미달했습니다. 별도의 Boot HTTP 시험에서도 30초 구간에 2·6건이 누락됐으며 실제 시작한 요청의 원본 오류와 오답은 0건이었습니다. 결과는 해당 합성 입력과 러너에 한정됩니다. 운영 처리량과 지연은 실제 트래픽 분포에서 별도로 확인해야 합니다. [스트레스 및 HTTP 원시 기록](https://github.com/youdozi/spring-shadow/actions/runs/50743080993)
- Redis Sentinel 시험은 장애 조치와 원래 주 서버로의 복귀, 중복 임대 배제, 새 시간창에서의 준비도 회복을 확인했습니다. 주 서버 종료 요청 후 785ms에도 이전 캐시의 READY가 관측됐고, 831ms에 처음 INCONCLUSIVE를 관측했습니다. 장애 발생과 감지 또는 캐시 만료 사이에 이전 READY가 반환될 수 있으며, 이 관측 시간은 운영 환경의 상한을 보장하지 않습니다. [Sentinel 원시 기록](https://github.com/youdozi/spring-shadow/actions/runs/50743080993/job/156582590448)

## English

- Distributed readiness withholds the previous verdict after detecting a Redis outage, primary change, or lease-owner change. Once the full roster returns, readiness uses a complete window starting at or after `fresh_after_ms`. Redis ACLs need `INFO` and `PTTL` alongside the existing permissions.
- Candidate submissions contend less and pending comparisons share deadline alarms. The operations profile exposes report delivery latency, loss, and counts outstanding at shutdown.
- Use `io.github.youdozi:shadow-spring-boot-starter:0.9.0` with Maven or Gradle. If declared directly, align Core at `io.github.youdozi:shadow-core:0.9.0`. The attached source ZIP builds with group ID `local.shadow`. Keep the application's Boot version and REMOTE contract, and verify LOCAL and both REMOTE directions. For rollback, restore both libraries and the previous operations and readiness settings. [Installation and upgrade](https://github.com/youdozi/spring-shadow/blob/v0.9.0/docs/guide.en.md#install)

### Synthetic verification

- On an isolated Linux runner, each path in the 61-minute LOCAL library test started exactly 120 calls per second, 439,200 calls total. Compared with 0.8.0, adaptive overload coverage went from 55.03% to 55.45%, timeouts were one in each version, recovery to 95% sampling took 11.40 s versus 4.05 s, and recovery original-call p95 was 37.53 µs versus 10.49 µs. The three-hour test started 1,296,000 calls per path, with zero original errors, incorrect originals, or Shadow threads left at shutdown. The separate six-minute main CI run measured 53.63% overload coverage for the candidate, below the 55% goal. [61-minute raw evidence](https://github.com/youdozi/spring-shadow/actions/runs/50743081243) · [Three-hour raw evidence](https://github.com/youdozi/spring-shadow/actions/runs/50744048646) · [Official CI](https://github.com/youdozi/spring-shadow/actions/runs/50775964012)
- At the 500 and 1,000 calls/s core stress targets, the generator missed up to 10 and 305 starts per 20-second path. Adaptive overload coverage was 8.88% and 5.64%, with 19 and 25 timeouts, missing the goals of 55% coverage and at most one timeout. The separate Boot HTTP test missed two and six starts in its corresponding 30-second windows. Every started request returned the expected original response. These measurements cover the synthetic inputs and runners used. Measure application throughput and latency under representative traffic before rollout. [Stress and HTTP raw evidence](https://github.com/youdozi/spring-shadow/actions/runs/50743080993)
- The Redis Sentinel test exercised failover, failback, duplicate lease exclusion, and readiness recovery with a fresh window. It still observed cached READY 785 ms after requesting the primary stop and first observed INCONCLUSIVE at 831 ms. A caller can see previous READY between a failure and its detection or cache expiry. This timing observation establishes no production upper bound. [Sentinel raw evidence](https://github.com/youdozi/spring-shadow/actions/runs/50743080993/job/156582590448)
