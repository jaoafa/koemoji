import json
import tempfile
import unittest
import urllib.error
from pathlib import Path

from updater.updater import (
    DEFAULT_IMAGE,
    Journal,
    Service,
    UpdateError,
    Updater,
    image_is_latest,
    parse_version,
    select_services,
)


class Response:
    def __init__(self, payload, status=200, content_type="application/json"):
        self.payload = payload
        self.status = status
        self.headers = {"Content-Type": content_type}

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return None

    def read(self):
        return self.payload if isinstance(self.payload, bytes) else json.dumps(self.payload).encode()


def config_for(*services):
    return {"services": {service["name"]: service for service in services}}


def service(name="koemoji", mode="all", image=DEFAULT_IMAGE):
    return {
        "name": name,
        "image": image,
        "labels": {"io.koemoji.autoupdate": "true"},
        "environment": {"MODE": mode, "HEALTH_PORT": "8080"},
    }


class UpdaterTests(unittest.TestCase):
    def test_stable_semver_only(self):
        self.assertEqual((2, 4, 0), parse_version("v2.4.0"))
        self.assertIsNone(parse_version("v2.4.0-rc.1"))
        self.assertIsNone(parse_version("latest"))
        self.assertIsNone(parse_version("v02.4.0"))

    def test_latest_image_detection(self):
        self.assertTrue(image_is_latest("ghcr.io/jaoafa/koemoji:latest"))
        self.assertTrue(image_is_latest("ghcr.io/jaoafa/koemoji"))
        self.assertFalse(image_is_latest("ghcr.io/jaoafa/koemoji:v2.4.0"))
        self.assertFalse(image_is_latest("ghcr.io/jaoafa/koemoji@sha256:" + "a" * 64))
        self.assertFalse(image_is_latest("ghcr.io/other/koemoji:latest"))

    def test_selects_all_mode_latest_service(self):
        selected = select_services(config_for(service()))
        self.assertEqual([Service("koemoji", "all", DEFAULT_IMAGE, 8080)], selected)

    def test_split_mode_requires_worker(self):
        with self.assertRaises(UpdateError):
            select_services(config_for(service(mode="capture")))
        selected = select_services(config_for(service(mode="capture"), service("worker", "worker")))
        self.assertEqual(["capture", "worker"], [item.mode for item in selected])

    def test_pinned_services_are_not_selected(self):
        self.assertEqual([], select_services(config_for(service(image="ghcr.io/jaoafa/koemoji:v2.4.0"))))

    def test_journal_is_atomic_and_private(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "transaction.json"
            journal = Journal(path)
            journal.write({"phase": "PULLING"})
            self.assertEqual({"phase": "PULLING"}, journal.read())
            self.assertEqual(0o600, path.stat().st_mode & 0o777)
            journal.clear()
            self.assertIsNone(journal.read())

    def test_latest_release_api_rejects_prerelease(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = Updater(None, Journal(Path(directory) / "state.json"), "secret",
                              opener=lambda *_args, **_kwargs: Response({"tag_name": "v2.5.0-rc.1", "prerelease": True}))
            self.assertIsNone(updater.latest_release())

    def test_latest_release_api_requires_stable_version_tag(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = Updater(None, Journal(Path(directory) / "state.json"), "secret",
                              opener=lambda *_args, **_kwargs: Response({"tag_name": "latest", "draft": False, "prerelease": False}))
            with self.assertRaises(UpdateError):
                updater.latest_release()

    def test_drain_retries_when_service_is_not_ready_yet(self):
        class FakeUpdater(Updater):
            def __init__(self):
                super().__init__(None, None, "secret", sleep=lambda _: None)
                self.calls = 0

            def _api(self, service, path, method="GET"):
                self.calls += 1
                if path == "/update/status":
                    return {"phase": "RUNNING" if self.calls < 4 else "READY"}
                return None

        updater = FakeUpdater()
        self.assertTrue(updater._drain([Service("koemoji", "all", DEFAULT_IMAGE, 8080)]))
        self.assertGreaterEqual(updater.calls, 4)

    def test_update_control_authentication_failure_is_fatal(self):
        def reject(*_args, **_kwargs):
            raise urllib.error.HTTPError("http://koemoji/update/status", 401, "unauthorized", {}, None)

        updater = Updater(None, Journal(Path(tempfile.gettempdir()) / "unused-417.json"), "secret", opener=reject)
        with self.assertRaisesRegex(UpdateError, "HTTP 401"):
            updater._api(Service("koemoji", "all", DEFAULT_IMAGE, 8080), "/update/status")

    def test_drain_refused_with_conflict_cancels_instead_of_aborting(self):
        class RefusedDrainUpdater(Updater):
            def __init__(self):
                super().__init__(None, None, "secret", sleep=lambda _: None)
                self.paths = []

            def _api(self, service, path, method="GET"):
                self.paths.append(path)
                if path == "/update/status":
                    return {"phase": "RUNNING"}
                if path == "/update/drain":
                    raise UpdateError("rejected (HTTP 409)", status=409)
                return None

        updater = RefusedDrainUpdater()
        self.assertFalse(updater._drain([Service("koemoji", "all", DEFAULT_IMAGE, 8080)]))
        self.assertEqual(["/update/status", "/update/drain", "/update/cancel"], updater.paths)

    def test_drain_rejected_with_another_status_is_fatal(self):
        class RejectedDrainUpdater(Updater):
            def __init__(self):
                super().__init__(None, None, "secret", sleep=lambda _: None)

            def _api(self, service, path, method="GET"):
                if path == "/update/status":
                    return {"phase": "RUNNING"}
                raise UpdateError("rejected (HTTP 401)", status=401)

        with self.assertRaisesRegex(UpdateError, "HTTP 401"):
            RejectedDrainUpdater()._drain([Service("koemoji", "all", DEFAULT_IMAGE, 8080)])

    def test_api_error_carries_the_http_status(self):
        def reject(*_args, **_kwargs):
            raise urllib.error.HTTPError("http://koemoji/update/drain", 409, "conflict", {}, None)

        updater = Updater(None, Journal(Path(tempfile.gettempdir()) / "unused-503.json"), "secret", opener=reject)
        with self.assertRaises(UpdateError) as caught:
            updater._api(Service("koemoji", "all", DEFAULT_IMAGE, 8080), "/update/drain", "POST")
        self.assertEqual(409, caught.exception.status)

    def test_drain_failure_prevents_update(self):
        class FailedDrainUpdater(Updater):
            def __init__(self):
                super().__init__(None, None, "secret", sleep=lambda _: None)
                self.cancelled = False

            def _api(self, service, path, method="GET"):
                if path == "/update/status":
                    return {"phase": "FAILED"}
                self.cancelled = path == "/update/cancel"
                return None

        updater = FailedDrainUpdater()
        self.assertFalse(updater._drain([Service("koemoji", "all", DEFAULT_IMAGE, 8080)]))
        self.assertTrue(updater.cancelled)

    def test_resume_pulls_before_drain_and_rolls_back_after_unhealthy_target(self):
        events = []

        class FakeCompose:
            def pull(self, services):
                events.append("pull")

            def image_metadata(self, image):
                return {"image_id": "target-id", "version": "2.0.0", "repo_digests": ["repo@sha256:target"]}

            def kill(self, services):
                events.append("kill")

            def up(self, services):
                events.append("up")

            def tag(self, image_id, image_ref):
                events.append("rollback-tag")

        with tempfile.TemporaryDirectory() as directory:
            updater = Updater(FakeCompose(), Journal(Path(directory) / "transaction.json"), "secret")
            updater._drain = lambda services: events.append("drain") or True
            health = iter((False, True))
            updater._healthy = lambda *args, **kwargs: next(health)
            transaction = {
                "id": "test",
                "release": "2.0.0",
                "image": DEFAULT_IMAGE,
                "services": [Service("koemoji", "all", DEFAULT_IMAGE, 8080).__dict__],
                "previous": {"koemoji": {"image_id": "prior-id", "version": "1.0.0"}},
                "phase": "PULLING",
            }

            self.assertTrue(updater.resume(transaction))
            self.assertLess(events.index("pull"), events.index("drain"))
            self.assertLess(events.index("drain"), events.index("kill"))
            self.assertLess(events.index("rollback-tag"), len(events) - 1)
            self.assertEqual(2, events.count("kill"))
            self.assertEqual(2, events.count("up"))


class FailedReleaseFlowTests(unittest.TestCase):
    def setUp(self):
        self._directory = tempfile.TemporaryDirectory()
        self.addCleanup(self._directory.cleanup)
        self.state = Path(self._directory.name)

    def updater(self, compose=None, release="v2.0.0"):
        updater = Updater(compose, Journal(self.state / "transaction.json"), "secret", sleep=lambda _: None)
        updater.latest_release = lambda: release
        return updater

    def compose(self):
        events = []

        class FakeCompose:
            def config(self):
                return config_for(service())

            def current_images(self, services):
                return {"koemoji": {"image_id": "prior-id", "version": "v1.0.0"}}

            def pull(self, services):
                events.append("pull")

            def image_metadata(self, image):
                return {"image_id": "target-id", "version": "v2.0.0", "repo_digests": []}

            def kill(self, services):
                events.append("kill")

            def up(self, services):
                events.append("up")

            def tag(self, image_id, image_ref):
                events.append("rollback-tag")

        compose = FakeCompose()
        compose.events = events
        return compose

    def record(self, content):
        (self.state / "failed-release.json").write_text(content, encoding="utf-8")

    def test_failed_health_check_records_release_before_rollback(self):
        compose = self.compose()
        recorded_before_rollback = []
        compose.kill = lambda services: recorded_before_rollback.append(
            (self.state / "failed-release.json").exists())
        updater = self.updater(compose)
        updater._drain = lambda services: True
        health = iter((False, True))
        updater._healthy = lambda *args, **kwargs: next(health)

        self.assertTrue(updater.check())

        self.assertEqual({"release": "v2.0.0"}, json.loads((self.state / "failed-release.json").read_text()))
        self.assertEqual([False, True], recorded_before_rollback)

    def test_release_is_not_retried_after_rollback(self):
        for failed, release in (("v2.0.0", "v2.0.0"), ("v2.0.0", "v1.5.0")):
            with self.subTest(failed=failed, release=release):
                self.record(json.dumps({"release": failed}))
                compose = self.compose()
                updater = self.updater(compose, release)

                self.assertFalse(updater.check())
                self.assertEqual([], compose.events)
                self.assertIsNone(updater.journal.read())

    def test_failure_record_survives_updater_restart(self):
        compose = self.compose()
        updater = self.updater(compose)
        updater._drain = lambda services: True
        health = iter((False, True))
        updater._healthy = lambda *args, **kwargs: next(health)
        updater._rollback = lambda transaction, services: None
        updater.resume({
            "id": "test", "release": "v2.0.0", "image": DEFAULT_IMAGE,
            "services": [Service("koemoji", "all", DEFAULT_IMAGE, 8080).__dict__],
            "previous": {"koemoji": {"image_id": "prior-id", "version": "v1.0.0"}},
            "target": {"image_id": "target-id"}, "phase": "HEALTHCHECK",
        })

        restarted = self.updater(self.compose())
        self.assertFalse(restarted.check())
        self.assertIsNone(restarted.journal.read())

    def test_newer_release_than_failed_one_is_applied(self):
        self.record(json.dumps({"release": "v2.0.0"}))
        compose = self.compose()
        updater = self.updater(compose, "v2.0.1")
        updater._drain = lambda services: True
        updater._healthy = lambda *args, **kwargs: True
        updater.compose.image_metadata = lambda image: {"image_id": "t", "version": "v2.0.1", "repo_digests": []}

        self.assertTrue(updater.check())
        self.assertEqual(["pull", "kill", "up"], compose.events)

    def test_unusable_failure_record_is_ignored(self):
        for content in ("{}", '{"release": 2}', '{"release": "latest"}'):
            with self.subTest(content=content):
                self.record(content)
                compose = self.compose()
                updater = self.updater(compose)
                updater._drain = lambda services: True
                updater._healthy = lambda *args, **kwargs: True

                self.assertTrue(updater.check())
                self.assertIn("pull", compose.events)

    def test_corrupt_failure_record_is_quarantined_and_ignored(self):
        for content in ("{", "[]"):
            with self.subTest(content=content):
                self.record(content)
                compose = self.compose()
                updater = self.updater(compose)
                updater._drain = lambda services: True
                updater._healthy = lambda *args, **kwargs: True

                with self.assertLogs("koemoji-updater", "ERROR"):
                    self.assertTrue(updater.check())
                self.assertEqual(content, (self.state / "failed-release.json.corrupt").read_text())

    def test_rollback_is_not_entered_when_recording_fails(self):
        compose = self.compose()
        updater = self.updater(compose)
        updater._failed_journal = lambda: self.fail_write()
        updater._healthy = lambda *args, **kwargs: False
        transaction = {
            "id": "test", "release": "v2.0.0", "image": DEFAULT_IMAGE,
            "services": [Service("koemoji", "all", DEFAULT_IMAGE, 8080).__dict__],
            "previous": {}, "target": {"image_id": "target-id"}, "phase": "HEALTHCHECK",
        }
        updater.journal.write(transaction)

        with self.assertRaises(OSError):
            updater.resume(transaction)
        self.assertEqual("HEALTHCHECK", updater.journal.read()["phase"])

    @staticmethod
    def fail_write():
        class Failing:
            def write(self, _):
                raise OSError("disk full")

        return Failing()


class JournalCorruptionTests(unittest.TestCase):
    def test_corrupt_file_is_quarantined(self):
        for content in (b"{", b"[]", b"\xff\xfe"):
            with self.subTest(content=content), tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "transaction.json"
                path.write_bytes(content)

                with self.assertLogs("koemoji-updater", "ERROR"):
                    self.assertIsNone(Journal(path).read())
                self.assertFalse(path.exists())
                self.assertEqual(content, (Path(directory) / "transaction.json.corrupt").read_bytes())


class CycleTests(unittest.TestCase):
    def updater(self, directory):
        return Updater(None, Journal(Path(directory) / "transaction.json"), "secret", sleep=lambda _: None)

    def test_unexpected_errors_are_logged_and_retried_after_a_minute(self):
        for error in (KeyError("services"), json.JSONDecodeError("bad", "", 0), UpdateError("boom")):
            with self.subTest(error=error), tempfile.TemporaryDirectory() as directory:
                updater = self.updater(directory)

                def fail():
                    raise error

                updater.check = fail
                with self.assertLogs("koemoji-updater", "ERROR") as logs:
                    self.assertEqual(60, updater.cycle())
                self.assertIsNotNone(logs.records[0].exc_info)

    def test_resume_error_is_logged_and_retried_after_a_minute(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = self.updater(directory)
            updater.journal.write({"phase": "PULLING"})

            with self.assertLogs("koemoji-updater", "ERROR") as logs:
                self.assertEqual(60, updater.cycle())
            self.assertIsInstance(logs.records[0].exc_info[1], KeyError)

    def test_journal_is_resumed_then_checked_after_a_minute(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = self.updater(directory)
            updater.journal.write({"phase": "DONE"})
            resumed = []
            updater.resume = resumed.append

            self.assertEqual(60, updater.cycle())
            self.assertEqual([{"phase": "DONE"}], resumed)

    def test_idle_cycle_checks_for_updates_every_ten_minutes(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = self.updater(directory)
            updater.check = lambda: False

            self.assertEqual(600, updater.cycle())

    def test_corrupt_journal_does_not_block_check(self):
        with tempfile.TemporaryDirectory() as directory:
            updater = self.updater(directory)
            updater.journal.path.write_text("{", encoding="utf-8")
            checked = []
            updater.check = lambda: checked.append(True) or False

            with self.assertLogs("koemoji-updater", "ERROR"):
                self.assertEqual(600, updater.cycle())
            self.assertEqual([True], checked)


if __name__ == "__main__":
    unittest.main()
