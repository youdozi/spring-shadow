import base64
import json
import os
import sys
import time
import urllib.error
import uuid
from pathlib import Path

from bundle import GROUP, candidates
from release import RateLimitBudget, github, request, require, verify_release

PORTAL = "https://central.sonatype.com/api/v1/publisher"
MAVEN = "https://repo.maven.apache.org/maven2"
RECORD_ENVIRONMENT = "maven-central-upload-record"
DEPLOYMENT_NAME = "spring-shadow-{version}"


def published_files(version, rate_limit):
    present = []
    missing = []
    for _, _, filename in candidates(version):
        for extension in ("", ".asc", ".md5", ".sha1"):
            path = filename + extension
            try:
                request(f"{MAVEN}/{path}", method="HEAD", headers={"Cache-Control": "no-cache"},
                        retry=True, rate_limit=rate_limit)
            except urllib.error.HTTPError as error:
                if error.code != 404:
                    raise
                missing.append(path)
            else:
                present.append(path)
    return present, missing


def find_upload_record(tag):
    records = github(f"/deployments?ref={tag}&environment={RECORD_ENVIRONMENT}&per_page=2")
    require(len(records) <= 1, "Multiple upload records exist. Inspect repository deployments.")
    return records[0] if records else None


def reserve_upload(tag, sha):
    record = github("/deployments", {
        "ref": tag,
        "environment": RECORD_ENVIRONMENT,
        "task": "publish:maven-central",
        "auto_merge": False,
        "required_contexts": [],
        "description": f"Maven Central upload for {tag}",
    })
    require(record["sha"] == sha, "Tag moved before the Central upload")
    return int(record["id"])


def record_state(record_id, state, description):
    github(f"/deployments/{record_id}/statuses", {
        "state": state, "description": description, "auto_inactive": False,
    })


def credentials():
    user = os.environ.pop("CENTRAL_PORTAL_USERNAME", "")
    password = os.environ.pop("CENTRAL_PORTAL_PASSWORD", "")
    require(user and password, "Configure the Central Portal token username and password")
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    return {"Authorization": f"Bearer {token}"}


def portal_upload(bundle, version, headers):
    boundary = uuid.uuid4().hex
    field = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="bundle"; filename="central-bundle.zip"\r\n'
        "Content-Type: application/octet-stream\r\n\r\n"
    ).encode()
    body = field + bundle.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    name = DEPLOYMENT_NAME.format(version=version)
    response = request(
        f"{PORTAL}/upload?name={name}&publishingType=AUTOMATIC",
        method="POST", headers={**headers, "Content-Type": f"multipart/form-data; boundary={boundary}"}, data=body,
    )
    return str(uuid.UUID(response.decode().strip()))


def portal_status(deployment_id, headers, rate_limit):
    return json.loads(request(
        f"{PORTAL}/status?id={deployment_id}", method="POST", headers=headers, data=b"",
        retry=True, rate_limit=rate_limit,
    ))


def verify_published(version, deployment_id, headers, rate_limit):
    deadline = time.monotonic() + 20 * 60
    while time.monotonic() < deadline:
        response = portal_status(deployment_id, headers, rate_limit)
        require(response["deploymentId"] == deployment_id, "Publisher Portal returned a different deployment ID")
        state = response["deploymentState"]
        print(f"Central deployment {deployment_id}: {state}", flush=True)
        if state == "PUBLISHED":
            expected = {f"pkg:maven/{GROUP}/{module}@{version}" for module, _, _ in candidates(version)}
            require(set(response["purls"]) == expected, "Published coordinates differ from the requested pair")
            break
        require(state in {"PENDING", "VALIDATING", "VALIDATED", "PUBLISHING"},
                f"Central deployment {deployment_id} stopped in state {state}. Inspect the Portal deployment.")
        time.sleep(15)
    else:
        raise ValueError(f"Timed out waiting for Central deployment {deployment_id}. A rerun resumes status checks.")

    deadline = time.monotonic() + 5 * 60
    while time.monotonic() < deadline:
        _, missing = published_files(version, rate_limit)
        if not missing:
            print(f"Both io.github.youdozi:{version} artifacts and their sidecars are available from Central.")
            return
        time.sleep(15)
    raise ValueError(f"Central deployment {deployment_id} is published but its files are still propagating.")


def publish(bundle):
    rate_limit = RateLimitBudget()
    version = os.environ["CENTRAL_VERSION"]
    sha = os.environ["CENTRAL_SHA"]
    release_id = int(os.environ["CENTRAL_RELEASE_ID"])
    tag = verify_release(release_id, sha)
    require(tag == f"v{version}", "Release version changed")
    record = find_upload_record(tag)
    if record:
        require(record["sha"] == sha, "Release tag has an upload record for a different commit")
        record_id = int(record["id"])
        statuses = github(f"/deployments/{record_id}/statuses?per_page=1")
        if statuses and statuses[0]["description"].startswith("Portal deployment "):
            deployment_id = str(uuid.UUID(statuses[0]["description"].removeprefix("Portal deployment ")))
            verify_published(version, deployment_id, credentials(), rate_limit)
            record_state(record_id, "success", f"Portal deployment {deployment_id}")
            return version

    present, missing = published_files(version, rate_limit)
    if not missing:
        print(f"Both release artifacts for {tag} already exist in Maven Central.")
        return
    require(not present, f"Central contains part of {tag} ({len(missing)} files missing). Inspect before proceeding.")
    require(record is None,
            f"Upload outcome is unknown for {tag}. Find {DEPLOYMENT_NAME.format(version=version)} in the Central Portal.")
    headers = credentials()
    record_id = reserve_upload(tag, sha)
    try:
        deployment_id = portal_upload(bundle, version, headers)
    except (OSError, ValueError) as error:
        raise ValueError(
            f"Upload once attempted for {tag}; inspect the Central Portal before any recovery. "
            f"GitHub upload record {record_id} prevents a repeat."
        ) from error

    print(f"Central deployment ID: {deployment_id}", flush=True)
    record_state(record_id, "in_progress", f"Portal deployment {deployment_id}")
    verify_published(version, deployment_id, headers, rate_limit)
    record_state(record_id, "success", f"Portal deployment {deployment_id}")
    return version


if __name__ == "__main__":
    published_version = publish(Path(sys.argv[1]))
    if published_version and "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
            output.write(f"published_version={published_version}\n")
