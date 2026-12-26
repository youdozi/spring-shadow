import argparse
import hashlib
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
from uuid import uuid4
import xml.etree.ElementTree as ET
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("compatibility", ROOT / "scripts/verify-compatibility.py")
compatibility = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(compatibility)
GROUP = "io.github.youdozi"
CENTRAL = "https://repo.maven.apache.org/maven2/" + GROUP.replace(".", "/")
CLASSES = {"shadow-core": "local/shadow/Shadow.class",
           "shadow-spring-boot-starter": "local/shadow/boot/RemoteWire.class"}
# Class file major version (JDK) and SHA-256 of each published JAR.
RELEASES = {
    "0.1.3": (21, {
        "shadow-core": "3585a3b7229c555e775bc7595d3a8d9d0baa562e920e8c4173d1adb352bd9fbe",
        "shadow-spring-boot-starter": "f9034100d2bb5321d34f2833452e26b0dd584f59983a3db2802e08012480de07"}),
    "0.9.1": (17, {
        "shadow-core": "4c28defae8a5faacd80b641f12a56138b6ab2e2d6e9ca86ac7ccc917ec90742a",
        "shadow-spring-boot-starter": "cffc3fd9bfb538eb2531e838c7671ca8f3d4917dff47887b47ae02a9b4e81163"}),
    "0.10.2": (17, {
        "shadow-core": "8769b063e644d54d0ce8a678b866c8d1bc71d55d53ce32020eaeb4065f1602b1",
        "shadow-spring-boot-starter": "d78a3aab98a4a6ee14486aa417f6b97c75d8baf3f7e8f203d98bbaa70313da7a"}),
}
PRIOR_V3_SHA256 = "5a8b557935e0369d540081a49aeb7f9e35d049f24ad586caba95c275e6801aca"
REPORTS = Path("shadow-spring-boot-starter/target/surefire-reports")
HISTORICAL_TESTS = {
    "NestedJsonReplayTest": ("priorTargetGetsNoStructuredPost", "oldTargetStillAcceptsExistingVersionThreeRecords"),
    "ExtendedJsonReplayTest": ("oldTargetRejectsNewContractsBeforeTheSourceSendsTheBody",),
}


def download_release(directory, version):
    java, digests = RELEASES[version]
    for module, digest in digests.items():
        name = f"{module}-{version}.jar"
        url = f"{CENTRAL}/{module}/{version}/{name}"
        jar = compatibility.download_central_reference(url)
        if hashlib.sha256(jar).hexdigest() != digest:
            raise ValueError(f"Unexpected SHA-256 for {url}")
        path = directory / name
        path.write_bytes(jar)
        with ZipFile(path) as archive:
            coordinates = dict(line.split("=", 1) for line in
                               archive.read(f"META-INF/maven/{GROUP}/{module}/pom.properties").decode().splitlines()
                               if line and not line.startswith("#"))
            if coordinates != {"groupId": GROUP, "artifactId": module, "version": version}:
                raise ValueError(f"Unexpected Maven coordinates for {name}")
            if archive.read(CLASSES[module])[:8] != b"\xca\xfe\xba\xbe" + (java + 44).to_bytes(4, "big"):
                raise ValueError(f"Expected JDK {java} bytecode in {name}")
        print(f"Verified {GROUP}:{module}:{version}, JDK {java}, SHA-256 {digest}", flush=True)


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
    parser = argparse.ArgumentParser(description="Verify published Spring Shadow releases against this checkout.")
    parser.add_argument("--maven", default="mvn", help="Maven executable (run with JAVA_HOME set to a JDK 21)")
    parser.add_argument("--prior-v3-source", type=Path, help="historical spring-shadow-nested-json-source.zip")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="shadow-replay-release-") as temporary:
        directory = Path(temporary)
        mixed = True
        for version in RELEASES:
            download_release(directory, version)
            code = run_tests(args.maven, ROOT, "ReplayReleaseCompatibilityIT", "-Dshadow.boot.baseline=4.2.0",
                             f"-Dshadow.replay.release.directory={directory}",
                             f"-Dshadow.replay.release.version={version}")
            mixed = code == 0 and completed(ROOT, "ReplayReleaseCompatibilityIT", 8) and mixed
        if args.prior_v3_source:
            historical = verify_prior_v3(args.maven, args.prior_v3_source, directory)
        else:
            print("Historical v3 TARGET tests require --prior-v3-source.", flush=True)
            historical = True
    return int(not (mixed and historical))


if __name__ == "__main__":
    raise SystemExit(main())
