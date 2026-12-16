import argparse
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GROUP = "io.github.youdozi"
MODULES = ("shadow-core", "shadow-spring-boot-starter")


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
    return f"""plugins {{
    id 'java'
    id 'org.springframework.boot' version '{boot}'
}}
repositories {{
    exclusiveContent {{
        forRepository {{ maven {{ url = uri('{repository.as_uri()}') }} }}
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
tasks.named('bootJar') {{ archiveFileName = 'shadow-consumer.jar' }}
"""


def check_libraries(jars):
    for module, jar in jars.items():
        with ZipFile(jar) as archive:
            classes = [entry for entry in archive.namelist() if entry.endswith(".class")]
            if not classes or any(archive.read(entry)[6:8] != b"\x00\x3d" for entry in classes):
                raise AssertionError(f"{module} must contain Java 17 bytecode")


def verify_app(boot, jar, libraries):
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
                raise AssertionError(f"Consumer did not package the staged {library.name}")
    subprocess.run([sys.executable, ROOT / "order-rest-sample/scripts/verify-http.py",
                    "--jar", jar], check=True)


def main():
    parser = argparse.ArgumentParser(description="Verify a standalone Central bundle in isolated Boot consumers.")
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--shadow-version", required=True)
    parser.add_argument("--boot", required=True, action="append")
    parser.add_argument("--maven-settings", type=Path)
    parser.add_argument("--gradle", action="store_true")
    args = parser.parse_args()
    shadow = args.shadow_version
    if any(not re.fullmatch(r"\d+\.\d+\.\d+", version) for version in [shadow, *args.boot]):
        parser.error("Expected stable X.Y.Z versions")

    with tempfile.TemporaryDirectory(prefix="shadow-consumer-") as temporary:
        work = Path(temporary)
        repository = work / "repository"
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
            (app / "pom.xml").write_text(maven_project(boot, shadow, web), encoding="utf-8")
            print(f"Testing Maven consumer on Spring Boot {boot}", flush=True)
            settings = ["-s", args.maven_settings.resolve()] if args.maven_settings else []
            subprocess.run(["mvn", "-B", "-ntp", "-C", *settings,
                            f"-Dmaven.repo.local={repository}", "package"], cwd=app, check=True)
            verify_app(boot, app / "target/shadow-consumer-1.jar", libraries)
            if args.gradle:
                print(f"Testing Gradle consumer on Spring Boot {boot}", flush=True)
                (app / "settings.gradle").write_text("rootProject.name = 'shadow-consumer'\n", encoding="utf-8")
                (app / "build.gradle").write_text(gradle_project(boot, shadow, web, repository), encoding="utf-8")
                subprocess.run(["gradle", "--no-daemon", "--console=plain", "-g", work / "gradle",
                                "bootJar"], cwd=app, check=True)
                verify_app(boot, app / "build/libs/shadow-consumer.jar", libraries)


if __name__ == "__main__":
    main()
