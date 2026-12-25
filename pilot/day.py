"""One day of the 14-day trial."""

import json
import secrets
import signal
import statistics
import subprocess
import time
from urllib.error import HTTPError

from harness import MIN_PAIRS, OTHER_CPUS, P95_LIMIT_MS, TARGET_PORT, bad, growth, http, leaking, metrics, p95_increase, total
from scenarios import ADAPTIVE, LOCAL, REMOTE, candidate, workers

OPERATIONS = "summary,total,quote"

# The load changes every day. "waves" multiplies the base rate from one round to the next.
CALM, STEPS, PEAKS = (1, 1, 1, 1), (.4, 1, 1.6, 1), (.5, .5, 3, .5)
COSTS = {"fast": candidate(), "database": candidate(db_millis=20), "cpu": candidate(cpu_millis=10),
         "wrong": candidate(mismatch_every=97, fail_every=101)}
# One worker is what the guide recommends for candidates that need much CPU in bursts. All others keep the default of two.
WORKERS = {"cpu": 1}
DEFAULT_WORKERS = 2
PLANS = [
    {"rate": rate, "waves": waves, "burst": burst, "sampling": sampling, "cost": cost, "boot": boot, "java": java,
     "workers": WORKERS.get(cost, DEFAULT_WORKERS)}
    for rate, waves, burst, sampling, cost, boot, java in (
        (60, CALM, 1, "fixed", "fast", "3.5.16", 17), (60, STEPS, 5, "adaptive", "wrong", "4.2.0", 21),
        (90, STEPS, 1, "fixed", "database", "3.5.16", 21), (60, PEAKS, 10, "adaptive", "cpu", "4.2.0", 17),
        (90, CALM, 5, "fixed", "wrong", "3.5.16", 17), (60, PEAKS, 20, "fixed", "fast", "4.2.0", 21),
        (90, STEPS, 1, "adaptive", "database", "3.5.16", 21), (120, CALM, 1, "fixed", "fast", "4.2.0", 17),
        (60, STEPS, 10, "fixed", "cpu", "3.5.16", 17), (60, PEAKS, 5, "adaptive", "wrong", "4.2.0", 21),
        (120, STEPS, 1, "adaptive", "fast", "3.5.16", 21), (60, PEAKS, 10, "fixed", "database", "4.2.0", 17),
        (90, CALM, 20, "adaptive", "cpu", "3.5.16", 17), (120, STEPS, 5, "fixed", "wrong", "4.2.0", 21))]


def history(app):
    """Every retained window that this instance observed from start to end, by start time."""
    latest = json.loads(http(app.port, "/pilot/readiness"))["distributed_readiness"]
    width, found = latest["window_end_ms"] - latest["window_start_ms"], {}
    for age in range(60):
        start = latest["window_start_ms"] - age * width
        try:
            report = json.loads(http(app.port, f"/pilot/readiness?start={start}"))["distributed_readiness"]
        except HTTPError:
            break
        (instance,) = report["instances"].values()
        if instance["state"] == "complete" and instance["assessment"]["evidence"]["counts"].get("OPPORTUNITIES"):
            found[str(start)] = instance["assessment"]["evidence"]
    return found


class Day:
    def __init__(self, lab, jars, plan, minutes, window, state):
        self.lab, self.jars, self.plan, self.seconds, self.window = lab, jars, plan, minutes * 60, window
        self.histories = state / "histories"
        self.violations, self.incomplete, self.blocks, self.checks, self.memory = [], [], [], [], []
        self.quotes_ok, self.round, self.version = 0, 0, "shadow"
        # The number of workers that each application reported after its starts.
        self.workers = {}
        self.control = lab.start("control", jars["control"])
        lab.golden(self.control)
        self.control.stop()

    def windows(self, name, backend):
        return ["--shadow.readiness-windows.enabled=true", f"--shadow.readiness-windows.backend={backend}",
                f"--shadow.readiness-windows.deployment=pilot-{name}", f"--shadow.readiness-windows.instance={name}",
                f"--shadow.readiness-windows.expected-instances={name}",
                f"--shadow.readiness-windows.operations={OPERATIONS if name == 'shadow' else 'total'}",
                f"--shadow.readiness-windows.window={self.window}m", "--shadow.readiness-windows.history-windows=60",
                f"--shadow.readiness-windows.history-directory={self.histories}"]

    def start(self, version, enabled=True):
        """Starts a LOCAL application with FILE history, a REMOTE pair with Redis history and the control.

        A JVM that just started is slow. The control starts and warms up together with the others, so that this counts for neither.
        """
        self.version = version
        jar, cost = self.jars[version], COSTS[self.plan["cost"]]
        if self.plan["workers"] != DEFAULT_WORKERS:
            cost = cost + workers(self.plan["workers"])
        sampling = ADAPTIVE if self.plan["sampling"] == "adaptive" else []
        # The token protects a loopback port of this run only. It is never logged.
        token = {"SHADOW_TARGET_TOKEN": secrets.token_hex(32)}
        port = f"--shadow.target.port={TARGET_PORT}"

        def switch(options):
            return options if enabled else ["--shadow.enabled=false", *options[1:]]

        self.target = self.lab.start("target", jar, *REMOTE, port, "--shadow.role=TARGET", *cost, env=token, cpus=OTHER_CPUS)
        self.local = self.lab.start("shadow", jar, *switch(LOCAL), *sampling, *cost, *self.windows("shadow", "FILE"))
        self.source = self.lab.start("source", jar, *switch(REMOTE), *sampling, port, "--shadow.role=SOURCE",
                                     # The source runs no candidate. It needs to know which verdicts are right.
                                     *cost, *self.windows("source", "REDIS"), env=token)
        self.control = self.lab.start("control", self.jars["control"])
        for app in (self.local, self.source, self.target):
            found = int(http(app.port, "/pilot/workers"))
            self.workers.setdefault(app.name, set()).add(found)
            if found != self.plan["workers"]:
                # Another setting than planned says nothing about this plan, so the day stops and is not usable.
                raise RuntimeError(f"{version}/{app.name} runs {found} workers instead of {self.plan['workers']}")
        for app, partner, seconds in ((self.local, self.local, 20), (self.control, self.local, 10),
                                      (self.source, self.source, 20), (self.control, self.source, 10)):
            self.lab.block(app, seconds, 100, mix=self.mix(partner))

    def mix(self, app):
        return "total:95,unknown:5" if app.name == "source" else "summary:40,total:40,quote:15,unknown:5"

    def send(self, phase, app, seconds, partner=None, **options):
        """Sends a block of the mix of the application, or of the partner that the control stands beside."""
        rate = self.plan["rate"] * self.plan["waves"][self.round % len(self.plan["waves"])]
        record = {"phase": phase, "version": self.version, "round": self.round, "partner": partner.name if partner else None,
                  **self.lab.block(app, seconds, rate, burst=self.plan["burst"], seed=self.round, mix=self.mix(partner or app), **options)}
        self.blocks.append(record)
        self.quotes_ok += record["quotes_ok"]
        if bad(record):
            message = f"{phase}/{app.name}: {bad(record)} {record['samples'][:1]}"
            # Trouble without Spring Shadow says nothing about Spring Shadow, but the day is not usable either.
            (self.incomplete if app is self.control or set(bad(record)) == {"driver_busy"} else self.violations).append(message)
        return record

    def traffic(self, phase, share):
        """Rounds of traffic: most to LOCAL, less to REMOTE, and a part to the application without Spring Shadow."""
        end = time.monotonic() + self.seconds * share
        # Short enough for about 16 rounds of a peak in the judged phases of a full day.
        unit = min(12, max(3, self.seconds * share / 24))
        readings = {"shadow": [], "source": [], "control": []}
        while time.monotonic() < end:
            pairs = [((self.local, 6, None), (self.control, 2, self.local)),
                     ((self.source, 3, None), (self.control, 2, self.source))]
            # Neither side always goes first. The shift every four rounds gives each step of the load both orders.
            swapped = (self.round + self.round // 4) % 2
            for app, parts, partner in (turn for pair in pairs for turn in (reversed(pair) if swapped else pair)):
                self.send(phase, app, unit * parts, partner)
                readings[app.name].append(app.memory())
            self.round += 1
        for name, values in readings.items():
            if len(values) >= 6:
                found = {"phase": phase, "app": name, "growth": growth(values[1:]), "leaking": leaking(values[1:]),
                         "first": values[1], "last": values[-1]}
                self.memory.append(found)
                if found["leaking"]:
                    (self.incomplete if name == "control" else self.violations).append(f"{phase}/{name} keeps growing: {found}")

    def check(self, name, passed, detail):
        self.checks.append({"check": name, "passed": passed, "detail": detail})
        if not passed:
            self.violations.append(f"{name}: {detail}")

    def snapshot(self):
        return {app.name: history(app) for app in (self.local, self.source)}

    def compare(self, name, earlier, first=False):
        """Every window still retained must read exactly as it did before."""
        now, detail = self.snapshot(), {}
        for app, old in earlier.items():
            same = [start for start in old if now[app].get(start) == old[start]]
            changed = [start for start in old if start in now[app] and now[app][start] != old[start]]
            detail[app] = {"before": len(old), "same": len(same), "changed": len(changed),
                           "gone": len(old) - len(same) - len(changed)}
        # The oldest windows may expire between both readings, so up to two may be gone within one day.
        passed = all(d["changed"] == 0 and d["same"] > 0 and (first or d["gone"] <= 2) for d in detail.values())
        self.check(name, passed, detail)
        return detail

    def stop(self, how=signal.SIGTERM):
        for app in (self.local, self.source, self.target, self.control):
            app.stop(how)

    def stop_under_load(self, how):
        """Stops both applications while requests are running. Requests already accepted must still be right."""
        for app in (self.local, self.source):
            record = self.send(f"stop-{how}", app, 10, stop_pid=app.process.pid, stop_signal=how, stop_after=6)
            app.process.wait(60)
            self.check(f"{app.name} serves until SIG{how}", record["outcomes"].get("ok", 0) > 0, record["outcomes"])
        self.target.stop()
        self.control.stop()

    def targets(self, app):
        now = metrics(app.port)
        return total(now, "shadow_comparison_targets_total"), total(now, "shadow_candidates_submitted_total")

    def switched_off(self, share):
        """Turns comparisons off without a restart, then on again."""
        for app in (self.local, self.source):
            http(app.port, "/pilot/runtime?enabled=false&rate=1.0", "POST")
        time.sleep(1)
        before = [self.targets(app) for app in (self.local, self.source)]
        self.traffic("runtime-off", share)
        after = [self.targets(app) for app in (self.local, self.source)]
        self.check("runtime off stops comparisons", before == after, {"before": before, "after": after})
        for app in (self.local, self.source):
            http(app.port, "/pilot/runtime?enabled=true&rate=1.0", "POST")
        self.traffic("runtime-on", share / 2)
        self.check("runtime on resumes comparisons",
                   all(self.targets(app)[0] > old[0] for app, old in zip((self.local, self.source), after)), "")

    def run(self, previous):
        self.start("shadow")
        carried = None
        if previous:
            carried = self.compare("history of the previous day", previous, first=True)
        self.traffic("published", .33)
        self.stop_under_load("TERM")
        self.start("shadow")
        self.traffic("restarted", .04)
        self.stop_under_load("KILL")
        # A killed process leaves its Redis lease behind until it expires after three refreshes.
        time.sleep(4)
        self.start("shadow")
        self.switched_off(.04)
        kept = self.snapshot()
        self.stop()
        self.start("shadow", enabled=False)
        before = [self.targets(app) for app in (self.local, self.source)]
        self.traffic("disabled", .04)
        after = [self.targets(app) for app in (self.local, self.source)]
        self.check("shadow.enabled=false makes no comparisons", before == after == [(0, 0), (0, 0)], after)
        self.stop()
        self.start("rollback")
        self.compare("rollback reads the history", kept)
        self.traffic("rolled-back", .23)
        kept = self.snapshot()
        self.stop()
        self.start("shadow")
        self.compare("upgrade reads the history of the rollback version", kept)
        self.traffic("upgraded", .25)
        for app in (self.local, self.source):
            valid = sum(b["shadow"]["valid"] for b in self.blocks if b["app"] == app.name and "shadow" in b)
            self.check(f"{app.name} made valid comparisons", valid > 0, valid)
        quotes = self.lab.saved_quotes()
        missing = self.quotes_ok > quotes["rows"]
        self.check("every original ran once", quotes["duplicates"] == 0 and not missing, {**quotes, "answered": self.quotes_ok})
        self.lab.golden(self.control)
        final = self.snapshot()
        self.stop()
        return carried, final


def increases(blocks):
    """Compares each round of the version under test with the control block of the same round, rate and mix.

    The median of all pairs could hide a rise in the few rounds of a peak, so the busiest rounds have a median of their own.
    """
    found = {}
    for app in ("shadow", "source"):
        rounds = {}
        for block in blocks:
            if block["phase"] in ("published", "upgraded"):
                if block["app"] == app:
                    rounds.setdefault(block["round"], {})["tested"] = block
                elif block["partner"] == app:
                    rounds.setdefault(block["round"], {})["control"] = block
        pairs = [(pair["control"], pair["tested"]) for pair in rounds.values() if len(pair) == 2]
        busiest = [pair for pair in pairs if pair[1]["rate"] == max(tested["rate"] for _, tested in pairs)]
        found[app] = {name: {"pairs": len(chosen), "ms": p95_increase(chosen) if chosen else None}
                      for name, chosen in (("all", pairs), ("busiest", busiest))}
    return found


def comparisons(blocks):
    """What became of the comparisons, by application and version. Recorded only, never judged."""
    found = {}
    for app in ("shadow", "source"):
        for version in ("shadow", "rollback"):
            chosen = [b["shadow"] for b in blocks if b["app"] == app and b["version"] == version and "shadow" in b]
            add = lambda key: sum(block[key] for block in chosen)
            # A comparison needs an original that answered. Requests for unknown customers have none.
            eligible = add("targets") - add("original_failures")
            if eligible <= 0:
                continue
            timed_out = sum(block["outcomes"].get("TIMED_OUT", 0) for block in chosen)
            other = {}
            for block in chosen:
                for status, count in block["outcomes"].items():
                    if status not in ("COMPARED", "TIMED_OUT"):
                        other[status] = other.get(status, 0) + count
            not_started = add("not_started")
            found.setdefault(app, {})[version] = {
                "eligible": eligible, "valid": add("valid"), "valid_percent": round(100 * add("valid") / eligible, 3),
                "timed_out": timed_out, "timed_out_percent": round(100 * timed_out / eligible, 3),
                "not_started": not_started,
                "not_started_percent_of_timed_out": round(100 * not_started / timed_out, 1) if timed_out else None,
                "matches": add("matches"), "mismatches": add("mismatches"), "other_outcomes": other,
                "wrong_verdicts": add("verdicts_wrong"), "unchecked_verdicts": add("verdicts_unknown"),
                "invented_verdicts": max(block["verdicts_invented"] for block in chosen)}
    return found


def judge(found):
    """A rise above the limit is a violation, however few pairs show it. Too few pairs are never a pass."""
    violations, incomplete = [], []
    for app, parts in found.items():
        for name, part in parts.items():
            if part["ms"] is not None and part["ms"] > P95_LIMIT_MS:
                violations.append(f"{app} raises the original p95 by more than {P95_LIMIT_MS} ms ({name} rounds): {part}")
            elif part["pairs"] < MIN_PAIRS:
                incomplete.append(f"{app} has too few pairs to judge the p95 ({name} rounds, {MIN_PAIRS} needed): {part}")
    return violations, incomplete


def latency(blocks):
    """Medians over blocks, by application. The rate of a round is the same for all applications."""
    found = {}
    for app in ("control", "shadow", "source"):
        chosen = [b for b in blocks if b["app"] == app and b["phase"] in ("published", "rolled-back", "upgraded")]
        if chosen:
            found[app] = {key: int(statistics.median(b["latency_us"][key] for b in chosen)) for key in ("p50", "p95", "p99")}
    return found


def day(make_lab, jars, args):
    plan, began = PLANS[args.plan % len(PLANS)], time.time()
    state = args.state.resolve()
    state.mkdir(parents=True, exist_ok=True)
    saved = state / "history.json"
    previous = json.loads(saved.read_text()) if saved.exists() else None
    saved.unlink(missing_ok=True)
    # A window expires 60 windows after it began. One that is about to expire is not expected back.
    horizon = (began - 57 * float(args.window) * 60) * 1000
    expected = {app: {start: value for start, value in windows.items() if int(start) > horizon}
                for app, windows in previous.items()} if previous else None
    expired = expected is not None and not all(expected.values())
    if expired:
        expected = None
    result = {"plan": args.plan % len(PLANS), "settings": plan, "minutes": args.minutes, "window_minutes": args.window}
    lab = make_lab(args.out / "day", redis_state=state / "dump.rdb")
    run = None
    try:
        run = Day(lab, jars, plan, args.minutes, args.window, state)
        carried, final = run.run(expected)
        lab.redis("SAVE")
        # The dump belongs to the user of the container.
        (state / "dump.rdb").write_bytes(subprocess.check_output(["docker", "exec", "pilot-redis", "cat", "/data/dump.rdb"]))
        # Written last, so that it never promises windows that were not saved.
        saved.write_text(json.dumps(final))
        result["history"] = carried or ("expired" if expired else "none")
    except Exception as failure:
        # An unexpected stop is never a pass. A crash of an application ends here as well.
        result["history"] = "unknown"
        dead = [app.name for app in lab.apps if app.process.poll() not in (None, 0, 143, -15, -9, 137)]
        (run.violations if run and dead else run.incomplete if run else result.setdefault("setup", [])).append(
            f"stopped early: {type(failure).__name__}: {failure} dead={dead}")
    finally:
        lab.close()
    violations, incomplete = (run.violations, run.incomplete) if run else ([], result.get("setup", []))
    if run:
        # Judged here, so that a rise also counts on a day that stopped early.
        for known, new in zip((violations, incomplete), judge(increases(run.blocks))):
            known += new
    result.update(status="FAIL" if violations else "INCOMPLETE" if incomplete else "PASS", violations=violations,
                  incomplete=incomplete, seconds=round(time.time() - began))
    if run:
        shadowed = [b for b in run.blocks if b["app"] != "control"]
        result.update(workers={app: sorted(found) for app, found in run.workers.items()}, checks=run.checks, memory=run.memory, latency=latency(run.blocks),
                      p95_increase_ms=increases(run.blocks), comparisons=comparisons(run.blocks), blocks=run.blocks,
                      responses={"checked": sum(sum(b["outcomes"].values()) for b in shadowed),
                                 "exact": sum(b["outcomes"].get("ok", 0) for b in shadowed),
                                 "control": sum(sum(b["outcomes"].values()) for b in run.blocks if b["app"] == "control")})
    else:
        result.update(latency={}, p95_increase_ms={})
    return result
