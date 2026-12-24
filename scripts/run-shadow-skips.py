#!/usr/bin/env python3
"""Measure how many LOCAL comparisons finish under bursts and overload, for published versions and this checkout.

A condition such as 250/2/q=116@700x3/y=400@700x1 is a 250 ms deadline, 2 workers, and two operations: q takes
116 ms and arrives three at once every 700 ms, y takes 400 ms and arrives alone. 300*60,10*40 takes 300 ms for 60%
of the calls and 10 ms for the rest, 50~150 varies evenly, and +20 after the burst shifts the start by 20 ms.
Candidates only sleep, and the queue holds 32.

measure-skipped-candidates.md has the commands behind the release-note tables.
"""

import argparse
import collections
import heapq
import importlib.util
import json
import os
from pathlib import Path
import random
import statistics
import subprocess
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("verify_release_baseline",
                                              Path(__file__).with_name("verify-release-baseline.py"))
BASELINE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BASELINE)
RELEASES = {BASELINE.RELEASE: BASELINE.MODULES, **BASELINE.LATER_RELEASES}
GROUPS = {
    "release": ["250/2/q=115@500x4", "250/2/q=115@1000x4", "250/4/q=115@500x8", "250/2/q=116@700x3",
                     "250/2/q=116@700x3/y=400@700x1", "250/2/q=116@700x3/y=10@700x1",
                     "250/2/q=120@500x4", "250/2/q=120@1000x4", "250/4/q=120@500x8", "250/2/q=120@700x3",
                     "250/2/q=120@700x3/y=400@700x1", "250/2/q=120@700x3/y=10@700x1",
                     "100/4/q=47@139x9", "250/4/q=120@309x10", "250/2/q=230@100x1", "250/2/q=100@45x1",
                     "100/2/q=25@8.3333x1", "100/2/q=40@8.3333x1", "250/2/q=50~150@40x1", "100/2/q=20~40@10x1",
                     "100/8/q=70*56,45*44@24x4"],
}


def longest(times):
    return max(float(choice.split("*")[0]) for choice in times.replace("~", ",").split(","))


def fits(condition):
    """Whether workers that run every candidate in order finish all that can meet the deadline at all.

    Each run counts with its longest time plus 2% and 1.5 ms.
    """
    deadline, workers, *streams = condition.split("/")
    deadline, workers = float(deadline), int(workers)
    jobs = []
    for index, stream in enumerate(streams):
        times, rest = stream.split("=")[1].split("@")
        period, burst = rest.split("x")
        burst, _, offset = burst.partition("+")
        at = float(offset or 0)
        while at < max(40 * deadline, 12 * float(period)):
            jobs += [(at, index, item, longest(times)) for item in range(int(burst))]
            at += float(period)
    free = [0.0] * workers
    waiting = []
    able = False
    for at, _, _, run in sorted(jobs):
        impossible = run >= deadline * .995
        start = max(at, free[0])
        if start - at >= deadline:
            if not impossible:
                return False
            continue
        end = start + run * 1.02 + 1.5
        if not impossible:
            able = True
            if end > at + deadline:
                return False
        heapq.heapreplace(free, min(end, at + deadline + 1.5))
        waiting = [until for until in waiting if until > at] + [start] * (start > at)
        if len(waiting) > 30:
            return False
    return able


def grid():
    """Bursts that just fill the workers, and one candidate less, over deadlines, workers and run times."""
    conditions = []
    for deadline in (100, 250, 1000):
        for workers in (1, 2, 4, 8):
            for percent in (20, 32, 40, 47, 49, 60, 75, 88, 92, 96):
                run = deadline * percent / 100
                rounds = max(1, int((deadline - 2) // (run * 1.02 + 1.5)))
                conditions += [f"{deadline}/{workers}/q={run:g}@{deadline * 2}x{burst}"
                               for burst in sorted({workers * rounds, max(1, workers * rounds - 1)}) if burst <= 30]
    return conditions


def mixed():
    """Full bursts next to operations that never finish, are short, or are both."""
    conditions = []
    for deadline in (100, 250):
        for workers in (2, 4):
            for percent in (32, 48):
                run = deadline * percent / 100
                rounds = int((deadline - 2) // (run * 1.02 + 1.5))
                never, short, period = f"{deadline * 1.6:g}", f"{deadline * .04:g}", deadline * 3
                conditions += [f"{deadline}/{workers}/q={run:g}@{period}x{workers * rounds - 1}/y={other}"
                               for other in (f"{never}@{period}x1", f"{short}@{period}x1",
                                             f"{short}@{deadline * .2:g}x1", f"{never}*50,{short}*50@{period}x1")]
                conditions += [f"{deadline}/{workers}/q={times}@{deadline * 2}x{workers * rounds}"
                               for times in (f"{run:g}*70,{run / 4:g}*30", f"{run / 2:g}~{run:g}")]
    return conditions


def random_conditions(count, seed):
    """Half of them fit."""
    source = random.Random(seed)
    conditions = []
    while len(conditions) < count:
        deadline = source.choice([100, 100, 250, 250, 500])
        streams, rate = [], 0
        workers = source.choice([1, 2, 2, 3, 4, 8])
        for name in "qyz"[:source.choice([1, 1, 2, 3])]:
            never = source.random() < .2
            run = deadline * (source.uniform(1.05, 2) if never else source.uniform(.05, .98))
            burst = source.randint(1, 2) if never else source.randint(1, source.choice([4, 12]))
            period = round(deadline * source.uniform(.2, 1) * source.uniform(.5, 5))
            kind, times = source.random(), f"{run:.0f}"
            if kind < .2:
                percent = source.randint(5, 95)
                times = f"{run:.0f}*{percent},{max(1, run * source.random()):.0f}*{100 - percent}"
            elif kind < .4:
                times = f"{run * source.uniform(.3, .95):.0f}~{run:.0f}"
            offset = f"+{source.randint(0, period)}" if source.random() < .5 else ""
            streams.append(f"{name}={times}@{period}x{burst}{offset}")
            rate += burst / period
        condition = f"{deadline}/{workers}/" + "/".join(streams)
        if rate <= .12 and fits(condition) == (len(conditions) % 2 == 0):
            conditions.append(condition)
    return conditions


def table(rows, versions):
    """Mean share of valid comparisons with the lowest and highest run."""
    shares = collections.defaultdict(list)
    for row in rows:
        for operation, counts in row["operations"].items():
            key = row["condition"], operation, row["sampler"], row["build"]
            shares[key].append(100 * counts["valid"] / counts["calls"])
    lines = ["| Condition | Fits | Operation | Sampling | " + " | ".join(versions) + " |",
             "| --- " * (4 + len(versions)) + "|"]
    for condition, operation, sampler in dict.fromkeys(key[:3] for key in shares):
        cells = [shares[condition, operation, sampler, version] for version in versions]
        lines.append(f"| {condition} | {'yes' if fits(condition) else 'no'} | {operation} | {sampler} | " + " | ".join(
            f"{statistics.mean(cell):.1f}% ({min(cell):.1f}–{max(cell):.1f})" for cell in cells) + " |")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--group", choices=[*GROUPS, "grid", "mixed", "random"])
    parser.add_argument("--condition", action="append", default=[], help="Add a condition of your own")
    parser.add_argument("--version", action="append", choices=[*RELEASES, "checkout"],
                        help="A published version, or checkout for shadow-core/target. Repeat to compare")
    parser.add_argument("--sampler", action="append", choices=["fixed", "adaptive"])
    parser.add_argument("--seconds", type=int, default=40)
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--shard", default="0/1", help="Measure only every Nth condition, such as 0/8")
    parser.add_argument("--count", type=int, default=160, help="Number of random conditions")
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    generated = {"grid": grid, "mixed": mixed, "random": lambda: random_conditions(args.count, args.seed)}
    conditions = GROUPS[args.group] if args.group in GROUPS else generated[args.group]() if args.group else []
    shard, shards = map(int, args.shard.split("/"))
    conditions = [*conditions[shard::shards], *args.condition]
    if not conditions:
        parser.error("Choose a --group or a --condition")
    versions = args.version or ["checkout"]
    args.out = args.out.resolve()
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "conditions.txt").write_text("\n".join(conditions) + "\n")
    dependencies = [BASELINE.fetch(args.out, f"io/opentelemetry/{module}/1.68.0/{module}-1.68.0.jar", digest)
                    for module, digest in BASELINE.DEPENDENCIES.items()]
    classpaths = {}
    for version in versions:
        if version == "checkout":
            current = ET.parse(ROOT / "pom.xml").findtext("{*}version")
            jar = (ROOT / f"shadow-core/target/shadow-core-{current}.jar").resolve(strict=True)
        else:
            jar = BASELINE.fetch(args.out, f"io/github/youdozi/shadow-core/{version}/shadow-core-{version}.jar",
                                 RELEASES[version]["shadow-core"])
        classes = args.out / f"classes-{version}"
        classes.mkdir(exist_ok=True)
        classpaths[version] = os.pathsep.join(map(str, [classes, jar, *dependencies]))
        subprocess.run(["javac", "-cp", classpaths[version], "-d", classes, ROOT / "scripts/ShadowSkips.java"],
                       check=True)
    rows = []
    first = int(os.environ.get("FIRST_RUN", 1))
    for run in range(first, first + args.runs):
        # The versions run at the same time, so a slow machine affects all of them.
        processes = {version: subprocess.Popen(
            ["java", f"-Dbuild={version}", "-cp", classpath, "ShadowSkips", str(args.seconds), str(run),
             ",".join(args.sampler or ["fixed", "adaptive"]), str(args.out / "conditions.txt")],
            stdout=subprocess.PIPE, text=True) for version, classpath in classpaths.items()}
        for version, process in processes.items():
            output, _ = process.communicate()
            if process.returncode:
                raise SystemExit(f"{version} failed with exit code {process.returncode}")
            rows += map(json.loads, output.splitlines())
    (args.out / "runs.jsonl").write_text("".join(json.dumps(row) + "\n" for row in rows))
    result = table(rows, versions)
    (args.out / "table.md").write_text(result + "\n")
    print(result)
    print(f"\nWrong originals: {sum(row['wrong_originals'] for row in rows)}. Late offers: "
          f"{sum(row['late_offers'] for row in rows)} of {sum(row['calls'] for row in rows)}.")


if __name__ == "__main__":
    main()
