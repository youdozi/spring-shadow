# Spring Shadow release procedure

Spring Shadow `0.1.0` is the first GitHub source release. Build and install it locally to use the Maven coordinates. Distribution through a Maven repository is a separate decision. See the [versioning policy](versioning.md) and [changelog](../CHANGELOG.md).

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
- [ ] If Maven Central is selected, verify control of the namespace, including whether the existing `local.shadow` coordinate can be used. Check coordinates, names, descriptions, project URL, license, developers and SCM. Plan to publish the parent POM and both library artifacts together. Review sources, Javadoc, signatures and checksums. Select sample binaries separately and check the assembled bundle against the repository requirements. [Central requirements](https://central.sonatype.org/publish/requirements/) · [Namespace verification](https://central.sonatype.org/register/namespace/)
- [ ] Obtain explicit approval for the exact tag, artifacts and destination. Record the candidate digest and test results before release.

After approval, create the annotated tag on the verified candidate, verify the tag and artifact version, attach the approved files and checksum, and re-check the distributed bytes and install path. For Maven distribution, verify dependency resolution from the approved public repository in a clean consumer build. Move the development tree to a new SNAPSHOT when the next development version is planned and authorized. If any gate fails, hold publication and preserve the candidate evidence locally.
