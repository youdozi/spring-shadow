# Contributing to Spring Shadow

Use JDK 21, Maven 3.9 or later, and the Spring Boot version in the [root POM](pom.xml). Run the reactor and the order REST HTTP checks from the source root.

```sh
mvn clean verify
python3 order-rest-sample/scripts/verify-http.py
```

Describe the behavior you want to change, the environment and versions you tested, and the checks you ran. For a bug, include a small example with synthetic inputs and the expected and observed behavior. For a change to documented APIs, settings, reports, or wire behavior, update the relevant guides and the [unreleased changelog](CHANGELOG.md) and include a regression test. See the [versioning policy](docs/versioning.md) for compatibility and migration requirements.

Use [GitHub Issues](https://github.com/youdozi/spring-shadow/issues) for bugs and proposals. Open an issue first for substantial changes. Changes to `main` require a [pull request](https://github.com/youdozi/spring-shadow/pulls) that is up to date with `main` and passes the **Regression tests** check. This repository does not require an approving review for these pull requests.

By submitting a contribution, you agree to license your contribution under the project's [MIT License](LICENSE). Submit material you have permission to contribute. Identify any third-party material and its terms, and preserve its notices. Keep credentials, real request data, and generated build files out of submissions. Follow the [security reporting guide](SECURITY.md) for suspected vulnerabilities.
