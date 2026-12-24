"""Runs the REMOTE pair for one version and JDK, and reads the packet times. Packet contents are never captured."""
import os, re, secrets, statistics, subprocess, sys, time

PORT = "18090"


def packets(path):
    """Gaps inside each exchange. A client sends a request, the server answers with one or more segments."""
    flows, gaps = {}, {"request_first_to_last": [], "request_last_to_response_first": [], "response_first_to_last": []}
    held = {"acknowledged_just_before": 0, "slow": 0}
    pattern = re.compile(r"^(\d+\.\d+) IP 127\.0\.0\.1\.(\d+) > 127\.0\.0\.1\.(\d+): tcp (\d+)", re.M)

    def finish(f):
        if f["q"] and f["r"]:
            gaps["request_first_to_last"].append(f["q"][-1] - f["q"][0])
            gaps["request_last_to_response_first"].append(f["r"][0] - f["q"][-1])
            gaps["response_first_to_last"].append(f["r"][-1] - f["r"][0])
            if f["r"][-1] - f["r"][0] > .02:
                held["slow"] += 1
                # Was the late segment released by an acknowledgement from the client?
                held["acknowledged_just_before"] += any(0 <= f["r"][-1] - ack < .001 for ack in f["a"])

    for at, source, destination, size in pattern.findall(open(path).read()):
        at, size, client = float(at), int(size), destination == PORT
        flow = flows.setdefault(source if client else destination, {"q": [], "r": [], "a": []})
        if client and size:
            if flow["r"]:
                finish(flow)
                flow.update(q=[], r=[], a=[])
            flow["q"].append(at)
        elif client:
            flow["a"].append(at)
        elif size:
            flow["r"].append(at)
    for flow in flows.values():
        finish(flow)
    lines = []
    for name, values in gaps.items():
        if values:
            values = sorted(v * 1000 for v in values)
            lines.append(f"  PACKETS {name}: n={len(values)} p50={statistics.median(values):.2f}ms p95={values[len(values) * 95 // 100]:.2f}ms "
                         f"over20ms={sum(v > 20 for v in values)}")
    lines.append(f"  PACKETS response delays over 20 ms: {held}")
    return "\n".join(lines)


def main(label, java, target_jar, source_jar, *jvm):
    env = {**os.environ, "SHADOW_TARGET_TOKEN": secrets.token_hex(32)}
    common = ["--shadow.enabled=true", "--shadow.mode=REMOTE", f"--shadow.target.port={PORT}",
              "--spring.main.keep-alive=true", "--spring.main.banner-mode=off"]
    print("CONFIG", label, *jvm, flush=True)
    target = subprocess.Popen([java, "-Xmx256m", *jvm, "-jar", target_jar, *common, "--shadow.role=TARGET"], env=env, stdout=subprocess.DEVNULL)
    time.sleep(5)
    # 60 bytes hold the link, IP and TCP headers only.
    with open("packets.txt", "w") as out:
        dump = subprocess.Popen(["sudo", "tcpdump", "-i", "lo", "-tt", "-n", "-q", "-l", "-s", "60", "tcp", "port", PORT],
                                stdout=out, stderr=subprocess.DEVNULL)
        source = subprocess.Popen([java, "-Xmx256m", "-jar", source_jar, *common, "--shadow.role=SOURCE"], env=env, stdout=subprocess.PIPE, text=True)
        results = 0
        for line in source.stdout:
            if line.startswith("RESULT"):
                print(" ", line.strip(), flush=True)
                results += 1
                if results == 4:
                    break
        source.kill()
        subprocess.run(["sudo", "pkill", "tcpdump"])
        dump.wait(10)
    target.kill()
    target.wait()
    source.wait()
    print(packets("packets.txt"), flush=True)
    assert results == 4, "the source stopped early"


main(*sys.argv[1:])
