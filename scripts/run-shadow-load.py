#!/usr/bin/env python3
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import signal
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "scripts/ShadowLoad.java"
CONTRACT = ROOT / "scripts/shadow-load-contract.yml"
CENTRAL = "https://repo.maven.apache.org/maven2"
CENTRAL_BOOT = "3.5.16"


def central_classpath(work, version, env):
    (work / "global.xml").write_text("<settings/>", encoding="utf-8")
    (work / "central.xml").write_text(f"""<settings><mirrors><mirror>
      <id>public-central</id><url>{CENTRAL}</url><mirrorOf>*</mirrorOf>
    </mirror></mirrors></settings>""", encoding="utf-8")
    (work / "pom.xml").write_text(f"""<project>
      <modelVersion>4.0.0</modelVersion>
      <groupId>local.verification</groupId><artifactId>shadow-load</artifactId><version>1</version>
      <dependencyManagement><dependencies><dependency>
        <groupId>org.springframework.boot</groupId><artifactId>spring-boot-dependencies</artifactId>
        <version>{CENTRAL_BOOT}</version><type>pom</type><scope>import</scope>
      </dependency></dependencies></dependencyManagement>
      <dependencies>
        <dependency>
          <groupId>io.github.youdozi</groupId><artifactId>shadow-spring-boot-starter</artifactId><version>{version}</version>
        </dependency>
        <dependency>
          <groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
      </dependencies>
    </project>""", encoding="utf-8")
    maven_env = {key: value for key, value in env.items() if not key.startswith("MAVEN_")}
    maven_env["MAVEN_SKIP_RC"] = "true"
    subprocess.run(["mvn", "-B", "-ntp", "-C", "-gs", "global.xml", "-s", "central.xml",
                    f"-Dmaven.repo.local={work / 'repository'}", f"-Duser.home={work}",
                    "-Dmaven.user.conf=" + str(work),
                    "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies",
                    "-DincludeScope=runtime", "-DoutputDirectory=lib"],
                   cwd=work, env=maven_env, check=True, timeout=360)
    libraries = sorted((work / "lib").glob("*.jar"))
    artifacts = [jar for jar in libraries if jar.name.startswith(("shadow-core-", "shadow-spring-boot-starter-"))]
    expected = {f"{module}-{version}.jar" for module in ("shadow-core", "shadow-spring-boot-starter")}
    if {jar.name for jar in artifacts} != expected:
        raise RuntimeError("The isolated classpath did not contain exactly the requested release")
    return os.pathsep.join(map(str, [work / "classes", *libraries])), {
        "origin": "maven-central", "repository": CENTRAL, "shadow_version": version, "spring_boot": CENTRAL_BOOT,
        "sha256": {jar.name: hashlib.sha256(jar.read_bytes()).hexdigest() for jar in artifacts},
    }


def run(command, cwd, env, timeout=65):
    process = subprocess.Popen(command, cwd=cwd, env=env, start_new_session=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        return process.communicate(timeout=timeout) + (process.returncode,)
    except BaseException:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            process.communicate(timeout=5)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.communicate()
        raise


def rows(stdout):
    for line in stdout.splitlines():
        if not line.startswith("RESULT\t"):
            continue
        result = {}
        for field in line.split("\t")[1:]:
            key, value = field.split("=", 1)
            result[key] = int(value) if value.lstrip("-").isdigit() else value
        seconds = result["offer_ns"] / 1e9
        result["arrival_rps"] = result["started_in_window"] / seconds
        result["completion_rps"] = result["completed_in_window"] / seconds
        result["completion_rps_to_last_response"] = result["completed"] * 1e9 / result["response_span_ns"]
        result["compared"] = result.get("reports.COMPARED", 0)
        result["compared_fraction"] = result["compared"] / result["eligible"] if result["eligible"] else None
        result["sampled"] = result.get("meter.shadow.sampling.decisions.SELECTED", 0)
        result["fixed_skipped"] = result.get("meter.shadow.sampling.decisions.FIXED_SKIP", 0)
        result["adaptive_skipped"] = result.get("meter.shadow.sampling.decisions.ADAPTIVE_SKIP", 0)
        result["report_capacity_skipped"] = result.get("meter.shadow.sampling.decisions.REPORT_CAPACITY_SKIP", 0)
        result["sampled_original_errors"] = result.get("meter.shadow.sampling.baseline.failures", 0)
        sampled_successful = result["sampled"] - result["sampled_original_errors"]
        result["sampled_fraction"] = sampled_successful / result["eligible"] if result["eligible"] else None
        result["sampled_completion_fraction"] = result["compared"] / sampled_successful if sampled_successful else None
        result["saturated"] = result.get("meter.shadow.outcomes.SATURATED", 0)
        result["timed_out"] = result.get("meter.shadow.outcomes.TIMED_OUT", 0)
        result["transport_failed"] = result.get("meter.shadow.outcomes.REMOTE_TRANSPORT_FAILED", 0)
        result["circuit_blocked"] = result.get("meter.shadow.outcomes.REMOTE_CIRCUIT_OPEN", 0)
        result["http_attempts"] = result.get("meter.shadow.remote.http.attempts", 0)
        result["submitted"] = result.get("meter.shadow.candidates.submitted", 0)
        result["comparison_opportunities"] = result["eligible"] - result["fixed_skipped"]
        result["comparison_opportunities_lost"] = result["comparison_opportunities"] - result["compared"]
        result["original_errors"] = result["failed"]
        result["generator_unoffered"] = result["generator_dropped"] + result["generator_missed_window"]
        result["completed_after_window"] = result["completed"] - result["completed_in_window"]
        result["http_failure_reports"] = sum(result.get("meter.shadow.outcomes." + status, 0) for status in
                                             ("REMOTE_PROTOCOL_FAILED", "REMOTE_CONTRACT_MISMATCH", "REMOTE_TRANSPORT_FAILED"))
        result["collection_delivery_failures"] = result.get("meter.shadow.collection.failures", 0)
        for cause in ("submission_rejected", "collector_failed"):
            key = "meter.shadow.collection.failures.by_cause." + cause
            if key in result:
                result["report_" + cause] = result[key]
        result["collection_trace_failures"] = result.get("meter.shadow.outcomes.COLLECTION_FAILED", 0)
        result["outcomes"] = sum(value for key, value in result.items() if key.startswith("meter.shadow.outcomes."))
        result["unreported_outcomes"] = result["outcomes"] - result["reports"]
        # The separate, intentionally failing preflight runs before the meter boundary.
        result["missing_outcomes"] = sampled_successful - result["outcomes"]
        result["unclassified_eligible"] = result["eligible"] - (
            sampled_successful + result["fixed_skipped"] + result["adaptive_skipped"] + result["report_capacity_skipped"])
        result["arrivals_reconciled"] = result["scheduled"] == (result["started"] + result["generator_dropped"]
                                                                + result["generator_missed_window"])
        if "circuit_events" in result:
            events = (entry.split(":") for entry in result["circuit_events"].split(",") if entry)
            result["circuit_events"] = [
                {"edge": edge, "observed_offset_ns": int(offset), "count": int(count)}
                for edge, offset, count in events
            ]
        fields = ("offset_ns", "rate_ppm", "sampled", "adaptive_skipped", "compared", "saturated", "timed_out",
                  "circuit_blocked", "http_attempts", "submitted", "queue_depth", "active_workers")
        if "sampling_timeline" in result:
            result["sampling_timeline"] = [dict(zip(fields, map(int, point.split(":"))))
                                           for point in result["sampling_timeline"].split(",")]
            result["minimum_rate_ppm"] = min(point["rate_ppm"] for point in result["sampling_timeline"])
            result["full_rate_from_ns"] = next((point["offset_ns"] for i, point in enumerate(result["sampling_timeline"])
                                                if all(p["rate_ppm"] == 1_000_000
                                                       for p in result["sampling_timeline"][i:])), None)
            interior = [point for point in result["sampling_timeline"] if 0 < point["offset_ns"] < result["offer_ns"]]
            result["observed_queue_max"] = max((p["queue_depth"] for p in interior), default=0)
            result["observed_active_mean"] = sum(p["active_workers"] for p in interior) / len(interior) if interior else 0
        input_prefix = "target.inputs." if result["mode"] == "remote" else "candidate.inputs."
        candidate_counts = [result.get(input_prefix + key[len("inputs."):], 0)
                            for key in result if key.startswith("inputs.")]
        candidate_total = sum(candidate_counts)
        if candidate_total and result["eligible"]:
            offered_counts = [result[key] for key in result if key.startswith("inputs.")]
            result["candidate_input_distribution_distance"] = sum(
                abs(candidate / candidate_total - offered / result["eligible"])
                for candidate, offered in zip(candidate_counts, offered_counts)) / 2
        yield result


def validate_breaker(pair):
    off, on = pair
    for stages in pair:
        for name, row in stages.items():
            if (row["uncollected"] or row["missing_outcomes"] or row["duplicates_detected"]
                    or row["unreported_outcomes"] or row["collection_delivery_failures"]
                    or row["remote_unique_ids"] != row["eligible"]
                    or row["baseline_calls"] != row["started"] + row["expected_exceptions_verified"]
                    or row["report_reconcile_deadline_hit"]):
                raise RuntimeError(f"{name}: AS-IS executions, reports or outcomes failed to reconcile")
            if row["circuit_blocked"] != row.get("meter.shadow.remote.circuit.blocked", 0):
                raise RuntimeError(f"{name}: circuit blocks failed to reconcile")
            if name != "connection_refused" and not (
                    row["compared"] <= row["target.started"] <= row["http_attempts"] <= row["eligible"]
                    and row["target.started"] == row["target.finished"]):
                raise RuntimeError(f"{name}: comparisons, HTTP sends and target entries failed to reconcile")
            for edge in ("CLOSED.OPEN", "OPEN.HALF_OPEN", "HALF_OPEN.OPEN", "HALF_OPEN.CLOSED"):
                observed = sum(event["count"] for event in row.get("circuit_events", []) if event["edge"] == edge)
                if observed != row.get("meter.shadow.remote.circuit.transitions." + edge, 0):
                    raise RuntimeError(f"{name}: timeline did not capture {edge}")
    if not (off["stress"]["http_attempts"] > on["stress"]["http_attempts"] > 0
            and on["stress"]["circuit_blocked"] > 0
            and on["stress"].get("meter.shadow.remote.circuit.transitions.HALF_OPEN.OPEN", 0) > 0
            and on["recovery"].get("meter.shadow.remote.circuit.transitions.HALF_OPEN.CLOSED", 0) >= 1
            and on["recovery"]["first_comparison_ns"] >= 0
            and on["stable"]["circuit_state_after"] == 0
            and min(stages["stable"]["compared_fraction"] for stages in pair) >= 0.90
            and off["connection_refused"]["transport_failed"] == off["connection_refused"]["http_attempts"]
            and 0 < on["connection_refused"]["transport_failed"] == on["connection_refused"]["http_attempts"]
            < off["connection_refused"]["transport_failed"]
            and on["connection_refused"]["circuit_blocked"] > 0):
        raise RuntimeError("Did not observe suppression, re-opening, recovery and connection-refused suppression")


def validate_adaptive(results, repeats):
    problems = []
    for row in results:
        if (row["uncollected"] or row["missing_outcomes"] or row["duplicates_detected"]
                or row["unreported_outcomes"] or row["unclassified_eligible"] or row["collection_delivery_failures"]
                or row["collection_trace_failures"] or row["report_reconcile_deadline_hit"]
                or row["baseline_calls"] != row["started"] + row["expected_exceptions_verified"]
                or row.get("reports.STEP_BINDING_MISMATCH", 0) or row.get("reports.REQUIRED_STEPS_MISSING", 0)
                or any(row.get(scope + ".structure.MATCHED", 0) != row["compared"]
                       for scope in ("final", "discount", "points", "shipping"))
                or not row["compared"] <= row["submitted"] <= row["sampled"]
                or (row["mode"] == "local" and not row["compared"] <= row["candidate.started"]
                    == row["candidate.finished"] <= row["submitted"])
                or (row["mode"] == "remote" and (row["remote_unique_ids"] != row["sampled"]
                    or not row["compared"] <= row["target.started"] == row["target.finished"] <= row["http_attempts"]
                    or row["circuit_blocked"] != row.get("meter.shadow.remote.circuit.blocked", 0)))):
            problems.append(f'{row["mode"]} {row["profile"]} {row["repeat"]} {row["phase"]}: reconciliation failed')
    for mode in ("local", "remote"):
        for repeat in range(1, repeats + 1):
            phases = {(r["profile"], r["phase"]): r for r in results if r["mode"] == mode and r["repeat"] == repeat}
            fixed = phases["adaptive-off", "stress"]
            on = phases["adaptive-on", "stress"]
            recovery = phases["adaptive-on", "recovery"]
            stable = phases["adaptive-on", "stable"]
            if not (0 < fixed["compared"] and 0 < on["compared"] and on["saturated"] < fixed["saturated"]
                    and on["adaptive_skipped"] > 0 and on["minimum_rate_ppm"] < 1_000_000
                    and recovery["full_rate_from_ns"] is not None and stable["compared_fraction"] >= 0.95):
                problems.append(f"{mode} repeat {repeat}: pressure reduction, comparison or convergence not observed")
    breaker = {r["phase"]: r for r in results if r["profile"] == "adaptive-breaker"}
    stress, recovery = breaker["stress"], breaker["recovery"]
    if not (stress["adaptive_skipped"] > 0 and stress["circuit_blocked"] > 0 and stress["http_attempts"] > 0
            and stress.get("meter.shadow.remote.circuit.transitions.HALF_OPEN.OPEN", 0) > 0
            and recovery.get("meter.shadow.remote.circuit.transitions.HALF_OPEN.CLOSED", 0) > 0
            and recovery["compared"] > 0 and recovery["circuit_state_after"] == 0):
        problems.append("remote: adaptive sampling and circuit failure/recovery interaction not observed")
    return problems


def stress_comparison(results):
    comparison = {}
    for mode in ("local", "remote"):
        fixed, adaptive = ([r for r in results if r["mode"] == mode and r["phase"] == "stress" and r["profile"] == profile]
                           for profile in ("adaptive-off", "adaptive-on"))
        fixed_compared, adaptive_compared = (sum(r["compared"] for r in rows) for rows in (fixed, adaptive))
        fixed_saturated, adaptive_saturated = (sum(r["saturated"] for r in rows) for rows in (fixed, adaptive))
        comparison[mode] = {
            "fixed_compared": fixed_compared, "adaptive_compared": adaptive_compared,
            "completion_retention": adaptive_compared / fixed_compared if fixed_compared else None,
            "fixed_saturated": fixed_saturated, "adaptive_saturated": adaptive_saturated,
            "saturation_reduction": 1 - adaptive_saturated / fixed_saturated if fixed_saturated else None,
        }
    return comparison


DELIVERY_CASES = {
    "pause": ("remote",),
    "burst": ("remote",),
    "normal": ("local", "remote"),
    "sustained": ("local", "remote"),
}


def delivery_problems(row):
    problems = []
    if (not row["arrivals_reconciled"] or row["generator_dropped"] or row["generator_missed_window"]
            or row["wrong"] or row["failed"]
            or row["baseline_calls"] != row["started"] + row["expected_exceptions_verified"]):
        problems.append("AS-IS or arrivals")
    if row["missing_outcomes"] or row["unclassified_eligible"] or row["report_reconcile_deadline_hit"]:
        problems.append("decision or terminal reconciliation")
    failures = row["report_submission_rejected"] + row["report_collector_failed"]
    if row["unreported_outcomes"] != failures or row["collection_delivery_failures"] != failures:
        problems.append("delivery failure reconciliation")
    if row["duplicates_detected"] or (row["mode"] == "remote" and row["remote_unique_ids"] != row["reports"]):
        problems.append("report identity")
    if row["build"] == "improved":
        if failures or row["uncollected"] or row["meter.shadow.collection.delivered"] != row["reports"]:
            problems.append("actual delivery")
        for key, value in row.items():
            status = key.removeprefix("meter.shadow.outcomes.")
            if status != key and row.get("reports." + status, 0) != value:
                problems.append("terminal status reconciliation")
                break
        if row["observed_report_outstanding_max"] > 81:
            problems.append("reservation bound")
        if row["phase"] != "sustained" and row["report_capacity_skipped"]:
            problems.append("unexpected comparison admission loss")
        if row["phase"] == "sustained" and not row["report_capacity_skipped"]:
            problems.append("capacity limit was not exercised")
    if row["phase"] in ("normal", "compared_pause", "sustained", "recovery") and row["compared"] < 50:
        problems.append("insufficient actual comparisons")
    if row["case"] in ("normal", "sustained") and row["phase"] != "warmup" and not (
            row.get("final.value.MATCH", 0) and row.get("final.value.MISMATCH", 0)):
        problems.append("missing collected value matches or mismatches")
    if row["phase"] in ("burst", "compared_pause", "stress") and row["collector_delayed_calls"] != 1:
        problems.append("one-shot collector delay was not exercised")
    if row["phase"] == "burst" and (row["sampled"] != 33 or row["circuit_blocked"] != 33):
        problems.append("33-request circuit burst")
    if row["phase"] == "stress" and (row["circuit_blocked"] < 3000 or row["timed_out"] < 3):
        problems.append("circuit did not open and probe under stress")
    if row["phase"] == "recovery" and row["case"] == "pause" and (
            row.get("meter.shadow.remote.circuit.transitions.HALF_OPEN.CLOSED", 0) < 1
            or row["compared"] != row["started"]):
        problems.append("circuit did not close after a successful probe")
    if row["phase"] == "sustained" and row["collector_delayed_calls"] < 100:
        problems.append("sustained collector delay was not exercised")
    return problems


def run_delivery(args, env, java_version):
    roots = {"improved": ROOT}
    if args.delivery_baseline:
        roots["baseline"] = args.delivery_baseline.resolve()
    plans = []
    for case in args.delivery_case or DELIVERY_CASES:
        for repeat in range(1, (args.repeats if case in ("pause", "burst") else 1) + 1):
            order = list(reversed(roots)) if repeat % 2 else list(roots)
            plans.extend((case, mode, repeat, build) for mode in DELIVERY_CASES[case] for build in order)
    settings = {
        "java": java_version, "os": platform.platform(), "workers": 2, "candidate_queue": 4,
        "baseline_report_queue": 16, "report_workers": 1, "improved_report_reservations": 81,
        "timeout_ms": 120, "slow_candidate_ms": 160, "breaker_failure_threshold": 3,
        "breaker_open_ms": 600, "collector_pause_ms": 100, "sustained_collector_delay_ms": 12,
        "otel_enabled": False, "adaptive_enabled": True,
    }
    results = []
    errors = []
    with tempfile.TemporaryDirectory(prefix="shadow-delivery-classes-") as staging:
        classpaths = {}
        for label, root in roots.items():
            jars = list((root / "order-sample/target").glob("order-sample-*.jar"))
            if len(jars) != 1:
                raise RuntimeError(f"Build {label} first with mvn clean verify")
            temp = Path(staging) / label
            temp.mkdir()
            with zipfile.ZipFile(jars[0]) as jar:
                for member in jar.namelist():
                    if member.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                        jar.extract(member, temp)
            classpath = os.pathsep.join(str(temp / entry) for entry in ("classes", "BOOT-INF/classes", "BOOT-INF/lib/*"))
            subprocess.run(["javac", "-cp", classpath, "-d", str(temp / "classes"), str(SOURCE)],
                           cwd=temp, env=env, check=True, timeout=30)
            classpaths[label] = classpath
        for case, mode, repeat, build in plans:
            print(f"Running {build} {mode} {case} repeat {repeat}", flush=True)
            command = ["java", "-Xms64m", "-Xmx256m", "-cp", classpaths[build], "local.shadow.boot.ShadowLoad",
                       mode, f"delivery-{case}", str(CONTRACT)]
            stdout, stderr, status = run(command, staging, env)
            stage = list(rows(stdout))
            expected = {"pause": 5, "burst": 2, "normal": 4, "sustained": 3}[case]
            if status or len(stage) != expected:
                print(stderr)
                errors.append(f"{build}/{mode}/{case}/{repeat}: exit={status}, phases={len(stage)}/{expected}")
            for row in stage:
                for key in ("source_pid", "target_pid", "target_port"):
                    row.pop(key, None)
                row.update(build=build, case=case, repeat=repeat)
                row["strict_delivery_pass"] = not (row["missing_outcomes"] or row["uncollected"]
                                                   or row["collection_delivery_failures"] or row["duplicates_detected"])
                problems = delivery_problems(row)
                row["validation_problems"] = problems
                errors.extend(f"{build}/{mode}/{case}/{repeat}/{row['phase']}: {problem}" for problem in problems)
                results.append(row)
            args.out.write_text(json.dumps({"settings": settings, "phases": results, "validation_problems": errors},
                                           indent=2) + "\n", encoding="utf-8")
    if errors:
        raise RuntimeError("; ".join(errors))
    print(f"Wrote {len(results)} phases to {args.out}", flush=True)


def main():
    parser = argparse.ArgumentParser(description="Run the bounded loopback-only synthetic Shadow load test.")
    parser.add_argument("--out", type=Path, required=True, help="JSON result file")
    parser.add_argument("--quick", action="store_true", help="Short run covering all modes and stress/recovery")
    parser.add_argument("--central", metavar="VERSION", help="Use only public Maven Central artifacts in a fresh cache")
    parser.add_argument("--jar", type=Path, help="Use a specific built order-sample jar with this generator")
    parser.add_argument("--soak-seconds", type=int, help="One 30–300 second steady phase per mode plus stress and recovery")
    parser.add_argument("--breaker", action="store_true", help="Compare breaker OFF and ON with continuous phases")
    parser.add_argument("--adaptive", action="store_true", help="Compare fixed and adaptive sampling with continuous phases")
    parser.add_argument("--delivery", action="store_true", help="Exercise paused and sustained ReportCollector delivery")
    parser.add_argument("--delivery-baseline", type=Path, help="Built root of the previous source ZIP for --delivery")
    parser.add_argument("--delivery-case", action="append", choices=DELIVERY_CASES, help="Select a delivery case")
    parser.add_argument("--repeats", type=int, default=2, help="Number of OFF/ON pairs for --breaker or --adaptive (1–5)")
    args = parser.parse_args()
    if args.breaker and (args.quick or not 1 <= args.repeats <= 5):
        parser.error("--breaker requires 1–5 repeats and cannot be combined with --quick")
    if args.adaptive and (args.breaker or args.quick or not 1 <= args.repeats <= 5):
        parser.error("--adaptive requires 1–5 repeats and cannot be combined with --quick or --breaker")
    if not args.delivery and (args.delivery_baseline or args.delivery_case):
        parser.error("--delivery-baseline and --delivery-case require --delivery")
    if args.central and (not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.central) or args.delivery):
        parser.error("--central requires a public X.Y.Z release and does not support --delivery")
    if args.jar and (args.central or args.delivery):
        parser.error("--jar is for normal, adaptive or breaker load against a built artifact")
    if args.soak_seconds is not None and (not 30 <= args.soak_seconds <= 300
            or any((args.quick, args.breaker, args.adaptive, args.delivery))):
        parser.error("--soak-seconds requires 30–300 seconds and the normal load profile")
    jars = [args.jar] if args.jar else list((ROOT / "order-sample/target").glob("order-sample-*.jar"))
    if not args.central and (len(jars) != 1 or not jars[0].is_file()):
        parser.error("Build the project first with mvn clean verify")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    results = []
    env = os.environ.copy()
    for name in list(env):
        if name.startswith(("SPRING_", "SHADOW_", "LOADER_")) or name in (
                "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"):
            del env[name]
    java_version = subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).strip()
    if args.delivery:
        if args.quick or args.breaker or args.adaptive or not 1 <= args.repeats <= 5:
            parser.error("--delivery requires 1–5 repeats and cannot be combined with --quick, --breaker or --adaptive")
        run_delivery(args, env, java_version)
        return
    settings = {
        "quick": args.quick,
        "soak_seconds_per_mode": args.soak_seconds,
        "java": java_version,
        "os": platform.platform(),
        "generator_sha256": hashlib.sha256(SOURCE.read_bytes()).hexdigest(),
        "sample_rate": 1.0,
        "absolute_tolerance_ns": 1_000_000,
        "relative_tolerance": 0.20,
        "normal": {"workers": 8, "queue": 128, "timeout_ms": 250},
        "stress": {"workers": 2, "queue": 4, "timeout_ms": 80, "candidate_delay_ms": 160},
    }
    if args.breaker:
        settings["circuit_breaker"] = {
            "repeats": args.repeats, "failure_threshold": 3, "open_ms": 600, "shadow_enabled": True,
            "workers": 2, "queue": 4, "timeout_ms": 80, "candidate_delay_ms": 160,
            "offer_rps": {"warmup": 25, "normal": 300, "stress": 500, "recovery": 25,
                          "stable": 25, "connection_refused": 25},
        }
    if args.adaptive:
        settings["adaptive_sampling"] = {
            "repeats": args.repeats, "workers": 2, "queue": 4, "timeout_ms": 120, "candidate_delay_ms": 12,
            "queue_reserve": 1, "rate_observation_decisions": 64,
            "breaker_fault_candidate_delay_ms": 160, "breaker_failure_threshold": 3, "breaker_open_ms": 600,
            "offer_rps": {"warmup": 25, "normal": 25, "stress": 500, "recovery": 25, "stable": 25},
            "offer_seconds": {"warmup": 4, "normal": 4, "stress": 8, "recovery": 12, "stable": 4},
        }
    with tempfile.TemporaryDirectory(prefix="shadow-load-classes-") as temporary:
        temp = Path(temporary)
        if args.central:
            classpath, settings["artifacts"] = central_classpath(temp, args.central, env)
        else:
            with zipfile.ZipFile(jars[0]) as jar:
                for member in jar.namelist():
                    if member.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                        jar.extract(member, temp)
            classpath = os.pathsep.join(str(temp / entry) for entry in ("classes", "BOOT-INF/classes", "BOOT-INF/lib/*"))
            settings["artifacts"] = {"origin": "supplied-jar" if args.jar else "local-reactor", "sample_jar": jars[0].name,
                                     "sha256": hashlib.sha256(jars[0].read_bytes()).hexdigest()}
        subprocess.run(["javac", "-cp", classpath, "-d", str(temp / "classes"), str(SOURCE)],
                       cwd=temp, env=env, check=True, timeout=120)
        plans = ([(repeat, profile, ("remote",)) for repeat in range(1, args.repeats + 1)
                  for profile in ("breaker-off", "breaker-on")] if args.breaker
                 else [(1, profile, ("off", "local", "remote")) for profile in ("normal", "stress")])
        if args.adaptive:
            plans = [(repeat, profile, (mode,)) for mode in ("local", "remote")
                     for repeat in range(1, args.repeats + 1)
                     for profile in (("adaptive-off", "adaptive-on") if repeat % 2
                                     else ("adaptive-on", "adaptive-off"))]
            plans.append((1, "adaptive-breaker", ("remote",)))
        pair = []
        for repeat, profile, modes in plans:
            for mode in modes:
                command = ["java", "-Xms64m", "-Xmx256m", "-cp", classpath, "local.shadow.boot.ShadowLoad",
                           mode, profile, str(CONTRACT)]
                if args.quick:
                    command.append("quick")
                elif args.soak_seconds is not None and profile == "normal":
                    command.append(str(args.soak_seconds))
                print(f"Running {mode} {profile}", flush=True)
                timeout = (args.soak_seconds or 0) + (180 if args.central else 65)
                stdout, stderr, status = run(command, temp, env, timeout=timeout)
                if stderr:
                    print(stderr, end="")
                stage = list(rows(stdout))
                if args.breaker:
                    for row in stage:
                        row["repeat"] = repeat
                        row["breaker_enabled"] = profile == "breaker-on"
                if args.adaptive:
                    for row in stage:
                        row.update(repeat=repeat, profile=profile, adaptive_enabled=profile != "adaptive-off",
                                   breaker_enabled=profile == "adaptive-breaker")
                results.extend(stage)
                args.out.write_text(json.dumps({"status": "incomplete", "settings": settings, "phases": results},
                                              indent=2) + "\n", encoding="utf-8")
                expected = 5 if args.adaptive else 6 if args.breaker else (
                    2 if args.quick or args.soak_seconds is not None else 6) if profile == "normal" else 4
                if status or len(stage) != expected:
                    print(stdout)
                    raise RuntimeError(f"{mode} {profile}: exit={status}, recorded phases={len(stage)}/{expected}")
                if any(not row["arrivals_reconciled"] or row["failed"] or row["wrong"] for row in stage):
                    raise RuntimeError(f"{mode} {profile}: inspect arrival or AS-IS failures in {args.out}")
                if args.breaker:
                    pair.append({row["phase"]: row for row in stage})
                    if len(pair) == 2:
                        validate_breaker(pair)
                        pair.clear()
    problems = validate_adaptive(results, args.repeats) if args.adaptive else []
    output = {"status": "failed" if problems else "passed", "settings": settings, "phases": results}
    if args.adaptive:
        output.update(validation_problems=problems, stress_comparison=stress_comparison(results))
    args.out.write_text(json.dumps(output, indent=2) + "\n", encoding="utf-8")
    if problems:
        raise RuntimeError("; ".join(problems))
    print(f"Wrote {len(results)} phases to {args.out}", flush=True)


if __name__ == "__main__":
    main()
