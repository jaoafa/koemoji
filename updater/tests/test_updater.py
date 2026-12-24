import json
import subprocess
import tempfile
import unittest
import urllib.error
from pathlib import Path

from updater.updater import (
    DEFAULT_IMAGE,
    Compose,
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

            def download_models(self, services):
                events.append("download")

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
            self.assertLess(events.index("pull"), events.index("download"))
            self.assertLess(events.index("download"), events.index("drain"))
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

            def download_models(self, services):
                events.append("download")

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
        self.assertEqual(["pull", "download", "kill", "up"], compose.events)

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


class StuckTransactionTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.state = Path(directory.name)
        self.events = []
        self.broken = set()
        self.target_version = "v2.0.0"
        test = self

        class FakeCompose:
            def __getattr__(self, name):
                def call(*_args):
                    test.events.append(name)
                    if name in test.broken:
                        raise UpdateError(f"{name} failed")

                return call

            def image_metadata(self, image):
                return {"image_id": "target-id", "version": test.target_version, "repo_digests": []}

        self.updater = Updater(FakeCompose(), Journal(self.state / "transaction.json"), "secret")
        self.updater.latest_release = lambda: "v2.0.0"
        self.updater._drain = lambda services: True
        self.updater._healthy = lambda *args, **kwargs: True

    def resume(self, phase):
        transaction = {
            "id": "test", "release": "v2.0.0", "image": DEFAULT_IMAGE,
            "services": [Service("koemoji", "all", DEFAULT_IMAGE, 8080).__dict__],
            "previous": {"koemoji": {"image_id": "prior-id", "version": "v1.0.0"}},
            "target": {"image_id": "target-id"}, "phase": phase,
        }
        self.updater.journal.write(transaction)
        with self.assertLogs("koemoji-updater", "ERROR"):
            return self.updater.resume(transaction)

    def assert_not_recorded_as_failed(self):
        self.assertFalse((self.state / "failed-release.json").exists())

    def test_version_mismatch_discards_the_transaction(self):
        self.target_version = "v2.0.1"
        self.assertFalse(self.resume("PULLING"))
        self.assertIsNone(self.updater.journal.read())
        self.assert_not_recorded_as_failed()

    def test_pull_or_download_failure_discards_the_transaction(self):
        for broken in ("pull", "download_models"):
            with self.subTest(broken=broken):
                self.broken = {broken}
                self.assertFalse(self.resume("PULLING"))
                self.assertIsNone(self.updater.journal.read())
                self.assertNotIn("kill", self.events)
                self.assert_not_recorded_as_failed()

    def test_drain_error_discards_the_transaction(self):
        def fail(_):
            raise UpdateError("rejected", status=401)

        cancelled = []
        self.updater._drain = fail
        self.updater._cancel_drain = cancelled.append
        self.assertFalse(self.resume("DRAINING_CAPTURE"))
        self.assertIsNone(self.updater.journal.read())
        self.assertEqual(1, len(cancelled))

    def test_journal_without_downloaded_models_downloads_them_before_recreating(self):
        for phase in ("DRAINING_CAPTURE", "DRAINING_WORKERS", "RECREATING"):
            with self.subTest(phase=phase):
                self.events.clear()
                transaction = {
                    "id": "test", "release": "v2.0.0", "image": DEFAULT_IMAGE,
                    "services": [Service("koemoji", "all", DEFAULT_IMAGE, 8080).__dict__],
                    "previous": {}, "target": {"image_id": "target-id"}, "phase": phase,
                }
                self.assertTrue(self.updater.resume(transaction))
                self.assertLess(self.events.index("download_models"), self.events.index("kill"))

    def test_download_failure_at_recreating_still_starts_the_release(self):
        self.broken = {"download_models"}
        self.assertTrue(self.resume("RECREATING"))
        self.assertIn("up", self.events)

    def test_pending_rollback_after_a_check_is_retried_within_a_minute(self):
        self.updater.check = lambda: self.updater.journal.write({"phase": "ROLLBACK"})
        self.assertEqual(60, self.updater.cycle())

    def test_start_failure_rolls_back_and_records_the_release(self):
        up_results = iter((UpdateError("up failed"), None))

        def up(_):
            error = next(up_results)
            if error:
                raise error

        self.updater.compose.up = up
        self.assertTrue(self.resume("RECREATING"))
        self.assertIn("tag", self.events)
        self.assertIsNone(self.updater.journal.read())
        self.assertEqual({"release": "v2.0.0"}, json.loads((self.state / "failed-release.json").read_text()))

    def test_failing_rollback_is_retried_while_no_newer_release_exists(self):
        self.broken = {"up"}
        self.assertFalse(self.resume("ROLLBACK"))
        self.assertEqual("ROLLBACK", self.updater.journal.read()["phase"])
        self.assertNotIn("pull", self.events)

    def test_newer_release_replaces_a_stuck_rollback(self):
        for phase in ("ROLLBACK", "ROLLBACK_HEALTHCHECK"):
            with self.subTest(phase=phase):
                self.broken = {"up"}
                self.target_version = "v2.0.1"
                self.updater.latest_release = lambda: "v2.0.1"
                self.updater._healthy = lambda *args, **kwargs: False

                self.assertFalse(self.resume(phase))

                state = self.updater.journal.read()
                self.assertEqual(("RECREATING", "v2.0.1"), (state["phase"], state["release"]))
                self.assertEqual({"koemoji": {"image_id": "prior-id", "version": "v1.0.0"}}, state["previous"])

    def test_stuck_rollback_is_kept_when_the_newer_release_cannot_be_prepared(self):
        self.broken = {"up", "pull"}
        self.updater.latest_release = lambda: "v2.0.1"
        self.assertFalse(self.resume("ROLLBACK"))
        state = self.updater.journal.read()
        self.assertEqual(("ROLLBACK", "v2.0.0"), (state["phase"], state["release"]))


class ComposeTests(unittest.TestCase):
    def compose(self, returncode=0, stdout=""):
        self.calls = []

        def runner(command, **kwargs):
            self.calls.append((command, kwargs))
            return subprocess.CompletedProcess(command, returncode, stdout, "")

        return Compose(Path("/project"), Path("/project/compose.yaml"), runner)

    def test_download_models_runs_a_one_off_container_per_service(self):
        self.compose().download_models([Service("a", "capture", DEFAULT_IMAGE, 8080),
                                        Service("b", "worker", DEFAULT_IMAGE, 8080)])
        prefix = ["docker", "compose", "--project-directory", "/project", "-f", "/project/compose.yaml",
                  "run", "--rm", "--no-deps", "-T"]
        commands = [command for command, _ in self.calls]
        names = [command.pop(command.index("--name") + 1) for command in commands]
        for command in commands:
            command.remove("--name")
        self.assertEqual([prefix + ["a", "download-models"], prefix + ["b", "download-models"]], commands)
        self.assertEqual(2, len(set(names)))
        self.assertIsNone(self.calls[0][1]["stdout"])
        self.assertEqual(3600, self.calls[0][1]["timeout"])

    def test_a_hung_model_download_removes_its_container(self):
        commands = []

        def runner(command, **kwargs):
            commands.append(command)
            if "download-models" in command:
                raise subprocess.TimeoutExpired(command, kwargs["timeout"])
            return subprocess.CompletedProcess(command, 0, "", "")

        compose = Compose(Path("/project"), Path("/project/compose.yaml"), runner)
        with self.assertRaisesRegex(UpdateError, r"^Model download for a did not finish in 3600 s$"):
            compose.download_models([Service("a", "all", DEFAULT_IMAGE, 8080)])
        name = commands[0][commands[0].index("--name") + 1]
        self.assertEqual(["docker", "rm", "--force", name], commands[1])

    def test_failed_command_raises_with_the_subcommand_and_exit_code(self):
        with self.assertRaisesRegex(UpdateError, r"^Docker Compose command failed \(pull, exit 1\)$"):
            self.compose(1).pull([Service("a", "all", DEFAULT_IMAGE, 8080)])

    def test_container_ids_are_split_by_line(self):
        self.assertEqual(["x", "y"], self.compose(stdout="x\ny\n\n").container_ids("a"))

    def test_inspect_ignores_one_off_run_containers(self):
        containers = [{"Id": "s", "Config": {"Labels": {"com.docker.compose.oneoff": "False"}}},
                      {"Id": "r", "Config": {"Labels": {"com.docker.compose.oneoff": "True"}}}]
        compose = self.compose(stdout=json.dumps(containers))
        self.assertEqual(["s"], [item["Id"] for item in compose.inspect(["s", "r"])])


class HealthyTests(unittest.TestCase):
    def healthy(self, containers, body=b"ok"):
        class FakeCompose:
            def container_ids(self, name):
                return ["id"] if containers else []

            def inspect(self, ids):
                return containers

        updater = Updater(FakeCompose(), None, "secret", health_timeout=0.01, sleep=lambda _: None,
                          opener=lambda *_args, **_kwargs: Response(body))
        return updater._healthy([Service("koemoji", "all", DEFAULT_IMAGE, 8080)], "target-id")

    def test_requires_a_running_target_container_that_answers_ok(self):
        running = {"State": {"Status": "running"}, "Image": "target-id"}
        self.assertTrue(self.healthy([running]))
        self.assertFalse(self.healthy([]))
        self.assertFalse(self.healthy([running], b"ng"))
        self.assertFalse(self.healthy([{**running, "Image": "other"}]))
        self.assertFalse(self.healthy([{**running, "State": {"Status": "exited"}}]))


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
