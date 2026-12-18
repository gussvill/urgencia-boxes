"""A disposable Compose project of the whole product, started like ./dev up, whose proxy listens on a loopback port that
Docker chooses (compose.isolated.yaml). The suites of QA-002 that run in the background of the build start these
beside the suites that publish 127.0.0.1:8080.

The proxy serves only the published names and the services accept only the origin of the console, so every client of
such a stack sends Host 127.0.0.1:8080 and that origin, as a browser on the published port does. Every patient is
fictitious, and the output of a command never reaches a report, because it may hold credentials.
"""

import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import tempfile
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
OVERLAY = "qa/isolated/compose.isolated.yaml"
PUBLISHED = "127.0.0.1:8080"
ORIGIN = "http://" + PUBLISHED
LAUNCH = ("import sys; sys.path.insert(0, 'scripts'); import runtime; "
          f"runtime.COMPOSE += ['-f', 'compose.yaml', '-f', '{OVERLAY}']; runtime.main()")


def stop_on_terminate():
    """The build stops a run that outlives it with SIGTERM: leave through the finally blocks, which remove the stacks."""
    def leave(signum, _frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, leave)


class Stack:
    def __init__(self, label, **settings):
        self.project = label + secrets.token_hex(8)
        self.private = tempfile.TemporaryDirectory(prefix=label + "-")
        self.keys = Path(self.private.name) / "keys"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "BEDS_"))}
        self.env.update(COMPOSE_PROJECT_NAME=self.project, URGENCY_SECRETS_DIR=str(self.keys), URGENCY_PREBUILT="true",
                        URGENCY_KAFKA_ENABLED="false", BEDS_TEST_RUN_ID="ops-startup",
                        BUILDX_NO_DEFAULT_ATTESTATIONS="1", **settings)
        self.port = None

    def command(self, *args, timeout=120, data=None):
        result = subprocess.run(args, cwd=ROOT, env=self.env, input=data, capture_output=True, text=True,
                                timeout=timeout, check=False)
        if result.returncode != 0:
            raise RuntimeError(f"{args[0]} {args[1]} {args[2] if len(args) > 2 else ''} ended with exit code "
                               f"{result.returncode}")
        return result.stdout

    def compose(self, *args, timeout=120):
        return self.command("docker", "compose", "--project-name", self.project, "-f", "compose.yaml", "-f", OVERLAY,
                            *args, timeout=timeout)

    def up(self):
        started = time.monotonic()
        self.command("python3", "-I", "-B", "-c", LAUNCH, "up", timeout=480)
        bound = self.compose("port", "web", "8080").split()[0]
        host, _, port = bound.rpartition(":")
        if host != "127.0.0.1":
            raise RuntimeError("the proxy of an isolated stack must listen on the loopback address only")
        self.port = int(port)
        self.started_in = time.monotonic() - started
        return self

    def down(self):
        # Within the 180 s that the build waits for a run it stops (BackgroundSuites in build.gradle.kts).
        try:
            subprocess.run(["docker", "compose", "--project-name", self.project, "-f", "compose.yaml", "-f", OVERLAY,
                            "--profile", "*", "down", "--volumes", "--remove-orphans"],
                           cwd=ROOT, env=self.env, capture_output=True, timeout=120, check=False)
        finally:
            self.private.cleanup()

    def describe(self):
        """What a Node suite needs to reach and operate this stack: its port, its Compose files, the settings it started
        with and the command that starts it again, as ./dev up does."""
        names = ("COMPOSE_PROJECT_NAME", "URGENCY_SECRETS_DIR", "URGENCY_PREBUILT", "URGENCY_KAFKA_ENABLED",
                 "BEDS_TEST_RUN_ID", "BUILDX_NO_DEFAULT_ATTESTATIONS")
        return {"project": self.project, "port": self.port, "files": ["compose.yaml", OVERLAY], "launch": LAUNCH,
                "environment": {name: self.env[name] for name in names}}


def exchange(port, method, route, body=None, headers=None, raw=None, timeout=30):
    """One HTTP exchange with the proxy of a stack, as the console on the published port sends it."""
    data = raw if raw is not None else (None if body is None else json.dumps(body).encode("utf-8"))
    address = f"http://127.0.0.1:{port}{route}"
    request = urllib.request.Request(address, data=data, method=method)
    request.add_header("Host", PUBLISHED)
    request.add_header("Accept", "application/json")
    if data is not None and raw is None:
        request.add_header("Content-Type", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, text, answer = response.status, response.read().decode("utf-8"), response.headers
    except urllib.error.HTTPError as error:
        status, text, answer = error.code, error.read().decode("utf-8"), error.headers
    try:
        document = json.loads(text) if text.strip() else None
    except ValueError:
        document = None
    return status, document, answer


class Session:
    """A session of the public API, opened as the console opens it."""

    def __init__(self, port):
        self.port = port
        self.keys = 0
        status, opening, _ = exchange(port, "GET", "/api/v1/bootstrap")
        if status != 200:
            raise AssertionError(f"bootstrap answered {status}")
        status, document, headers = exchange(port, "POST", "/api/v1/sessions", {},
                                             {"Origin": ORIGIN, "X-CSRF-Token": opening["csrfToken"]})
        cookie = re.match(r"URGENCY_SESSION=([^;]+)", headers.get("Set-Cookie") or "")
        if status != 201 or not cookie:
            raise AssertionError(f"opening a session answered {status}")
        self.cookie = cookie.group(1)
        self.csrf = document["csrfToken"]
        self.run = document["runId"]

    def read(self, route):
        path = "/api/v1" + route
        status, document, _ = exchange(self.port, "GET", path, None, {"Cookie": "URGENCY_SESSION=" + self.cookie})
        if status != 200:
            raise AssertionError(f"GET {route} answered {status}")
        return document

    def write(self, route, body=None, expected=200, raw=None, kind=None):
        self.keys += 1
        headers = {"Origin": ORIGIN, "Cookie": "URGENCY_SESSION=" + self.cookie, "X-CSRF-Token": self.csrf,
                   "Idempotency-Key": f"qa-{secrets.token_hex(6)}-{self.keys}"}
        if kind:
            headers["Content-Type"] = kind
        path = "/api/v1" + route
        status, document, _ = exchange(self.port, "POST", path, body, headers, raw=raw)
        if status != expected:
            raise AssertionError(f"POST {route} answered {status}: {(document or {}).get('code')}")
        return document

    def imported(self, lines, patience=120):
        """Imports a JSONL day into a new replay shift of this session and waits until its evidence is complete."""
        content = "".join(json.dumps(line, ensure_ascii=False) + "\n" for line in lines).encode("utf-8")
        run = self.write("/imports", raw=content, expected=202, kind="application/x-ndjson")["runId"]
        route = "/runs/" + run + "/evidence"
        deadline = time.monotonic() + patience
        while True:
            evidence = self.read(route)
            if evidence["status"] != "processing":
                self.run = run
                return evidence
            if time.monotonic() > deadline:
                raise AssertionError("the import did not end in time")
            time.sleep(0.2)
