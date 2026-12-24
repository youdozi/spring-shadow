"""Logs when this CPU did not run a thread that only sleeps for 2 ms. A gap here means the machine stalled."""
import os, sys, time
cpu = int(sys.argv[1])
os.sched_setaffinity(0, {cpu})
with open(sys.argv[2], "w", buffering=1) as out:
    print(f"started {time.time():.3f}", file=out)
    last = time.monotonic_ns()
    while True:
        time.sleep(.002)
        now = time.monotonic_ns()
        if now - last > 10_000_000:
            print(f"{time.time():.4f} mono_ns={now} gap_ms={(now - last) / 1e6:.1f}", file=out)
        last = now
