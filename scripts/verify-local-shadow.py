#!/usr/bin/env python3
import os
from pathlib import Path
import re
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parent.parent
CONTRACT = ROOT / "config/synthetic-local-order-shadow.yml"
CALLS = {
    "NORMAL": ("EXPECTED", "EXPECTED"),
    "WRONG_SOURCE": ("WRONG_BEAN", "EXPECTED"),
    "WRONG_TARGET": ("EXPECTED", "WRONG_BEAN"),
    "WRONG_BOTH": ("WRONG_BEAN", "WRONG_BEAN"),
    "MISSING_SOURCE": ("OMITTED", "EXPECTED"),
    "MISSING_TARGET": ("EXPECTED", "OMITTED"),
    "MISSING_BOTH": ("OMITTED", "OMITTED"),
}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(*args, diagnostic=None):
    jars = list((ROOT / "order-sample/target").glob("order-sample-*.jar"))
    require(len(jars) == 1, "Build order-sample with mvn clean verify first")
    command = [os.environ.get("JAVA", "java"), "-jar", str(jars[0]), *args]
    result = subprocess.run(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=25)
    if diagnostic is None:
        require(result.returncode == 0, result.stdout)
    else:
        require(result.returncode != 0 and diagnostic in result.stdout, result.stdout)
    return result.stdout.splitlines()


def meter(lines, name, count, **tags):
    labels = ", ".join(f"tag({key}={value})" for key, value in sorted(tags.items()))
    expected = f"METER {name}[{labels}] count={count}"
    require(lines.count(expected) == 1, f"Missing or repeated: {expected}")


def verify_contract(path, bean_binding):
    lines = run(f"--shadow.contract-location=file:{path}")
    for case, calls in CALLS.items():
        expected_calls = [f"CALL {case} {role} {call} discount=1000 payable=8500"
                          for role, call in zip(("SOURCE", "TARGET"), calls)]
        actual_calls = [line for line in lines if line.startswith(f"CALL {case} ")]
        require(actual_calls == expected_calls, f"{case}: unexpected calls {actual_calls}")
        side = case.split("_", 1)[1] if case != "NORMAL" else None
        gaps = [line for line in lines if line.startswith(f"GAP {case} ")]
        bindings = [line for line in lines if line.startswith(f"BINDING {case} ")]
        gap = binding = []
        if case.startswith("MISSING"):
            discount = {"SOURCE": "discount=EXTRA, ", "TARGET": "discount=MISSING, ", "BOTH": ""}[side]
            expected = f"status=REQUIRED_STEPS_MISSING final=MATCH steps=[{discount}points=MATCHED] value=2/1 time=2/1"
            gap = [f"GAP {case} discount {side}"]
        elif case.startswith("WRONG") and bean_binding:
            expected = "status=STEP_BINDING_MISMATCH final=none steps=[] value=0/1 time=0/1"
            source = "BEAN_INSTANCE" if side in ("SOURCE", "BOTH") else ""
            target = "BEAN_INSTANCE" if side in ("TARGET", "BOTH") else ""
            binding = [f"BINDING {case} discount {side} source=[{source}] target=[{target}]"]
        else:
            expected = "status=COMPARED final=MATCH steps=[discount=MATCHED, points=MATCHED] value=3/0 time=3/0"
        require(lines.count(f"RESULT {case} {expected}") == 1, f"{case}: expected {expected}; got {lines}")
        require(gaps == gap and bindings == binding, f"{case}: unexpected diagnostics {gaps} {bindings}")
        print(f"{case}: discount=1000 payable=8500 on both sides, {expected}")
        for diagnostic in gap + binding:
            print(diagnostic)

    normal_count = 1 if bean_binding else 4
    for scope in ("final", "step.discount", "step.points"):
        count = normal_count if scope == "step.discount" else normal_count + 3
        meter(lines, "shadow.checks", count, scope=scope, axis="value", verdict="MATCH")
        for side in ("as-is", "to-be"):
            meter(lines, "shadow.execution", count, scope=scope, side=side)
    for side in ("SOURCE", "TARGET", "BOTH"):
        meter(lines, "shadow.required.missing", 1, scope="step.discount", side=side)
        if bean_binding:
            meter(lines, "shadow.binding.mismatch", 1, scope="step.discount", side=side)
    for axis in ("value", "time"):
        meter(lines, "shadow.checks", 6 if bean_binding else 3, scope="step.discount", axis=axis, verdict="EXCLUDED")
    if bean_binding:
        for side in ("SOURCE", "TARGET"):
            meter(lines, "shadow.binding.mismatch.reason", 2, scope="step.discount", side=side, reason="BEAN_INSTANCE")
    meter(lines, "shadow.outcomes", normal_count, status="COMPARED")
    meter(lines, "shadow.outcomes", 3 if bean_binding else 0, status="STEP_BINDING_MISMATCH")
    meter(lines, "shadow.outcomes", 3, status="REQUIRED_STEPS_MISSING")
    meter(lines, "shadow.collection.failures", 0)
    require(not any(line.startswith("METER ") and "step.shipping" in line for line in lines),
            "Omitted optional shipping must not be counted")
    print("Micrometer counts, exclusions and optional shipping confirmed")


def main():
    print("Local order with bean bindings")
    verify_contract(CONTRACT, bean_binding=True)
    with tempfile.TemporaryDirectory(prefix="shadow-local-contract-") as directory:
        variant = Path(directory) / "order.yml"
        original = CONTRACT.read_text(encoding="utf-8")
        variant.write_text(re.sub(r", beanName: [^,]+", "", original), encoding="utf-8")
        print("Local order with method-only bindings")
        verify_contract(variant, bean_binding=False)
        for role, expected in (("SOURCE", "orderSteps"), ("TARGET", "targetOrderSteps")):
            variant.write_text(original.replace(f"beanName: {expected},", "beanName: absentBean,"),
                               encoding="utf-8")
            run(f"--shadow.contract-location=file:{variant}", diagnostic=f"Spring bean does not exist for {role}/discount")
        print("Both roles rejected missing beans at startup")

    legacy = run()
    require(any("compared=440 queueSamples=440 collectionFailures=0" in line for line in legacy),
            "Contract-free LOCAL sample did not complete all comparisons")
    print("Contract-free LOCAL: 440 comparisons, no collection failures")
    disabled = run("--shadow.enabled=false", "--shadow.contract-location=invalid")
    require("OrderSteps Spring proxy=none" in disabled
            and "shadow disabled, AS-IS payable explicit=8500 annotated=8500" in disabled,
            "Disabled LOCAL sample did not preserve AS-IS without a proxy")
    print("Disabled LOCAL: no proxy, both AS-IS paths returned 8500")
    print("All LOCAL JVMs exited")


if __name__ == "__main__":
    main()
