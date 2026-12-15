#!/usr/bin/env python3
import argparse
from contextlib import contextmanager
from importlib.util import module_from_spec, spec_from_file_location
import os
from pathlib import Path
import secrets
import socket
import sys
import tempfile

SPEC = spec_from_file_location("verify_remote", Path(__file__).with_name("verify-remote.py"))
remote = module_from_spec(SPEC)
sys.dont_write_bytecode = True
SPEC.loader.exec_module(remote)

MANIFEST = remote.ROOT / "config/synthetic-order-bound-shadow.yml"
LEGACY = remote.ROOT / "config/synthetic-order-shadow.yml"
WRONG = {"SOURCE_WRONG_STEP": "SOURCE", "TARGET_WRONG_STEP": "TARGET", "BOTH_WRONG_STEP": "BOTH"}
BOUNDARY_EXPECTATIONS = {
    4_999: {"discount": 750, "points": 500, "shipping": 2500, "final": 6249},
    5_000: {"discount": 1000, "points": 500, "shipping": 2500, "final": 6000},
    9_999: {"discount": 1000, "points": 500, "shipping": 2500, "final": 10999},
    10_000: {"discount": 1000, "points": 500, "shipping": 0, "final": 8500},
}


@contextmanager
def apps(source_port, target_port, manifest, target_manifest=None):
    env = dict(os.environ, SHADOW_TARGET_TOKEN=secrets.token_hex(32))
    source = target = None
    with tempfile.TemporaryDirectory(prefix="shadow-binding-apps-") as workspace:
        source_log, target_log = (Path(workspace) / name for name in ("source.log", "target.log"))
        contract = f"--shadow.contract-location=file:{manifest}"
        try:
            target = remote.start("target", env, target_log, f"--shadow.target.port={target_port}",
                                  f"--shadow.contract-location=file:{target_manifest or manifest}")
            remote.wait_ready(target, target_port, "/_shadow/v1/compare", 405)
            source = remote.start("source", env, source_log, f"--server.port={source_port}", contract,
                                  f"--shadow.target.url=http://127.0.0.1:{target_port}/_shadow/v1/compare")
            remote.wait_ready(source, source_port, "/demo/ready", 200)
            yield source_log, target_log
        except Exception:
            for log in (source_log, target_log):
                if log.exists():
                    for line in log.read_text().splitlines()[-15:]:
                        print(line.replace(env["SHADOW_TARGET_TOKEN"], "[redacted]"))
            raise
        finally:
            remote.stop(source)
            remote.stop(target)
            remote.require(all(process is None or process.poll() is not None for process in (source, target)),
                           "JVM cleanup failed")


def observe(port, scenario, price, payable, status):
    remote.require(remote.order(port, scenario, price) == {"payable": payable}, f"{scenario}: AS-IS changed")
    sample = remote.get(port, "/demo/report")
    report = sample["report"]
    remote.require(report["operation"] == "synthetic-order" and report["status"] == status,
                   f"{scenario}: expected {status}, got {report['status']}")
    return sample


def step_errors(sample, expected):
    """Check both implementations against independently declared values."""
    observed = sample["prices"]
    return {
        (scope, side): (value, observed.get(scope, {}).get(side))
        for scope, value in expected.items()
        for side in ("asIs", "toBe")
        if observed.get(scope, {}).get(side) != value
    }


def verify_twin_bug(port, scenario, payable, bad_discount):
    price = 4_999
    sample = observe(port, scenario, price, payable, "COMPARED")
    report = sample["report"]
    remote.require(not report["stepBindingMismatches"] and not report["requiredStepGaps"]
                   and report["finalCheck"]["value"] == "MATCH"
                   and all(check["value"] in {"MATCH", "DISABLED"} for check in report["steps"]),
                   f"{scenario}: the deliberately identical bugs should agree with each other")
    errors = step_errors(sample, BOUNDARY_EXPECTATIONS[price])
    expected = {(scope, side): (want, wrong)
                for scope, want, wrong in (("discount", 750, bad_discount), ("final", 6249, payable))
                for side in ("asIs", "toBe")}
    remote.require(errors == expected, f"{scenario}: wrong expectation failures: {errors}")
    print(f"{scenario} 4999: both match each other, independent checks reject discount and final on both sides")


def verify(source_port, target_port):
    for port in (source_port, target_port):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))

    with apps(source_port, target_port, MANIFEST):
        for price, expected in BOUNDARY_EXPECTATIONS.items():
            sample = observe(source_port, "SAME", price, expected["final"], "COMPARED")
            remote.require(not sample["report"]["stepBindingMismatches"] and not step_errors(sample, expected),
                           f"{price}: independent step expectations failed")
        print("Different allowed implementations: exact boundary values passed on both sides")
        for scenario, side in WRONG.items():
            sample = observe(source_port, scenario, 10_000, 8500, "STEP_BINDING_MISMATCH")
            report = sample["report"]
            remote.require(report["stepBindingMismatches"] == [{
                               "stepId": "discount", "side": side, "mode": "BOTH",
                               "sourceReasons": [] if side == "TARGET" else ["METHOD"],
                               "targetReasons": [] if side == "SOURCE" else ["METHOD"],
                           }]
                           and not report["requiredStepGaps"] and report["finalCheck"] is None
                           and not report["steps"] and not sample["prices"],
                           f"{scenario}: binding mismatch leaked observations or reported the wrong side")
            print(f"{scenario}: AS-IS=8500, discount mismatch={side}, value/time comparisons excluded")
        verify_twin_bug(source_port, "RULE_BUG", 5999, 1000)

        meters = remote.get(source_port, "/demo/meters")
        for side in WRONG.values():
            remote.require(remote.meter(meters, "shadow.binding.mismatch", "COUNT",
                                       scope="step.discount", side=side) == 1, f"{side}: unexpected mismatch count")
        for axis in ("value", "time"):
            remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope="step.discount",
                                       axis=axis, verdict="EXCLUDED") == 3, f"{axis}: unexpected exclusion count")
        for scope in ("final", "step.discount", "step.points", "step.shipping"):
            remote.require(remote.meter(meters, "shadow.checks", "COUNT", scope=scope,
                                       axis="value", verdict="MATCH") == 5, f"{scope}: unexpected match count")
        for status, count in (("COMPARED", 5), ("STEP_BINDING_MISMATCH", 3)):
            remote.require(remote.meter(meters, "shadow.outcomes", "COUNT", status=status) == count,
                           f"{status}: unexpected outcome count")

    with apps(source_port, target_port, LEGACY):
        seen = set()
        for scenario in WRONG:
            remote.scenario_report(source_port, scenario, seen, expected=remote.EXPECTED["SAME"])
        print("Same three wrong invocations with legacy contract: discount=1000 and final=8500 on both sides")

    with tempfile.TemporaryDirectory(prefix="shadow-wrong-registration-") as workspace:
        wrong_manifest = Path(workspace) / "wrong-registration.yml"
        wrong_manifest.write_text(
            MANIFEST.read_text()
            .replace("method: discount\n      parameters: [int, 'local.shadow.remote.source.SourceSample$Scenario']",
                     "method: loyaltyCredit\n      parameters: [int]")
            .replace("method: promotionAmount, parameters: [long, int]",
                     "method: rewardDeduction, parameters: [int]"))
        with apps(source_port, target_port, wrong_manifest):
            verify_twin_bug(source_port, "BOTH_WRONG_STEP", 6499, 500)
    print("All JVMs stopped")


def main():
    parser = argparse.ArgumentParser(description="Verify method bindings and independent order expectations")
    parser.add_argument("--source-port", type=int, default=18761)
    parser.add_argument("--target-port", type=int, default=18762)
    args = parser.parse_args()
    if args.source_port == args.target_port or not all(1 <= port <= 65535 for port in (args.source_port, args.target_port)):
        parser.error("Use distinct ports in the range 1–65535")
    verify(args.source_port, args.target_port)


if __name__ == "__main__":
    main()
