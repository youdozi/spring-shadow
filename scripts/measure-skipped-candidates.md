# Measure skipped candidates

These programs produced the valid-comparison tables in the 0.10.0, 0.10.1 and 0.10.2 release notes. Required CI does
not run them, and the library JARs do not contain them. Use Linux: timers on macOS wake later, which moves the
conditions near a deadline.

## 0.10.2

At the tag `v0.10.2`, `checkout` is the library built from that source. `run-shadow-skips.py` downloads the older JARs,
checks their SHA-256 and prints the table.

```bash
./mvnw -B -pl shadow-core package -DskipTests
versions="--version 0.9.1 --version 0.10.1 --version checkout"
python3 scripts/run-shadow-skips.py $versions --group release --runs 8 --out /tmp/skips-release
python3 scripts/run-shadow-skips.py $versions --group grid --sampler fixed --runs 2 --shard 0/8 --out /tmp/skips-grid-0
python3 scripts/run-shadow-skips.py $versions --group mixed --runs 3 --shard 0/3 --out /tmp/skips-mixed-0
python3 scripts/run-shadow-skips.py $versions --group random --seed 1 --shard 0/8 --out /tmp/skips-random-0
```

Run every shard, preferably on separate machines. `--condition` measures a load of your own.

## 0.10.0 and 0.10.1

```bash
out=/tmp/skips-old; central=https://repo.maven.apache.org/maven2
mkdir -p "$out/classes"
fetch() { curl -fsSL --retry 8 --retry-all-errors -o "$out/${1##*/}" "$central/$1"; }
for module in api context; do
  fetch "io/opentelemetry/opentelemetry-$module/1.68.0/opentelemetry-$module-1.68.0.jar"
done
for version in 0.9.1 0.10.0 0.10.1; do
  fetch "io/github/youdozi/shadow-core/$version/shadow-core-$version.jar"
done
classpath() { echo "$out/classes:$out/shadow-core-$1.jar:$(ls "$out"/opentelemetry-*.jar | paste -sd: -)"; }
javac -cp "$(classpath 0.9.1)" -d "$out/classes" scripts/QueueExperiment.java scripts/IdleExperiment.java

# Bursts and expiring candidates: compare two versions at a time, each on two CPUs of its own.
queue() {
  taskset -c 0,1 java "${@:2}" -Dbuild="$1" -cp "$(classpath "$1")" QueueExperiment $mode 30 3 \
    > "$out/$mode-$1.jsonl" &
  taskset -c 2,3 java "${@:2}" -Dbuild=0.10.1 -cp "$(classpath 0.10.1)" QueueExperiment $mode 30 3 \
    > "$out/$mode-0.10.1.jsonl" &
  wait
}
mode=matrix; queue 0.9.1 -Ddeadlines=100 -Dcandidates=30,40   # also 10,20, and -Ddeadlines=250
mode=varied; queue 0.9.1
mode=stale; queue 0.9.1

# Skipped candidates below capacity and in overload (0.10.1), three versions side by side.
idle() {
  for version in 0.9.1 0.10.0 0.10.1; do
    java -Dbuild=$version -cp "$(classpath $version)" IdleExperiment 40 5 "$@" > "$out/idle-$version.jsonl" &
  done
  wait
}
idle 250:225:200:1 250:230:200:1 250:230:1000:2 250:200:200:1 250:230:333:1 250:300x60+10:200:1
idle 250:230:100:1 250:230:20:1 250:300x40+10:100:1 250:300x20+10:50:1 250:240x50+60:100:1 250:100:45:1 \
  250:200:80:1:10@20 250:400:100:1:10@20
```

Each line is one run with `valid_percent`. The tables show the mean over the runs of a condition. Use `0.10.0` instead of
`0.9.1` as the first argument of `queue` for the other comparison. Another call overwrites the earlier files.
