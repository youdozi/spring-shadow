"""The first measurements for release condition 3. Every scenario runs beside the application without Spring Shadow."""

LOCAL = ["--shadow.enabled=true", "--shadow.mode=LOCAL", "--shadow.final-check.mode=BOTH"]
ADAPTIVE = ["--shadow.adaptive-sampling.enabled=true", "--shadow.adaptive-sampling.min-rate=0.01",
            "--shadow.adaptive-sampling.max-rate=1.0", "--shadow.adaptive-sampling.target-error-rate=0.01"]
REMOTE = ["--shadow.enabled=true", "--shadow.mode=REMOTE", "--shadow.final-check.mode=VALUE"]


def pool(size):
    return [f"--spring.datasource.hikari.maximum-pool-size={size}", f"--spring.datasource.hikari.minimum-idle={size}"]


def candidate(**settings):
    return [f"--pilot.candidate.{name.replace('_', '-')}={value}" for name, value in settings.items()]


def workers(count):
    return [f"--shadow.workers={count}"]


HOLD = candidate(db_millis=100)
BURN = candidate(cpu_millis=50)

BURSTS = {"rate": 90, "burst": 20, "seconds": 40}
TENS = {"rate": 48, "burst": 10, "seconds": 40}

# These let candidates take every connection of a shared pool. They are measured as a warning and not judged.
NOT_RECOMMENDED = {"db-shared-4", "db-shared-4-long", "db-shared-4-limited", "db-shared-4-1pct", "db-shared-4-adaptive"}

# name: (what it shows, settings of both applications, settings of the application with Spring Shadow, traffic)
SCENARIOS = {
    # Two copies without Spring Shadow. Their difference is the noise of this method.
    "noise": ("two copies without Shadow", [], None, {}),
    # The same under the lowest rate and the highest peak of the daily plans, in blocks as long as those of the control there.
    "noise-low": ("two copies without Shadow, 24 requests/s", [], None, {"rate": 24, "seconds": 40}),
    "noise-peak": ("two copies without Shadow, 180 requests/s in bursts of 20", [], None, {"rate": 180, "burst": 20, "seconds": 40}),
    # The peaks of the daily plans with bursts of 20. Requests of a burst wait for each other, which multiplies any extra work.
    "local-off-peak": ("LOCAL with shadow.enabled=false, 180 requests/s in bursts of 20", [], ["--shadow.enabled=false"],
                       {"rate": 180, "burst": 20, "seconds": 40}),
    "remote-off-peak": ("REMOTE with shadow.enabled=false, 180 requests/s in bursts of 20", [], ["--shadow.enabled=false", *REMOTE[1:]],
                        {"target": [], "rate": 180, "burst": 20, "seconds": 40}),
    "noise-bursts": ("two copies without Shadow, 30 requests/s in bursts of 20", [], None, {"rate": 30, "burst": 20, "seconds": 40}),
    "local-off-bursts": ("LOCAL with shadow.enabled=false, 30 requests/s in bursts of 20", [], ["--shadow.enabled=false"],
                         {"rate": 30, "burst": 20, "seconds": 40}),
    "remote-off-bursts": ("REMOTE with shadow.enabled=false, 30 requests/s in bursts of 20", [], ["--shadow.enabled=false", *REMOTE[1:]],
                          {"target": [], "rate": 30, "burst": 20, "seconds": 40}),
    "local-peak": ("LOCAL, every request, 180 requests/s in bursts of 20", [], LOCAL, {"rate": 180, "burst": 20, "seconds": 40}),
    "remote-peak": ("REMOTE, every request, 180 requests/s in bursts of 20", [], REMOTE,
                    {"target": [], "rate": 180, "burst": 20, "seconds": 40}),
    "local-bursts": ("LOCAL, every request, 30 requests/s in bursts of 20", [], LOCAL, {"rate": 30, "burst": 20, "seconds": 40}),
    "remote-bursts": ("REMOTE, every request, 30 requests/s in bursts of 20", [], REMOTE,
                      {"target": [], "rate": 30, "burst": 20, "seconds": 40}),
    # The busiest rounds of the daily plans whose candidate needs 10 ms of CPU.
    "plan-3-peak": ("LOCAL, adaptive, 10 ms of CPU, 180 requests/s in bursts of 10", [], LOCAL + ADAPTIVE + candidate(cpu_millis=10),
                    {"rate": 180, "burst": 10, "seconds": 40}),
    "plan-8-peak": ("LOCAL, every request, 10 ms of CPU, 96 requests/s in bursts of 10", [], LOCAL + candidate(cpu_millis=10),
                    {"rate": 96, "burst": 10, "seconds": 40}),
    "plan-12-peak": ("LOCAL, adaptive, 10 ms of CPU, 90 requests/s in bursts of 20", [], LOCAL + ADAPTIVE + candidate(cpu_millis=10),
                     {"rate": 90, "burst": 20, "seconds": 40}),
    # Why plan 12 is slow. Each differs from plan-12-peak in one thing.
    "cause-plain": ("no Shadow at all, two plain threads burn the same 10 ms of CPU after each original", [], None,
                    {**BURSTS, "tested": ["--pilot.background-cpu-millis=10"]}),
    "cause-fast": ("the candidate needs no extra CPU", [], LOCAL + ADAPTIVE, BURSTS),
    "cause-wait": ("the candidate waits 10 ms in the database on its own pool instead of using CPU", [],
                   LOCAL + ADAPTIVE + candidate(db_millis=10, own_pool=4), BURSTS),
    "cause-even": ("the same rate without bursts", [], LOCAL + ADAPTIVE + candidate(cpu_millis=10), {**BURSTS, "burst": 1}),
    "cause-worker-1": ("one worker", [], LOCAL + ADAPTIVE + candidate(cpu_millis=10) + workers(1), BURSTS),
    "cause-10pct": ("10% sampled", [], LOCAL + candidate(cpu_millis=10) + ["--shadow.sample-rate=0.1"], BURSTS),
    "cause-remote": ("REMOTE, the target burns the CPU on other cores", [], REMOTE + ADAPTIVE,
                     {**BURSTS, "target": candidate(cpu_millis=10)}),
    # Why REMOTE is slow under plan 8. The rate is 48 so that one core is enough for the target.
    "cause-r": ("REMOTE, the target needs 10 ms of CPU on the cores of the databases and the driver", [], REMOTE,
                {**TENS, "target": candidate(cpu_millis=10)}),
    "cause-r-apart": ("the same, the target has a core of its own", [], REMOTE,
                      {**TENS, "target": candidate(cpu_millis=10), "apart": True}),
    "cause-r-plain": ("no Shadow, the same CPU work sent by plain HTTP to the cores of the databases and the driver", [], None,
                      {**TENS, "plain_target": 10}),
    "cause-r-fast": ("REMOTE, fast target", [], REMOTE, {**TENS, "target": []}),
    "cause-r-wait": ("REMOTE, the target waits 10 ms in the database instead of using CPU", [], REMOTE,
                     {**TENS, "target": candidate(db_millis=10, own_pool=4)}),
    "cause-r-apart-fast": ("REMOTE, fast target with a core of its own", [], REMOTE, {**TENS, "target": [], "apart": True}),
    # Choices for the owner under the busiest loads of the daily plans with 10 ms of CPU.
    "plan-3-remote": ("REMOTE at the busiest load of plan 3", [], REMOTE + ADAPTIVE, {"target": candidate(cpu_millis=10), "rate": 180, "burst": 10, "seconds": 40}),
    "plan-3-remote-1": ("the same, source and target handle one at a time", [], REMOTE + ADAPTIVE + workers(1),
                        {"target": candidate(cpu_millis=10) + workers(1), "rate": 180, "burst": 10, "seconds": 40}),
    "cause-3-plain": ("no Shadow, the CPU work of plan 3 sent by plain HTTP to the cores of the target", [], None,
                      {"plain_target": 10, "rate": 180, "burst": 10, "seconds": 40}),
    "plan-3-local-1": ("LOCAL at the busiest load of plan 3 with one worker", [], LOCAL + ADAPTIVE + candidate(cpu_millis=10) + workers(1),
                       {"rate": 180, "burst": 10, "seconds": 40}),
    "plan-8-remote": ("REMOTE at the busiest load of plan 8", [], REMOTE, {"target": candidate(cpu_millis=10), "rate": 96, "burst": 10, "seconds": 40}),
    "plan-8-remote-1": ("the same, source and target handle one at a time", [], REMOTE + workers(1),
                        {"target": candidate(cpu_millis=10) + workers(1), "rate": 96, "burst": 10, "seconds": 40}),
    "cause-8-plain": ("no Shadow, the CPU work of plan 8 sent by plain HTTP to the cores of the target", [], None,
                      {"plain_target": 10, "rate": 96, "burst": 10, "seconds": 40}),
    "plan-8-local-1": ("LOCAL at the busiest load of plan 8 with one worker", [], LOCAL + candidate(cpu_millis=10) + workers(1),
                       {"rate": 96, "burst": 10, "seconds": 40}),
    "plan-12-remote": ("REMOTE at the busiest load of plan 12", [], REMOTE + ADAPTIVE, {"target": candidate(cpu_millis=10), "rate": 90, "burst": 20, "seconds": 40}),
    "plan-12-remote-1": ("the same, source and target handle one at a time", [], REMOTE + ADAPTIVE + workers(1),
                        {"target": candidate(cpu_millis=10) + workers(1), "rate": 90, "burst": 20, "seconds": 40}),
    "cause-12-plain": ("no Shadow, the CPU work of plan 12 sent by plain HTTP to the cores of the target", [], None,
                      {"plain_target": 10, "rate": 90, "burst": 20, "seconds": 40}),
    "local": ("LOCAL, every request, fast candidate", [], LOCAL, {}),
    "local-adaptive": ("LOCAL, adaptive", [], LOCAL + ADAPTIVE, {}),
    "local-off": ("shadow.enabled=false", [], ["--shadow.enabled=false"], {}),
    "db-shared-2": ("pool of 4 shared, 2 workers hold connections 100 ms", pool(4), LOCAL + HOLD, {}),
    "db-shared-3": ("pool of 4 shared, 3 workers hold connections 100 ms", pool(4), LOCAL + HOLD + workers(3), {}),
    "db-default": ("default pool of 10 and 2 workers, held 100 ms", [], LOCAL + HOLD, {}),
    # Longer than the connection timeout of 1 s, so originals are expected to fail here.
    "db-shared-4-long": ("pool of 4 shared, 4 workers hold connections 1.5 s", pool(4),
                         LOCAL + candidate(db_millis=1500) + workers(4), {}),
    "db-own-pool-long": ("workers hold connections of their own pool 1.5 s", pool(4),
                         LOCAL + candidate(db_millis=1500, own_pool=4) + workers(4), {}),
    "db-shared-2-long": ("pool of 4 shared, 2 workers hold connections 1.5 s", pool(4),
                         LOCAL + candidate(db_millis=1500) + workers(2), {}),
    "db-shared-3-long": ("pool of 4 shared, 3 workers hold connections 1.5 s", pool(4),
                         LOCAL + candidate(db_millis=1500) + workers(3), {}),
    "db-shared-4-limited": ("4 workers want connections 1.5 s, PostgreSQL stops them after 250 ms", pool(4),
                            LOCAL + candidate(db_millis=1500, db_limit_millis=250) + workers(4), {}),
    "db-shared-4": ("pool of 4 shared, 4 workers hold connections 100 ms", pool(4), LOCAL + HOLD + workers(4), {}),
    "db-shared-4-1pct": ("the same, 1% sampled", pool(4), LOCAL + HOLD + workers(4) + ["--shadow.sample-rate=0.01"], {}),
    "db-shared-4-adaptive": ("the same, adaptive", pool(4), LOCAL + HOLD + workers(4) + ADAPTIVE, {}),
    "db-own-pool": ("the same, candidates use their own pool", pool(4), LOCAL + HOLD + workers(4) + candidate(own_pool=4), {}),
    "cpu-1": ("50 ms of CPU per candidate, 1 worker on 2 cores", [], LOCAL + BURN + workers(1), {}),
    "cpu-2": ("50 ms of CPU per candidate, 2 workers on 2 cores", [], LOCAL + BURN, {}),
    "cpu-4": ("50 ms of CPU per candidate, 4 workers on 2 cores", [], LOCAL + BURN + workers(4), {}),
    "cpu-2-1pct": ("the same with 2 workers, 1% sampled", [], LOCAL + BURN + ["--shadow.sample-rate=0.01"], {}),
    "cpu-2-adaptive": ("the same with 2 workers, adaptive", [], LOCAL + BURN + ADAPTIVE, {}),
    "remote": ("REMOTE, every request, fast target", [], REMOTE, {"target": []}),
    # The JDK server of the target sends headers and body in two writes. Without this JVM option, Linux may hold the second
    # one back until the client acknowledges the first, which takes 40 ms.
    "remote-nodelay": ("the same, target JVM with sun.net.httpserver.nodelay=true", [], REMOTE,
                       {"target": [], "target_jvm": "-Dsun.net.httpserver.nodelay=true"}),
    "remote-slow": ("target needs 200 ms per comparison", [], REMOTE, {"target": candidate(db_millis=200)}),
    "remote-slow-async": ("the same, remote-async-http and circuit breaker", [],
                          REMOTE + ["--shadow.remote-async-http=true", "--shadow.circuit-breaker.enabled=true"],
                          {"target": candidate(db_millis=200)}),
    "remote-frozen": ("target accepts connections and never answers", [], REMOTE, {"target": [], "fault": "freeze"}),
    "remote-down": ("target process is gone", [], REMOTE, {"target": [], "fault": "kill"}),
}
