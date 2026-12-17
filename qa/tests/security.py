"""SCN-029: two anonymous sessions stay isolated on the actual Compose stack.

Sessions, runs and credentials are disposable. Assertions on tokens never print their values.
"""

from collections import namedtuple
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import json
import os
from pathlib import Path
import re
import secrets
import tempfile
import threading
import time
import unittest

import startup


ORIGIN = "http://127.0.0.1:8080"
JSON = "application/json"
EMPTY = b'{"scenario":"empty"}'
IDENTIFIER = re.compile(r"[A-Za-z0-9_-]{1,128}")
INTERNALS = (b"jdbc", b"postgres", b"sql", b"exception", b"java", b"kotlin", b"spring", b"tomcat", b"/run/secrets")
WRITES_PER_MINUTE = 60

Reply = namedtuple("Reply", "status body headers")
Session = namedtuple("Session", "cookie csrf run")


class SecurityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        private = tempfile.TemporaryDirectory(prefix="sec-", dir="/tmp")
        cls.addClassCleanup(private.cleanup)
        cls.stack = stack = startup.StartupTest()
        stack.project = "sec" + secrets.token_hex(10)
        stack.directory = Path(private.name) / "keys"
        stack.keys = {}
        stack.env = {k: v for k, v in os.environ.items() if not k.startswith("COMPOSE_")}
        stack.env.update(URGENCY_SECRETS_DIR=str(stack.directory), BEDS_TEST_RUN_ID=startup.RUN,
                         URGENCY_KAFKA_ENABLED="false", BUILDX_NO_DEFAULT_ATTESTATIONS="1")
        cls.addClassCleanup(stack.down, stack.project)
        stack.up()
        stack.check_keys()

    def call(self, method, path, expected, *, cookie=None, csrf=None, origin=ORIGIN, body=None, key=None,
             content=JSON, extra=None):
        headers = {"Accept": JSON, **(extra or {})}
        if method == "POST":
            headers.update({name: value for name, value in (
                ("Origin", origin), ("Content-Type", content), ("X-CSRF-Token", csrf), ("Idempotency-Key", key),
            ) if value is not None})
        if cookie:
            headers["Cookie"] = "URGENCY_SESSION=" + cookie
        client = HTTPConnection("127.0.0.1", 8080, timeout=10)
        try:
            client.request(method, "/api/v1/" + path, body=body, headers=headers)
            response = client.getresponse()
            raw, status, metadata = response.read(65536), response.status, response.headers
        finally:
            client.close()
        allowed = expected if isinstance(expected, tuple) else (expected,)
        self.assertIn(status, allowed, f"{method} /api/v1/{path.split('/')[0]}")
        self.assertEqual(metadata.get_content_type(), JSON)
        self.assertIn("no-store", metadata.get("Cache-Control", ""))
        self.assertIsNone(metadata.get("Access-Control-Allow-Origin"))
        self.assertFalse(cookie and cookie.encode() in raw, "Session identifier in a response body")
        result = json.loads(raw)
        if status >= 400:
            self.assertEqual(set(result), {"code"})
            self.assertRegex(result["code"], IDENTIFIER)
            self.assertIsNone(metadata.get("Set-Cookie"))
            self.assertFalse([word for word in INTERNALS if word in raw.lower()], "Internal detail in an error")
        return Reply(status, result, metadata)

    def bootstrap(self, cookie=None):
        reply = self.call("GET", "bootstrap", 200, cookie=cookie)
        self.assertIsNone(reply.headers.get("Set-Cookie"))
        self.assertEqual(set(reply.body), {"csrfToken", "runId", "revision"} if cookie else {"csrfToken"})
        return reply.body

    def accept(self, reply):
        self.assertEqual(reply.status, 201)
        self.assertEqual(set(reply.body), {"csrfToken", "runId", "revision"})
        self.assertRegex(reply.body["runId"], IDENTIFIER)
        self.assertEqual(reply.body["revision"], 0)
        (header,) = reply.headers.get_all("Set-Cookie")
        (item,) = SimpleCookie(header).values()
        self.assertEqual(item.key, "URGENCY_SESSION")
        self.assertTrue(item["httponly"])
        self.assertEqual((item["samesite"], item["path"], item["domain"]), ("Strict", "/", ""))
        self.assertGreaterEqual(len(item.value), 43, "At least 256 random bits")
        return Session(item.value, reply.body["csrfToken"], reply.body["runId"])

    def open(self, cookie=None):
        token = self.bootstrap(cookie)["csrfToken"]
        session = self.accept(self.call("POST", "sessions", 201, cookie=cookie, csrf=token, body=b"{}"))
        self.assertFalse(session.csrf == token, "The token must rotate with the session")
        return session

    def start(self, session, expected=201, *, key=None, body=EMPTY, **changes):
        values = {"cookie": session.cookie, "csrf": session.csrf, "key": key or secrets.token_hex(16), **changes}
        return self.call("POST", "scenarios", expected, body=body, **values)

    def evidence(self, session, run, expected):
        return self.call("GET", f"runs/{run}/evidence", expected, cookie=session and session.cookie)

    def assert_current(self, session, run=None):
        state = self.bootstrap(session.cookie)
        self.assertEqual(state["runId"], run or session.run)
        self.assertTrue(state["csrfToken"] == session.csrf, "A reload must keep the current token")

    def runs(self):
        return self.stack.sql("urgency", "SELECT session_digest, run_id, ordinal, revision FROM run ORDER BY run_id;")

    def test_scn_029_missing_csrf_or_foreign_owner_has_no_effect(self):
        first, second = self.open(), self.open()
        self.assertFalse(first.cookie == second.cookie or first.csrf == second.csrf or first.run == second.run)
        before = self.runs()
        for changes in ({"csrf": None}, {"csrf": second.csrf}, {"csrf": first.csrf + "x"},
                        {"csrf": self.bootstrap()["csrfToken"]},
                        {"origin": None}, {"origin": "https://other.invalid"}, {"origin": "null"}):
            self.start(first, 403, **changes)
        self.start(first, 401, cookie=None)
        self.start(first, 401, cookie=secrets.token_urlsafe(32))

        self.assertEqual(self.evidence(second, second.run, 200).body["runId"], second.run)
        foreign = self.evidence(first, second.run, 404).body
        unknown = self.evidence(first, "run-" + secrets.token_hex(12), 404).body
        self.assertEqual(foreign, unknown, "A foreign run must look like an unknown one")
        self.evidence(None, second.run, 401)

        self.assertEqual(self.runs(), before)
        self.assert_current(first)
        self.assert_current(second)

    def test_scn_029_forged_internal_identity_is_ignored(self):
        first, second = self.open(), self.open()
        forged = {"X-Run-Id": second.run, "X-Session-Id": second.cookie,
                  "X-Service-Token": self.stack.keys["app-token"]}
        path = f"runs/{second.run}/evidence"
        self.call("GET", path, 404, cookie=first.cookie, extra=forged)
        self.call("GET", path, 401, extra=forged)
        self.assertEqual(self.call("GET", "bootstrap", 200, cookie=first.cookie, extra=forged).body["runId"], first.run)
        # The service itself ignores the same headers when a caller skips the proxy.
        lines = "".join(f"{name}: {value}\n" for name, value in forged.items())
        for cookie, expected in ((f"Cookie: URGENCY_SESSION={first.cookie}\n", 404), ("", 401)):
            self.stack.http("web", "http://app:8080/api/v1/" + path, expected, headers=lines + cookie)

    def test_scn_029_scenario_retries_stay_inside_their_session(self):
        first, second = self.open(), self.open()
        key = secrets.token_hex(16)
        created = self.start(first, key=key).body
        self.assertEqual(set(created), {"runId", "revision"})
        self.assertNotEqual(created["runId"], first.run)
        self.assertEqual(self.start(first, key=key).body, created)
        self.start(first, 409, key=key, body=b'{"scenario":"queue"}')
        self.assert_current(first, created["runId"])
        self.assert_current(second)
        other = self.start(second, key=key).body
        self.assertNotEqual(other["runId"], created["runId"])
        self.evidence(first, first.run, 200)
        self.evidence(first, other["runId"], 404)

    def together(self, *actions):
        barrier = threading.Barrier(len(actions), timeout=10)

        def release(action):
            barrier.wait()
            return action()

        with ThreadPoolExecutor(len(actions)) as pool:
            return [task.result() for task in [pool.submit(release, action) for action in actions]]

    def test_opening_token_is_consumed_once_under_concurrency(self):
        token = self.bootstrap()["csrfToken"]
        replies = self.together(*[lambda: self.call("POST", "sessions", (201, 403), csrf=token, body=b"{}")] * 4)
        self.assertEqual(sorted(reply.status for reply in replies), [201, 403, 403, 403])
        self.assert_current(self.accept(next(reply for reply in replies if reply.status == 201)))

    def test_concurrent_scenarios_are_serialized_by_session(self):
        session, key = self.open(), secrets.token_hex(16)
        same = self.together(*[lambda: self.start(session, key=key)] * 4)
        self.assertEqual(len({reply.body["runId"] for reply in same}), 1, "One action creates one run")
        distinct = self.together(*[lambda: self.start(session)] * 4)
        self.assertEqual(len({reply.body["runId"] for reply in same + distinct}), 5)

    def test_rotation_revokes_the_previous_session(self):
        previous = self.open()
        current = self.open(previous.cookie)
        self.assertFalse(previous.cookie == current.cookie or previous.run == current.run)
        self.start(previous, 401)
        self.start(current, 403, csrf=previous.csrf)
        self.evidence(current, previous.run, 404)
        self.assert_current(current)

    def age(self, session, column, minutes):
        self.stack.sql("urgency", f"UPDATE web_session SET {column} = {column} - interval '{minutes} minutes' "
                       f"WHERE digest = (SELECT session_digest FROM run WHERE run_id = '{session.run}');")

    def test_sessions_expire_by_inactivity_and_by_age(self):
        idle, old = self.open(), self.open()
        self.age(idle, "last_seen_at", 59)
        self.assert_current(idle)
        self.age(idle, "last_seen_at", 60)
        self.age(old, "opened_at", 239)
        self.assert_current(old)
        self.age(old, "opened_at", 1)
        for session in (idle, old):
            self.evidence(session, session.run, 401)
            self.start(session, 401)
            reply = self.call("GET", "bootstrap", 200, cookie=session.cookie)
            self.assertEqual(set(reply.body), {"csrfToken"}, "An expired session starts over")

    def test_write_budget_does_not_affect_other_sessions(self):
        busy, calm = self.open(), self.open()
        key = secrets.token_hex(16)
        created = self.start(busy, key=key).body["runId"]
        for _ in range(WRITES_PER_MINUTE - 1):
            self.start(busy, key=key)
        reply = self.start(busy, 429, key=key)
        self.assertEqual(reply.headers.get("Retry-After"), "60")
        self.assert_current(busy, created)
        self.start(calm)

    def test_sessions_survive_a_replaced_application_container(self):
        session = self.open()
        created = self.start(session).body["runId"]
        token = self.bootstrap()["csrfToken"]
        self.stack.command("docker", "compose", "up", "-d", "--no-deps", "--force-recreate",
                           "--wait", "--wait-timeout", "120", "app", timeout=150)
        self.wait_for_proxy()
        self.assert_current(session, created)
        self.evidence(session, session.run, 200)
        self.accept(self.call("POST", "sessions", 201, csrf=token, body=b"{}"))

    def wait_for_proxy(self):
        # The proxy caches the address of the replaced container for a few seconds.
        deadline = time.monotonic() + 20
        while True:
            client = HTTPConnection("127.0.0.1", 8080, timeout=5)
            try:
                client.request("GET", "/api/v1/health")
                status = client.getresponse().status
            except OSError:
                status = None
            finally:
                client.close()
            if status == 200:
                return
            self.assertLess(time.monotonic(), deadline, "The proxy does not reach the new container")
            time.sleep(0.5)

    def test_private_routes_accept_only_the_credential_of_their_service(self):
        services = ("app", "assignments", "beds")
        for source, target, url, scope, accepted in (
            ("assignments", "app", "http://app:8080/internal/v1/operations/unknown/eligibility?runId=unknown", "", 404),
            ("app", "assignments", "http://assignments:8082/internal/v1/assignments/unknown?runId=unknown", "", 404),
            ("assignments", "beds", "http://beds:8081/estado", f"X-Run-Id: {startup.RUN}\n", 200),
        ):
            lines = {name: f"X-Service-Token: {self.stack.keys[name + '-token']}\n" for name in services}
            rejected = ["", "X-Service-Token;\n", lines[target] * 2,
                        *(lines[name] for name in services if name != target)]
            for credential in rejected:
                body = self.stack.http(source, url, 403, headers=scope + credential)
                if target != "beds":
                    self.assertEqual(json.loads(body), {"code": "forbidden"})
            body = json.loads(self.stack.http(source, url, accepted, headers=scope + lines[target]))
            if accepted == 404:
                self.assertEqual(body, {"code": "not_found"})

        # Unlisted private routes are closed too, and the proxy publishes none of them.
        for source, url in (("assignments", "http://beds:8081/internal/v1/reservations/unknown?runId=unknown"),
                            ("assignments", "http://app:8080/internal/unknown"),
                            ("app", "http://assignments:8082/internal/unknown")):
            self.stack.http(source, url, 403)
        for name in services:
            credential = f"X-Service-Token: {self.stack.keys[name + '-token']}\n"
            self.stack.http(None, ORIGIN + "/internal/v1/operations/unknown/eligibility?runId=unknown", 404,
                            headers=credential)

    def test_invalid_input_is_rejected_without_echo(self):
        session, marker = self.open(), secrets.token_hex(12)
        for body, content, expected in (
            (b'{"scenario":', JSON, 400),
            (EMPTY, "text/plain", 415),
            (b'{"scenario":7}', JSON, 422),
            (json.dumps({"scenario": marker}).encode(), JSON, 422),
            (json.dumps({"scenario": "empty", "extra": marker}).encode(), JSON, 422),
            (json.dumps({"scenario": marker * 1000}).encode(), JSON, 413),
        ):
            reply = self.start(session, expected, body=body, content=content)
            self.assertNotIn(marker, json.dumps(reply.body))
        self.assert_current(session)

    def test_logs_and_database_hold_no_session_material(self):
        opening = self.bootstrap()["csrfToken"]
        session = self.accept(self.call("POST", "sessions", 201, csrf=opening, body=b"{}"))
        self.start(session)
        self.start(session, 403, csrf=None)
        self.start(session, 400, body=b'{"scenario":')
        output = self.stack.command("docker", "compose", "logs", "--no-color")
        logs = output.stdout + output.stderr
        self.assertIn("Started Application", logs)
        self.stack.assert_redacted(logs)
        self.assertFalse(any(value in logs for value in (opening, *session)), "Session material in a log")
        stored = "".join(str(self.stack.sql("urgency", f"SELECT row_to_json(t) FROM {table} t;"))
                         for table in ("web_session", "run", "session_action", "consumed_opening"))
        self.assertIn(session.run, stored)
        self.assertFalse(any(value in stored for value in (opening, session.cookie, session.csrf)),
                         "Session material in the database")


if __name__ == "__main__":
    unittest.main()
