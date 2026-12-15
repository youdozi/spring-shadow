#!/usr/bin/env python3
import argparse
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Verify Shadow sampling and export synthetic spans locally")
    parser.add_argument("--maven", default="mvn", help="Maven executable")
    parser.add_argument("--out", type=Path, required=True, help="Local evidence directory outside the project")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    output = args.out.resolve()
    if output == root or root in output.parents:
        parser.error("--out must be outside the project")
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run([
        args.maven, "-B", "-pl", "shadow-spring-boot-starter", "-am",
        "-Dtest=RequestSamplingTest,ShadowTraceVerificationTest",
        "-Dsurefire.failIfNoSpecifiedTests=false",
        f"-Dshadow.trace.evidence={output}", "test",
    ], cwd=root, check=True)


if __name__ == "__main__":
    main()
