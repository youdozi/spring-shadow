#!/usr/bin/env python3
import argparse
from contextlib import contextmanager
from dataclasses import dataclass, replace
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener
from zipfile import ZipFile

JAR = Path(__file__).resolve().parents[1] / "target/order-rest-sample-0.2.1.jar"
MATCH = "status=COMPARED final=MATCH steps=[member-discount=MATCH, shipping=MATCH]"
MISMATCH = "status=COMPARED final=MISMATCH steps=[member-discount=MATCH, shipping=MISMATCH]"
TRANSPORT_FAILED = "status=REMOTE_TRANSPORT_FAILED final=- steps=[]"
HTTP = build_opener(ProxyHandler({}))


@dataclass(frozen=True)
class Runtime:
    jar: Path
    java: Path
    boot_version: str
    java_major: int

    @property
    def label(self):
        return f"Boot {self.boot_version}/Java {self.java_major}"


class RuntimeMismatch(AssertionError):
    pass


def verify_jar(runtime):
    with ZipFile(runtime.jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode().splitlines()
        boot_prefix = "Spring-Boot-Version: "
        jdk_prefix = "Build-Jdk-Spec: "
        boot = [line.removeprefix(boot_prefix) for line in manifest if line.startswith(boot_prefix)]
        jdk = [line.removeprefix(jdk_prefix) for line in manifest if line.startswith(jdk_prefix)]
        if boot != [runtime.boot_version]:
            raise RuntimeMismatch(f"{runtime.jar}: expected packaged Boot {runtime.boot_version}, found {boot}")
        if jdk != [str(runtime.java_major)]:
            raise RuntimeMismatch(f"{runtime.jar}: expected build JDK {runtime.java_major}, found {jdk}")
        class_path = "BOOT-INF/classes/local/shadow/orderrest/OrderRestApplication.class"
        header = archive.read(class_path)[:8]
        major = int.from_bytes(header[6:8], "big")
        assert header[:4] == bytes.fromhex("cafebabe") and major == 61, (class_path, major)
    digest = sha256(runtime.jar.read_bytes()).hexdigest()
    print(f"{runtime.label}: packaged {runtime.jar.name}, class-file major {major}, SHA-256 {digest}")
    return digest


def verify_runtime(runtime, process, log):
    [banner] = wait_for(process, log, ":: Spring Boot ::")
    [startup] = wait_for(process, log, "Starting OrderRestApplication ")
    boot = re.search(r":: Spring Boot ::\s+\(v([^)]*)\)", banner)
    java = re.search(rf" using Java (\d+)(\S*) with PID {process.pid}\b", startup)
    if not boot or boot[1] != runtime.boot_version:
        raise RuntimeMismatch(f"expected loaded Boot {runtime.boot_version}: {banner}")
    if not java or int(java[1]) != runtime.java_major:
        raise RuntimeMismatch(f"expected running Java {runtime.java_major}: {startup}")
    print(f"{log.stem}: loaded Boot {boot[1]}, Java {java[1]}{java[2]}, PID {process.pid}")


@contextmanager
def start(jar, log, *options, token=None, runtime=None):
    env = {key: value for key, value in os.environ.items()
           if not key.startswith(("SHADOW_", "SPRING_", "SERVER_"))}
    if token is not None:
        env["SHADOW_TARGET_TOKEN"] = token
    with log.open("w") as output:
        java = runtime.java if runtime else "java"
        process = subprocess.Popen([java, "-jar", str(jar), *options],
                                   env=env, stdout=output, stderr=subprocess.STDOUT)
        try:
            wait_for(process, log, "Started OrderRestApplication")
            if runtime:
                verify_runtime(runtime, process, log)
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def wait_for(process, log, marker, count=1):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        lines = [line for line in log.read_text().splitlines() if marker in line]
        if len(lines) >= count:
            return lines[:count]
        if process.poll() is not None:
            break
        time.sleep(0.05)
    raise AssertionError(f"Missing {marker!r} in {log}:\n{log.read_text()}")


def rest_port(process, log):
    [line] = wait_for(process, log, "Tomcat started on port")
    return int(re.search(r"Tomcat started on port(?:\(s\):)? (\d+)", line)[1])


def post(port, order):
    body = order if isinstance(order, bytes) else json.dumps(order).encode()
    request = Request(f"http://127.0.0.1:{port}/orders/quote", data=body,
                      headers={"Content-Type": "application/json"})
    try:
        with HTTP.open(request, timeout=3) as response:
            return response.status, response.headers.get_content_type(), response.read()
    except HTTPError as error:
        with error:
            return error.code, error.headers.get_content_type(), error.read()


def quote(port, unit_price, quantity, membership, payable):
    response = post(port, {"unitPrice": unit_price, "quantity": quantity, "membership": membership})
    original = f'{{"payable":{payable},"currency":"KRW"}}'.encode()
    assert response == (200, "application/json", original), response


def invalid_orders(port):
    valid = {"unitPrice": 25000, "quantity": 2, "membership": "MEMBER"}
    invalid = [
        {"unitPrice": 0}, {"unitPrice": 1000001}, {"unitPrice": 25000.5},
        {"quantity": 0}, {"quantity": 101}, {"quantity": None},
        {"membership": "GOLD"}, {"membership": 1},
    ]
    bodies = [valid | update for update in invalid]
    bodies.extend(({"unitPrice": 25000, "quantity": 2}, b"{"))
    for body in bodies:
        status, _, error = post(port, body)
        assert status == 400 and json.loads(error)["status"] == 400, (body, status, error)


def wait_report(process, log, verdict, remote, count=1):
    marker = f"quote-shadow operation=order-quote {verdict} remote={str(remote).lower()}"
    for line in wait_for(process, log, marker, count):
        assert re.search(r"\[shadow-report-\d+\]", line), line


def log_counts(log, served, reports):
    content = log.read_text()
    assert content.count(" - quote-served\n") == served, content
    assert content.count(" - quote-shadow ") == reports, content


def verify(jar, logs, runtime=None):
    local_log = logs / "local.log"
    with start(jar, local_log, "--server.port=0", runtime=runtime) as local:
        port = rest_port(local, local_log)
        invalid_orders(port)
        quote(port, 49999, 1, "STANDARD", 52999)
        wait_report(local, local_log, MATCH, remote=False)
        quote(port, 25000, 2, "MEMBER", 45000)
        wait_report(local, local_log, MISMATCH, remote=False)
        quote(port, 55555, 1, "MEMBER", 50000)
        quote(port, 1_000_000, 100, "MEMBER", 90_000_000)
        wait_report(local, local_log, MATCH, remote=False, count=3)
    log_counts(local_log, served=4, reports=4)
    print("LOCAL: 4 original responses, 3 matches, 1 shipping mismatch; 10 invalid requests returned 400")

    for profile in ("", "remote-source"):
        log = logs / (f"{profile}-disabled.log" if profile else "local-disabled.log")
        with start(jar, log, "--server.port=0", "--shadow.enabled=false",
                   f"--spring.profiles.active={profile}", runtime=runtime) as disabled:
            quote(rest_port(disabled, log), 25000, 2, "MEMBER", 45000)
        log_counts(log, served=1, reports=0)
    print("Disabled: LOCAL and REMOTE SOURCE returned the original without a token or report")

    verify_remote(jar, jar, logs, runtime, runtime)
    print("Verification complete; all sample JVMs stopped")


def assert_closed(port):
    with socket.socket() as connection:
        connection.settimeout(1)
        try:
            connection.connect(("127.0.0.1", port))
        except ConnectionRefusedError:
            return
        raise AssertionError(f"Loopback port {port} still accepts connections")


def verify_remote(source_jar, target_jar, logs, source_runtime=None, target_runtime=None):
    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1", 0))
        target_port = reserve.getsockname()[1]
    token = secrets.token_hex(32)
    target_log = logs / "target.log"
    source_log = logs / "source.log"
    target_option = f"--shadow.target.port={target_port}"
    with start(source_jar, source_log, "--spring.profiles.active=remote-source", "--server.port=0",
               "--shadow.timeout=8s", target_option, token=token, runtime=source_runtime) as source:
        port = rest_port(source, source_log)
        with start(target_jar, target_log, "--spring.profiles.active=remote-target",
                   target_option, token=token, runtime=target_runtime) as target:
            assert source.pid != target.pid and target.poll() is None
            invalid_orders(port)
            quote(port, 50000, 1, "STANDARD", 50000)
            wait_report(source, source_log, MATCH, remote=True)
            target.send_signal(signal.SIGSTOP)
            try:
                quote(port, 25000, 2, "MEMBER", 45000)
                log_counts(source_log, served=2, reports=1)
            finally:
                target.send_signal(signal.SIGCONT)
            wait_report(source, source_log, MISMATCH, remote=True)
        assert target.poll() is not None
        assert_closed(target_port)
        log_counts(target_log, served=0, reports=0)
        quote(port, 25000, 2, "MEMBER", 45000)
        wait_report(source, source_log, TRANSPORT_FAILED, remote=True)
    assert source.poll() is not None
    assert_closed(port)
    log_counts(source_log, served=3, reports=3)
    print("REMOTE: match; original returned while TARGET paused; mismatch after resume; original and transport failure after TARGET exit")


def verify_mixed(boot3, boot4, logs):
    digests = [verify_jar(runtime) for runtime in (boot3, boot4)]
    assert digests[0] != digests[1], "The Boot variants must have different JAR contents"
    try:
        verify_jar(replace(boot3, jar=boot4.jar))
    except RuntimeMismatch as error:
        assert "expected packaged Boot" in str(error), error
        print(f"Wrong JAR rejected: {error}")
    else:
        raise AssertionError("The Boot 4 artifact passed as Boot 3")

    try:
        with start(boot3.jar, logs / "wrong-java.log", "--server.port=0",
                   runtime=replace(boot3, java=boot4.java)):
            raise AssertionError("Running Boot 3 on Java 21 passed as Java 17")
    except RuntimeMismatch as error:
        assert "expected running Java 17" in str(error), error
        print(f"Wrong JVM rejected: {error}")

    for source, target in ((boot3, boot4), (boot4, boot3)):
        direction = logs / f"{source.boot_version}-to-{target.boot_version}"
        direction.mkdir(exist_ok=True)
        print(f"REMOTE SOURCE {source.label} -> TARGET {target.label}")
        verify_remote(source.jar, target.jar, direction, source, target)
    assert [sha256(runtime.jar.read_bytes()).hexdigest() for runtime in (boot3, boot4)] == digests
    print("Mixed-version verification complete; both artifact hashes unchanged and all sample JVMs stopped")


def handle_termination(_signal, _frame):
    raise SystemExit(143)


def main():
    signal.signal(signal.SIGTERM, handle_termination)
    parser = argparse.ArgumentParser(description="Verify the order quote sample using loopback HTTP and separate JVMs.")
    parser.add_argument("--jar", type=Path, default=JAR)
    parser.add_argument("--java", type=Path)
    parser.add_argument("--java-major", type=int)
    parser.add_argument("--boot")
    parser.add_argument("--wrong-java", type=Path)
    parser.add_argument("--boot3-jar", type=Path)
    parser.add_argument("--boot3-java", type=Path)
    parser.add_argument("--boot4-java", type=Path)
    parser.add_argument("--logs", type=Path, help="Directory for JVM logs; omit to use a temporary directory.")
    args = parser.parse_args()
    mixed_options = (args.boot3_jar, args.boot3_java, args.boot4_java)
    if any(mixed_options) and not all(mixed_options):
        parser.error("Mixed mode requires --boot3-jar, --boot3-java and --boot4-java together")
    runtime_options = (args.java, args.java_major, args.boot)
    if any(runtime_options) and (not all(runtime_options) or any(mixed_options)):
        parser.error("Single-runtime validation requires --java, --java-major and --boot together")
    if args.wrong_java and not all(runtime_options):
        parser.error("--wrong-java requires single-runtime validation")
    jar = args.jar.resolve()
    for artifact in (jar, args.boot3_jar) if all(mixed_options) else (jar,):
        if not artifact.is_file():
            parser.error(f"Build the sample jar first: {artifact}")

    def run(logs):
        if all(mixed_options):
            boot3 = Runtime(args.boot3_jar.resolve(), args.boot3_java.resolve(), "3.5.16", 17)
            boot4 = Runtime(jar, args.boot4_java.resolve(), "4.2.0", 21)
            verify_mixed(boot3, boot4, logs)
        elif all(runtime_options):
            runtime = Runtime(jar, args.java.resolve(), args.boot, args.java_major)
            verify_jar(runtime)
            verify(jar, logs, runtime)
            if args.wrong_java:
                for wrong, reason, name in (
                    (replace(runtime, boot_version="0.0.0"), "expected loaded Boot", "boot"),
                    (replace(runtime, java=args.wrong_java.resolve()), "expected running Java", "java"),
                ):
                    try:
                        with start(jar, logs / f"wrong-{name}.log", "--server.port=0", runtime=wrong):
                            raise AssertionError(f"Wrong {name} passed as {runtime.label}")
                    except RuntimeMismatch as error:
                        assert reason in str(error), error
                        print(f"Wrong {name} rejected: {error}")
        else:
            verify(jar, logs)

    if args.logs:
        args.logs.mkdir(parents=True, exist_ok=True)
        run(args.logs)
    else:
        with tempfile.TemporaryDirectory(prefix="order-rest-http-") as temporary:
            run(Path(temporary))


if __name__ == "__main__":
    main()
