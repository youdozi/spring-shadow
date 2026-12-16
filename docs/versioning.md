# Spring Shadow versioning policy

The first release and current reactor version is `0.1.0`. Publishing a candidate or release requires the gates in the [release procedure](releasing.md). The versioning rules follow [Semantic Versioning 2.0.0](https://semver.org/).

| Version | Rule |
| --- | --- |
| `0.MINOR.PATCH` | The public contract is evolving. Increase PATCH for compatible fixes and increase MINOR for new features or planned incompatible changes. Reset PATCH to zero when increasing MINOR. Document affected users, upgrade and rollback steps, and any unsupported combinations. |
| `1.MINOR.PATCH` and later stable lines | Increase PATCH for compatible fixes, MINOR for backward-compatible functionality or API deprecation, and MAJOR for incompatible changes to the supported contract. Reset lower components to zero when increasing a higher component. |
| `X.Y.Z-rc.N` | A fixed release candidate, starting at `rc.1`. After any candidate change, increment N and rerun release gates. |
| `X.Y.Z-SNAPSHOT` | A mutable development build useful for integration testing. Record the exact source revision or ZIP digest when comparing SNAPSHOT builds. |

Use annotated Git tags `vX.Y.Z` and `vX.Y.Z-rc.N` when release authorization exists. The tag prefix stays out of the Maven version. SNAPSHOT builds have no release tag. Preserve the contents and tags of all published versions. When the next development version is planned, choose a SNAPSHOT that reflects the intended change, for example `0.1.1-SNAPSHOT` for a compatible fix.

The parent, `shadow-core`, `shadow-spring-boot-starter`, and all samples share one product version. Child POMs inherit it from the root and use `${project.version}` for dependencies within the reactor. Consumers should align core and starter versions. Source builds use `local.shadow` coordinates. The two libraries use `io.github.youdozi` on Maven Central and have standalone POMs.

## Supported compatibility

- The baseline to verify is JDK 21 and Maven 3.9 or later. The starter's Spring Boot baseline is the version declared in the [root POM](../pom.xml), currently 4.2.0. The core also runs without Spring. List additional Java, Maven and Spring Boot combinations in release notes only after testing them.
- Compatibility covers the documented Java API and extension points, starter properties and defaults, documented comparison and reporting semantics, and supported REMOTE and replay combinations. Internal classes, sample-specific code, diagnostic log wording and incidental implementation details may change. Before declaring 1.0, inventory the supported surface and record the tested runtime and protocol matrix.
- In 0.x, announce planned incompatible changes in the changelog and supply a replacement or migration steps whenever feasible. In stable lines, deprecate documented APIs in a minor release, identify the replacement and earliest removal version, and retain the old behavior until a later major release. Give at least one published minor release with the deprecation before removal where feasible. Flag exceptions driven by urgent security needs in release notes and document the mitigation and required migration.
- For breaking changes, show old and new API calls or configurations, default changes, the required upgrade order, and rollback conditions. Verify documented API source and binary compatibility and default settings when declaring a stable release backward compatible.

## REMOTE and Record & Replay versions

- The Maven product version, REMOTE wire protocol, YAML comparison contract, and external replay schemas evolve independently. The comparison route is `/_shadow/v1/compare`; the base wire protocol value is 1. The replay route is `/_shadow/v1/external-replay/compare` and carries replay payload versions 1–4 for scalar, numeric object, structured numeric, and extended JSON forms. These values describe the formats in the current source. See the [wire implementation](../shadow-spring-boot-starter/src/main/java/local/shadow/boot/RemoteWire.java).
- Align SOURCE and TARGET operation IDs, YAML contract `version`, `schemaVersion`, and normalized SHA-256 where configured. Align each external replay registration and its response schema on both sides. Verify documented mismatch results, including `REMOTE_CONTRACT_MISMATCH`, and verify that an incompatible replay request cannot invoke the candidate or fall through to live external calls.
- Run the same product version on SOURCE and TARGET by default. Claim mixed-product support only for the exact directions and format combinations verified. For a bridge release that reads older payloads, roll out compatible readers first and confirm contract agreement before enabling new writers or schemas. If mixed versions are unsupported, pause candidate dispatch, drain, switch both roles and contracts, validate, then resume. Roll back the product pair and matching contract/schema together if compatibility checks fail. See the [REMOTE guide](guide.en.md#run-remote-in-separate-jvms).

## Maintenance and problem releases

- For 0.x, maintain the latest published minor line. For 1.x and later stable versions, maintain the latest minor on the current major line, and handle critical security fixes on the last minor of the previous major for six months after its successor's general release. Any wider support and its end date must be stated separately. Release notes list supported lines and their upgrade path.
- Gate each release on the reactor tests and documented LOCAL and REMOTE smoke checks. Starting with the second release, also build and exercise the latest prior patch of each affected supported line, compare documented behavior, and test supported upgrades against the candidate. For protocol changes, use synthetic fixtures for every supported older format and test old SOURCE → new TARGET and new SOURCE → old TARGET for any claimed pair, plus rejection tests for unsupported combinations. Keep the prior test fixtures with their source version and record commands and outcomes. The first release establishes the baseline.
- If a released version has a serious regression or security issue, identify affected versions and affected settings, recommend a known-good version or mitigation, and publish a corrected version with a new number. Mark the affected release as discouraged in release notes or a security advisory, and request a repository withdrawal only through the approved maintainer process if required. Keep the original tag and bytes intact. Record fixes, verification and any rollback or migration in the [changelog](../CHANGELOG.md).
