import importlib.util
import io
from pathlib import Path
import subprocess
import unittest
from contextlib import redirect_stdout
from unittest.mock import call, patch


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
