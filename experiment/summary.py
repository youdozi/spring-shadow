"""Mean valid percentage per condition, operation, sampler and build, with the lowest and highest run."""
import collections, glob, json, sys
rows = [json.loads(line) for path in glob.glob(sys.argv[1] + "/**/*.jsonl", recursive=True) for line in open(path) if line.startswith("{")]
table = collections.defaultdict(lambda: collections.defaultdict(list))
for row in rows:
    for name, item in row["operations"].items():
        table[row["condition"], name, row["sampler"]][row["build"]].append(100 * item["valid"] / item["calls"])
builds = sorted({row["build"] for row in rows})
print("| condition | op | sampler | " + " | ".join(builds) + " |\n|" + " --- |" * (3 + len(builds)))
for key in sorted(table):
    cells = [f"{sum(v)/len(v):.1f} ({min(v):.1f}-{max(v):.1f}, n={len(v)})" if (v := table[key][b]) else "" for b in builds]
    print("| " + " | ".join(key) + " | " + " | ".join(cells) + " |")
print(f"\nruns {len(rows)}, wrong originals {sum(r['wrong_originals'] for r in rows)}, late offers {sum(r['late_offers'] for r in rows)}, slowest original {max(r['original_max_us'] for r in rows)} us")
