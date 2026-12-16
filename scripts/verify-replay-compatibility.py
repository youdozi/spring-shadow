import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
from uuid import uuid4
import xml.etree.ElementTree as ET
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GROUP = "io.github.youdozi"
VERSION = "0.1.3"
CENTRAL = "https://repo.maven.apache.org/maven2/" + GROUP.replace(".", "/")
ARTIFACTS = {
    "shadow-core": ("3585a3b7229c555e775bc7595d3a8d9d0baa562e920e8c4173d1adb352bd9fbe",
                    "local/shadow/Shadow.class"),
    "shadow-spring-boot-starter": ("f9034100d2bb5321d34f2833452e26b0dd584f59983a3db2802e08012480de07",
                                   "local/shadow/boot/RemoteWire.class"),
}
PRIOR_V3_SHA256 = "5a8b557935e0369d540081a49aeb7f9e35d049f24ad586caba95c275e6801aca"
REPORTS = Path("shadow-spring-boot-starter/target/surefire-reports")
HISTORICAL_TESTS = {
    "NestedJsonReplayTest": ("priorTargetGetsNoStructuredPost", "oldTargetStillAcceptsExistingVersionThreeRecords"),
    "ExtendedJsonReplayTest": ("oldTargetRejectsNewContractsBeforeTheSourceSendsTheBody",),
}


def download_release(directory):
    for module, (digest, class_file) in ARTIFACTS.items():
        name = f"{module}-{VERSION}.jar"
        url = f"{CENTRAL}/{module}/{VERSION}/{name}"
        jar = subprocess.check_output(["curl", "--fail", "--silent", "--show-error", "--location", "--max-time", "30", url])
        if hashlib.sha256(jar).hexdigest() != digest:
            raise ValueError(f"Unexpected SHA-256 for {url}")
        path = directory / name
        path.write_bytes(jar)
        with ZipFile(path) as archive:
            coordinates = dict(line.split("=", 1) for line in
                               archive.read(f"META-INF/maven/{GROUP}/{module}/pom.properties").decode().splitlines()
                               if line and not line.startswith("#"))
            if coordinates != {"groupId": GROUP, "artifactId": module, "version": VERSION}:
                raise ValueError(f"Unexpected Maven coordinates for {name}")
            if archive.read(class_file)[:8] != b"\xca\xfe\xba\xbe\x00\x00\x00\x41":
                raise ValueError(f"Expected JDK 21 bytecode in {name}")
        print(f"Verified {GROUP}:{module}:{VERSION}, JDK 21, SHA-256 {digest}", flush=True)


def run_tests(maven, root, tests, *properties):
    environment = os.environ.copy()
    environment["EXTERNAL_REPLAY_TEST_TOKEN"] = uuid4().hex
    environment.pop("SHADOW_NESTED_SAMPLE_DIR", None)
    environment.pop("SHADOW_EXTENDED_SAMPLE_DIR", None)
    return subprocess.run([maven, "-B", "-ntp", "-pl", "shadow-spring-boot-starter", "-am",
                           f"-Dtest={tests}", "-Dsurefire.failIfNoSpecifiedTests=false",
                           *properties, "test"], cwd=root, env=environment).returncode


def report(root, test):
    return ET.parse(root / REPORTS / f"TEST-local.shadow.boot.{test}.xml").getroot()


def verify_prior_v3(maven, archive_path, temporary):
    if hashlib.sha256(archive_path.read_bytes()).hexdigest() != PRIOR_V3_SHA256:
        raise ValueError("Unexpected SHA-256 for the historical nested-JSON source ZIP")
    print(f"Verified historical nested-JSON source ZIP, SHA-256 {PRIOR_V3_SHA256}", flush=True)
    with ZipFile(archive_path) as archive:
        archive.extractall(temporary)
    prior = temporary / "spring-shadow"
    if run_tests(maven, prior, "ExternalJsonReplayTest"):
        return False
    baseline = report(prior, "ExternalJsonReplayTest").find("./properties/property[@name='surefire.test.class.path']")
    selection = ",".join(f"{test}#{'+'.join(methods)}" for test, methods in HISTORICAL_TESTS.items())
    if run_tests(maven, ROOT, selection, f"-Dshadow.replay.baseline.classpath={baseline.attrib['value']}"):
        return False
    return all(completed(ROOT, test, len(methods)) for test, methods in HISTORICAL_TESTS.items())


def completed(root, test, count):
    suite = report(root, test)
    if len(suite.findall("testcase")) == count and suite.get("skipped") == "0":
        return True
    print(f"Expected {count} executed cases for {test}.", flush=True)
    return False


def main():
    parser = argparse.ArgumentParser(description="Verify the published JDK 21 Spring Shadow release against this checkout.")
    parser.add_argument("--maven", default="mvn", help="Maven executable (run with JAVA_HOME set to a JDK 21)")
    parser.add_argument("--prior-v3-source", type=Path, help="historical spring-shadow-nested-json-source.zip")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="shadow-replay-release-") as temporary:
        directory = Path(temporary)
        download_release(directory)
        mixed = run_tests(args.maven, ROOT, "ReplayReleaseCompatibilityIT", "-Dshadow.boot.baseline=4.2.0",
                          f"-Dshadow.replay.release.directory={directory}")
        mixed = mixed == 0 and completed(ROOT, "ReplayReleaseCompatibilityIT", 8)
        if args.prior_v3_source:
            historical = verify_prior_v3(args.maven, args.prior_v3_source, directory)
        else:
            print("Historical v3 TARGET tests require --prior-v3-source.", flush=True)
            historical = True
    return int(not (mixed and historical))


if __name__ == "__main__":
    raise SystemExit(main())
