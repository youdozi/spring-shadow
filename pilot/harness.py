"""Starts the synthetic services and applications, sends traffic and reads the results."""

from concurrent.futures import Future
import itertools
import json
import os
from pathlib import Path
import re
import signal
import statistics
import subprocess
from threading import Event, Lock, Thread
import time
from urllib.request import Request, urlopen

HERE = Path(__file__).resolve().parent
# The application under test has these cores to itself. Databases, the remote target and the driver use the others.
APP_CPUS, OTHER_CPUS = "0,1", "2,3"
PORTS = {"control": 18080, "control-b": 18084, "shadow": 18081, "source": 18082, "target": 18083}
TARGET_PORT = 18090
POSTGRES, REDIS = "postgres:17-alpine", "redis:7.4-alpine"
SAMPLE = re.compile(r"^([a-zA-Z_:][\w:]*)(?:\{(.*)\})? (\S+)$", re.M)


def http(port, path, method="GET", timeout=10):
    with urlopen(Request(f"http://127.0.0.1:{port}{path}", method=method), timeout=timeout) as response:
        return response.read().decode()


def metrics(port):
    found = {}
    for name, labels, value in SAMPLE.findall(http(port, "/actuator/prometheus")):
        tags = dict(re.findall(r'(\w+)="([^"]*)"', labels))
        found[(name, tuple(sorted(tags.items())))] = float(value)
    return found


def total(values, name, **tags):
    """The sum of every series with this name and these tags."""
    return sum(value for (key, labels), value in values.items()
               if key == name and all(dict(labels).get(tag) == wanted for tag, wanted in tags.items()))


def waits(before, after, caller):
    """Upper bounds of the connection wait between two readings, from histogram buckets."""
    name = "pilot_connection_wait_seconds"
    buckets = {}
    for (key, labels), value in after.items():
        tags = dict(labels)
        if key == name + "_bucket" and tags["caller"] == caller:
            bound = float("inf") if tags["le"] == "+Inf" else float(tags["le"])
            buckets[bound] = buckets.get(bound, 0) + value - before.get((key, labels), 0)
    count = buckets.get(float("inf"), 0)

    def quantile(share):
        if not count:
            return None
        bound = next(bound for bound in sorted(buckets) if buckets[bound] >= count * share)
        return None if bound == float("inf") else round(bound * 1000, 3)

    return {"count": int(count), "p50_ms": quantile(.5), "p95_ms": quantile(.95), "p99_ms": quantile(.99),
            "failed": int(total(after, name + "_count", caller=caller, result="failed")
                          - total(before, name + "_count", caller=caller, result="failed"))}


def cores():
    """Busy and total ticks of each core since boot."""
    found = {}
    for line in Path("/proc/stat").read_text().splitlines():
        name, *ticks = line.split()
        if re.fullmatch(r"cpu\d+", name):
            ticks = [int(tick) for tick in ticks[:8]]
            found[name[3:]] = (sum(ticks) - ticks[3] - ticks[4], sum(ticks))
    return found


def cpu_seconds(process):
    fields = Path(f"/proc/{process.pid}/stat").read_text().rsplit(")", 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")


class Driver:
    def __init__(self, java, log):
        self.log = log.open("w")
        self.process = subprocess.Popen(
            ["taskset", "-c", OTHER_CPUS, java, "-Xms256m", "-Xmx512m",
             # No silent retry: a dropped response has to be seen. Idle connections close before Tomcat closes them.
             "-Djdk.httpclient.redirects.retrylimit=1", "-Djdk.httpclient.keepalive.timeout=5",
             str(HERE / "driver/PilotDriver.java")],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log, text=True)
        self.waiting, self.lock, self.ids = {}, Lock(), itertools.count(1)
        Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            answer = json.loads(line)
            with self.lock:
                self.waiting.pop(answer["id"]).set_result(answer)
        with self.lock:
            for future in self.waiting.values():
                future.set_exception(RuntimeError("the driver stopped"))

    def send(self, prefix, **options):
        name, future = f"{prefix}-{os.getpid()}-{next(self.ids)}", Future()
        with self.lock:
            self.waiting[name] = future
        words = " ".join(f"{key}={value}" for key, value in {"id": name, **options}.items())
        self.process.stdin.write(words + "\n")
        self.process.stdin.flush()
        return future

    def call(self, prefix, timeout, **options):
        answer = self.send(prefix, **options).result(timeout)
        if "failure" in answer:
            raise RuntimeError(answer["failure"])
        return answer


class App:
    def __init__(self, name, process, port, log):
        self.name, self.process, self.port, self.log = name, process, port, log

    def memory(self):
        return json.loads(http(self.port, "/pilot/memory", "POST", 30))

    def stop(self, how=signal.SIGTERM):
        if self.process.poll() is None:
            self.process.send_signal(how)
        self.process.wait(60)


class Lab:
    """One database, one Redis, one driver and any number of applications."""

    def __init__(self, out, java, driver_java, redis_state=None):
        self.out, self.java = out, java
        out.mkdir(parents=True, exist_ok=True)
        self.apps, self.starts = [], itertools.count(1)
        self.containers = []
        self.redis_dir = out / "redis"
        self.redis_dir.mkdir(exist_ok=True)
        if redis_state and redis_state.exists():
            (self.redis_dir / "dump.rdb").write_bytes(redis_state.read_bytes())
        self.redis_dir.chmod(0o777)
        for image in (POSTGRES, REDIS):
            # A failed download must not cost a day of the trial.
            self.until(lambda: self.docker("pull", "-q", image), 300, 20)
        self.container("pilot-postgres", "-p", "127.0.0.1:15432:5432", "-e", "POSTGRES_USER=pilot",
                       "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "--shm-size=256m", POSTGRES,
                       "-c", "max_connections=200", "-c", "synchronous_commit=off")
        self.container("pilot-redis", "-p", "127.0.0.1:16379:6379", "-v", f"{self.redis_dir.resolve()}:/data", REDIS,
                       "redis-server", "--save", "")
        self.until(lambda: self.docker("exec", "pilot-postgres", "pg_isready", "-h", "127.0.0.1", "-U", "pilot"), 60)
        with (HERE / "sql/data.sql").open() as script:
            subprocess.run(["docker", "exec", "-i", "pilot-postgres", "psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", "pilot"],
                           stdin=script, check=True)
        self.driver = Driver(driver_java, out / "driver.log")

    def container(self, name, *arguments):
        subprocess.run(["docker", "rm", "-f", name], capture_output=True)
        subprocess.run(["docker", "run", "-d", "--name", name, f"--cpuset-cpus={OTHER_CPUS}", *arguments],
                       check=True, stdout=subprocess.DEVNULL)
        self.containers.append(name)

    @staticmethod
    def docker(*arguments):
        return subprocess.run(["docker", *arguments], capture_output=True).returncode == 0

    @staticmethod
    def until(condition, seconds, pause=.25):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if condition():
                return
            time.sleep(pause)
        raise TimeoutError("the expected state was not reached")

    def sql(self, query):
        return subprocess.check_output(["docker", "exec", "pilot-postgres", "psql", "-U", "pilot", "-Atc", query],
                                       text=True).strip()

    def redis(self, *command):
        return subprocess.check_output(["docker", "exec", "pilot-redis", "redis-cli", *command], text=True).strip()

    def start(self, name, jar, *options, env=None, cpus=APP_CPUS):
        port = PORTS[name]
        log = self.out / f"{next(self.starts):02d}-{name}.log"
        with log.open("w") as console:
            process = subprocess.Popen(
                ["taskset", "-c", cpus, self.java, "-Xms256m", "-Xmx512m", "-XX:+UseG1GC", "-jar", str(jar),
                 f"--server.port={port}", f"--logging.file.name={log.with_suffix('.app.log')}", *options],
                stdout=console, stderr=subprocess.STDOUT, env={**os.environ, **(env or {})})
        app = App(name, process, port, log)
        self.apps.append(app)

        def healthy():
            if process.poll() is not None:
                raise RuntimeError(f"{name} did not start:\n{log.read_text()[-3000:]}")
            try:
                return "UP" in http(port, "/actuator/health", timeout=2)
            except OSError:
                return False

        self.until(healthy, 90)
        return app

    def golden(self, control):
        answer = self.driver.call("golden", 300, do="golden", url=f"http://127.0.0.1:{control.port}")
        if answer["answers"] != 4200 or answer["changed"] or answer["failed"]:
            raise RuntimeError(f"the reference answers are unusable: {answer}")

    def block(self, app, seconds, rate, **options):
        """Sends one stretch of traffic to one application and returns everything measured meanwhile."""
        before, (cores_before, used_before) = metrics(app.port), self.usage()
        done, peaks = Event(), {"heap": 0, "threads": 0, "pending": 0, "queue": 0}

        def watch():
            while not done.wait(1):
                try:
                    now = metrics(app.port)
                except OSError:
                    continue
                for key, value in (("heap", total(now, "jvm_memory_used_bytes", area="heap")),
                                   ("threads", total(now, "jvm_threads_live_threads")),
                                   ("pending", total(now, "hikaricp_connections_pending", pool="HikariPool-1")),
                                   ("queue", total(now, "shadow_candidates_queue_depth"))):
                    peaks[key] = max(peaks[key], int(value))

        watcher = Thread(target=watch, daemon=True)
        watcher.start()
        try:
            answer = self.driver.call(app.name, seconds + 60, do="run", url=f"http://127.0.0.1:{app.port}",
                                      seconds=seconds, rate=rate, **options)
        finally:
            done.set()
            watcher.join()
        record = {"app": app.name, "seconds": seconds, "rate": rate, **answer, "peaks": peaks}
        if "stop_pid" in options:
            return record
        cores_after, used_after = self.usage()
        time.sleep(.3)
        after = metrics(app.port)
        delta = lambda name, **tags: total(after, name, **tags) - total(before, name, **tags)
        record["original_wait"] = waits(before, after, "original")
        record["candidate_wait"] = waits(before, after, "candidate")
        # The longest use of a connection of the shared pool. HikariCP decays this maximum within a few minutes.
        record["connection_held_max_ms"] = round(1000 * total(after, "hikaricp_connections_usage_seconds_max", pool="HikariPool-1"), 1)
        count = delta("pilot_candidate_database_seconds_count")
        record["candidate_database"] = {"count": int(count), "mean_ms": round(
            1000 * delta("pilot_candidate_database_seconds_sum") / count, 1) if count else None}
        # How long an original kept a connection, on average. Only in REMOTE and without Spring Shadow, no candidate shares this pool.
        held = delta("hikaricp_connections_usage_seconds_count", pool="HikariPool-1")
        record["connection_use_mean_ms"] = round(
            1000 * delta("hikaricp_connections_usage_seconds_sum", pool="HikariPool-1") / held, 3) if held else None
        record["busy_by_core"] = {core: round((busy - cores_before[core][0]) / max(1, whole - cores_before[core][1]), 3)
                                  for core, (busy, whole) in cores_after.items()}
        record["cores_used_by"] = {name: round((value - used_before[name]) / seconds, 3) for name, value in used_after.items()}
        record["cpu_cores"] = round(delta("process_cpu_time_ns_total") / 1e9 / seconds, 3)
        if any(name == "shadow_outcomes_total" for name, _ in after):
            record["shadow"] = {
                "targets": int(delta("shadow_comparison_targets_total")), "valid": int(delta("shadow_comparison_valid_total")),
                "submitted": int(delta("shadow_candidates_submitted_total")),
                "original_failures": int(delta("shadow_sampling_baseline_failures_total")),
                # Reports whose candidateStarted is false. SATURATED and CLOSED reports have no queue time and are not among them.
                "not_started": int(delta("shadow_queue_seconds_count", started="false")),
                "verdicts_made": int(delta("pilot_verdicts_total")),
                "verdicts_wrong": int(delta("pilot_verdicts_wrong_total")),
                "verdicts_unknown": int(delta("pilot_verdicts_unknown_total")),
                # Since the start of the application. A verdict may miss its deadline, but none may be reported that was not made.
                "verdicts_invented": int(sum(max(0, total(after, "shadow_checks_total", scope="final", axis="value", verdict=verdict)
                                                 - total(after, "pilot_verdicts_total", verdict=verdict))
                                             for verdict in ("MATCH", "MISMATCH"))),
                "lost_reports": int(delta("shadow_collection_lost_total")),
                "matches": int(delta("shadow_checks_total", scope="final", axis="value", verdict="MATCH")),
                "mismatches": int(delta("shadow_checks_total", scope="final", axis="value", verdict="MISMATCH")),
                "remote_seconds": round(delta("shadow_remote_http_seconds_sum"), 3),
                "remote_answers": int(delta("shadow_remote_http_seconds_count")),
                "outcomes": {dict(labels)["status"]: int(value - before.get((name, labels), 0))
                             for (name, labels), value in after.items()
                             if name == "shadow_outcomes_total" and value != before.get((name, labels), 0)}}
        return record

    def usage(self):
        """Who used the machine. Tells a slow original from slow databases and a slow driver."""
        target = next((app for app in reversed(self.apps) if app.name == "target" and app.process.poll() is None), None)
        database = subprocess.check_output(["docker", "exec", "pilot-postgres", "cat", "/sys/fs/cgroup/cpu.stat"], text=True)
        return cores(), {"driver": cpu_seconds(self.driver.process), "target": cpu_seconds(target.process) if target else 0,
                         "postgres": int(re.search(r"usage_usec (\d+)", database)[1]) / 1e6}

    def saved_quotes(self):
        rows, ids = map(int, self.sql("select count(*), count(distinct request_id) from saved_quote").split("|"))
        return {"rows": rows, "duplicates": rows - ids}

    def close(self):
        for app in self.apps:
            if app.process.poll() is None:
                app.process.kill()
        self.driver.process.kill()
        for name in self.containers:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)


# The owner's release criterion: with recommended settings, the p95 of originals may rise by this much at most.
P95_LIMIT_MS = 5
# A verdict needs this many pairs. Two copies without Spring Shadow show how far a median strays with fewer: see README.
MIN_PAIRS = 12


def p95_increase(pairs):
    """The median over pairs of blocks that sent the same kind of traffic on the same machine, in milliseconds."""
    return round(statistics.median((tested["latency_us"]["p95"] - control["latency_us"]["p95"]) / 1000
                                   for control, tested in pairs), 3)


def bad(record):
    """Responses that differ from the reference, by kind. Refusals after a requested stop are not among them."""
    return {kind: count for kind, count in record["outcomes"].items() if kind not in ("ok", "unavailable_after_stop")}


def growth(readings):
    """What a process kept between its early and late readings. Every reading follows a garbage collection."""
    third = max(1, len(readings) // 3)
    found = {}
    for key in ("heap", "threads", "files"):
        found[key] = int(statistics.median(r[key] for r in readings[-third:])
                         - statistics.median(r[key] for r in readings[:third]))
    return found


def leaking(readings):
    change = growth(readings)
    # Tomcat keeps up to 100 request threads and opens one file per client connection, so only a larger rise counts.
    return [key for key, limit in (("heap", 24_000_000), ("threads", 120), ("files", 300)) if change[key] > limit]
