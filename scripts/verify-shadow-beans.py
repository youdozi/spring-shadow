#!/usr/bin/env python3
import argparse
from importlib.util import module_from_spec, spec_from_file_location
import os
from pathlib import Path
import secrets
import socket
import sys
import tempfile

sys.dont_write_bytecode = True
SPEC = spec_from_file_location("verify_bindings", Path(__file__).with_name("verify-shadow-bindings.py"))
bindings = module_from_spec(SPEC)
SPEC.loader.exec_module(bindings)
remote = bindings.remote

MANIFEST = remote.ROOT / "config/synthetic-order-bean-shadow.yml"
CASES = (
    ("SAME_BEAN", 14, None),
    ("SOURCE_WRONG_BEAN", 15, "SOURCE"),
    ("TARGET_WRONG_BEAN", 16, "TARGET"),
    ("BOTH_WRONG_BEAN", 17, "BOTH"),
)


def check_local_calls(logs, code, side):
    for role, log in zip(("SOURCE", "TARGET"), logs):
        actual = [line for line in log.read_text().splitlines() if line.startswith("DEMO ") and f"case={code} " in line]
        variant = "alternate" if side in (role, "BOTH") else "regular"
        expected = [f"DEMO discount case={code} variant={variant} amount=1000", f"DEMO final case={code} amount=8500"]
        remote.require(actual == expected, f"{role} case {code}: unexpected JVM-local calls: {actual}")


def check_cases(source_port, target_port, manifest, enforce):
    with bindings.apps(source_port, target_port, manifest) as logs:
        seen = set()
        for scenario, code, side in CASES:
            if not enforce or side is None:
                remote.scenario_report(source_port, scenario, seen, expected=remote.EXPECTED["SAME"])
            else:
                sample = bindings.observe(source_port, scenario, 10_000, 8500, "STEP_BINDING_MISMATCH")
                report = sample["report"]
                expected = {
                    "stepId": "discount", "mode": "BOTH", "side": side,
                    "sourceReasons": ["BEAN_INSTANCE"] if side in ("SOURCE", "BOTH") else [],
                    "targetReasons": ["BEAN_INSTANCE"] if side in ("TARGET", "BOTH") else [],
                }
                remote.require(report["stepBindingMismatches"] == [expected] and not report["steps"]
                               and not report["requiredStepGaps"] and report["finalCheck"] is None
                               and not sample["prices"], f"{scenario}: unexpected report: {sample}")
            check_local_calls(logs, code, side)
            print(f"{scenario}: JVM-local calls confirmed, both discount=1000 and payable=8500, "
                  f"outcome={side if enforce and side else 'COMPARED'}")

        meters = remote.get(source_port, "/demo/meters")
        normal_count = 1 if enforce else len(CASES)
        for scope in ("final", "step.discount", "step.points", "step.shipping"):
            remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope=scope,
                                       axis="value", verdict="MATCH") == normal_count, f"{scope}: wrong value count")
            for side in ("as-is", "to-be"):
                remote.require(remote.meter(meters, "shadow.execution", "COUNT", scope=scope, side=side) == normal_count,
                               f"{scope} {side}: wrong execution timer count")
        remote.require(remote.meter(meters, "shadow.outcomes", "COUNT", status="COMPARED") == normal_count,
                       "Wrong normal outcome count")
        if enforce:
            for side in ("SOURCE", "TARGET", "BOTH"):
                remote.require(remote.meter(meters, "shadow.binding.mismatch", "COUNT", scope="step.discount", side=side)
                               == 1, f"{side}: wrong mismatch count")
            for side in ("SOURCE", "TARGET"):
                remote.require(remote.meter(meters, "shadow.binding.mismatch.reason", "COUNT",
                                           scope="step.discount", side=side, reason="BEAN_INSTANCE") == 2,
                               f"{side}: wrong reason count")
            for axis in ("value", "time"):
                remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope="step.discount",
                                           axis=axis, verdict="EXCLUDED") == 3, f"{axis}: wrong exclusion count")
            remote.require(remote.meter(meters, "shadow.outcomes", "COUNT", status="STEP_BINDING_MISMATCH") == 3,
                           "Wrong binding outcome count")


def check_startup(role, manifest, source_port, target_port, log, message):
    env = dict(os.environ, SHADOW_TARGET_TOKEN=secrets.token_hex(32))
    port_settings = (f"--server.port={source_port}",
                     f"--shadow.target.url=http://127.0.0.1:{target_port}/_shadow/v1/compare") if role == "source" else (
                         f"--shadow.target.port={target_port}",)
    process = remote.start(role, env, log, f"--shadow.contract-location=file:{manifest}", *port_settings)
    try:
        status = process.wait(timeout=20)
        remote.require(status != 0 and message in log.read_text(), f"{role}: startup did not reject {message}")
    finally:
        remote.stop(process)


def verify(source_port, target_port):
    for port in (source_port, target_port):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))

    print("Role-specific bean names:")
    check_cases(source_port, target_port, MANIFEST, enforce=True)
    print("Same method bindings with no bean names:")
    check_cases(source_port, target_port, bindings.MANIFEST, enforce=False)

    text = MANIFEST.read_text()
    with tempfile.TemporaryDirectory(prefix="shadow-bean-contracts-") as workspace:
        variant = Path(workspace) / "variant.yml"
        variant.write_text(text.replace("beanName: targetSteps", "beanName: targetAlternateSteps"))
        with bindings.apps(source_port, target_port, MANIFEST, variant) as logs:
            report = bindings.observe(source_port, "SAME_BEAN", 10_000, 8500, "REMOTE_CONTRACT_MISMATCH")["report"]
            remote.require(report["finalCheck"] is None and not report["steps"]
                           and not report["stepBindingMismatches"], "Unexpected checks on incompatible bean contract")
            source_log, target_log = logs
            remote.require("DEMO discount case=14 variant=regular amount=1000" in source_log.read_text()
                           and "DEMO " not in target_log.read_text(), "Unexpected execution on contract mismatch")
        print("Changing only the TARGET bean name produced REMOTE_CONTRACT_MISMATCH before TARGET execution")

        for role in ("source", "target"):
            for name, diagnostic in (("absentDemoBean", "does not exist"), ("meterRegistry", "differs from method binding")):
                variant.write_text(text.replace(f"beanName: {role}Steps", f"beanName: {name}"))
                check_startup(role, variant, source_port, target_port, Path(workspace) / "startup.log",
                              f"{diagnostic} for {role.upper()}/discount")
        print("Both roles rejected missing and wrong-type beans at startup")
    print("All JVMs stopped")


def main():
    parser = argparse.ArgumentParser(description="Verify role-specific Spring bean bindings on loopback")
    parser.add_argument("--source-port", type=int, default=18771)
    parser.add_argument("--target-port", type=int, default=18772)
    args = parser.parse_args()
    if args.source_port == args.target_port or not all(1 <= port <= 65535 for port in (args.source_port, args.target_port)):
        parser.error("Use distinct ports in the range 1–65535")
    verify(args.source_port, args.target_port)


if __name__ == "__main__":
    main()
