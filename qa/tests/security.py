"""SCN-029: two anonymous sessions stay isolated on the actual Compose stack.

Sessions, runs and credentials are disposable. Assertions on tokens never print their values.
"""

import base64
from collections import namedtuple
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from email import message_from_string
import hmac
from http.client import HTTPConnection, HTTPMessage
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
MOST_OPENINGS_PER_CLIENT = 30  # Half of the 60 per minute that all clients share.
IMPORT_BYTES = 2 * 1024 * 1024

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

    def published(self, method, path, headers, body):
        client = HTTPConnection("127.0.0.1", 8080, timeout=10)
        try:
            client.request(method, path, body=body, headers=headers)
            response = client.getresponse()
            return response.status, response.read(65536), response.headers
        finally:
            client.close()

    def inside(self, source, method, path, headers, body):
        # The container is another client address. From web the request goes straight to the service.
        target = "app" if source == "web" else "web"
        lines = {"Host": "127.0.0.1:8080", **headers}
        data = ["--data-binary", body.decode()] if body else []
        output = self.stack.command(
            "docker", "compose", "exec", "-T", source, "curl", "-sS", "-i", "--max-time", "20", "-X", method,
            "--header", "@-", *data, f"http://{target}:8080{path}",
            data="".join(f"{name}: {value}\n" for name, value in lines.items())).stdout
        head, _, text = output.partition("\n\n")
        status, _, fields = head.partition("\n")
        return int(status.split()[1]), text.encode(), message_from_string(fields, HTTPMessage)

    def call(self, method, path, expected, *, cookie=None, csrf=None, origin=ORIGIN, body=None, key=None,
             content=JSON, extra=None, source=None):
        headers = {"Accept": JSON, **(extra or {})}
        if method == "POST":
            headers.update({name: value for name, value in (
                ("Origin", origin), ("Content-Type", content), ("X-CSRF-Token", csrf), ("Idempotency-Key", key),
            ) if value is not None})
        if cookie:
            headers["Cookie"] = "URGENCY_SESSION=" + cookie
        address = path if path.startswith("/") else "/api/v1/" + path
        status, raw, metadata = (self.inside(source, method, address, headers, body) if source
                                 else self.published(method, address, headers, body))
        allowed = expected if isinstance(expected, tuple) else (expected,)
        self.assertIn(status, allowed, f"{method} {path.split('/')[0]}")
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
        header, recovery = reply.headers.get_all("Set-Cookie")
        (proof,) = SimpleCookie(recovery).values()
        self.assertEqual(proof.key, "URGENCY_RECOVERY")
        self.assertTrue(proof["httponly"])
        self.assertEqual((proof["samesite"], proof["path"], proof["domain"]), ("Strict", "/api/v1/sessions", ""))
        self.assertGreaterEqual(len(proof.value), 43)
        (item,) = SimpleCookie(header).values()
        self.assertEqual(item.key, "URGENCY_SESSION")
        self.assertTrue(item["httponly"])
        self.assertEqual((item["samesite"], item["path"], item["domain"]), ("Strict", "/", ""))
        self.assertGreaterEqual(len(item.value), 43, "At least 256 random bits")
        return Session(item.value, reply.body["csrfToken"], reply.body["runId"])

    def post_session(self, token, expected=201, *, cookie=None, source="web", extra=None):
        # By default without the proxy, which limits the sessions that one address can open.
        return self.call("POST", "sessions", expected, cookie=cookie, csrf=token, body=b"{}", source=source,
                         extra=extra)

    def open_together(self, *attempts):
        # One process sends them all: starting one for each takes longer than a request waits for a lock.
        lines = []
        for number, (token, cookie) in enumerate(attempts):
            headers = {"Origin": ORIGIN, "Content-Type": JSON, "X-CSRF-Token": token}
            if cookie:
                headers["Cookie"] = "URGENCY_SESSION=" + cookie
            lines += ["next"] if number else []
            lines += [f'header = "{name}: {value}"' for name, value in headers.items()]
            lines += ['url = "http://app:8080/api/v1/sessions"', 'data = "{}"', 'output = "/dev/null"',
                      "max-time = 20", f'write-out = "{number} %{{http_code}}\\n"']
        output = self.stack.command("docker", "compose", "exec", "-T", "web", "curl", "-sS", "--parallel",
                                    "--parallel-immediate", "--config", "-", data="\n".join(lines) + "\n").stdout
        statuses = dict(line.split() for line in output.splitlines())
        return [int(statuses[str(number)]) for number in range(len(attempts))]

    def open(self, cookie=None):
        token = self.bootstrap(cookie)["csrfToken"]
        session = self.accept(self.post_session(token, cookie=cookie))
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

    def test_openings_wait_at_the_gate_and_use_their_token_once(self):
        # A transaction holds the gate until every request waits for it, so all of them compete for certain.
        session, token = self.open(), self.bootstrap()["csrfToken"]
        waiting = "(SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock')"
        holder = f"""BEGIN;
            UPDATE opening_gate SET window_started_at = now(), window_used = 0;
            DO $$ BEGIN
                FOR attempt IN 1..150 LOOP
                    PERFORM pg_stat_clear_snapshot();
                    EXIT WHEN {waiting} = 5;
                    PERFORM pg_sleep(0.1);
                END LOOP;
            END $$;
            SELECT 'waiting', {waiting};
            SELECT 'session', 'free' FROM web_session WHERE digest =
                (SELECT session_digest FROM run WHERE run_id = '{session.run}') FOR UPDATE SKIP LOCKED;
            COMMIT;"""
        with ThreadPoolExecutor(1) as pool:
            held = self.hold(pool, holder)
            *same, rotated = self.open_together(*[(token, None)] * 4, (session.csrf, session.cookie))
            state = held.result()
        with self.subTest("Every opening waits at the gate, before it locks any session"):
            self.assertEqual(state, ["waiting|5", "session|free"])
        with self.subTest("One token opens one session"):
            self.assertEqual((sorted(same), rotated), ([201, 403, 403, 403], 201))
        with self.subTest("No opening is lost from the shared budget"):
            self.assertEqual(self.stack.sql("urgency", "SELECT window_used FROM opening_gate;"), ["2"])

    def hold(self, pool, transaction):
        held = pool.submit(self.stack.sql, "urgency", transaction)
        sleeping = "SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'PgSleep';"
        while self.stack.sql("urgency", sleeping) == ["0"]:
            self.assertFalse(held.done(), "The gate was never held")
        return held

    @contextmanager
    def held_gate(self):
        # Another transaction keeps the gate until the block ends, or for 10 seconds at most.
        mark = "release-" + secrets.token_hex(8)
        with ThreadPoolExecutor(1) as pool:
            held = self.hold(pool, f"""BEGIN;
                SELECT 1 FROM opening_gate FOR UPDATE;
                DO $$ BEGIN
                    FOR attempt IN 1..100 LOOP
                        EXIT WHEN EXISTS (SELECT 1 FROM consumed_opening WHERE nonce = '{mark}');
                        PERFORM pg_sleep(0.1);
                    END LOOP;
                END $$;
                COMMIT;""")
            try:
                yield held
            finally:
                self.stack.sql("urgency", f"INSERT INTO consumed_opening VALUES ('{mark}', now());")
                held.result()

    def test_only_openings_with_a_valid_proof_wait_for_the_gate(self):
        ended = self.open()
        self.open(ended.cookie)
        invented = secrets.token_urlsafe(32)
        signature = hmac.digest(invented.encode(), b"csrf", "sha256")
        forged = base64.urlsafe_b64encode(signature).decode().rstrip("=")
        for name, csrf, cookie in (("A pair signed by the client", forged, invented),
                                   ("The pair of an ended session", ended.csrf, ended.cookie),
                                   ("An altered token", self.bootstrap()["csrfToken"] + "x", None)):
            with self.subTest(name), self.held_gate() as held:
                self.post_session(csrf, 403, cookie=cookie)
                self.assertFalse(held.done(), "The rejection waited for the gate")

    def test_a_held_gate_rejects_openings_without_spending_their_token(self):
        session, token = self.open(), self.bootstrap()["csrfToken"]
        with self.held_gate() as held:
            reply = self.post_session(token, 503)
            self.assertEqual(reply.body, {"code": "storage_unavailable"})
            self.assertFalse(held.done(), "The opening waited until the gate was free")
            self.start(session)
        self.accept(self.post_session(token))

    def test_one_client_cannot_use_the_whole_opening_budget(self):
        accepted, rejected = 0, None
        while rejected is None:
            # The address is the one of the connection: the client cannot choose another one with a header.
            reply = self.post_session(self.bootstrap()["csrfToken"], (201, 429), source=None,
                                      extra={"X-Forwarded-For": f"203.0.113.{accepted + 1}"})
            if reply.status == 429:
                rejected = reply
            else:
                self.accept(reply)
                accepted += 1
                self.assertLessEqual(accepted, MOST_OPENINGS_PER_CLIENT, "One address can spend the shared budget")
        self.assertEqual((rejected.body, rejected.headers.get("Retry-After")), ({"code": "session_quota"}, "3"))
        # Another address still opens its session through the same proxy.
        token = self.call("GET", "bootstrap", 200, source="app").body["csrfToken"]
        self.accept(self.post_session(token, source="app"))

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

    def test_expired_turn_with_a_pending_order_is_recovered_only_by_its_original_browser(self):
        reply = self.post_session(self.bootstrap()["csrfToken"])
        owner = self.accept(reply)
        recovery = reply.headers.get_all("Set-Cookie")[1].split(";")[0]
        key = secrets.token_hex(16)
        run = self.call("POST", "cases/CA6", 202, cookie=owner.cookie, csrf=owner.csrf, key=key, body=b"{}").body["runId"]
        for _ in range(60):
            evidence = self.evidence(owner, run, 200).body
            if evidence["status"] != "processing":
                break
            time.sleep(0.5)
        self.assertEqual(evidence["status"], "passed")
        self.age(owner, "last_seen_at", 120)
        self.evidence(owner, run, 401)
        self.evidence(self.open(), run, 404)
        self.evidence(self.accept(self.post_session(self.bootstrap()["csrfToken"], cookie=owner.cookie)), run, 404)
        resumed = self.post_session(self.bootstrap()["csrfToken"], cookie=owner.cookie + "; " + recovery)
        self.assertEqual(resumed.body["runId"], run)
        new_cookie = SimpleCookie(resumed.headers.get_all("Set-Cookie")[0])["URGENCY_SESSION"].value
        self.assertTrue(new_cookie != owner.cookie)
        self.evidence(owner, run, 401)
        self.assertEqual(self.call("GET", f"runs/{run}/evidence", 200, cookie=new_cookie).body, evidence)
        again = self.call("POST", "cases/CA6", 202, cookie=new_cookie, csrf=resumed.body["csrfToken"], key=key, body=b"{}")
        self.assertEqual(again.body["runId"], run)

    def test_write_budget_does_not_affect_other_sessions(self):
        busy, calm = self.open(), self.open()
        key = secrets.token_hex(16)
        created = self.start(busy, key=key).body["runId"]
        for _ in range(WRITES_PER_MINUTE - 1):
            self.start(busy, key=key)
        reply = self.start(busy, 429, key=key)
        self.assertIn(int(reply.headers.get("Retry-After")), range(1, 61))
        self.assert_current(busy, created)
        self.start(calm)

    def test_sessions_survive_a_replaced_application_container(self):
        session = self.open()
        created = self.start(session).body["runId"]
        token = self.bootstrap()["csrfToken"]
        self.stack.command("docker", "compose", "stop", "app", timeout=60)
        try:
            self.assertEqual(self.call("GET", "bootstrap", (502, 504)).body, {"code": "service_unavailable"})
        finally:
            self.stack.command("docker", "compose", "up", "-d", "--no-deps", "--force-recreate",
                               "--wait", "--wait-timeout", "120", "app", timeout=150)
        self.wait_for_proxy()
        self.assert_current(session, created)
        self.evidence(session, session.run, 200)
        self.accept(self.post_session(token))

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
        missing = {"code": "not_found"}
        for source, target, url, scope, accepted, found in (
            ("assignments", "app", "http://app:8080/internal/v1/operations/unknown/eligibility?runId=unknown", "", 404,
             missing),
            ("app", "assignments", "http://assignments:8082/internal/v1/assignments/unknown?runId=unknown", "", 404,
             missing),
            # Camas serves this route for the turns of the deployment: an unknown operation of one of them is not found.
            ("assignments", "beds", f"http://beds:8081/internal/v1/reservations/unknown?runId={startup.RUN}", "", 404,
             {"code": "reservation_not_found"}),
            ("assignments", "beds", "http://beds:8081/estado", f"X-Run-Id: {startup.RUN}\n", 200, []),
        ):
            lines = {name: f"X-Service-Token: {self.stack.keys[name + '-token']}\n" for name in services}
            rejected = ["", "X-Service-Token;\n", lines[target] * 2,
                        *(lines[name] for name in services if name != target)]
            for credential in rejected:
                body = self.stack.http(source, url, 403, headers=scope + credential)
                if accepted == 404:
                    self.assertEqual(json.loads(body), {"code": "forbidden"})
            body = json.loads(self.stack.http(source, url, accepted, headers=scope + lines[target]))
            self.assertEqual(body, found)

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

    def test_proxy_errors_of_the_api_have_a_code(self):
        oversized = {"body": b"x" * (IMPORT_BYTES + 1), "content": "application/x-ndjson"}
        for method, path, status, code, options in (
            ("GET", "unknown", 404, "not_found", {}),
            ("DELETE", "health", 404, "not_found", {}),
            ("GET", "/api/unknown", 404, "not_found", {}),
            ("GET", "bootstrap", 421, "misdirected_request", {"extra": {"Host": "rebind.example:8080"}}),
            ("POST", "imports", 413, "payload_too_large", oversized),
        ):
            with self.subTest(method=method, path=path, status=status):
                self.assertEqual(self.call(method, path, status, **options).body, {"code": code})
        # The proxy declares the size of a chunked body, which the service alone rejects.
        self.start(self.open(), body=iter([EMPTY]))
        # A body of exactly the import limit crosses the proxy and the service: only the session is missing.
        most = self.call("POST", "imports", 401, body=b"x" * IMPORT_BYTES, content="application/x-ndjson")
        self.assertEqual(most.body, {"code": "session_required"})

    def test_requests_rejected_before_any_route_have_no_code(self):
        health = "/api/v1/health"
        for method, path, status, host in (("GET", health, 400, None), ("TRACE", health, 405, "127.0.0.1:8080"),
                                           ("GET", health + "?" + "x" * 9000, 414, "127.0.0.1:8080"),
                                           ("GET", health + "?x=|", 400, "127.0.0.1:8080")):
            client = HTTPConnection("127.0.0.1", 8080, timeout=10)
            try:
                client.putrequest(method, path, skip_host=True)
                if host:
                    client.putheader("Host", host)
                client.endheaders()
                response = client.getresponse()
                raw = response.read(65536).lower()
            finally:
                client.close()
            with self.subTest(method=method, status=status, host=host):
                self.assertEqual(response.status, status)
                self.assertNotIn(b'"code"', raw)
                self.assertFalse([word for word in INTERNALS if word in raw], "Internal detail in an error")

    def test_logs_and_database_hold_no_session_material(self):
        opening = self.bootstrap()["csrfToken"]
        session = self.accept(self.post_session(opening))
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
