import json
import os
from pathlib import Path
import runpy
import signal
import socket
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("verify-http.py").resolve()
VERIFIER = runpy.run_path(str(SCRIPT))

TOOL = r"""#!/usr/bin/env python3
import os
from pathlib import Path
import subprocess
import sys
import time

tool = Path(sys.argv[0])
if tool.name == "java":
    print(f"    java.home = {tool.parent.parent}\n    java.version = 17.0.1")
elif tool.name == "javac":
    print("javac 17.0.1")
else:
    version = sys.argv[1] == "--version"
    mode = os.environ["TEST_MODE"]
    if (version and mode == "version") or (not version and mode != "version"):
        code = ("import socket, time; s = socket.socket(); s.bind(('127.0.0.1', 0)); "
                "s.listen(); print(s.getsockname()[1], flush=True); time.sleep(60)")
        with open(os.environ["TEST_PORT"], "w") as output:
            subprocess.Popen([sys.executable, "-c", code], stdout=output)
        while not Path(os.environ["TEST_PORT"]).read_text().strip():
            time.sleep(0.01)
    if version:
        print("Apache Maven 3.9.11\nJava version: 17.0.1")
    else:
        time.sleep(60)
"""


@unittest.skipUnless(os.name == "posix", "The demo requires POSIX processes")
class DemoTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        for name in ("java", "javac", "mvn"):
            tool = bin_dir / name
            tool.write_text(TOOL)
            tool.chmod(0o700)
        self.port = self.root / "port"
        self.env = dict(os.environ, PATH=f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
                        JAVA_HOME=str(self.root), TEST_PORT=str(self.port))

    def launch(self, mode, *args, timeout=None):
        if timeout is None:
            command = [str(SCRIPT)]
        else:
            code = textwrap.dedent("""\
                import runpy, signal, sys
                verifier = runpy.run_path(sys.argv[1])
                verifier["demo"].__globals__["DEMO_TIMEOUT"] = int(sys.argv[2])
                signal.signal(signal.SIGTERM, verifier["handle_termination"])
                sys.exit(verifier["demo"](sys.argv[3:]))
                """)
            command = ["-c", code, str(SCRIPT), str(timeout)]
        process = subprocess.Popen([sys.executable, *command, "--demo", "--json", *args],
                                   env=dict(self.env, TEST_MODE=mode), stdout=subprocess.PIPE,
                                   stderr=subprocess.PIPE, text=True)
        self.addCleanup(process.__exit__, None, None, None)
        self.addCleanup(lambda: process.kill() if process.poll() is None else None)
        return process

    def assert_result(self, process, status, stage, code):
        stdout, stderr = process.communicate(timeout=12)
        report = json.loads(stdout)
        self.assertEqual((process.returncode, report["exit_code"], report["status"], report["stage"]),
                         (code, code, status, stage), stderr)
        self.assertEqual(report["checks"], {"local": None, "disabled": None, "remote": None})
        self.assertEqual(bool(report["next_action"]), code != 0)
        address = ("127.0.0.1", int(self.port.read_text()))
        deadline = time.monotonic() + 1
        while True:
            with socket.socket() as probe:
                probe.settimeout(1)
                if probe.connect_ex(address) != 0:
                    break
            if time.monotonic() >= deadline:
                self.fail("A child process is still accepting connections")
            time.sleep(0.02)

    def test_check_returns_when_version_launcher_leaves_a_child(self):
        self.assert_result(self.launch("version", "--check"), "passed", "preflight", 0)

    def test_demo_timeout_stops_build_group(self):
        self.assert_result(self.launch("build", timeout=3), "timed_out", "build", 124)

    def test_demo_sigterm_stops_build_group(self):
        process = self.launch("build")
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if self.port.exists() and self.port.read_text().strip():
                break
            if process.poll() is not None:
                break
            time.sleep(0.02)
        self.assertTrue(self.port.is_file() and self.port.read_text().strip())
        process.send_signal(signal.SIGTERM)
        self.assert_result(process, "interrupted", "build", 143)

    def test_sample_uses_verifier_tempdir_and_stops_on_failure(self):
        directory = self.root / "temporary with spaces"
        directory.mkdir()
        java = directory / "java"
        java.write_text(textwrap.dedent("""\
            #!/usr/bin/env python3
            import os
            from pathlib import Path
            import sys
            import time
            assert sys.argv[1].startswith("-Djava.io.tmpdir=")
            assert Path(sys.argv[1].split("=", 1)[1]).resolve() == Path.cwd()
            print(":: Spring Boot :: (v3.5.16)", flush=True)
            print(f"Starting OrderRestApplication using Java 17.0.1 with PID {os.getpid()}", flush=True)
            print("Started OrderRestApplication", flush=True)
            time.sleep(60)
            """))
        java.chmod(0o700)
        jar = self.root / "sample.jar"
        runtime = VERIFIER["Runtime"](jar, java, "3.5.16", 17, isolated=True)
        with self.assertRaisesRegex(RuntimeError, "verification failed"):
            with VERIFIER["start"](jar, directory / "jvm.log", runtime=runtime) as process:
                raise RuntimeError("verification failed")
        self.assertIsNotNone(process.poll())

    def test_target_port_is_free_and_never_assigned_by_the_system(self):
        assigned = Path("/proc/sys/net/ipv4/ip_local_port_range")
        first = int(assigned.read_text().split()[0]) if assigned.exists() else 49_152
        port = VERIFIER["free_target_port"]()
        self.assertLess(port, first)
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", port))
            free = port - 1 if port > 20_000 else port + 1
            with mock.patch("random.sample", return_value=[port, free]):
                self.assertEqual(VERIFIER["free_target_port"](), free)


if __name__ == "__main__":
    unittest.main()
