import importlib.util
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from urllib.error import HTTPError, URLError
from contextlib import redirect_stdout
from email.message import Message
from unittest.mock import MagicMock, call, patch


spec = importlib.util.spec_from_file_location(
    "compatibility", Path(__file__).resolve().parents[1] / "verify-compatibility.py")
compatibility = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compatibility)

POM = "org/springframework/boot/spring-boot-loader-tools/3.5.16/spring-boot-loader-tools-3.5.16.pom"
HEADER = """FAILURE: Build failed with an exception.

* What went wrong:
A problem occurred configuring root project 'shadow-consumer'.
> Could not resolve all artifacts for configuration 'classpath'.
"""
CAUSE = f"""   > Could not resolve org.springframework.boot:spring-boot-loader-tools:3.5.16.
     Required by:
         root project : > org.springframework.boot:org.springframework.boot.gradle.plugin:3.5.16
      > Could not resolve org.springframework.boot:spring-boot-loader-tools:3.5.16.
         > Could not get resource 'https://plugins.gradle.org/m2/{POM}'.
            > Could not GET 'https://repo.maven.apache.org/maven2/{POM}'. Received status code 429 from server: Too Many Requests
"""
PORTAL_429 = HEADER + CAUSE + "\n* Try:\n> Run with --stacktrace option to get the stack trace.\n"


class GradlePluginRetryTests(unittest.TestCase):
    def setUp(self):
        self.run = self.enterContext(patch.object(compatibility.subprocess, "run"))
        self.sleep = self.enterContext(patch.object(compatibility.time, "sleep"))
        self.output = self.enterContext(redirect_stdout(io.StringIO()))
        self.command = ["gradle", "help"]

    def result(self, output, code=1):
        return subprocess.CompletedProcess(self.command, code, output)

    def test_recovers_from_portal_pom_429(self):
        self.run.side_effect = [self.result(PORTAL_429), self.result("BUILD SUCCESSFUL", 0)]
        self.assertEqual(compatibility.run_build(self.command, Path("."), plugin_resolution=True),
                         "BUILD SUCCESSFUL")
        self.assertEqual(self.run.call_count, 2)
        self.sleep.assert_called_once_with(5)
        self.assertIn("attempt 2/3", self.output.getvalue())

    def test_exhausts_retry_budget_and_preserves_failure(self):
        self.run.return_value = self.result(PORTAL_429, 9)
        with self.assertRaises(subprocess.CalledProcessError) as error:
            compatibility.run_build(self.command, Path("."), plugin_resolution=True)
        self.assertEqual(error.exception.returncode, 9)
        self.assertEqual(self.run.call_count, 3)
        self.assertEqual(self.sleep.call_args_list, [call(5), call(15)])
        self.assertIn("retry limit reached (3 attempts)", self.output.getvalue())

    def test_other_or_mixed_failures_surface_without_retry(self):
        for output in (
            PORTAL_429.replace("429", "403"),
            PORTAL_429.replace("plugins.gradle.org/m2", "repo.maven.apache.org/maven2"),
            PORTAL_429.replace(".pom", ".jar"),
            PORTAL_429.replace("'classpath'", "':runtimeClasspath'"),
            PORTAL_429.replace("Could not GET", "Could not HEAD"),
            PORTAL_429.replace("Too Many Requests", "Too Many Requests elsewhere"),
            HEADER + CAUSE + CAUSE.replace("429", "404"),
            HEADER + CAUSE + "   > Compilation failed\n",
            "Execution failed for task ':test'.\n",
        ):
            with self.subTest(output=output):
                self.run.reset_mock()
                self.run.return_value = self.result(output)
                with self.assertRaises(subprocess.CalledProcessError):
                    compatibility.run_build(self.command, Path("."), plugin_resolution=True)
                self.run.assert_called_once()
        self.sleep.assert_not_called()

    def test_packaging_is_never_retried(self):
        self.run.return_value = self.result(PORTAL_429)
        with self.assertRaises(subprocess.CalledProcessError):
            compatibility.run_build(["gradle", "bootJar"], Path("."))
        self.run.assert_called_once()
        self.sleep.assert_not_called()


class CentralReferenceRetryTests(unittest.TestCase):
    def test_retries_each_reference_pom_or_jar(self):
        for extension in ("pom", "jar"):
            with self.subTest(extension=extension), redirect_stdout(io.StringIO()):
                url = f"{compatibility.CENTRAL}/io/github/youdozi/shadow-core/0.2.3/shadow-core-0.2.3.{extension}"
                response = MagicMock(status=200)
                response.__enter__.return_value = response
                response.geturl.return_value = url
                response.read.return_value = b"reference"
                headers = Message()
                headers["Retry-After"] = " 3 "
                failures = [HTTPError(url, 429, "Too Many Requests", headers, io.BytesIO())]
                headers = Message()
                headers["Retry-After"] = "Thu, 01 Jan 1970 00:00:12 GMT"
                failures.append(HTTPError(url, 429, "Too Many Requests", headers, io.BytesIO()))
                with patch.object(compatibility.urllib.request, "urlopen", side_effect=[*failures, response]) as open_url, \
                        patch.object(compatibility.time, "sleep") as sleep, patch.object(compatibility.time, "time", return_value=5):
                    self.assertEqual(compatibility.download_central_reference(url), b"reference")
                self.assertEqual(open_url.call_args_list, [call(url, timeout=30)] * 3)
                self.assertEqual(sleep.call_args_list, [call(3), call(7)])
                self.assertTrue(all(failure.fp.closed for failure in failures))

    def test_exhausted_or_unrelated_errors_preserve_original_failure(self):
        url = f"{compatibility.CENTRAL}/reference.pom"
        invalid = Message()
        invalid["Retry-After"] = "-1"
        for failure, waits, jitter in (
            (HTTPError(url, 429, "Too Many Requests", invalid, None), [call(4), call(8)],
             [call(2.5, 5), call(5, 10)]),
            (HTTPError(url, 404, "Not found", None, None), [], []),
            (HTTPError(url, 503, "Unavailable", None, None), [], []),
            (HTTPError("https://redirect.example/reference.pom", 429, "Too Many Requests", None, None), [], []),
            (URLError("connection refused"), [], []),
        ):
            with self.subTest(failure=failure), redirect_stdout(io.StringIO()), \
                    patch.object(compatibility.urllib.request, "urlopen", side_effect=failure) as open_url, \
                    patch.object(compatibility.time, "sleep") as sleep, \
                    patch.object(compatibility.random, "uniform", side_effect=(4, 8)) as uniform:
                with self.assertRaises(type(failure)) as caught:
                    compatibility.download_central_reference(url)
                self.assertIs(caught.exception, failure)
                self.assertEqual(open_url.call_count, len(waits) + 1)
                self.assertEqual(sleep.call_args_list, waits)
                self.assertEqual(uniform.call_args_list, jitter)

    def test_retry_after_cannot_overrun_remaining_budget(self):
        url = f"{compatibility.CENTRAL}/reference.jar"
        failures = []
        for value in ("35", "26"):
            headers = Message()
            headers["Retry-After"] = value
            failures.append(HTTPError(url, 429, "Too Many Requests", headers, io.BytesIO()))
        with redirect_stdout(io.StringIO()), \
                patch.object(compatibility.urllib.request, "urlopen", side_effect=failures) as open_url, \
                patch.object(compatibility.time, "sleep") as sleep:
            with self.assertRaises(HTTPError) as caught:
                compatibility.download_central_reference(url)
            self.assertIs(caught.exception, failures[1])
            self.assertEqual(open_url.call_count, 2)
            sleep.assert_called_once_with(35)


class CentralDownloadTests(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.cache = self.work / "repository"
        self.module = "shadow-core"
        self.version = "0.2.0"
        coordinate = f"io/github/youdozi/{self.module}/{self.version}"
        self.reference = self.work / f"{self.module}-{self.version}.pom"
        self.reference.write_bytes(b"<project/>")
        self.url = f"{compatibility.CENTRAL}/{coordinate}/{self.reference.name}"
        self.files = {(self.module, "pom"): (self.url, self.reference)}
        self.cached = self.cache / coordinate / self.reference.name
        self.cached.parent.mkdir(parents=True)
        self.cached.write_bytes(self.reference.read_bytes())
        self.download = f"[INFO] Downloaded from public-central: {self.url} (10 B at 1 kB/s)\n"
        self.output = self.enterContext(redirect_stdout(io.StringIO()))

    def test_install_keeps_transfer_logging_when_runner_sets_no_transfer_progress(self):
        def maven(command, *, env, **kwargs):
            output = "[INFO] BUILD SUCCESS\n"
            if "-ntp" not in env.get("MAVEN_ARGS", ""):
                output = self.download + output
            self.assertIn(f"-Dmaven.repo.local={self.cache}", command)
            self.assertIn("-C", command)
            self.assertEqual(command[-1], "install")
            self.assertEqual(env["JAVA_HOME"], "/jdk")
            return subprocess.CompletedProcess(command, 0, output)

        with patch.dict(os.environ, {"MAVEN_ARGS": "-ntp", "JAVA_HOME": "/jdk"}), \
                patch.object(compatibility.subprocess, "run", side_effect=maven) as run:
            output = compatibility.install_public_maven_app(
                self.work, self.cache, self.work / "global.xml", self.work / "central.xml")
            self.assertEqual(os.environ["MAVEN_ARGS"], "-ntp")
        run.assert_called_once()
        compatibility.verify_downloads(self.files, self.version, self.cache, output)
        self.assertIn(f"Maven downloaded {self.url} (SHA-256 ", self.output.getvalue())

    def test_matching_cache_requires_expected_central_transfer(self):
        for output in ("[INFO] BUILD SUCCESS\n",
                       self.download.replace("repo.maven.apache.org", "mirror.example"),
                       self.download.replace("public-central", "other-repo")):
            with self.subTest(output=output):
                with self.assertRaisesRegex(AssertionError, "exists, but .* no Central transfer evidence"):
                    compatibility.verify_downloads(self.files, self.version, self.cache, output)

    def test_central_log_does_not_excuse_missing_or_modified_cache(self):
        self.cached.write_bytes(b"<changed/>")
        with self.assertRaisesRegex(AssertionError, "cached SHA-256 .* differs from"):
            compatibility.verify_downloads(self.files, self.version, self.cache, self.download)
        self.cached.unlink()
        with self.assertRaisesRegex(AssertionError, "expected one cached file .* found"):
            compatibility.verify_downloads(self.files, self.version, self.cache, self.download)

    def test_gradle_requires_one_cached_file_and_central_transfer(self):
        cache = self.work / "gradle"
        root = cache / "caches/modules-2/files-2.1" / compatibility.GROUP / self.module / self.version
        first = root / "hash1" / self.reference.name
        first.parent.mkdir(parents=True)
        first.write_bytes(self.reference.read_bytes())
        output = f"Downloading {self.url} to {cache}/.tmp/download"
        compatibility.verify_downloads(self.files, self.version, cache, output, gradle=True)
        self.assertIn(f"Gradle downloaded {self.url} (SHA-256 ", self.output.getvalue())
        second = root / "hash2" / self.reference.name
        second.parent.mkdir()
        second.write_bytes(self.reference.read_bytes())
        with self.assertRaisesRegex(AssertionError, "expected one cached file .* found"):
            compatibility.verify_downloads(self.files, self.version, cache, output, gradle=True)
