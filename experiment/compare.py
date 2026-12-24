"""Compare builds. Usage: compare.py DIRECTORY [FULL]. fits conditions must stay within a point of 0.9.1 with fixed sampling."""
import collections, glob, json, os, statistics, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from conditions import fits
rows = [json.loads(l) for p in glob.glob(sys.argv[1] + "/**/*.jsonl", recursive=True) for l in open(p) if l.startswith("{")]
data = collections.defaultdict(lambda: collections.defaultdict(dict))
for r in rows:
    able = {n: o for n, o in r["operations"].items()}
    for n, o in able.items():
        data[r["condition"], r["sampler"], n][r["build"]][r["run"]] = 100 * o["valid"] / o["calls"]
    data[r["condition"], r["sampler"], "*"][r["build"]][r["run"]] = 100 * r["valid"] / r["calls"]
def impossible(condition, name):
    for s in condition.split("/")[2:]:
        if s.startswith(name + "="):
            return max(float(x.split("*")[0]) for x in s.split("=")[1].split("@")[0].replace("~", ",").split(",")) >= float(condition.split("/")[0]) * .995
mean = lambda d: sum(d.values()) / len(d)
def error(a, b):
    k = sorted(set(a) & set(b)); d = [a[i] - b[i] for i in k]
    return statistics.stdev(d) / len(d) ** .5 if len(d) > 1 else 0
print(f"runs {len(rows)}, conditions {len({r['condition'] for r in rows})}, wrong originals {sum(r['wrong_originals'] for r in rows)}, late offers {sum(r['late_offers'] for r in rows)} of {sum(r['calls'] for r in rows)}")
cache = {}
for sampler in ("fixed", "adaptive"):
    for kind in (True, False):
        items = []
        for (c, s, n), b in data.items():
            if s != sampler or cache.setdefault(c, fits(c)) != kind or (n == "*") == kind or len(b) < 3:
                continue
            if n != "*" and impossible(c, n):
                continue
            items.append((c, n, b))
        if not items:
            continue
        print(f"\n## {sampler}, {'every candidate fits' if kind else 'over capacity (all operations together)'}: {len(items)} rows, mean " + ", ".join(f"{v} {sum(mean(b[v]) for _, _, b in items) / len(items):.2f}" for v in ("0.9.1", "0.10.1", "new")))
        for old in ("0.9.1", "0.10.1"):
            limit = 1 if kind else 3
            for other in ("new",) + (("0.10.1",) if old == "0.9.1" else ()):
                worse = sorted(((mean(b[old]) - mean(b[other]), error(b[old], b[other]), c, n, b) for c, n, b in items), key=lambda x: -x[0])
                print(f"{other} below {old} by more than {limit}: {sum(w[0] > limit for w in worse)}, worst {worse[0][0]:.2f}; above by more than {limit}: {sum(w[0] < -limit for w in worse)}")
                if other == "new":
                    for w in worse[:12]:
                        if w[0] > .5:
                            print(f"   -{w[0]:.2f} ±{w[1]:.2f}  {w[2]} {w[3]}: " + " -> ".join(f"{mean(w[4][v]):.1f}" for v in ("0.9.1", "0.10.1", "new")) + f"  n={len(w[4]['new'])}")
if len(sys.argv) > 2:
    for (c, s, n), b in sorted(data.items()):
        if len(b) == 3 and (n != "*" or c.count("=") > 1):
            print(f"{c} | {n} | {s} | " + " | ".join(f"{mean(b[v]):.1f} ({min(b[v].values()):.1f}-{max(b[v].values()):.1f})" for v in ("0.9.1", "0.10.1", "new")))
