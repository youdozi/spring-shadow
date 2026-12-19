import base64
import json
import os
import random
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from pathlib import Path
from xml.etree import ElementTree as ET

from bundle import VERSION, pom_text

REPOSITORY = "youdozi/spring-shadow"
API = f"https://api.github.com/repos/{REPOSITORY}"
BUILD_WORKFLOW = ".github/workflows/central-build.yml"
CI_WORKFLOW_ID = 455036391
CI_WORKFLOW = ".github/workflows/ci.yml"
SHA = re.compile(r"[a-f0-9]{40}")
RETRYABLE = {408, 500, 502, 503, 504}
RATE_LIMIT_WAIT_SECONDS = 60
RELEASE_POLL_DELAYS = (1, 2, 4, 8, 16)
HTTP_DATE = re.compile(
    r"(?:[A-Za-z]{3}, [0-9]{2} [A-Za-z]{3} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT"
    r"|[A-Za-z]+, [0-9]{2}-[A-Za-z]{3}-(?P<short_year>[0-9]{2}) [0-9]{2}:[0-9]{2}:[0-9]{2} GMT"
    r"|[A-Za-z]{3} [A-Za-z]{3} (?: [0-9]|[0-9]{2}) [0-9]{2}:[0-9]{2}:[0-9]{2} [0-9]{4})"
)


class RejectRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


HTTP = urllib.request.build_opener(RejectRedirect())


def retry_after(value):
    if value is None:
        return None
    value = value.strip()
    if value.isascii() and value.isdecimal():
        return float(value)
    match = HTTP_DATE.fullmatch(value)
    if match is None:
        return None
    now = time.time()
    if match["short_year"] is not None:
        # HTTP gives recipients a rolling 50-year window for the obsolete two-digit year.
        current = datetime.fromtimestamp(now, timezone.utc)
        cutoff = current.year + 50
        year = cutoff - (cutoff - int(match["short_year"])) % 100
        start, end = match.span("short_year")
        value = value[:start] + str(year) + value[end:]
    try:
        date = parsedate_to_datetime(value)
        if match["short_year"] is not None and date.year == cutoff:
            if date.timetuple()[1:6] > current.timetuple()[1:6]:
                date = date.replace(year=date.year - 100)
    except (ValueError, OverflowError):
        return None
    if date.tzinfo is None:
        date = date.replace(tzinfo=timezone.utc)
    return max(0, date.timestamp() - now)


class RateLimitBudget:
    def __init__(self):
        self.remaining = RATE_LIMIT_WAIT_SECONDS

    def wait(self, request, error, attempt, attempts):
        target = f"{request.get_method()} {urllib.parse.urlsplit(request.full_url).hostname}"
        value = error.headers.get("Retry-After") if error.headers else None
        delay = retry_after(value)
        if attempt + 1 == attempts:
            wait = (f"Wait at least {delay:.3f}s (Retry-After) before resuming."
                    if delay is not None else "Wait for the rate limit to clear before resuming.")
            print(f"HTTP 429 for {target}. Retry limit reached ({attempts} attempts). {wait}",
                  file=sys.stderr, flush=True)
            return False
        source = "Retry-After"
        if delay is None:
            delay = random.uniform(2 ** attempt, 2 ** (attempt + 1))
            source = "backoff"
        if delay > self.remaining:
            print(f"HTTP 429 for {target}. {source} requires {delay:.3f}s, "
                  f"exceeding the remaining {self.remaining:.3f}s retry wait budget. "
                  "Wait for the rate limit to clear before resuming.", file=sys.stderr, flush=True)
            return False
        print(f"HTTP 429 for {target}. Waiting {delay:.3f}s ({source}) "
              f"before attempt {attempt + 2}/{attempts}.", file=sys.stderr, flush=True)
        error.close()
        time.sleep(delay)
        self.remaining -= delay
        return True


def request(url, *, method="GET", headers=None, data=None, retry=False, rate_limit=None):
    attempts = 3 if retry else 1
    if retry and rate_limit is None:
        rate_limit = RateLimitBudget()
    for attempt in range(attempts):
        try:
            req = urllib.request.Request(url, method=method, headers=headers or {}, data=data)
            with HTTP.open(req, timeout=30) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if error.code == 429 and retry:
                if rate_limit.wait(req, error, attempt, attempts):
                    continue
                raise
            if error.code not in RETRYABLE or attempt == attempts - 1:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == attempts - 1:
                raise
        time.sleep(2 ** attempt)


def github(path, data=None):
    return json.loads(request(
        API + path, method="POST" if data is not None else "GET",
        data=json.dumps(data).encode() if data is not None else None,
        headers={
            "Authorization": f"Bearer {os.environ['GH_TOKEN']}",
            "Accept": "application/vnd.github+json",
            "Content-Type": "application/json",
            "X-GitHub-Api-Version": "2022-11-28",
        },
        retry=data is None,
    ))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify_release(release_id, sha, *, wait_for_publication=False):
    require(type(release_id) is int and release_id > 0, "Invalid GitHub release ID")
    require(SHA.fullmatch(sha), "Invalid source commit")
    delays = RELEASE_POLL_DELAYS if wait_for_publication else ()
    for delay in (*delays, None):
        try:
            release = github(f"/releases/{release_id}")
        except urllib.error.HTTPError as error:
            if error.code != 404 or delay is None:
                raise
        else:
            require(release["id"] == release_id and release["prerelease"] is False,
                    "Expected the requested stable GitHub release")
            require(type(release["draft"]) is bool and type(release.get("immutable")) is bool,
                    "GitHub release API did not return boolean draft and immutable states")
            if (release["draft"] is False and release["immutable"] is True
                    and isinstance(release["published_at"], str) and release["published_at"]):
                break
            require(delay is not None, "GitHub did not confirm a published, immutable release")
        print(f"Waiting {delay}s for GitHub to confirm published immutable release {release_id}.", flush=True)
        time.sleep(delay)

    tag = release["tag_name"]
    require(tag.startswith("v") and VERSION.fullmatch(tag[1:]), "Expected a stable vX.Y.Z release tag")
    ref = github(f"/git/ref/tags/{tag}")["object"]
    require(ref["type"] == "tag" and SHA.fullmatch(ref["sha"]), "Expected an annotated release tag")
    annotated = github(f"/git/tags/{ref['sha']}")
    require(annotated["tag"] == tag and annotated["object"]["type"] == "commit"
            and annotated["object"]["sha"] == sha, "The release tag must point directly to the workflow commit")
    pom = github(f"/contents/pom.xml?ref={sha}")
    version = pom_text(ET.fromstring(base64.b64decode(pom["content"])), "version")
    require(version == tag[1:], "The tagged root POM version differs from the release tag")
    return tag


def verify_main_and_ci(sha):
    require(SHA.fullmatch(sha), "Invalid source commit")
    comparison = github(f"/compare/{sha}...main?per_page=1")
    require(comparison["status"] in ("ahead", "identical") and comparison["merge_base_commit"]["sha"] == sha,
            "Release commit is outside the history of main")
    runs_path = f"/actions/workflows/{CI_WORKFLOW_ID}/runs"
    filters = {"branch": "main", "head_sha": sha}
    push_query = urllib.parse.urlencode(dict(filters, event="push", per_page=1))
    pushes = github(f"{runs_path}?{push_query}")["workflow_runs"]
    if pushes:
        run = pushes[0]
        require(run["event"] == "push", "Expected a CI push run")
    else:
        recovery_query = urllib.parse.urlencode(dict(filters, event="workflow_dispatch", per_page=100))
        dispatches = github(f"{runs_path}?{recovery_query}")["workflow_runs"]
        run = next((candidate for candidate in dispatches
                    if candidate["event"] == "workflow_dispatch"
                    and candidate["actor"]["id"] == 41898282
                    and candidate["display_title"] == f"Main CI recovery for {sha}"), None)
    require(run and run["workflow_id"] == CI_WORKFLOW_ID and run["path"] == CI_WORKFLOW
            and run["repository"]["full_name"] == REPOSITORY
            and run["head_repository"]["full_name"] == REPOSITORY
            and run["head_branch"] == "main" and run["head_sha"] == sha
            and run["status"] == "completed" and run["conclusion"] == "success",
            "The exact commit needs a successful official CI push or auto-merge recovery run on main")
    jobs = github(f"/actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs")["jobs"]
    require(any(job["name"] == "Regression tests" and job["conclusion"] == "success" for job in jobs),
            "Regression tests did not succeed in that CI run")
    print(f"Regression verified: {run['html_url']}")


def write_values(sha, tag, release_id):
    with Path(os.environ["GITHUB_ENV"]).open("a") as env:
        env.write(f"CENTRAL_SHA={sha}\nCENTRAL_VERSION={tag[1:]}\nCENTRAL_RELEASE_ID={release_id}\n")


def build():
    sha = os.environ["GITHUB_SHA"]
    version = pom_text(ET.parse("pom.xml").getroot(), "version")
    release_id = os.environ.get("RELEASE_ID", "")
    if os.environ["GITHUB_EVENT_NAME"] == "release":
        require(version is not None and VERSION.fullmatch(version), "The root POM must have a stable X.Y.Z version")
        verify_main_and_ci(sha)
        tag = verify_release(int(release_id), sha, wait_for_publication=True)
        require(os.environ["GITHUB_REF"] == f"refs/tags/{tag}" and tag == f"v{version}",
                "Release ref, tag and root POM version differ")
    else:
        require(os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch" and os.environ["GITHUB_REF"] == "refs/heads/main",
                "Dry runs must select main")
        require(version is not None and VERSION.fullmatch(version.removesuffix("-SNAPSHOT")),
                "The root POM must have an X.Y.Z or X.Y.Z-SNAPSHOT version")
        tag = f"v{version}"
    write_values(sha, tag, release_id)


def verify_build():
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    source = event["workflow_run"]
    run_id, attempt = int(source["id"]), int(source["run_attempt"])
    run = github(f"/actions/runs/{run_id}/attempts/{attempt}")
    workflow = github("/actions/workflows/central-build.yml")
    require(
        event["action"] == "completed" and run["id"] == run_id and run["run_attempt"] == attempt
        and run["head_sha"] == source["head_sha"] and run["workflow_id"] == workflow["id"]
        and run["path"] == BUILD_WORKFLOW and run["head_repository"]["full_name"] == REPOSITORY
        and run["event"] == "release" and run["status"] == "completed" and run["conclusion"] == "success",
        "Publisher requires a successful release run of the official build workflow",
    )
    sha = run["head_sha"]
    verify_main_and_ci(sha)
    name = re.compile(rf"central-unsigned-{attempt}-([1-9][0-9]*)\.zip")
    artifacts = github(f"/actions/runs/{run_id}/artifacts?per_page=100")
    require(artifacts["total_count"] <= 100, "Too many build artifacts to verify")
    selected = [item for item in artifacts["artifacts"] if name.fullmatch(item["name"]) and not item["expired"]]
    require(len(selected) == 1, "Expected one unsigned bundle for the completed build attempt")
    artifact = selected[0]
    require(re.fullmatch(r"sha256:[a-f0-9]{64}", artifact.get("digest") or ""),
            "The unsigned bundle needs a SHA-256 digest from GitHub Actions")
    release_id = int(name.fullmatch(artifact["name"])[1])
    tag = verify_release(release_id, sha)
    require(run["head_branch"] in (None, tag), "Source run tag differs from the published release")
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
        output.write(f"artifact_id={int(artifact['id'])}\nartifact_name={artifact['name']}\n")
        output.write(f"sha={sha}\nversion={tag[1:]}\nrelease_id={release_id}\n")


if __name__ == "__main__":
    {"build": build, "verify-build": verify_build}[sys.argv[1]]()
