# Changelog

## Unreleased

- Say in the TARGET startup log that setting `sun.net.httpserver.nodelay` has no effect if other code created an `HttpServer` first, and how to start the JVM in that case. Behavior is unchanged.

## 0.10.2

- Fix LOCAL candidates being skipped although they would finish in time. 0.10.1 added up to an eighth to the usual run time, so bursts that the workers could handle lost up to a third of their comparisons. It also gave way to candidates that could not finish, or that another worker was about to take. A candidate is now skipped only when no recent run would have finished in the time left, or when it is unlikely to finish and that saves another candidate. Overload gains remain.
- Fix REMOTE responses that arrived about 40 ms late on Linux when TARGET runs on JDK 17 or 21. Two workers finished only about 50 comparisons per second. TARGET now sets the system property `sun.net.httpserver.nodelay` when it starts, unless you set it. This applies to every JDK `HttpServer` in the same JVM. The problem dates back to 0.1.0.
- Check public API compatibility, mixed-version REMOTE and overload behavior against 0.10.1 in CI.
- Align Starter and Core at `0.10.2`. The public API, setting keys, wire formats and storage formats are unchanged. See the [Korean and English release notes](docs/release-0.10.2.md).

## 0.10.1

- Fix LOCAL candidates being skipped with a free worker. 0.10.0 skipped any candidate whose median run time plus an eighth exceeded `shadow.timeout`, even without overload, and never recovered. A candidate that did not wait now runs, unless every recent run exceeded the deadline and another candidate needs the worker. Candidates that waited too long are still skipped so that others can finish.
- Correct the 0.10.0 notes and both guides, which described the skipping as limited to overload.
- Check public API compatibility, mixed-version REMOTE and overload behavior against 0.10.0 in CI.
- Align Starter and Core at `0.10.1`. The public API, setting keys, wire formats and storage formats are unchanged. See the [Korean and English release notes](docs/release-0.10.1.md).

## 0.10.0

- Mark 40 wiring types and the starter-only members of `Shadow` and `CandidateExecution` with `@Internal`. Nothing moved or was removed, so code built with 0.9.1 still compiles and links. Internal elements are not covered by compatibility guarantees. Use `Shadow.compare`, `RemoteSource`, `ExternalHttp` and `ReadinessWindows` instead.
- Deprecate replacing the auto-configured `Shadow` bean. It still works and will keep working in 1.x, and startup now logs a warning because metrics, HTML reports, the LOCAL contract and circuit breakers are not connected to a custom engine. Use `shadow.*` settings with `ValueComparator` and `ReportCollector` beans.
- Fix the order of stored readiness counts and the text behind the history key in code, so renaming a field cannot lose or misread FILE and Redis history. Bytes and keys are the same as in 0.9.1.
- Accept the default `@Shadow` operation ID, such as `com.shop.Pricing#quote`, in readiness windows. Operation IDs can now have up to 256 letters, digits or `_ $ . : # -`. 0.9.1 rejects such IDs at startup and in its report reader, so use an explicit `operation` if you may roll back.
- Name the wrong key and its value when a `shadow.readiness-windows` setting is invalid, and include the value in other settings errors.
- Include configuration metadata in the starter, so editors complete `shadow.*` keys and show types, defaults and descriptions. A misspelled key is still ignored at startup without a warning, because applications can own keys under `shadow.` too.
- Add `hold_reason_codes` and `insufficient_reason_codes` to the JSON report. Each code matches the sentence at the same position. Read the codes instead of the Korean sentences, whose wording may change.
- Change the default `shadow.html-report.baseline-version` and `candidate-version` from `미지정` to `unspecified`. Set the versions, or update scripts that look for the old text.
- Show `annotationComparisons` in the startup diagnostics. `enabled=false` alone looked as if `@Shadow` methods were not compared.
- Skip a queued LOCAL candidate when the operation's usual run time, plus an eighth, no longer fits before the deadline. It is reported as `TIMED_OUT` with `candidateStarted=false`, possibly before the deadline itself. Workers then run candidates that can still finish, so sustained overload no longer makes almost every comparison expire. An operation that is always skipped still runs once per timeout and recovers when a run finishes. REMOTE and operations behind a circuit breaker are unchanged. `TIMED_OUT` now also counts candidates that never ran, and a candidate may run less often under overload, so do not rely on the number of candidate runs.
- Use feedback when adaptive sampling is enabled without any rate. Earlier versions silently fell back to skipping only when the queue was nearly full. The defaults are `min-rate` 0.01, `max-rate` 1.0 and `target-error-rate` 0.01. The core constructors behave as before.
- Keep the adaptive rate during bursts that can finish before the deadline. The rate now falls when the queue reaches the work that fits, using demand averaged over about a second. Bursts beyond capacity can complete fewer comparisons than in 0.9.1. See the [known limits](docs/release-0.10.0.md#known-limits).
- Correct the guides: `@Shadow` compares without `shadow.enabled`, the Redis backend needs Redis 6.2 or later, and report defaults differ from policy defaults. Add guidance for a pilot in a real service.
- Publish a [draft of the compatibility policy for 1.0.0](docs/compatibility-1.0-draft.md). It is not in effect yet.
- Align Starter and Core at `0.10.0`. See the [Korean and English release notes](docs/release-0.10.0.md) for migration, known limits and rollback.

## 0.9.1

- Verify live Redis primary generation, member leases, and window evidence before returning `READY` from `ReadinessWindows.latestJson()`, returning `INCONCLUSIVE` immediately on store failure or generation/membership change without adding Redis I/O to the original comparison path.
- Enforce the 55% adaptive overload valid-comparison coverage goal in required CI alongside the existing 0.8.0 relative 3 percentage-point regression check.

- Retain the recent demand rate across short adaptive congestion windows so sampling keeps following observed capacity under overload.
- Stop the report worker when `Shadow.close()` reaches the drain timeout or is interrupted. Queued reports are discarded, and `undeliveredAtShutdown` counts each undelivered report once, separately from lost reports. Earlier versions kept delivering queued reports after `close()` returned. A collector that ignores interruption keeps its daemon thread until it returns.
- Release only the instance's own Redis readiness lease on graceful shutdown, waiting at most 1 second, so the same instance ID can restart immediately.
- Read the report delivery state once per metrics scrape instead of once per meter.
- Check public API compatibility and mixed-version REMOTE against 0.9.0 in CI.
- Align Starter and Core at `0.9.1`. See the [Korean and English release notes](docs/release-0.9.1.md) for verification, upgrade and rollback details.

## 0.9.0

- Require fresh distributed readiness evidence after detected Redis or roster changes and expose the assessment time, cache expiry and freshness cutoff.
- Reduce comparison submission contention and share deadline alarms across pending comparisons while retaining comparison timeouts.
- Add report delivery latency, loss and shutdown metrics with an opt-in operations profile.
- Align Starter and Core at `0.9.0`. See the [Korean and English release notes](docs/release-0.9.0.md) for synthetic verification, upgrade and rollback details.

## 0.8.0

- Adjust opt-in adaptive sampling using candidate queue occupancy and observed service throughput. Preserve fixed sampling ceilings, queue-only settings and circuit probes.
- Assess cutover readiness across aligned UTC windows with an explicit roster of instances and operations. Pool comparison counts and timing buckets, and require sufficient evidence across the roster before reporting READY. Add a CI report reader and Grafana views for coverage and readiness by instance.
- Keep in-memory observation available and add optional file history and Redis coordination. The distributed example verifies application instance stop and restart, duplicate identities, hidden instance mismatches and Redis container pause and resume. See the [verification scope and load results](docs/guide.en.md#080-capacity-and-distributed-verification).
- Verify Spring Boot 3 and 4 on JDK 17, 21 and 25 and mixed-version REMOTE with 0.7.0 in both directions.

### Upgrade

- Align Starter and any directly declared Core dependency at `0.8.0`. Keep the application's Boot version and verify LOCAL behavior and the existing REMOTE contract before rolling out. Enable distributed readiness explicitly and choose thresholds based on representative traffic.
- For a rollback to 0.7.0, remove distributed readiness settings and calls to the new readiness API, align both library versions, and recheck LOCAL and REMOTE.

## 0.7.0

- Add opt-in bounded adaptive sampling for LOCAL and REMOTE SOURCE, with gradual feedback from load and comparison errors.
- Report cutover readiness from total-target coverage, valid comparisons, match and error rates, and paired execution p95. Validate READY evidence in CI.
- Add hourly report trends, Grafana coverage and exclusion panels, and 0.6.1 mixed-version REMOTE checks.

### Upgrade

- Align Starter and any explicitly declared Core dependency at `0.7.0`. Keep the application’s Spring Boot version and verify LOCAL behavior before updating REMOTE peers. Enable feedback-based sampling and cutover readiness explicitly. Check coverage on representative traffic before planning a cutover.

## 0.6.1

- Reject contradictory quality-gate PASS reports and preserve the reader's exit codes.
- Verify exact and histogram percentile estimates and bounds in LOCAL and REMOTE, and retain synthetic Java quality-gate JSON in CI for replay.
- Honor HTTP 429 `Retry-After` within a bounded retry budget when downloading Central reference files.
- Verify REMOTE exchanges with 0.6.0 in both directions.

### Upgrade

- Align Starter and any explicitly declared Core dependency at `0.6.1`. Keep the application's Spring Boot version and recheck LOCAL before deploying to REMOTE peers.

## 0.6.0

- Add exact-path comparison rules for ignored fields, inclusive numeric and time tolerances, and duplicate-preserving unordered arrays and lists. Report applied rule identities without result values.
- Add an opt-in quality gate for settled reports with explicit comparison coverage. Export versioned JSON and CI exit codes for PASS, FAIL and INCONCLUSIVE.
- Reconcile generator drops and late original completions separately, support sustained isolated application load, and verify REMOTE with 0.5.0 peers in both directions.

### Upgrade

- Align the Starter and any directly declared Core dependency at `0.6.0`. The libraries target JDK 17 and retain Spring Boot 3 and 4 support.
- Existing comparison settings remain valid. Verify LOCAL behavior first, then verify SOURCE and TARGET with the deployed contract, credentials and replay registration. The 0.5.0 and 0.6.0 candidate exchanged REMOTE comparisons in both directions.
- Enable comparison rules and the quality gate explicitly. Before rolling back to 0.5.0, remove the new configuration and any application calls to the new APIs, then align both libraries and recheck LOCAL and REMOTE.

## 0.5.0 - 2026-12-19

- Allow one dedicated REMOTE API key or the existing Bearer token. Classify rejected credentials in comparison reports and connection preparation. Enable distributed HTTPS targets using JSSE and retain loopback HTTP and the existing REMOTE wire format.
- Verify optional OpenTelemetry trace propagation on LOCAL workers and across REMOTE asynchronous HTTP workers. Exercise candidate database, payment HTTP and message guards with synthetic resources and preserve the AS-IS response and exception.
- Add a Boot 3 Docker Compose sample with an authenticated HTTPS target, connection preflight, Prometheus and a provisioned Grafana dashboard. Extend the report review skill with mismatch classification, coverage checks and transition gates.
- Add isolated load verification from public Maven Central artifacts. Measure the published 0.4.0 separately from the 0.5.0 source candidate. Run the public 0.5.0 verification after publication.

### Upgrade

- Align the Starter and any direct Core dependency at `0.5.0`. The libraries still target JDK 17, and the Starter supports the tested Spring Boot 3 and 4 combinations.
- Keep loopback HTTP and Bearer credentials during a rolling upgrade with a 0.4.0 peer. Enable HTTPS or change the credential type after both peers run 0.5.0. Restore the loopback Bearer configuration on both peers before rolling back.

## 0.4.0 - 2026-12-19

- Add opt-in LOCAL circuit breakers per operation and hold asynchronous slots for exchanges that ignore cancellation. Withhold sensitive field previews even when a value path is allowlisted.
- Add an in-process runtime control for activation and sampling. Keep Micrometer optional and bound operation and step tag counts.
- Export aggregate JSON with coverage, outcomes, mismatch rates, timing p95 and top field paths. Add field summaries to HTML and extend the report review workflow.
- Verify the order sample with the 0.3.0 wire format in both directions and run the core and starter suites on Java 17, 21 and 25 in CI.
- Add the isolated core soak harness with loopback transport, candidate faults, latency and resource samples.

### Upgrade

- Keep the Starter and any direct Core dependency on `0.4.0`. JDK 17 remains the library minimum and the Starter supports Spring Boot 3 and 4 in the tested combinations.
- Use the application's own administrative authorization when wiring runtime control. New requests observe the new settings, and previously admitted work can settle. Review configured record previews and operation or step tag counts when upgrading.
- For a rollback to 0.3.0, remove calls to the new APIs, align both library versions and rerun LOCAL and REMOTE checks.

## 0.3.0 - 2026-12-19

### Added

- Compare synchronous Spring Bean methods in LOCAL mode with `@Shadow(target = "newCalculate")`. The default starter handles annotation calls without settings or a user-defined Bean. Explicit settings and user Beans take precedence. The existing programmatic and REMOTE entry points retain their activation rules.
- Report changed Java record field paths for final mismatches. Values are withheld by default. Exact-path opt-in exposes bounded scalar previews in the default log and `ReportCollector.Detailed`.
- Extend the order demo skill to review a host Spring project, recommend a side-effect-free comparison, and verify approved changes.

### Fixed

- Retry only HTTP 429 from the read-only Central reference POM and JAR downloads, with waits of 5 and 15 seconds. Other download errors, transfer evidence and SHA-256 comparisons retain their verification behavior.
- Include the affected setting and a valid range or format in execution-limit and annotation configuration errors.

### Upgrade

- Use 0.3.0 for the Starter and any explicitly declared Core. The source checkout uses group `local.shadow` and Maven Central uses `io.github.youdozi`. The Java 17 and Boot 3 baseline carries over. For rollback, remove the new annotations and difference settings, restore both 0.2.3 libraries and rerun the original LOCAL and REMOTE checks.

## 0.2.3 - 2026-12-19

### Fixed

- Apply one 240-second deadline to order REST demo prerequisites, build and verification, with time for cleanup and a single JSON result on timeout or interruption.
- Rebuild the sample from clean reactor outputs and keep diagnostic output on stderr so agents can read the JSON directly.

### Documentation

- Describe explicit skill invocation from a checkout or source ZIP, and document Gemini CLI project skill discovery and older-version setup. Gemini sign-in and demo execution are deferred for this release.

### Upgrade

- Use 0.2.3 for the Starter and any directly declared Core. The Java 17 baseline, Spring Boot compatibility and replay formats carry forward from 0.2.2. For rollback, restore 0.2.2 for both dependencies and rerun the LOCAL and REMOTE checks.

## 0.2.2 - 2026-12-19

### Added

- Run the order REST demo from a source checkout or the release source ZIP with the `$spring-shadow` agent skill. The verifier supports a prerequisite check and reports a single JSON result with stages, exit codes, and LOCAL and REMOTE verdicts.
- Exercise the JDK 17 agent demo in CI, including an expected shipping mismatch in both modes and the expected transport failure after TARGET shuts down.

### Upgrade

- Use 0.2.2 for the Starter and any directly declared Core. The Java 17 baseline, Spring Boot compatibility and replay formats carry forward from 0.2.1. For rollback, restore 0.2.1 for both dependencies and rerun the LOCAL and REMOTE checks.

## 0.2.1 - 2026-12-18

### Added

- Verify published Starter and transitive Core artifacts from Maven Central with independent Maven and Gradle consumers on JDK 17, 21, and 25. The read-only workflow runs after confirmed publication and can also run separately for an already published version. It verifies public Central transfers, compares cached and embedded artifacts with direct downloads, and exercises LOCAL and REMOTE HTTP behavior.

### Fixed

- Keep Maven transfer evidence available when the runner supplies `MAVEN_ARGS=-ntp` and distinguish missing cached files, missing transfer logs, and hash mismatches.
- Retry Gradle plugin resolution only when the Plugin Portal lookup of a transitive plugin POM returns HTTP 429 from Maven Central. Wait 5 and 15 seconds for up to three total attempts.

### Upgrade

- Use 0.2.1 for the Starter and any directly declared Core. The Java 17 baseline, Spring Boot compatibility and replay formats carry forward from 0.2.0. For rollback, restore 0.2.0 for both dependencies.

## 0.2.0 - 2026-12-17

### Added

- Core and the Starter now run on Java 17. The Starter builds against Spring Boot 3.0.13 and is tested with selected Boot 3 and 4 releases. See the [tested matrix](docs/guide.en.md#compatibility).
- Added independent Maven and Gradle consumer checks, bidirectional REMOTE order checks across Boot 3 and 4, and replay compatibility checks against the published 0.1.3 libraries.

### Fixed

- Preserve REMOTE replay connections after the consent HEAD request on older JDKs.

### Upgrade

- Update the Starter and any explicitly declared Core to 0.2.0 together. Public Maven coordinates and Java package names are unchanged. See [upgrade and rollback](docs/guide.en.md#upgrade-and-rollback) for mixed peers and the requirements of a rollback to 0.1.3.

## 0.1.3 - 2026-12-16

### Changed

- Maven Central publication requires a stable, immutable GitHub release. The workflow rechecks the release before entering the publishing environment and again before upload.
- Updated the reactor version, Korean and English installation instructions, sample commands, and verification scripts to 0.1.3.

## 0.1.2 - 2026-12-16

### Fixed

- The Maven Central publishing tool now retries rate-limited artifact checks, Portal status reads, and GitHub API reads with bounded waits that honor HTTP 429 `Retry-After`. The upload remains a single attempt.

### Changed

- Updated the reactor version, Korean and English installation instructions, sample commands, and verification scripts to 0.1.2.

## 0.1.1 - 2026-12-16

### Added

- GitHub Actions builds, signs, and automatically publishes the Core and Starter packages and checks their availability on Maven Central.
- Korean and English installation instructions for Maven and Gradle using the `io.github.youdozi` group ID. Source builds continue to use `local.shadow`.

### Changed

- Updated the reactor, sample commands, and verification scripts to use version 0.1.1.

## 0.1.0 - 2026-12-15

First GitHub source release. Requires JDK 21 and Maven 3.9 or later. The starter uses Spring Boot 4.2.0. Install the `local.shadow` artifacts from source for use in a separate Maven project. For 0.x compatibility and REMOTE upgrade rules, see the [versioning policy](docs/versioning.md).

### Added

- LOCAL comparison in the application JVM and REMOTE comparison against a separate TARGET JVM, with candidate execution and reporting handled asynchronously.
- Spring Boot starter, sample applications, shared comparison contracts, external HTTP Record & Replay, and candidate side-effect guards for configured integrations.
- Comparison reports, metrics and tracing, an HTML validation report, and Grafana dashboard examples.
- Korean and English quickstarts and usage guides, including the order REST example with LOCAL and REMOTE verification.
- Versioning, release, contribution, and security reporting guides.
- MIT license, license notices in the core and starter JARs, and GitHub contribution templates.

### Changed

- Maven project metadata now identifies Spring Shadow and its GitHub repository.
