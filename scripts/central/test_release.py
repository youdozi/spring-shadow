import base64
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError

import publish
import release

SHA = "a" * 40
TAG_SHA = "b" * 40
TAG = "v1.2.3"
RELEASE_PATH = "/releases/123"
POM = '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>1.2.3</version></project>'
IMMUTABLE = {"id": 123, "tag_name": TAG, "draft": False, "prerelease": False,
             "published_at": "2026-12-16T04:00:00Z", "immutable": True}


def github_response(path):
    return {
        RELEASE_PATH: IMMUTABLE,
        f"/git/ref/tags/{TAG}": {"object": {"type": "tag", "sha": TAG_SHA}},
        f"/git/tags/{TAG_SHA}": {"tag": TAG, "object": {"type": "commit", "sha": SHA}},
        f"/contents/pom.xml?ref={SHA}": {"content": base64.b64encode(POM.encode()).decode()},
    }[path]


class ReleaseTests(unittest.TestCase):
    def test_published_immutable_release_matches_tag_commit_and_pom(self):
        with patch.object(release, "github", side_effect=github_response):
            self.assertEqual(release.verify_release(123, SHA), TAG)

    def test_release_guards_fail_closed(self):
        cases = [
            {**IMMUTABLE, "immutable": False},
            {key: value for key, value in IMMUTABLE.items() if key != "immutable"},
            {**IMMUTABLE, "immutable": "true"},
            {**IMMUTABLE, "immutable": 1},
            {**IMMUTABLE, "immutable": None},
            {**IMMUTABLE, "prerelease": True},
            {**IMMUTABLE, "draft": True},
            {**IMMUTABLE, "published_at": None},
            {**IMMUTABLE, "id": 124},
        ]
        for state in cases:
            with self.subTest(state=state), patch.object(release, "github", return_value=state) as api:
                with self.assertRaises(ValueError):
                    release.verify_release(123, SHA)
                api.assert_called_once_with(RELEASE_PATH)

    def test_release_build_waits_for_published_immutable_state(self):
        states = iter([HTTPError(RELEASE_PATH, 404, "Not Found", {}, None),
                       {**IMMUTABLE, "draft": True, "published_at": None, "immutable": False},
                       {**IMMUTABLE, "immutable": False}, IMMUTABLE])

        def api(path):
            if path != RELEASE_PATH:
                return github_response(path)
            state = next(states)
            if isinstance(state, HTTPError):
                raise state
            return state

        with patch.object(release, "github", side_effect=api), patch.object(release.time, "sleep") as sleep:
            self.assertEqual(release.verify_release(123, SHA, wait_for_publication=True), TAG)
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [1, 2, 4])

    def test_release_build_stops_after_bounded_wait(self):
        with patch.object(release, "github", return_value={**IMMUTABLE, "immutable": False}) as api, \
                patch.object(release.time, "sleep") as sleep:
            with self.assertRaisesRegex(ValueError, "published, immutable"):
                release.verify_release(123, SHA, wait_for_publication=True)
        self.assertEqual(api.call_count, 6)
        self.assertEqual(sum(call.args[0] for call in sleep.call_args_list), 31)

    def test_unconfirmed_release_stops_before_upload_or_record(self):
        error = HTTPError(RELEASE_PATH, 403, "Forbidden", {}, None)
        for response, expected in [(error, HTTPError), ({**IMMUTABLE, "immutable": False}, ValueError)]:
            with self.subTest(expected=expected), patch.dict(
                os.environ, {"CENTRAL_VERSION": "1.2.3", "CENTRAL_SHA": SHA, "CENTRAL_RELEASE_ID": "123"},
            ), patch.object(release, "github", side_effect=[response]), \
                    patch.object(publish, "find_upload_record") as record, \
                    patch.object(publish, "credentials") as credentials, \
                    patch.object(publish, "portal_upload") as upload, self.assertRaises(expected):
                publish.publish(Path("unused.zip"))
            record.assert_not_called()
            credentials.assert_not_called()
            upload.assert_not_called()

    def test_tag_commit_and_pom_version_must_match(self):
        cases = [
            (f"/git/tags/{TAG_SHA}", {"tag": TAG, "object": {"type": "commit", "sha": TAG_SHA}}),
            (f"/contents/pom.xml?ref={SHA}", {"content": base64.b64encode(POM.replace("1.2.3", "1.2.4").encode())}),
        ]
        for path, mismatch in cases:
            with self.subTest(path=path), patch.object(
                release, "github", side_effect=lambda url: mismatch if url == path else github_response(url),
            ), self.assertRaises(ValueError):
                release.verify_release(123, SHA)

    def test_manual_main_dry_run_uses_no_github_release(self):
        output = io.StringIO()
        with patch.dict(os.environ, {"GITHUB_SHA": SHA, "GITHUB_EVENT_NAME": "workflow_dispatch",
                                     "GITHUB_REF": "refs/heads/main", "RELEASE_ID": "", "GITHUB_ENV": "unused"}), \
                patch.object(release.ET, "parse", return_value=release.ET.ElementTree(release.ET.fromstring(POM))), \
                patch.object(release.Path, "open") as env, patch.object(release, "github") as api:
            env.return_value.__enter__.return_value = output
            release.build()
        self.assertIn("CENTRAL_VERSION=1.2.3\n", output.getvalue())
        api.assert_not_called()

    def test_snapshot_is_allowed_only_in_manual_dry_run(self):
        pom = release.ET.ElementTree(release.ET.fromstring(POM.replace("1.2.3", "1.2.3-SNAPSHOT")))
        output = io.StringIO()
        settings = {"GITHUB_SHA": SHA, "GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main",
                    "RELEASE_ID": "", "GITHUB_ENV": "unused"}
        with patch.object(release.ET, "parse", return_value=pom), patch.object(release.Path, "open") as env, \
                patch.object(release, "github") as api:
            env.return_value.__enter__.return_value = output
            with patch.dict(os.environ, settings):
                release.build()
            with patch.dict(os.environ, settings | {"GITHUB_EVENT_NAME": "release", "RELEASE_ID": "123"}):
                with self.assertRaisesRegex(ValueError, "stable X.Y.Z"):
                    release.build()
        self.assertIn("CENTRAL_VERSION=1.2.3-SNAPSHOT\n", output.getvalue())
        api.assert_not_called()

    def test_main_ci_requires_the_official_workflow_and_exact_successful_attempt(self):
        repository = {"full_name": release.REPOSITORY}
        recovery = {
            "id": 42, "run_attempt": 2, "event": "workflow_dispatch",
            "display_title": f"Main CI recovery for {SHA}", "actor": {"id": 41898282},
            "workflow_id": release.CI_WORKFLOW_ID, "path": release.CI_WORKFLOW,
            "repository": repository, "head_repository": repository,
            "head_branch": "main", "head_sha": SHA, "status": "completed", "conclusion": "success",
            "html_url": "https://github.com/youdozi/spring-shadow/actions/runs/42",
        }
        push = {**recovery, "event": "push"}
        cases = [
            (push, None, "success", True, True),
            (None, recovery, "success", True, True),
            ({**push, "conclusion": "failure"}, recovery, "success", True, False),
            (None, {**recovery, "actor": {"id": 9062428}}, "success", True, False),
            (None, {**recovery, "display_title": f"Main CI recovery for {TAG_SHA}"}, "success", True, False),
            (None, {**recovery, "head_sha": TAG_SHA}, "success", True, False),
            (None, {**recovery, "head_branch": "branch"}, "success", True, False),
            (None, {**recovery, "head_repository": {"full_name": "fork/spring-shadow"}}, "success", True, False),
            (None, {**recovery, "workflow_id": 123}, "success", True, False),
            (None, {**recovery, "path": ".github/workflows/other.yml"}, "success", True, False),
            (None, {**recovery, "conclusion": "cancelled"}, "success", True, False),
            (None, recovery, "skipped", True, False),
            (None, recovery, "success", False, False),
        ]
        for index, (push_run, dispatch, job, on_main, eligible) in enumerate(cases):
            responses = {
                f"/compare/{SHA}...main?per_page=1": {
                    "status": "ahead" if on_main else "diverged", "merge_base_commit": {"sha": SHA},
                },
                f"/actions/workflows/{release.CI_WORKFLOW_ID}/runs?branch=main&head_sha={SHA}&event=push&per_page=1":
                    {"workflow_runs": [push_run] if push_run else []},
                f"/actions/workflows/{release.CI_WORKFLOW_ID}/runs?branch=main&head_sha={SHA}"
                "&event=workflow_dispatch&per_page=100":
                    {"workflow_runs": [dispatch] if dispatch else []},
                "/actions/runs/42/attempts/2/jobs": {"jobs": [{"name": "Regression tests", "conclusion": job}]},
            }
            with self.subTest(case=index), patch.object(release, "github", side_effect=responses.__getitem__):
                if eligible:
                    release.verify_main_and_ci(SHA)
                else:
                    with self.assertRaises(ValueError):
                        release.verify_main_and_ci(SHA)

    def test_publisher_requires_official_release_run_and_artifact_digest(self):
        run = {"id": 42, "run_attempt": 2, "head_sha": SHA, "workflow_id": 3,
               "path": release.BUILD_WORKFLOW, "head_repository": {"full_name": release.REPOSITORY},
               "event": "release", "status": "completed", "conclusion": "success", "head_branch": TAG}
        artifact = {"id": 456, "name": "central-unsigned-2-123.zip", "expired": False,
                    "digest": "sha256:" + "c" * 64}
        cases = [
            (run, artifact, None),
            ({**run, "event": "workflow_dispatch"}, artifact, "official build workflow"),
            ({**run, "head_repository": {"full_name": "fork/spring-shadow"}}, artifact, "official build workflow"),
            ({**run, "head_sha": TAG_SHA}, artifact, "official build workflow"),
            (run, {**artifact, "name": "central-unsigned-1-123.zip"}, "completed build attempt"),
            (run, {**artifact, "digest": None}, "SHA-256 digest"),
        ]
        with tempfile.TemporaryDirectory() as temporary:
            event = Path(temporary) / "event.json"
            event.write_text(json.dumps({"action": "completed", "workflow_run": run}))
            for index, (api_run, api_artifact, reason) in enumerate(cases):
                output = Path(temporary) / f"output-{index}"
                responses = {
                    "/actions/runs/42/attempts/2": api_run,
                    "/actions/workflows/central-build.yml": {"id": 3},
                    "/actions/runs/42/artifacts?per_page=100": {"total_count": 1, "artifacts": [api_artifact]},
                }
                with self.subTest(reason=reason), patch.dict(
                    os.environ, {"GITHUB_EVENT_PATH": str(event), "GITHUB_OUTPUT": str(output)},
                ), patch.object(release, "github", side_effect=lambda path: (
                    responses[path] if path in responses else github_response(path)
                )), patch.object(release, "verify_main_and_ci") as ci:
                    if reason:
                        with self.assertRaisesRegex(ValueError, reason):
                            release.verify_build()
                        self.assertFalse(output.exists())
                    else:
                        release.verify_build()
                        self.assertIn("artifact_id=456\n", output.read_text())
                        ci.assert_called_once_with(SHA)
