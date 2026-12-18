import io
import json
import os
import tempfile
import unittest
import urllib.error
from email.message import Message
from pathlib import Path
from unittest.mock import call, patch

import publish
import release

VERSION = "0.1.1"
SHA = "a" * 40
TAG = f"v{VERSION}"
DEPLOYMENT_ID = "12345678-1234-1234-1234-123456789abc"


def http_error(code, retry_after=None):
    headers = Message()
    if retry_after is not None:
        headers["rEtRy-AfTeR"] = retry_after
    return urllib.error.HTTPError(publish.MAVEN, code, "Test response", headers, io.BytesIO())


class PublishTests(unittest.TestCase):
    def setUp(self):
        self.open = self.enterContext(patch.object(release.HTTP, "open"))
        self.sleep = self.enterContext(patch.object(release.time, "sleep"))
        self.stderr = self.enterContext(patch("sys.stderr", new_callable=io.StringIO))
        self.rate_limit = release.RateLimitBudget()
        self.headers = {"Authorization": "Bearer mocked-token"}
        self.enterContext(patch.dict(os.environ, {
            "CENTRAL_VERSION": VERSION, "CENTRAL_SHA": SHA, "CENTRAL_RELEASE_ID": "10",
        }))

    def test_preflight_head_recovers_from_429(self):
        throttled = http_error(429, " 3 ")
        self.open.side_effect = [throttled, io.BytesIO()] + [http_error(404) for _ in range(31)]
        present, missing = publish.published_files(VERSION, self.rate_limit)
        self.assertEqual((len(present), len(missing)), (1, 31))
        self.sleep.assert_called_once_with(3)
        self.assertTrue(throttled.fp.closed)
        first, second = (item.args[0] for item in self.open.call_args_list[:2])
        self.assertEqual(first.full_url, second.full_url)
        self.assertEqual(second.get_method(), "HEAD")
        self.assertEqual(second.get_header("Cache-control"), "no-cache")
        self.assertIn("attempt 2/3", self.stderr.getvalue())

    def test_retry_after_header_variants(self):
        with patch.object(release.time, "time", return_value=784111770):
            for header, delay in (
                ("Sun, 06 Nov 1994 08:49:37 GMT", 7),
                ("Sunday, 06-Nov-94 08:49:37 GMT", 7),
                ("Sun Nov  6 08:49:37 1994", 7),
                ("Sun, 06 Nov 1994 08:49:29 GMT", 0),
                ("000", 0),
                (None, None),
                ("", None),
                ("-1", None),
                ("1.5", None),
                ("invalid", None),
                ("1, 2", None),
                ("Sun, 06 Nov 1994 08:49:37 GMT, 1", None),
                ("Sun, 06 Nov 1994 08:49:37 PST", None),
            ):
                with self.subTest(header=header):
                    self.assertEqual(release.retry_after(header), delay)
            self.assertEqual(release.retry_after("Monday, 06-Jun-44 08:49:37 GMT"),
                             release.retry_after("Mon, 06 Jun 2044 08:49:37 GMT"))
            self.assertEqual(release.retry_after("Tuesday, 06-Dec-44 08:49:37 GMT"), 0)

    def test_repeated_429_uses_bounded_jitter_and_stops(self):
        self.open.side_effect = [http_error(429), http_error(429, "-1"), http_error(429)]
        with patch.object(release.random, "uniform", return_value=2) as jitter:
            with self.assertRaises(urllib.error.HTTPError) as error:
                release.request(publish.MAVEN, retry=True)
        self.assertEqual(error.exception.code, 429)
        self.assertEqual(self.open.call_count, 3)
        self.assertEqual(self.sleep.call_args_list, [call(2), call(2)])
        self.assertEqual(jitter.call_args_list, [call(1, 2), call(2, 4)])
        self.assertIn("Retry limit reached", self.stderr.getvalue())

    def test_server_delay_over_budget_never_retries_early(self):
        self.open.side_effect = [http_error(429, "61")]
        with self.assertRaises(urllib.error.HTTPError):
            release.request(publish.MAVEN, retry=True)
        self.open.assert_called_once()
        self.sleep.assert_not_called()
        self.assertIn("exceeding the remaining 60.000s", self.stderr.getvalue())

    def test_budget_is_shared_between_portal_status_and_public_checks(self):
        self.open.side_effect = [http_error(429, "35"), io.BytesIO(b"{}"), http_error(429, "26")]
        self.assertEqual(publish.portal_status(DEPLOYMENT_ID, self.headers, self.rate_limit), {})
        with self.assertRaises(urllib.error.HTTPError):
            publish.published_files(VERSION, self.rate_limit)
        self.sleep.assert_called_once_with(35)
        self.assertEqual(self.open.call_count, 3)
        self.assertEqual(self.open.call_args_list[1].args[0].get_method(), "POST")
        self.assertIn("exceeding the remaining 25.000s", self.stderr.getvalue())
        self.assertNotIn("mocked-token", self.stderr.getvalue())
        self.assertNotIn(DEPLOYMENT_ID, self.stderr.getvalue())

    def test_non_429_behavior_is_preserved(self):
        self.open.side_effect = [
            http_error(503, "60"), urllib.error.URLError("network"), io.BytesIO(b"ok"), http_error(403),
        ]
        self.assertEqual(release.request(publish.MAVEN, retry=True), b"ok")
        self.assertEqual(self.sleep.call_args_list, [call(1), call(2)])
        with self.assertRaises(urllib.error.HTTPError) as error:
            release.request(publish.MAVEN, retry=True)
        self.assertEqual(error.exception.code, 403)
        self.assertEqual(self.open.call_count, 4)
        self.assertEqual(self.stderr.getvalue(), "")

    def test_preflight_429_blocks_upload_reservation(self):
        self.open.side_effect = [http_error(429, "61")]
        with patch.object(publish, "verify_release", return_value=TAG), \
                patch.object(publish, "find_upload_record", return_value=None), \
                patch.object(publish, "reserve_upload") as reserve:
            with self.assertRaises(urllib.error.HTTPError):
                publish.publish(Path("unused.zip"))
        reserve.assert_not_called()
        self.assertEqual(self.open.call_args.args[0].get_method(), "HEAD")

    def test_preflight_skips_complete_versions_and_blocks_partial_versions(self):
        with patch.object(publish, "verify_release", return_value=TAG), \
                patch.object(publish, "find_upload_record", return_value=None), \
                patch.object(publish, "published_files", side_effect=[(["present"], []), (["present"], ["missing"])]), \
                patch.object(publish, "reserve_upload") as reserve:
            self.assertIsNone(publish.publish(Path("unused.zip")))
            with self.assertRaisesRegex(ValueError, "contains part"):
                publish.publish(Path("unused.zip"))
        reserve.assert_not_called()
        self.open.assert_not_called()

    def test_upload_429_is_attempted_once_and_unknown_record_blocks_rerun(self):
        record = {"id": 23, "sha": SHA}
        self.open.side_effect = [http_error(429, "1")]
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(publish, "verify_release", return_value=TAG), \
                patch.object(publish, "find_upload_record", side_effect=[None, record]), \
                patch.object(publish, "published_files", return_value=([], ["missing"])), \
                patch.object(publish, "credentials", return_value=self.headers), \
                patch.object(publish, "reserve_upload", return_value=23) as reserve, \
                patch.object(publish, "github", return_value=[]):
            bundle = Path(directory) / "bundle.zip"
            bundle.write_bytes(b"test bundle")
            with self.assertRaisesRegex(ValueError, "prevents a repeat") as error:
                publish.publish(bundle)
            self.assertEqual(error.exception.__cause__.code, 429)
            with self.assertRaisesRegex(ValueError, "Upload outcome is unknown"):
                publish.publish(bundle)
        reserve.assert_called_once_with(TAG, SHA)
        self.open.assert_called_once()
        self.assertIn("/upload?", self.open.call_args.args[0].full_url)
        self.sleep.assert_not_called()

    def test_recorded_deployment_resumes_and_public_sync_retries(self):
        record = {"id": 23, "sha": SHA}
        description = f"Portal deployment {DEPLOYMENT_ID}"
        status = {
            "deploymentId": DEPLOYMENT_ID, "deploymentState": "PUBLISHED",
            "purls": [f"pkg:maven/{publish.GROUP}/{module}@{VERSION}"
                      for module, _, _ in publish.candidates(VERSION)],
        }
        self.open.side_effect = [
            http_error(429, "1"), io.BytesIO(json.dumps(status).encode()),
            http_error(429, "2"), *(io.BytesIO() for _ in range(32)),
        ]
        with patch.object(publish, "verify_release", return_value=TAG), \
                patch.object(publish, "find_upload_record", return_value=record), \
                patch.object(publish, "github", side_effect=[[{"description": description}], {}]) as github, \
                patch.object(publish, "credentials", return_value=self.headers):
            self.assertEqual(publish.publish(Path("unused.zip")), VERSION)
        requests = [item.args[0] for item in self.open.call_args_list]
        self.assertTrue(all("/status?" in request.full_url for request in requests[:2]))
        self.assertTrue(all(request.get_method() == "HEAD" for request in requests[2:]))
        self.assertEqual(self.sleep.call_args_list, [call(1), call(2)])
        self.assertEqual(github.call_args, call("/deployments/23/statuses", {
            "state": "success", "description": description, "auto_inactive": False,
        }))


if __name__ == "__main__":
    unittest.main()
