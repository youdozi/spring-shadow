#!/usr/bin/env python3
"""Counts the days of the 14-day trial. A day without a recorded pass is never counted as one."""

import argparse
from datetime import date, datetime, timedelta, timezone
import json
from pathlib import Path

REQUIRED_DAYS = 14
FULL_MINUTES = 290


def verdicts(entries, version):
    """The verdict of each date. A violation stays, and a later pass on the same date replaces an incomplete run."""
    days = {}
    for entry in entries:
        if entry["kind"] != "trial" or entry["version"] != version:
            continue
        status = entry["status"]
        if status == "PASS" and entry["minutes"] < FULL_MINUTES:
            status = "INCOMPLETE"
        rank = ("INCOMPLETE", "PASS", "FAIL")
        known = days.get(entry["date"])
        if known is None or rank.index(status) > rank.index(known["status"]):
            days[entry["date"]] = {**entry, "status": status}
    return days


def status(entries, today, version=None):
    """Lists every date since the first run of the newest version, including dates without a run."""
    trials = [entry for entry in entries if entry["kind"] == "trial"]
    if not trials:
        return {"version": version, "days": [], "streak": 0, "passed": 0, "complete": False}
    version = version or trials[-1]["version"]
    days = verdicts(entries, version)
    listed, streak, best = [], 0, 0
    if days:
        # Another version in between restarts the count.
        others = [e["date"] for e in trials[:max(i for i, e in enumerate(trials) if e["version"] == version)]
                  if e["version"] != version]
        current = date.fromisoformat(min(d for d in days if not others or d >= max(others)))
        while current <= today:
            entry = days.get(current.isoformat())
            verdict = entry["status"] if entry else "PENDING" if current == today else "MISSED"
            if verdict == "PASS" and streak and entry["history"] in (None, "none", "expired"):
                # The previous day left a history, so a day that did not read it has not tested everything.
                verdict = "INCOMPLETE"
            if verdict == "PASS":
                streak += 1
            elif verdict != "PENDING":
                streak = 0
            best = max(best, streak)
            listed.append({"date": current.isoformat(), "status": verdict, "streak": streak,
                           "run": entry["run"] if entry else None, "history": entry.get("history") if entry else None,
                           "p95": entry.get("p95_increase_ms") if entry else None,
                           "comparisons": entry.get("comparisons") if entry else None,
                           "workers": entry.get("workers") if entry else None,
                           "harness": entry.get("harness") if entry else None})
            current += timedelta(days=1)
    return {"version": version, "days": listed, "streak": streak, "passed": sum(d["status"] == "PASS" for d in listed),
            "complete": best >= REQUIRED_DAYS}


def page(found):
    lines = ["# 14-day trial", "", f"Version `{found['version']}`. **{found['streak']} of {REQUIRED_DAYS} consecutive days passed.**",
             "", "`MISSED` means that no run was recorded for the date. It ends the streak, as `FAIL` and `INCOMPLETE` do.",
             "", "| Date (UTC) | Result | Streak | Workers | p95 increase ms (busiest rounds) | History of the previous day | Run |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for day in found["days"]:
        run = f"[{day['run']}](https://github.com/youdozi/spring-shadow/actions/runs/{day['run']})" if day["run"] else "-"
        rise = ", ".join(f"{app} {part['all']['ms']:+.1f} ({part['busiest']['ms']:+.1f})"
                         for app, part in (day["p95"] or {}).items() if part["all"]["ms"] is not None) or "-"
        count = "/".join(sorted({str(n) for used in (day["workers"] or {}).values() for n in used})) or "-"
        lines.append(f"| {day['date']} | {day['status']} | {day['streak']} | {count} | {rise} | {day['history'] or '-'} | {run} |")
    compared = [(day["date"], app, version, c) for day in found["days"] for app, versions in (day["comparisons"] or {}).items()
                for version, c in versions.items()]
    if compared:
        lines += ["", "## Comparisons", "", "Recorded only. They do not decide a day.", "",
                  "| Date | Mode | Version | Valid | TIMED_OUT | of these not started | Match / mismatch | Wrong verdicts |",
                  "| --- | --- | --- | --- | --- | --- | --- | --- |"]
        for date_, app, version, c in compared:
            started = "-" if c["not_started_percent_of_timed_out"] is None else f"{c['not_started_percent_of_timed_out']}%"
            lines.append(f"| {date_} | {'LOCAL' if app == 'shadow' else 'REMOTE'} | {'tested' if version == 'shadow' else 'rollback'} | "
                         f"{c['valid_percent']}% | {c['timed_out_percent']}% | {started} | {c['matches']} / {c['mismatches']} | "
                         f"{c['wrong_verdicts'] + c['invented_verdicts']} |")
        lines += ["", "In REMOTE, `not started` means that the source did not begin to send. Whether the candidate of the target ran is unknown."]
    harness = {day["harness"] for day in found["days"] if day["harness"]}
    if len(harness) > 1:
        lines += ["", "The test application or tool changed during this trial. Review whether the days are comparable."]
    return "\n".join(lines) + "\n"


def carried(history):
    """A short description of whether the history of the previous day was read."""
    if not isinstance(history, dict):
        return history
    return ", ".join(f"{app} {d['same']}/{d['before']}" for app, d in sorted(history.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="checkout of the ledger branch")
    parser.add_argument("--result", type=Path, help="day.json of a finished run, which may be missing")
    parser.add_argument("--kind", choices=("trial", "rehearsal"), default="rehearsal")
    for name in ("version", "run", "date", "harness"):
        parser.add_argument(f"--{name}")
    args = parser.parse_args()
    book = args.directory / "ledger.jsonl"
    entries = [json.loads(line) for line in book.read_text().splitlines()] if book.exists() else []
    if args.run:
        result = json.loads(args.result.read_text()) if args.result and args.result.exists() else {
            "status": "INCOMPLETE", "minutes": 0, "history": None, "violations": [], "incomplete": ["no result was produced"]}
        entries.append({"kind": args.kind, "date": args.date, "version": args.version, "run": args.run, "harness": args.harness,
                        "status": result["status"], "minutes": result["minutes"], "plan": result.get("plan"),
                        "workers": result.get("workers"),
                        "history": carried(result["history"]), "responses": result.get("responses"),
                        "latency": result.get("latency"), "p95_increase_ms": result.get("p95_increase_ms"),
                        "comparisons": result.get("comparisons"), "violations": result["violations"][:5],
                        "incomplete": result["incomplete"][:5]})
        with book.open("a") as stream:
            stream.write(json.dumps(entries[-1]) + "\n")
    found = status(entries, datetime.now(timezone.utc).date())
    (args.directory / "README.md").write_text(page(found))
    print(page(found))


if __name__ == "__main__":
    main()
