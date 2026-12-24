"""Write condition files for SkipExperiment. A condition is fits when a plain first-in, first-out schedule with the
longest run times plus 2% and 1.5 ms finishes every candidate that is able to meet the deadline at all."""
import heapq, random, sys

def worst(times):
    return max(float(x.split("*")[0]) for x in times.replace("~", ",").split(","))

def fits(condition):
    part = condition.split("/")
    deadline, workers = float(part[0]), int(part[1])
    jobs, able = [], False
    for index, stream in enumerate(part[2:]):
        times, rest = stream.split("=")[1].split("@")
        period, burst = rest.split("x")
        offset = 0.0
        if "+" in burst:
            burst, offset = burst.split("+")
        at = float(offset)
        while at < max(40 * deadline, 12 * float(period)):
            for item in range(int(burst)):
                jobs.append((at, index, item, worst(times)))
            at += float(period)
    free = [0.0] * workers
    waiting = []
    for at, index, item, run in sorted(jobs):
        impossible = run >= deadline * 0.995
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
        waiting = [t for t in waiting if t > at]
        if start > at:
            waiting.append(start)
        if len(waiting) > 30:
            return False
    return able

REVIEW = ["250/2/q=115@500x4", "250/2/q=115@1000x4", "250/4/q=115@500x8", "250/2/q=116@700x3",
          "250/2/q=116@700x3/y=400@700x1", "250/2/q=116@700x3/y=10@700x1",
          "250/2/q=120@500x4", "250/2/q=120@1000x4", "250/4/q=120@500x8", "250/2/q=120@700x3",
          "250/2/q=120@700x3/y=400@700x1", "250/2/q=120@700x3/y=10@700x1", "250/2/q=122@500x4", "250/4/q=122@500x8"]
FIXED_IN_0101 = ["250/2/q=225@200x1", "250/2/q=230@200x1", "250/2/q=230@1000x2", "250/2/q=200@200x1", "250/2/q=230@333x1",
                 "250/2/q=300*60,10*40@200x1", "250/2/q=240@300x1"]
OVERLOAD = ["250/2/q=230@100x1", "250/2/q=100@45x1", "100/2/q=25@8.3333x1", "100/2/q=40@8.3333x1", "250/2/q=40@8.3333x1",
            "100/2/q=20@100x12", "100/2/q=20@200x24", "100/2/q=30@100x12", "100/2/q=40@100x12", "100/2/q=10@200x24",
            "100/2/q=34*20,4*80@200x24", "100/2/q=68*20,8*80@8.3333x1", "100/2/q=68*20,8*80@200x24",
            "250/2/q=85*20,10*80@8.3333x1", "250/2/q=50~150@40x1", "100/2/q=20~40@10x1",
            "100/4/q=47@139x9", "250/4/q=120@309x10", "100/8/q=70*56,45*44@24x4"]

def grid():
    out = []
    for deadline in (100, 250, 1000):
        for workers in (1, 2, 4, 8):
            for percent in (20, 32, 40, 47, 49, 60, 75, 88, 92, 96):
                rounds = max(1, int((deadline - 2) // (deadline * percent / 100 * 1.02 + 1.5)))
                for burst in {workers * rounds, max(1, workers * rounds - 1)}:
                    if burst <= 30:
                        out.append(f"{deadline}/{workers}/q={deadline * percent / 100:g}@{deadline * 2}x{burst}")
    return out

def mixed():
    out = []
    for deadline in (100, 250):
        for workers in (2, 4):
            for percent in (32, 48):
                run = deadline * percent / 100
                rounds = int((deadline - 2) // (run * 1.02 + 1.5))
                quote = f"q={run:g}@{deadline * 3}x{workers * rounds - 1}"
                for other in (f"y={deadline * 1.6:g}@{deadline * 3}x1", f"y={deadline * 0.04:g}@{deadline * 3}x1",
                              f"y={deadline * 0.04:g}@{deadline * 0.2:g}x1", f"y={deadline * 1.6:g}*50,{deadline * 0.04:g}*50@{deadline * 3}x1"):
                    out.append(f"{deadline}/{workers}/{quote}/{other}")
                out.append(f"{deadline}/{workers}/q={run:g}*70,{run / 4:g}*30@{deadline * 2}x{workers * rounds}")
                out.append(f"{deadline}/{workers}/q={run / 2:g}~{run:g}@{deadline * 2}x{workers * rounds}")
    return out

def rand(count, seed):
    r = random.Random(seed)
    out = []
    while len(out) < count:
        deadline = r.choice([100, 100, 250, 250, 500])
        workers = r.choice([1, 2, 2, 3, 4, 8])
        streams, rate = [], 0
        for name in "qyz"[:r.choice([1, 1, 2, 3])]:
            slow = r.random() < 0.2
            run = deadline * (r.uniform(1.05, 2) if slow else r.uniform(0.05, 0.98))
            burst = r.randint(1, 2) if slow else r.randint(1, r.choice([4, 12]))
            period = round(deadline * r.uniform(0.2, 1) * r.uniform(0.5, 5))
            kind = r.random()
            times = f"{run:.0f}"
            if kind < 0.2:
                percent = r.randint(5, 95)
                times = f"{run:.0f}*{percent},{max(1, run * r.random()):.0f}*{100 - percent}"
            elif kind < 0.4:
                times = f"{run * r.uniform(0.3, 0.95):.0f}~{run:.0f}"
            offset = f"+{r.randint(0, period)}" if r.random() < 0.5 else ""
            streams.append(f"{name}={times}@{period}x{burst}{offset}")
            rate += burst / period
        if rate > 0.12:
            continue
        condition = f"{deadline}/{workers}/" + "/".join(streams)
        # Half of the sample must fit, because those conditions carry the strict limit.
        if fits(condition) != (len(out) % 2 == 0):
            continue
        out.append(condition)
    return out

if __name__ == "__main__":
    group, shard, shards = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    suspects = open(__file__.replace("conditions.py", "suspects.txt")).read().split()
    groups = {"suspects": suspects, "review": REVIEW + FIXED_IN_0101, "overload": OVERLOAD, "grid": grid(), "mixed": mixed(),
              "random": rand(int(sys.argv[4]) if len(sys.argv) > 4 else 160, int(sys.argv[5]) if len(sys.argv) > 5 else 1)}
    chosen = groups[group][shard::shards]
    print("\n".join(f"{c} {'fits' if fits(c) else 'over'}" for c in chosen))
