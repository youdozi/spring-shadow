#!/usr/bin/env python3
import argparse
from importlib.util import module_from_spec, spec_from_file_location
import os
from pathlib import Path
import secrets
import socket
import sys
import tempfile
import uuid

REMOTE_SCRIPT = Path(__file__).with_name("verify-remote.py")
SPEC = spec_from_file_location("verify_remote", REMOTE_SCRIPT)
remote = module_from_spec(SPEC)
sys.dont_write_bytecode = True
SPEC.loader.exec_module(remote)

MANIFEST = remote.ROOT / "config/synthetic-order-shadow.yml"
SAME_PRICES = remote.EXPECTED["SAME"]


def check_order(port, scenario, status, seen):
    remote.require(remote.order(port, scenario) == {"payable": 8500}, f"{scenario}: unexpected AS-IS response")
    sample = remote.get(port, "/demo/report")
    report = sample["report"]
    remote.require(report["status"] == status and report["operation"] == "synthetic-order",
                   f"{scenario}: expected {status}, got {report['status']}")
    identity = uuid.UUID(report["comparisonId"])
    remote.require(identity.version == 4 and identity not in seen, f"{scenario}: invalid comparison ID")
    seen.add(identity)
    return report, sample["prices"]


def check_missing(port, name, side, seen):
    report, prices = check_order(port, name, "REQUIRED_STEPS_MISSING", seen)
    remote.require(report["requiredStepGaps"] == [{"stepId": "discount", "missingSide": side, "mode": "BOTH"}],
                   f"{name}: incorrect required step gaps")
    checks = {step["key"]["stepId"]: step for step in report["steps"]}
    branches = {"SOURCE": ("EXTRA", 0, 1), "TARGET": ("MISSING", 1, 0)}
    if side == "BOTH":
        remote.require(set(checks) == {"scenario", "shipping", "points"}, f"{name}: unexpected executed steps")
    else:
        remote.require(set(checks) == {"scenario", "shipping", "points", "discount"},
                       f"{name}: unexpected executed steps")
        discount = checks["discount"]
        remote.require(discount["key"]["repeatKey"] == "@ShadowStep", f"{name}: wrong repeat key")
        remote.require((discount["structure"], discount["baselineCount"], discount["candidateCount"])
                       == branches[side], f"{name}: wrong paired observation counts")
        remote.require(discount["value"] == discount["time"] == "EXCLUDED" and discount["timing"] is None,
                       f"{name}: missing discount was treated as comparable")
    verify_values(report, prices, "discount")
    print(f"{name}: AS-IS=8500 TO-BE=8500 final=MATCH required=discount missing={side} status={report['status']}")


def verify_values(report, prices, absent):
    expected = {key: {"asIs": pair[0], "toBe": pair[1]} for key, pair in SAME_PRICES.items() if key != absent}
    remote.require(prices == expected and report["finalCheck"]["value"] == "MATCH",
                   "Expected final and observed step values to match")
    for check in report["steps"]:
        step = check["key"]["stepId"]
        if step != absent:
            verdict = "DISABLED" if step == "scenario" else "MATCH"
            remote.require(check["structure"] == "MATCHED" and check["value"] == verdict,
                           f"{step}: unexpected verdict {check['value']}")


def check_failure(port, scenario, status, seen, label):
    report, prices = check_order(port, scenario, status, seen)
    remote.require(report["finalCheck"] is None and not report["steps"] and not report["requiredStepGaps"] and not prices,
                   f"{label}: unexpected comparison")
    print(f"{label}: AS-IS=8500 status={status} final=none")


def verify_startup(role, env, log, properties):
    process = remote.start(role, env, log, *properties)
    try:
        remote.require(process.wait(timeout=20) != 0, f"{role}: invalid contract did not fail startup")
        remote.require("Invalid shadow contract: duplicate step ID" in log.read_text(),
                       f"{role}: startup did not fail for the expected rule")
        print(f"{role.upper()} startup: duplicate step ID rejected")
    finally:
        remote.stop(process)


def verify(source_port, target_port):
    for port in (source_port, target_port):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))

    env = dict(os.environ, SHADOW_TARGET_TOKEN=secrets.token_hex(32))
    source_properties = (f"--server.port={source_port}",
                         f"--shadow.target.url=http://127.0.0.1:{target_port}/_shadow/v1/compare")
    target_properties = (f"--shadow.target.port={target_port}",)
    manifest = MANIFEST.read_text()
    seen = set()
    with tempfile.TemporaryDirectory(prefix="shadow-contract-apps-") as workspace:
        work = Path(workspace)
        source_log = work / "source.log"
        target_log = work / "target.log"
        original = f"--shadow.contract-location=file:{MANIFEST}"
        source = target = None

        def variant(name, content):
            path = work / f"{name}.yml"
            path.write_text(content)
            return f"--shadow.contract-location=file:{path}"

        def start_target(*location):
            process = remote.start("target", env, target_log, *target_properties, *location)
            try:
                remote.wait_ready(process, target_port, "/_shadow/v1/compare", 405)
            except Exception:
                remote.stop(process)
                raise
            return process

        def stop_target(process, captures):
            remote.stop(process)
            actual = [line for line in target_log.read_text().splitlines() if line.startswith("TARGET captures=")]
            expected = [] if captures == 0 else [f"TARGET captures={captures}"]
            remote.require(actual == expected, f"Unexpected TARGET capture counts: {actual}")

        try:
            duplicate = variant("duplicate", manifest.replace("id: shipping", "id: discount"))
            verify_startup("source", env, source_log, (*source_properties, duplicate))
            verify_startup("target", env, target_log, (*target_properties, duplicate))

            target = start_target(original)
            source = remote.start("source", env, source_log, *source_properties, original)
            remote.wait_ready(source, source_port, "/demo/ready", 200)

            normal, _ = remote.scenario_report(source_port, "SAME", seen)
            remote.require(not normal["requiredStepGaps"], "SAME: unexpected gaps")
            print("SAME: AS-IS=8500 TO-BE=8500 final=MATCH status=COMPARED")
            for name, side in (("SOURCE_SKIPPED", "SOURCE"), ("TARGET_SKIPPED", "TARGET"), ("BOTH_SKIPPED", "BOTH")):
                check_missing(source_port, name, side, seen)

            report, prices = check_order(source_port, "OPTIONAL_SKIPPED", "COMPARED", seen)
            remote.require(not report["requiredStepGaps"]
                           and {step["key"]["stepId"] for step in report["steps"]} == {"discount", "points", "shipping"},
                           "OPTIONAL_SKIPPED: optional absence was incorrectly included")
            verify_values(report, prices, "scenario")
            print("OPTIONAL_SKIPPED: AS-IS=8500 TO-BE=8500 final=MATCH required gaps=0 status=COMPARED")

            meters = remote.get(source_port, "/demo/meters")
            for side in ("SOURCE", "TARGET", "BOTH"):
                remote.require(remote.meter(meters, "shadow.required.missing", "COUNT",
                                            scope="step.discount", side=side) == 1, f"{side}: missing counter")
            remote.require(remote.meter(meters, "shadow.outcomes", "COUNT", status="REQUIRED_STEPS_MISSING") == 3,
                           "Unexpected number of comparisons with required gaps")
            remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope="step.discount", axis="value",
                                        verdict="MATCH") == 2, "Missing observations inflated discount matches")
            for axis in ("value", "time"):
                remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope="step.discount", axis=axis,
                                            verdict="EXCLUDED") == 3, f"Missing discount wasn't excluded on {axis}")
            print("SOURCE meters: discount gaps SOURCE=1 TARGET=1 BOTH=1, value MATCH=2, value/time EXCLUDED=3")

            check_failure(source_port, "TARGET_FAILED", "CANDIDATE_FAILED", seen, "TARGET threw")
            check_failure(source_port, "TARGET_TIMEOUT", "TIMED_OUT", seen, "TARGET deadline")
            stop_target(target, 5)
            check_failure(source_port, "SAME", "REMOTE_TRANSPORT_FAILED", seen, "TARGET stopped")

            header, steps = manifest.split("steps:\n")
            reordered = "steps:\n" + "\n".join(reversed(steps.splitlines())) + "\n" + header
            target = start_target(variant("equivalent", reordered.replace("0.20", "0.2")))
            ordered, _ = remote.scenario_report(source_port, "SAME", seen)
            remote.require(not ordered["requiredStepGaps"], "Equivalent YAML produced an unexpected gap")
            stop_target(target, 1)
            print("Reordered equivalent YAML: AS-IS=8500 TO-BE=8500 status=COMPARED")

            for label, properties in (
                ("Same version, different unit", (variant("unit", manifest.replace("unit: KRW", "unit: cents")),)),
                ("Different version, same definition", (variant("version", manifest.replace("version: 1", "version: 2")),)),
                ("TARGET contract absent", ()),
            ):
                target = start_target(*properties)
                check_failure(source_port, "SAME", "REMOTE_CONTRACT_MISMATCH", seen, label)
                stop_target(target, 0)

            remote.stop(source)
            target = start_target(original)
            source = remote.start("source", env, source_log, *source_properties)
            remote.wait_ready(source, source_port, "/demo/ready", 200)
            check_failure(source_port, "SAME", "REMOTE_CONTRACT_MISMATCH", seen, "SOURCE contract absent")
            stop_target(target, 0)
        except Exception:
            for log in (source_log, target_log):
                if log.exists():
                    for line in log.read_text().splitlines()[-15:]:
                        print(line.replace(env["SHADOW_TARGET_TOKEN"], "[redacted]"))
            raise
        finally:
            remote.stop(source)
            remote.stop(target)

        remote.require(source.poll() is not None and target.poll() is not None, "JVM cleanup failed")
    print("Both JVMs stopped")


def main():
    parser = argparse.ArgumentParser(description="Verify the shared Shadow Contract with two loopback Boot JVMs")
    parser.add_argument("--source-port", type=int, default=18751)
    parser.add_argument("--target-port", type=int, default=18752)
    args = parser.parse_args()
    if args.source_port == args.target_port or not all(1 <= port <= 65535 for port in (args.source_port, args.target_port)):
        parser.error("Use distinct ports in the range 1–65535")
    verify(args.source_port, args.target_port)


if __name__ == "__main__":
    main()
