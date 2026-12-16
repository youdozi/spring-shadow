# Contributing to Spring Shadow

Use JDK 21, Maven 3.9 or later, and the Spring Boot version in the [root POM](pom.xml). Run the reactor and the order REST HTTP checks from the source root.

```sh
mvn clean verify
python3 order-rest-sample/scripts/verify-http.py
```

Describe the behavior you want to change, the environment and versions you tested, and the checks you ran. For a bug, include a small example with synthetic inputs and the expected and observed behavior. For a change to documented APIs, settings, reports, or wire behavior, update the relevant guides and the [unreleased changelog](CHANGELOG.md) and include a regression test. See the [versioning policy](docs/versioning.md) for compatibility and migration requirements.

Use [GitHub Issues](https://github.com/youdozi/spring-shadow/issues) for bugs and proposals. Open an issue first for substantial changes. Changes to `main` require a [pull request](https://github.com/youdozi/spring-shadow/pulls) that is up to date with `main` and passes the **Regression tests** check. No approving reviews are required.

A non-draft pull request opened by `youdozi` from a branch in this repository to `main` is eligible for GitHub auto-merge with a merge commit. The workflow tries to enable auto-merge when the pull request opens, becomes ready for review, reopens, or receives a new commit. GitHub merges it after it is up to date with `main` and **Regression tests** passes. GitHub only offers auto-merge while a merge requirement is still pending.

To stop auto-merge for a pull request, choose **Disable auto-merge** in its merge box or run `gh pr merge <number> --disable-auto`. Later updates leave it disabled. Keep a pull request in draft if you want to hold it before auto-merge is enabled. To stop automatic activation across the repository, disable **Owner PR auto-merge** in Actions and turn off auto-merge on any pull requests that already have it enabled.

If a merge does not trigger push CI, the scheduled recovery job checks for a **CI** run on the current `main` commit every 15 minutes and starts one if it is missing. GitHub can delay scheduled runs. Maintainers can also select **Run workflow** for **CI** on `main` in Actions.

By submitting a contribution, you agree to license your contribution under the project's [MIT License](LICENSE). Submit material you have permission to contribute. Identify any third-party material and its terms, and preserve its notices. Keep credentials, real request data, and generated build files out of submissions. Follow the [security reporting guide](SECURITY.md) for suspected vulnerabilities.
