import argparse
from datetime import timezone
from email.utils import parsedate_to_datetime
from hashlib import file_digest, sha256
import os
from pathlib import Path
import random
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GROUP = "io.github.youdozi"
MODULES = ("shadow-core", "shadow-spring-boot-starter")
CENTRAL = "https://repo.maven.apache.org/maven2"
PLUGIN_PORTAL = "https://plugins.gradle.org/m2"
PLUGIN_RETRY_DELAYS = (5, 15)
REFERENCE_MAX_ATTEMPTS = 3
REFERENCE_WAIT_BUDGET = 60
GRADLE = {
    "3": ("8.14.6", "7988ed071b2a07900e2ec715fca15c6ab72bce6db433af301fa7fa7e9407bd24"),
    "4": ("9.9.4", "b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b"),
}


def maven_project(boot, shadow, web):
    dependencies = (
        (GROUP, MODULES[1], shadow),
        ("org.springframework.boot", web, None),
        ("org.springframework.boot", "spring-boot-starter-validation", None),
    )
    entries = []
    for group, artifact, version in dependencies:
        version_element = f"<version>{version}</version>" if version else ""
        entries.append(f"<dependency><groupId>{group}</groupId>"
                       f"<artifactId>{artifact}</artifactId>{version_element}</dependency>")
    return f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>{boot}</version>
        <relativePath/>
    </parent>
    <groupId>compatibility</groupId>
    <artifactId>shadow-consumer</artifactId>
    <version>1</version>
    <properties><java.version>17</java.version></properties>
    <dependencies>{''.join(entries)}</dependencies>
    <build><plugins><plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
    </plugin></plugins></build>
</project>
"""


def gradle_project(boot, shadow, web, repository):
    shadow_repository = repository.as_uri() if repository else CENTRAL
    return f"""plugins {{
    id 'java'
    id 'org.springframework.boot' version '{boot}'
}}
repositories {{
    exclusiveContent {{
        forRepository {{ maven {{ url = uri('{shadow_repository}') }} }}
        filter {{ includeGroup('{GROUP}') }}
    }}
    mavenCentral()
}}
dependencies {{
    implementation platform('org.springframework.boot:spring-boot-dependencies:{boot}')
    implementation '{GROUP}:{MODULES[1]}:{shadow}'
    implementation 'org.springframework.boot:{web}'
    implementation 'org.springframework.boot:spring-boot-starter-validation'
}}
tasks.withType(JavaCompile).configureEach {{
    options.release = 17
    options.compilerArgs += ['-parameters']
}}
tasks.named('bootJar') {{
    archiveFileName = 'shadow-consumer.jar'
    manifest.attributes('Build-Jdk-Spec': JavaVersion.current().majorVersion)
}}
"""


def gradle_distribution(boot, work):
    version, expected = GRADLE[boot.split(".")[0]]
    distribution = work / f"gradle-{version}"
    if not distribution.exists():
        name = f"gradle-{version}-bin.zip"
        archive = work / name
        subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location",
                        "--retry", "3", "--output", archive,
                        f"https://downloads.gradle.org/distributions/{name}"], check=True)
        with archive.open("rb") as source:
            actual = file_digest(source, "sha256").hexdigest()
        if actual != expected:
            raise AssertionError(f"{name}: expected SHA-256 {expected}, got {actual}")
        subprocess.run(["unzip", "-q", archive, "-d", work], check=True)
        archive.unlink()
    return distribution / "bin/gradle"


def portal_pom_rate_limited(output):
    failures = output.split("* What went wrong:\n")
    if len(failures) != 2 or output.count("FAILURE: Build failed with an exception.") != 1:
        return False
    section = failures[1].split("\n* Try:", 1)[0].strip()
    header = ("A problem occurred configuring root project 'shadow-consumer'.\n"
              "> Could not resolve all artifacts for configuration 'classpath'.\n")
    if not section.startswith(header):
        return False
    causes = []
    for line in section.splitlines()[2:]:
        detail = line.lstrip()
        if detail.startswith("> "):
            causes.append(line)
        elif detail and detail != "Required by:" and not detail.startswith("root project :"):
            return False
    parents = []
    matches = 0
    for index, line in enumerate(causes):
        message = line.lstrip()[2:]
        indent = len(line) - len(line.lstrip())
        while parents and parents[-1][0] >= indent:
            parents.pop()
        is_parent = index + 1 < len(causes) and causes[index + 1].startswith(" " * (indent + 1))
        if is_parent:
            if not message.startswith(("Could not resolve ", "Could not get resource ")):
                return False
            parents.append((indent, message))
            continue
        match = re.fullmatch(rf"Could not GET '{re.escape(CENTRAL)}/([^'\s]+\.pom)'\. "
                             r"Received status code 429 from server: Too Many Requests", message)
        if not match or not parents or parents[-1][1] != f"Could not get resource '{PLUGIN_PORTAL}/{match[1]}'.":
            return False
        matches += 1
    return matches > 0


def run_build(command, app, *, plugin_resolution=False, env=None):
    delays = PLUGIN_RETRY_DELAYS if plugin_resolution else ()
    for attempt, delay in enumerate((*delays, None), 1):
        result = subprocess.run(command, cwd=app, env=env, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode == 0:
            return result.stdout
        print(result.stdout, end="", flush=True)
        if not plugin_resolution or not portal_pom_rate_limited(result.stdout):
            result.check_returncode()
        if delay is None:
            print(f"Plugin Portal → Maven Central POM HTTP 429: retry limit reached ({attempt} attempts).", flush=True)
            result.check_returncode()
        print(f"Plugin Portal → Maven Central POM HTTP 429: waiting {delay}s before "
              f"attempt {attempt + 1}/{len(delays) + 1}.", flush=True)
        time.sleep(delay)


def install_public_maven_app(app, cache, global_settings, central_settings):
    env = os.environ.copy()
    # The runner's MAVEN_ARGS can include -ntp, which suppresses transfer evidence.
    if env.pop("MAVEN_ARGS", None):
        print("Using verifier Maven arguments so transfer evidence stays enabled.", flush=True)
    return run_build(["mvn", "-B", "-C", "-gs", global_settings, "-s", central_settings,
                      f"-Dmaven.repo.local={cache}", "install"], app, env=env)


def reference_retry_after(headers):
    value = (headers.get("Retry-After", "") if headers else "").strip()
    if re.fullmatch(r"[0-9]+", value):
        return float(value)
    try:
        date = parsedate_to_datetime(value)
        if date.tzinfo is None:
            date = date.replace(tzinfo=timezone.utc)
        return max(0, date.timestamp() - time.time())
    except (ValueError, OverflowError):
        return None


def download_central_reference(url):
    remaining = REFERENCE_WAIT_BUDGET
    for attempt in range(1, REFERENCE_MAX_ATTEMPTS + 1):
        try:
            with urllib.request.urlopen(url, timeout=30) as response:
                if response.geturl() != url or response.status != 200:
                    raise AssertionError(f"Expected HTTP 200 directly from {url}")
                return response.read()
        except urllib.error.HTTPError as failure:
            if failure.code != 429 or failure.geturl() != url:
                raise
            if attempt == REFERENCE_MAX_ATTEMPTS:
                print(f"Central reference HTTP 429: retry limit reached ({attempt} attempts).", flush=True)
                raise
            delay = reference_retry_after(failure.headers)
            source = "Retry-After"
            if delay is None:
                cap = 5 * 2 ** (attempt - 1)
                delay = random.uniform(cap / 2, cap)
                source = "backoff"
            if delay > remaining:
                print(f"Central reference HTTP 429: {source} exceeds the remaining {remaining:.3f}s wait budget.",
                      flush=True)
                raise
            failure.close()
            print(f"Central reference HTTP 429: waiting {delay:.3f}s ({source}) before "
                  f"attempt {attempt + 1}/{REFERENCE_MAX_ATTEMPTS} for {url}", flush=True)
            time.sleep(delay)
            remaining -= delay


def published_artifacts(version, directory):
    files = {}
    directory.mkdir()
    for module in MODULES:
        for extension in ("pom", "jar"):
            filename = f"{module}-{version}.{extension}"
            url = f"{CENTRAL}/{GROUP.replace('.', '/')}/{module}/{version}/{filename}"
            target = directory / filename
            target.write_bytes(download_central_reference(url))
            files[(module, extension)] = (url, target)
    return files


def verify_downloads(files, version, cache, output, *, gradle=False):
    tool = "Gradle" if gradle else "Maven"
    for (module, extension), (url, reference) in files.items():
        if gradle:
            root = cache / "caches/modules-2/files-2.1" / GROUP / module / version
            candidates = list(root.glob(f"*/{reference.name}"))
            downloaded = f"Downloading {url} to "
        else:
            root = cache / GROUP.replace(".", "/") / module / version
            candidates = list(root.glob(reference.name))
            downloaded = f"Downloaded from public-central: {url} ("
        if len(candidates) != 1 or not candidates[0].is_file():
            raise AssertionError(f"{tool}: expected one cached file for {url} under {root}; found {candidates}")
        if downloaded not in output:
            raise AssertionError(f"{tool}: {candidates[0]} exists, but the build log has no Central transfer "
                                 f"evidence for {url} (expected {downloaded!r})")
        digest = sha256(reference.read_bytes()).hexdigest()
        actual = sha256(candidates[0].read_bytes()).hexdigest()
        if actual != digest:
            raise AssertionError(f"{tool}: cached SHA-256 {actual} differs from {url} (SHA-256 {digest})")
        print(f"{tool} downloaded {url} (SHA-256 {digest})", flush=True)


def check_libraries(jars):
    for module, jar in jars.items():
        with ZipFile(jar) as archive:
            classes = [entry for entry in archive.namelist() if entry.endswith(".class")]
            if not classes or any(archive.read(entry)[6:8] != b"\x00\x3d" for entry in classes):
                raise AssertionError(f"{module} must contain Java 17 bytecode")


def verify_app_libraries(boot, jar, libraries):
    with ZipFile(jar) as archive:
        names = [Path(entry).name for entry in archive.namelist() if entry.startswith("BOOT-INF/lib/")]
        boot_jars = [name for name in names if name.startswith("spring-boot-")]
        if f"spring-boot-{boot}.jar" not in boot_jars or any(not name.endswith(f"-{boot}.jar") for name in boot_jars):
            raise AssertionError(f"Expected a consistent Spring Boot {boot} runtime: {boot_jars}")
        framework = [name for name in names if re.match(r"spring-(aop|beans|context|core|expression|web|webmvc)-\d", name)]
        versions = {name.rsplit("-", 1)[1].removesuffix(".jar") for name in framework}
        expected_major = "6." if boot.startswith("3.") else "7."
        if len(versions) != 1 or not next(iter(versions)).startswith(expected_major):
            raise AssertionError(f"Unexpected Spring Framework runtime: {framework}")
        for library in libraries.values():
            if archive.read(f"BOOT-INF/lib/{library.name}") != library.read_bytes():
                raise AssertionError(f"Consumer did not package the verified {library.name}")


def verify_app(boot, jar, libraries, runtime_options=()):
    verify_app_libraries(boot, jar, libraries)
    subprocess.run([sys.executable, ROOT / "order-rest-sample/scripts/verify-http.py",
                    "--jar", jar, *runtime_options], check=True)
    print(f"{jar.name} passed HTTP verification with both verified Spring Shadow JARs", flush=True)


def annotation_project(app):
    target = app / "src/main/java/example"
    target.mkdir(parents=True)
    shutil.copy2(ROOT / "scripts/fixtures/annotated-consumer/AnnotationConsumer.java", target)


def verify_annotation_app(boot, jar, libraries):
    verify_app_libraries(boot, jar, libraries)
    java_home = os.environ.get("JAVA_HOME")
    java = Path(java_home) / "bin/java" if java_home else "java"
    for options, differences in (
        ([], "FieldChange[path=totalCents, before=<withheld>, after=<withheld>]"),
        (["--shadow.differences.value-paths[0]=totalCents"], "FieldChange[path=totalCents, before=450, after=480]"),
        (["--shadow.enabled=false"], None),
    ):
        command = [java, "-jar", jar, "--spring.main.web-application-type=none", *options]
        result = subprocess.run(command, check=True, timeout=30, text=True, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT)
        output = result.stdout
        if "quote=450" not in output or "fixture-original-private" in output or "fixture-candidate-private" in output:
            raise AssertionError(f"Expected the original quote and private comparison values:\n{output}")
        if differences:
            if ("status=COMPARED" not in output or "mismatches=1" not in output or differences not in output
                    or "FieldChange[path=account, before=<withheld>, after=<withheld>]" not in output):
                raise AssertionError(f"Expected the configured field differences:\n{output}")
        elif "shadow status=" in output:
            raise AssertionError(f"Expected comparison to be disabled:\n{output}")
    print(f"Annotation consumer on Boot {boot} preserved the result, bounded value output and respected opt-out",
          flush=True)


def main():
    parser = argparse.ArgumentParser(description="Verify staged or published Central artifacts in isolated Boot consumers.")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("bundle", type=Path, nargs="?")
    source.add_argument("--central", action="store_true", help="Resolve both libraries from public Maven Central.")
    parser.add_argument("--shadow-version", required=True)
    parser.add_argument("--annotations", action="store_true", help="Also verify a staged annotation consumer.")
    parser.add_argument("--boot", required=True, action="append")
    parser.add_argument("--maven-settings", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--gradle", action="store_true", help="Also test a Gradle consumer.")
    mode.add_argument("--gradle-only", action="store_true", help="Build only the Gradle consumer.")
    parser.add_argument("--java-major", type=int, choices=(17, 21, 25))
    parser.add_argument("--wrong-java", type=Path, help="Java executable of a different major for the negative check.")
    args = parser.parse_args()
    shadow = args.shadow_version
    library_version = shadow if args.central else shadow.removesuffix("-SNAPSHOT")
    if any(not re.fullmatch(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)", version)
           for version in [library_version, *args.boot]):
        parser.error("Expected X.Y.Z versions (Spring Shadow SNAPSHOT allowed only in staged bundles)")
    if args.central and args.annotations:
        parser.error("--annotations requires a staged bundle")
    if args.central and (not args.gradle or not args.java_major or args.maven_settings):
        parser.error("--central requires --gradle and --java-major and uses its own Maven settings")
    if args.gradle_only and args.java_major is None:
        parser.error("--gradle-only requires --java-major")
    if args.wrong_java and not args.java_major:
        parser.error("--wrong-java requires --java-major")
    if args.java_major and not (args.gradle or args.gradle_only):
        parser.error("--java-major requires a Gradle consumer")
    if args.gradle or args.gradle_only:
        if any(boot.split(".")[0] not in GRADLE for boot in args.boot):
            parser.error("Gradle consumers require Boot 3.x or 4.x")
        if args.java_major == 25 and any(boot.startswith("3.") for boot in args.boot):
            parser.error("Boot 3.x uses Gradle 8, which cannot build on JDK 25")

    runtime_options = []
    if args.java_major:
        java_home = os.environ.get("JAVA_HOME")
        java = Path(java_home) / "bin/java" if java_home else shutil.which("java")
        if not java or not Path(java).is_file():
            parser.error("Set JAVA_HOME to the JDK used to build and run the Gradle consumer")
        runtime_options += ["--java", Path(java).resolve(), "--java-major", str(args.java_major)]
        if args.wrong_java:
            runtime_options += ["--wrong-java", args.wrong_java.resolve()]

    with tempfile.TemporaryDirectory(prefix="shadow-consumer-") as temporary:
        work = Path(temporary)
        repository = work / "repository"
        if args.central:
            references = published_artifacts(shadow, work / "references")
            libraries = {module: references[module, "jar"][1] for module in MODULES}
            global_settings = work / "global-settings.xml"
            global_settings.write_text("<settings/>", encoding="utf-8")
            central_settings = work / "central-settings.xml"
            central_settings.write_text(f"""<settings><mirrors><mirror>
    <id>public-central</id><url>{CENTRAL}</url><mirrorOf>*</mirrorOf>
</mirror></mirrors></settings>""", encoding="utf-8")
        else:
            prefix = GROUP.replace(".", "/")
            libraries = {}
            with ZipFile(args.bundle) as staged:
                for module in MODULES:
                    path = f"{prefix}/{module}/{shadow}/{module}-{shadow}"
                    for extension in (".pom", ".jar"):
                        staged.extract(path + extension, repository)
                    libraries[module] = repository / (path + ".jar")
        check_libraries(libraries)

        for boot in args.boot:
            web = "spring-boot-starter-web" if boot.startswith("3.") else "spring-boot-starter-webmvc"
            app = work / boot
            shutil.copytree(ROOT / "order-rest-sample/src/main", app / "src/main")
            if boot.startswith("3."):
                settings = app / "src/main/resources/application.yml"
                config = settings.read_text(encoding="utf-8")
                config = config.replace("    datatype:\n      enum:\n        fail-on-numbers-for-enums: true",
                                        "      fail-on-numbers-for-enums: true")
                settings.write_text(config, encoding="utf-8")
            quickstart = work / f"annotated-{boot}"
            if args.annotations:
                annotation_project(quickstart)
            if not args.gradle_only:
                (app / "pom.xml").write_text(maven_project(boot, shadow, web), encoding="utf-8")
                print(f"Testing Maven consumer on Spring Boot {boot}", flush=True)
                settings = ["-s", args.maven_settings.resolve()] if args.maven_settings else []
                if args.central:
                    cache = work / f"maven-{boot}"
                    output = install_public_maven_app(app, cache, global_settings, central_settings)
                    verify_downloads(references, shadow, cache, output)
                    jar = cache / "compatibility/shadow-consumer/1/shadow-consumer-1.jar"
                    verify_app(boot, jar, libraries, ["--boot", boot, *runtime_options])
                else:
                    command = ["mvn", "-B", "-ntp", "-C", *settings, f"-Dmaven.repo.local={repository}", "package"]
                    subprocess.run(command, cwd=app, check=True)
                    verify_app(boot, app / "target/shadow-consumer-1.jar", libraries)
                    if args.annotations:
                        shutil.copy2(app / "pom.xml", quickstart)
                        subprocess.run(command, cwd=quickstart, check=True)
                        verify_annotation_app(boot, quickstart / "target/shadow-consumer-1.jar", libraries)
            if args.gradle or args.gradle_only:
                gradle = gradle_distribution(boot, work)
                print(f"Testing {gradle.parents[1].name} consumer on Spring Boot {boot}", flush=True)
                (app / "settings.gradle").write_text("rootProject.name = 'shadow-consumer'\n", encoding="utf-8")
                (app / "build.gradle").write_text(
                    gradle_project(boot, shadow, web, None if args.central else repository), encoding="utf-8")
                cache = work / f"gradle-{boot}-home"
                command = [gradle, "--no-daemon", "--console=plain", "-g", cache,
                           f"-Dmaven.repo.local={work / 'unused-maven-local'}"]
                run_build([*command, "help"], app, plugin_resolution=True)
                output = run_build([*command, *(["--info"] if args.central else []), "bootJar"], app)
                if args.central:
                    verify_downloads(references, shadow, cache, output, gradle=True)
                else:
                    print(output, end="", flush=True)
                verify_app(boot, app / "build/libs/shadow-consumer.jar", libraries,
                           ["--boot", boot, *runtime_options] if runtime_options else ())

                if args.annotations:
                    shutil.copy2(app / "settings.gradle", quickstart)
                    shutil.copy2(app / "build.gradle", quickstart)
                    print(run_build([*command, "bootJar"], quickstart), end="", flush=True)
                    verify_annotation_app(boot, quickstart / "build/libs/shadow-consumer.jar", libraries)


if __name__ == "__main__":
    main()
