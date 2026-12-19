import argparse
import hashlib
import os
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

GROUP = "io.github.youdozi"
MODULES = ("shadow-core", "shadow-spring-boot-starter")
SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar")
HASHES = ("md5", "sha1", "sha256", "sha512")
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
LICENSE = "META-INF/LICENSE"
VERSION = re.compile(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")


def source_ref(version):
    return ("main", "refs/heads/main") if version.endswith("-SNAPSHOT") else (f"v{version}", f"v{version}")


def candidates(version):
    for module in MODULES:
        for suffix in SUFFIXES:
            yield module, suffix, f"io/github/youdozi/{module}/{version}/{module}-{version}{suffix}"


def pom_text(model, field):
    return model.findtext(f"m:{field}", namespaces=NS)


def validate_pom(content, module, version):
    model = ET.fromstring(content)
    tree, tag = source_ref(version)
    fields = {
        "groupId": GROUP,
        "artifactId": module,
        "version": version,
        "name": None,
        "description": None,
        "url": "https://github.com/youdozi/spring-shadow",
        "licenses/m:license/m:name": "MIT License",
        "licenses/m:license/m:url": "https://opensource.org/license/mit",
        "developers/m:developer/m:id": "youdozi",
        "scm/m:connection": "scm:git:https://github.com/youdozi/spring-shadow.git",
        "scm/m:developerConnection": "scm:git:ssh://git@github.com/youdozi/spring-shadow.git",
        "scm/m:url": f"https://github.com/youdozi/spring-shadow/tree/{tree}",
        "scm/m:tag": tag,
    }
    for field, expected in fields.items():
        value = pom_text(model, field)
        if not value or (expected is not None and value != expected):
            raise ValueError(f"{module} has invalid POM metadata for {field}")
    for field in ("parent", "repositories", "pluginRepositories", "dependencyManagement", "build"):
        if model.find(f"m:{field}", NS) is not None:
            raise ValueError(f"{module} has unexpected POM element {field}")
    if b"${" in content or b"local.shadow" in content:
        raise ValueError(f"{module} POM contains unresolved properties or local coordinates")
    dependencies = model.findall("m:dependencies/m:dependency", NS)
    if any(not pom_text(dep, "version") for dep in dependencies):
        raise ValueError(f"{module} has an unversioned dependency")
    if module == MODULES[1]:
        core = [dep for dep in dependencies if pom_text(dep, "artifactId") == MODULES[0]]
        if len(core) != 1 or any(
            pom_text(core[0], field) != expected
            for field, expected in (("groupId", GROUP), ("version", version), ("scope", "compile"))
        ):
            raise ValueError("Starter must depend on the Central build of Core")


def prepare(version):
    root = Path("pom.xml")
    content = root.read_text()
    content = re.sub(
        r"(?s)<modules>.*?</modules>",
        "<modules>\n" + "".join(f"        <module>{m}</module>\n" for m in MODULES) + "    </modules>",
        content,
        count=1,
    )
    tree, tag = source_ref(version)
    content = content.replace(
        "        <url>https://github.com/youdozi/spring-shadow</url>\n    </scm>",
        f"        <url>https://github.com/youdozi/spring-shadow/tree/{tree}</url>\n"
        f"        <tag>{tag}</tag>\n    </scm>",
    )
    root.write_text(content)
    for pom in (root, *(Path(module) / "pom.xml" for module in MODULES)):
        pom.write_text(pom.read_text().replace("<groupId>local.shadow</groupId>", f"<groupId>{GROUP}</groupId>"))


def stage(version, output):
    license_bytes = Path("LICENSE").read_bytes()
    with ZipFile(output, "x", compression=ZIP_DEFLATED) as bundle:
        for module, suffix, name in candidates(version):
            target = Path(module) / "target"
            pom = (target / "central.pom").read_bytes()
            validate_pom(pom, module, version)
            if suffix == ".pom":
                bundle.writestr(name, pom)
                continue
            jar = target / Path(name).name
            with ZipFile(jar) as archive:
                if archive.testzip() is not None or len(set(archive.namelist())) != len(archive.namelist()):
                    raise ValueError(f"Invalid archive {jar}")
                if suffix == ".jar":
                    if (archive.read(LICENSE) != license_bytes
                            or archive.read(f"META-INF/maven/{GROUP}/{module}/pom.xml") != pom):
                        raise ValueError(f"Incorrect license or embedded POM in {jar}")
                elif suffix == "-sources.jar":
                    source = Path(module) / "src/main/java"
                    files = {path.relative_to(source).as_posix(): path for path in source.rglob("*.java")}
                    if set(files) != {entry for entry in archive.namelist() if entry.endswith(".java")}:
                        raise ValueError(f"Unexpected source entries in {jar}")
                    if any(archive.read(entry) != path.read_bytes() for entry, path in files.items()):
                        raise ValueError(f"Source mismatch in {jar}")
                elif "index.html" not in archive.namelist():
                    raise ValueError(f"Missing generated documentation in {jar}")
                if LICENSE in archive.namelist():
                    if archive.read(LICENSE) != license_bytes:
                        raise ValueError(f"Incorrect license in {jar}")
                    bundle.write(jar, name)
                    continue
                licensed = Path(tempfile.mkdtemp(dir=target)) / jar.name
                try:
                    with ZipFile(licensed, "x", compression=ZIP_DEFLATED) as result:
                        for entry in archive.infolist():
                            result.writestr(entry, archive.read(entry))
                        entry = archive.infolist()[0]
                        result.writestr(ZipInfo(LICENSE, entry.date_time), license_bytes, ZIP_DEFLATED)
                    bundle.write(licensed, name)
                finally:
                    shutil.rmtree(licensed.parent)


def signing_key(gpg, dry_run):
    if dry_run:
        gpg("--passphrase", "", "--quick-generate-key", "Spring Shadow dry run", "ed25519", "sign", "1d")
        listing = gpg("--with-colons", "--list-secret-keys", stdout=subprocess.PIPE).stdout.decode()
        return next(line.split(":")[9] for line in listing.splitlines() if line.startswith("fpr:")), b""
    key = os.environ.pop("CENTRAL_GPG_PRIVATE_KEY", "")
    passphrase = os.environ.pop("CENTRAL_GPG_PASSPHRASE", "")
    fingerprint = os.environ.get("CENTRAL_GPG_FINGERPRINT", "").upper()
    if not key or not passphrase or not re.fullmatch(r"[A-F0-9]{40}|[A-F0-9]{64}", fingerprint):
        raise ValueError("Configure the Central signing key, passphrase and full signing fingerprint")
    if "\n" in passphrase or "\r" in passphrase:
        raise ValueError("The signing passphrase must fit on one line")
    gpg("--quiet", "--import", input=key.encode(), stderr=subprocess.DEVNULL)
    return fingerprint, passphrase.encode()


def sign(version, unsigned, output, dry_run):
    expected = {name for _, _, name in candidates(version)}
    with tempfile.TemporaryDirectory() as temporary, ZipFile(unsigned) as source:
        if sorted(source.namelist()) != sorted(expected):
            raise ValueError("Unsigned archive does not contain the exact Central artifact list")
        if sum(info.file_size for info in source.infolist()) > 100 * 1024 * 1024:
            raise ValueError("Unsigned artifacts exceed the release size limit")

        def gpg(*args, **kwargs):
            return subprocess.run(
                ["gpg", "--homedir", temporary, "--batch", "--no-tty", "--pinentry-mode", "loopback", *args],
                check=True, **kwargs,
            )

        fingerprint, passphrase = signing_key(gpg, dry_run)
        try:
            with ZipFile(output, "x", compression=ZIP_DEFLATED) as bundle:
                for module, suffix, name in candidates(version):
                    content = source.read(name)
                    if suffix == ".pom":
                        validate_pom(content, module, version)
                    artifact = Path(temporary) / Path(name).name
                    artifact.write_bytes(content)
                    signature = artifact.with_suffix(artifact.suffix + ".asc")
                    gpg("--passphrase-fd", "0", "--local-user", f"{fingerprint}!", "--armor", "--detach-sign",
                        "--output", signature, artifact, input=passphrase + b"\n")
                    gpg("--verify", signature, artifact, stderr=subprocess.DEVNULL)
                    bundle.writestr(name, content)
                    bundle.write(signature, f"{name}.asc")
                    for algorithm in HASHES:
                        bundle.writestr(f"{name}.{algorithm}", hashlib.new(
                            algorithm, content, usedforsecurity=False
                        ).hexdigest())
            entries = expected | {f"{name}.{ext}" for name in expected for ext in ("asc", *HASHES)}
            with ZipFile(output) as bundle:
                if sorted(bundle.namelist()) != sorted(entries) or bundle.testzip() is not None:
                    raise ValueError("Signed bundle failed ZIP verification")
        finally:
            subprocess.run(["gpgconf", "--homedir", temporary, "--kill", "gpg-agent"], check=False)
    print(f"Verified {len(entries)} entries, including {len(expected)} detached signatures")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("prepare").add_argument("version")
    stage_command = commands.add_parser("stage")
    stage_command.add_argument("version")
    stage_command.add_argument("output", type=Path)
    sign_command = commands.add_parser("sign")
    sign_command.add_argument("version")
    sign_command.add_argument("unsigned", type=Path)
    sign_command.add_argument("output", type=Path)
    sign_command.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    allow_snapshot = args.command != "sign" or args.dry_run
    version = args.version.removesuffix("-SNAPSHOT") if allow_snapshot else args.version
    if not VERSION.fullmatch(version):
        parser.error("Expected a Maven X.Y.Z version (SNAPSHOT allowed for staging and dry runs)")
    if args.command == "prepare":
        prepare(args.version)
    elif args.command == "stage":
        stage(args.version, args.output)
    else:
        sign(args.version, args.unsigned, args.output, args.dry_run)


if __name__ == "__main__":
    main()
