#!/usr/bin/env python3
import argparse
from contextlib import contextmanager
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

JAR = Path(__file__).resolve().parents[1] / "target/order-rest-sample-0.1.3.jar"
MATCH = "status=COMPARED final=MATCH steps=[member-discount=MATCH, shipping=MATCH]"
MISMATCH = "status=COMPARED final=MISMATCH steps=[member-discount=MATCH, shipping=MISMATCH]"
HTTP = build_opener(ProxyHandler({}))


@contextmanager
def start(jar, log, *options, token=None):
    env = {key: value for key, value in os.environ.items()
           if not key.startswith(("SHADOW_", "SPRING_", "SERVER_"))}
    if token is not None:
        env["SHADOW_TARGET_TOKEN"] = token
    with log.open("w") as output:
        process = subprocess.Popen(["java", "-jar", str(jar), *options],
                                   env=env, stdout=output, stderr=subprocess.STDOUT)
        try:
            wait_for(process, log, "Started OrderRestApplication")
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
            return response.status, json.load(response)
    except HTTPError as error:
        with error:
            return error.code, json.load(error)


def quote(port, unit_price, quantity, membership, payable):
    status, body = post(port, {"unitPrice": unit_price, "quantity": quantity, "membership": membership})
    assert (status, body) == (200, {"payable": payable, "currency": "KRW"}), (status, body)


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
        status, error = post(port, body)
        assert status == 400 and error["status"] == 400, (body, status, error)


def wait_report(process, log, verdict, remote, count=1):
    marker = f"quote-shadow operation=order-quote {verdict} remote={str(remote).lower()}"
    for line in wait_for(process, log, marker, count):
        assert re.search(r"\[shadow-report-\d+\]", line), line


def log_counts(log, served, reports):
    content = log.read_text()
    assert content.count(" - quote-served\n") == served, content
    assert content.count(" - quote-shadow ") == reports, content


def verify(jar, logs):
    local_log = logs / "local.log"
    with start(jar, local_log, "--server.port=0") as local:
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
                   f"--spring.profiles.active={profile}") as disabled:
            quote(rest_port(disabled, log), 25000, 2, "MEMBER", 45000)
        log_counts(log, served=1, reports=0)
    print("Disabled: LOCAL and REMOTE SOURCE returned the original without a token or report")

    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1", 0))
        target_port = reserve.getsockname()[1]
    token = secrets.token_hex(32)
    target_log = logs / "target.log"
    source_log = logs / "source.log"
    target_option = f"--shadow.target.port={target_port}"
    with start(jar, source_log, "--spring.profiles.active=remote-source", "--server.port=0",
               "--shadow.timeout=8s", target_option, token=token) as source:
        port = rest_port(source, source_log)
        with start(jar, target_log, "--spring.profiles.active=remote-target", target_option, token=token) as target:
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
        log_counts(target_log, served=0, reports=0)
        quote(port, 25000, 2, "MEMBER", 45000)
        wait_report(source, source_log, "status=REMOTE_TRANSPORT_FAILED final=- steps=[]", remote=True)
    log_counts(source_log, served=3, reports=3)
    print("REMOTE: match; original returned while TARGET paused; mismatch after resume; original and transport failure after TARGET exit")
    print("Verification complete; all sample JVMs stopped")


def handle_termination(_signal, _frame):
    raise SystemExit(143)


def main():
    signal.signal(signal.SIGTERM, handle_termination)
    parser = argparse.ArgumentParser(description="Verify the order quote sample using loopback HTTP and separate JVMs.")
    parser.add_argument("--jar", type=Path, default=JAR)
    parser.add_argument("--logs", type=Path, help="Directory for JVM logs; omit to use a temporary directory.")
    args = parser.parse_args()
    jar = args.jar.resolve()
    if not jar.is_file():
        parser.error(f"Build the sample jar first: {jar}")
    if args.logs:
        args.logs.mkdir(parents=True, exist_ok=True)
        verify(jar, args.logs)
    else:
        with tempfile.TemporaryDirectory(prefix="order-rest-http-") as temporary:
            verify(jar, Path(temporary))


if __name__ == "__main__":
    main()
