# Spring Shadow release procedure

Spring Shadow releases are distributed through [GitHub Releases](https://github.com/youdozi/spring-shadow/releases) and Maven Central. See the [versioning policy](versioning.md) and [changelog](../CHANGELOG.md).

## Maven Central publishing

1. Run **Actions → Maven Central build → Run workflow** on `main`. The dry run packages the version from the root POM and checks the ZIP, checksums and eight signatures using a temporary test key. It does not upload anything or use publishing credentials. This dry run also accepts a development SNAPSHOT. A release build still requires a stable `X.Y.Z` version.
2. After release approval, create the annotated `vX.Y.Z` tag on the exact commit that passed **CI → Regression tests** on `main`. Match the root POM version to the tag. Create a draft release for that tag, upload all approved assets to the draft, then publish it as a stable GitHub Release. GitHub locks the tag and attached assets when the release becomes immutable. [GitHub release instructions](https://docs.github.com/en/repositories/releasing-projects-on-github/managing-releases-in-a-repository)
3. The build briefly polls the GitHub Releases API after publication and stops unless the stable release reports `immutable: true`. The publisher rechecks that state, the tag, the CI run and the build artifact before entering the `maven-central` environment, then checks the release again before the Central upload. The Central Portal gets one bundle with only `io.github.youdozi:shadow-core` and `io.github.youdozi:shadow-spring-boot-starter`, including their standalone POMs, MIT notices, source and Javadoc JARs, signatures and checksums. The workflow checks Portal status and public availability of both modules. [Central requirements](https://central.sonatype.org/publish/requirements/) · [Publisher API](https://central.sonatype.org/publish/publish-portal-api/)

Check a published release with `gh release verify vX.Y.Z --repo youdozi/spring-shadow`. If the build times out waiting for GitHub to confirm immutability, rerun it only after that verification succeeds. GitHub applies the setting to new releases. The existing `v0.1.0` through `v0.1.2` releases remain mutable and ineligible for a new Central upload through this workflow. A repository ruleset protects their tags from changes and deletion, while their release assets retain the original GitHub permissions. [Enabling release immutability](https://docs.github.com/en/code-security/how-tos/secure-your-supply-chain/establish-provenance-and-integrity/prevent-release-changes)

### First-time account setup

- In Central Portal, verify control of `io.github.youdozi` and generate a user token with publishing access. Use the token username and password. [Namespaces](https://central.sonatype.org/register/namespace/) · [Portal token](https://central.sonatype.org/publish/generate-portal-token/)
- Use a passphrase-protected OpenPGP signing key. Publish its public key on a supported keyserver and note the full fingerprint of the exact signing key or subkey you export. [GPG requirements](https://central.sonatype.org/publish/requirements/gpg/)
- In **Settings → Environments → maven-central**, allow only the `main` branch under **Selected branches and tags** and turn off **Allow administrators to bypass configured protection rules**. Restrict writes to `main` to trusted maintainers and enable immutable GitHub Releases. Add the following secrets to this environment. [Deployment environments](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments) · [Immutable releases](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases)

  | Environment secret | Value |
  | --- | --- |
  | `CENTRAL_PORTAL_USERNAME` | Central Portal token username |
  | `CENTRAL_PORTAL_PASSWORD` | Central Portal token password |
  | `CENTRAL_GPG_PRIVATE_KEY` | ASCII-armored secret signing key export |
  | `CENTRAL_GPG_PASSPHRASE` | Signing key passphrase |

  Set the environment variable `CENTRAL_GPG_FINGERPRINT` to the full signing fingerprint. Keep the credentials scoped to this environment.

### Recover a stopped publication

The publisher retries HTTP 429 during the public Maven Central HEAD checks before upload and during propagation, and during the read-only Portal deployment status POST. Each request gets at most three attempts including the first. The Central checks share up to 60 seconds of 429 retry sleep per publisher invocation. GitHub API reads also honor 429 with up to three attempts and a separate 60-second retry sleep budget per request. The logs show the host, method, wait and next attempt or stop reason. The client honors `Retry-After` in seconds or as an HTTP date and falls back to exponential backoff with jitter when the header is missing or invalid. When the requested delay exceeds the remaining budget or the attempts run out, wait for the rate limit to clear before resuming the publication. A stop during the pre-upload checks occurs before a new upload record is created.

The bundle upload is attempted once. The Publisher API gives no guarantee that an upload returning 429 was rejected before deployment creation, so handle it as an ambiguous upload and recover through the existing record.

The publisher skips a fully available version and stops if only part of it is public. A rerun with a recorded Portal deployment ID resumes status checks for the same upload. For an ambiguous upload with no recorded ID, check the workflow log and look for `spring-shadow-X.Y.Z` in [Central Portal Deployments](https://central.sonatype.com/publishing/deployments). The GitHub `maven-central-upload-record` prevents another automatic upload. If you recover the matching Portal ID, an administrator can append a GitHub deployment status with the description `Portal deployment <UUID>` to that record, then rerun the publisher to verify it. For a partial publication or an unresolved upload, keep the record and resolve the deployment with Sonatype before choosing how to proceed.

### Add the release to the compatibility checks

Add the new version to `ci.yml` and `scripts/verify-release-baseline.py` in the first pull request that changes library code after the release, not before. Until then `main` has the same library classes as the release, and the check that requires two different builds fails on purpose, even for a pull request that only changes documentation.

### Verify published consumers

Once the publisher confirms a Portal deployment and both coordinates are public, it starts **Verify published Maven Central consumers** with the verified release version. A Central build dry run or a publisher that skips an already-public version without confirming a Portal deployment leaves the automatic check skipped.

The read-only workflow runs Maven and Gradle separately with empty caches on JDK 17 and Boot 3.5.16, and on JDK 21 and 25 with Boot 4.2.0. Each app declares only the Starter from Spring Shadow and resolves Core transitively. Both build tools must record the expected public Central transfer for each POM and JAR. The Maven consumer install clears inherited `MAVEN_ARGS` to keep transfer logging enabled and uses strict checksum validation. The verifier reports missing files, missing transfer evidence, and hash mismatches separately. The check compares the resolved files and both embedded JARs against direct Central downloads and runs the packaged app's LOCAL and REMOTE HTTP checks.

To verify a public version independently of publication, select **Actions → Verify published Maven Central consumers → Run workflow** on `main` and enter the published version and the exact current `main` commit. The same workflow can recover a failed consumer check without rerunning the publisher.

Gradle checks plugin resolution before building the sample. If the Plugin Portal's lookup of a transitive plugin POM receives HTTP 429 from Maven Central, the verifier waits 5 seconds and then 15 seconds before retrying, for three attempts total. The logs show the original error and each wait or final stop. Other plugin errors, app build errors and HTTP test failures stop immediately. Gradle ZIP download retries are separate.

Direct Central reference POM and JAR downloads retry HTTP 429 for up to three attempts per file. The verifier honors `Retry-After` in seconds or as an HTTP date, or uses exponential backoff with jitter. Each file has a total wait budget of 60 seconds. Other errors and rate limits from a redirected URL are returned immediately.

## Maven Central 배포

1. **Actions → Maven Central build → Run workflow**에서 `main`을 선택합니다. 루트 POM 버전으로 패키지를 만들고 임시 키로 ZIP, 체크섬과 서명 8개를 검사합니다. 이 실행에서는 업로드나 배포 자격 증명 사용이 발생하지 않습니다.
2. 릴리스 승인 후 **CI → Regression tests**가 성공한 바로 그 `main` 커밋에 주석 태그 `vX.Y.Z`를 붙입니다. 루트 POM 버전을 태그와 맞춘 뒤 해당 태그의 릴리스 초안을 만듭니다. 승인된 파일을 모두 초안에 첨부한 다음 정식 릴리스를 게시하면 GitHub가 태그와 첨부 파일을 잠급니다.
3. 빌드는 게시 직후 GitHub Releases API를 잠시 다시 조회하고 정식 릴리스의 `immutable: true`가 확인돼야 진행합니다. 게시 워크플로는 불변 상태, 태그, CI 실행, 산출물을 재검증한 뒤 `maven-central` 환경에 진입하며 업로드 전에도 릴리스를 다시 확인합니다. Central에는 `io.github.youdozi:shadow-core`와 `io.github.youdozi:shadow-spring-boot-starter`만 POM, MIT 고지, 소스, Javadoc, 서명, 체크섬과 함께 한 번에 제출합니다. 워크플로에서 Portal 상태와 두 모듈의 공개 저장소 반영을 확인합니다.

`gh release verify vX.Y.Z --repo youdozi/spring-shadow`로 게시된 릴리스를 확인합니다. 빌드가 불변성 확인을 기다리다 중단됐다면 이 명령이 성공한 뒤 다시 실행합니다. GitHub는 새 릴리스부터 불변성을 적용합니다. 기존 `v0.1.0`~`v0.1.2` 릴리스는 이 워크플로로 새로 게시할 수 없습니다. 세 태그는 저장소 규칙으로 수정·삭제를 차단하며, 릴리스 첨부 파일에는 기존 GitHub 권한이 적용됩니다.

`maven-central` 환경에서 `main` 브랜치만 허용하고 **Allow administrators to bypass configured protection rules**를 끄세요. 신뢰할 수 있는 관리자만 `main`을 수정할 수 있게 하고 GitHub 릴리스 불변성도 활성화하세요. Central Portal에서 `io.github.youdozi`를 인증하고 발행 권한이 있는 토큰을 준비하세요. 서명용 OpenPGP 공개키를 지원 키 서버에 등록하고, 위 표의 환경 시크릿 네 개와 변수 `CENTRAL_GPG_FINGERPRINT`를 설정하세요.

업로드 전과 공개 반영 확인 중의 Maven Central HEAD 요청, Portal 배포 상태 조회 POST가 HTTP 429를 받으면 최초 요청을 포함해 요청당 최대 세 번 시도합니다. Central 조회에 쓰는 429 재시도 대기 시간은 게시 실행 한 번에 합계 60초로 제한합니다. GitHub API 읽기에도 최대 세 번을 적용하며 대기 시간은 각 요청에 60초씩 따로 적용합니다. `Retry-After`가 초 또는 HTTP 날짜로 오면 그만큼 기다립니다. 헤더가 없거나 잘못된 경우에는 지수적으로 늘어나는 대기 시간에 무작위 편차를 적용합니다. 로그에서 대기 시간과 다음 시도 또는 중단 원인을 확인할 수 있습니다. 서버가 요구한 대기가 남은 한도를 넘거나 시도 횟수를 모두 쓰면 제한이 해제된 뒤 게시를 재개하세요. 업로드 전 조회에서 중단되면 새 업로드 기록은 생성되기 전입니다.

새 버전은 릴리스 뒤 라이브러리 코드를 처음 바꾸는 PR에서 `ci.yml`과 `scripts/verify-release-baseline.py`에 추가합니다. 그전에는 `main`과 릴리스의 라이브러리 클래스가 같아서, 서로 다른 빌드인지 확인하는 검사가 문서만 바꾼 PR에서도 일부러 실패합니다.

번들 업로드는 한 번만 시도합니다. Portal API는 업로드 응답이 429여도 배포가 생성되지 않았다고 보장하지 않으므로 아래 절차로 기존 기록을 확인하세요.

두 모듈이 이미 모두 공개됐다면 건너뜁니다. 일부만 공개됐거나 업로드 응답을 받지 못했다면 Central Portal의 `spring-shadow-X.Y.Z` 배포 기록을 먼저 확인하세요. 확인된 배포 ID가 GitHub 기록에 있으면 다시 실행할 때 그 배포의 상태를 확인합니다. ID를 찾았지만 GitHub에 기록되지 않았다면 관리자가 해당 `maven-central-upload-record`에 `Portal deployment <UUID>` 설명으로 배포 상태를 추가한 뒤 재실행할 수 있습니다. 일부만 공개됐거나 결과가 불분명한 경우에는 기록을 유지하고 Sonatype에서 배포 상태를 확인하세요.

### 공개본 소비 앱 검증

게시 워크플로가 Portal 배포 성공과 두 모듈의 공개 반영을 확인하면 검증된 릴리스 버전으로 **Verify published Maven Central consumers**를 실행합니다. Central 빌드 드라이런이나, 두 모듈이 이미 공개되어 Portal 배포를 확인하지 않고 게시를 생략한 경우에는 자동 검증도 생략됩니다.

읽기 전용 워크플로는 JDK 17과 Boot 3.5.16, JDK 21·25와 Boot 4.2.0에서 Maven과 Gradle을 각각 빈 캐시로 실행합니다. 소비 앱은 Spring Shadow의 Starter만 선언하고 Core는 전이 의존성으로 받습니다. 두 빌드 도구의 로그에서 각 POM과 JAR을 공개 Central 주소에서 내려받았는지 확인합니다. Maven 소비 앱을 설치할 때는 상속된 `MAVEN_ARGS`를 제거해 전송 로그를 남기고 엄격한 체크섬 검사를 적용합니다. 파일 누락, 전송 증거 누락, 해시 불일치를 구분해 보고하고, 캐시 파일과 앱에 내장된 두 JAR을 Central에서 직접 받은 파일과 대조합니다. 패키징한 앱으로 LOCAL과 REMOTE HTTP 동작도 확인합니다.

게시와 별개로 검증하려면 **Actions → Verify published Maven Central consumers → Run workflow**에서 `main`을 선택하고 이미 공개된 버전과 현재 `main`의 정확한 커밋 SHA를 입력하세요. 소비 앱 검증에 실패했을 때도 이 워크플로를 다시 실행하면 됩니다.

Gradle은 앱 빌드 전에 플러그인 의존성을 확인합니다. Plugin Portal을 경유한 Maven Central의 전이 플러그인 POM 조회가 HTTP 429를 받으면 5초와 15초를 차례로 기다려 총 세 번까지 시도합니다. 로그에는 원본 오류와 대기 시간 또는 중단 이유가 남습니다. 다른 플러그인 오류와 앱 빌드·HTTP 테스트 실패는 즉시 중단되며, Gradle ZIP 다운로드 재시도는 별도로 동작합니다.

공개 파일을 대조하기 위해 Central에서 POM·JAR을 직접 받을 때 HTTP 429가 오면 파일마다 최대 세 번 시도합니다. 초 또는 HTTP 날짜로 받은 `Retry-After`를 따르고, 유효한 헤더가 없으면 지수 백오프에 무작위 편차를 적용합니다. 누적 대기 한도는 파일당 60초입니다. 다른 오류나 리디렉션된 주소의 429는 즉시 반환합니다.

## Prepare GitHub source publication

1. Confirm publication rights for the reviewed source and confirm the copyright attribution in [LICENSE](../LICENSE) and the repository path `youdozi/spring-shadow`. Compare the publication file list and SHA-256 with the locally verified candidate. Review any Git history proposed for publication.
2. Once authorized, verify the repository owner, visibility and default branch. Enable Issues in Settings → General and check the issue and pull request templates from the default branch. Confirm the project and SCM URLs and verify GitHub detects the MIT license.
3. Enable private vulnerability reporting in Settings → Advanced Security as soon as the public repository is available. Verify the **Report a vulnerability** button on Security → Advisories and check maintainer notifications. Until the feature is available, follow the fallback in [SECURITY.md](../SECURITY.md). [GitHub instructions](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/configure-vulnerability-reporting/configure-for-a-repository)

Publishing the reviewed development source and creating a versioned release require separate approval.

## Prepare the candidate locally

1. Confirm the target version, intended distribution, and scope. Record the exact source revision or ZIP digest. For a release or RC candidate, update the root POM, every child parent version, and version-pinned Maven coordinates, JAR examples, and script defaults together. Verify that each internal dependency uses the shared version. Search for the previous version in README files, guides, scripts and modules, preserving historical entries.
2. On the authorized release candidate, move the applicable Unreleased entries to the target version and add the release date when confirmed. Include user-visible changes, compatibility scope, known issues, and migration and rollback instructions when needed. Preserve a fresh Unreleased section for subsequent work.
3. Create the source ZIP from a reviewed list of files and calculate SHA-256. List the archive contents, test ZIP integrity, check the digest, and extract into a new directory. In the extraction, run the checks below with JDK 21 and Maven 3.9 or later. Run the version-matched scripts and record commands, tool versions and results.

```sh
mvn -B clean verify
python3 order-rest-sample/scripts/verify-http.py
mvn -B -pl shadow-spring-boot-starter -am install
```

Run the install check with an isolated Maven local repository and verify the parent, core, and starter are consumable from a separate sample app via the README coordinates. For releases after the first, apply the previous-version and migration checks from the [versioning policy](versioning.md#maintenance-and-problem-releases). Test each combination listed in release notes.

## Review before approving publication

- [ ] Confirm project ownership and permission to publish all code, docs, assets and samples. Apply the approved project license, verified copyright attribution and required third-party notices. Check component origins and transitive dependencies. For each executable sample JAR, inspect embedded dependencies and their license and notice files before approving binary distribution.
- [ ] Check the source, archive file list, generated artifacts and any proposed public Git history for secrets, credentials, personal or machine-specific paths, internal task notes, private URLs, runtime captures, caches, and stale build output. Preserve legitimate notices. Use synthetic samples and recordings. If a real credential is discovered, remove it from the candidate and coordinate rotation before approval.
- [ ] Confirm both READMEs link to the guides and policy files, relative links and anchors resolve, and all examples use the right coordinates, JAR names and contract versions. Validate source ZIP integrity and checksum. Inspect JAR manifests, Maven metadata, packaged resources and executable sample dependencies separately.
- [ ] Review [contribution](../CONTRIBUTING.md) and [reporting](../SECURITY.md) instructions, and confirm the GitHub settings above.
- [ ] Review the raw, effective and packaged POMs for Spring Shadow's MIT license, developer, project URL and SCM metadata. Verify that both library JARs contain `META-INF/LICENSE`.
- [ ] Run the Maven Central dry run and review the public coordinates, metadata, sources, Javadoc, signatures and checksums. Verify core and starter consumption in a separate project once the published modules are available.
- [ ] Obtain explicit approval for the exact tag, artifacts and destination. Record the candidate digest and test results before release.

After approval, create the annotated tag on the verified candidate, verify the tag and artifact version, attach the approved files and checksum, and re-check the distributed bytes and install path. For Maven distribution, verify dependency resolution from the approved public repository in a clean consumer build. Move the development tree to a new SNAPSHOT when the next development version is planned and authorized. If any gate fails, hold publication and preserve the candidate evidence locally.
