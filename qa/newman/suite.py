"""newmanTest: the Postman collections of qa/newman/collections against the services of this build.

Brings up a disposable Compose stack (the shared simulator in fast mode with three test turns) and, in a second
project, the isolated Camas instance of the official-qa profile. The private networks stay internal: a relay
container joins them and publishes each service port on the loopback address only, so Newman runs on this host.
Every collection runs once, in order. The JUnit report holds one case per assertion and the checks of the run
itself; the exchanges are kept for contractTest. Both are sanitized: no credential, session token or local path.
"""

import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "qa" / "tests"))
import startup  # noqa: E402

COLLECTIONS = ROOT / "qa" / "newman" / "collections"
REPORT = ROOT / "build" / "suite-reports" / "newmanTest.xml"
EXCHANGES = ROOT / "build" / "qa" / "newman" / "exchanges.json"
MODULES = os.environ.get("QA_NODE_MODULES", "/opt/qa/node_modules")
PUBLIC = "http://127.0.0.1:8080"
# Relay port inside the container, the service behind it and the name of that service in the record.
ROUTES = {18080: ("app:8080", "app"), 18082: ("assignments:8082", "assignments"),
          18081: ("beds:8081", "beds"), 18091: ("beds-official:8081", "official")}
RELAY_CONF = ("worker_processes 1; pid /tmp/relay.pid; error_log stderr warn; events { worker_connections 128; } "
              "stream { " + " ".join(f"server {{ listen {port}; proxy_pass {target}; }}"
                                     for port, (target, _) in ROUTES.items()) + " }")


class Suite:
    def __init__(self, private: Path):
        self.stack = startup.StartupTest()
        self.stack.project = "nm" + secrets.token_hex(10)
        self.official = self.stack.project + "qa"
        self.relay = self.stack.project + "-relay"
        self.stack.directory = private / "keys"
        self.stack.keys = {}
        self.runs = {name: f"qa-{name.lower()}-{uuid.uuid4().hex[:12]}" for name in ("publicRun", "otherRun", "simRun")}
        self.stack.env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "BEDS_"))}
        self.stack.env.update(URGENCY_SECRETS_DIR=str(self.stack.directory), BEDS_TEST_RUN_ID=",".join(self.runs.values()),
                              BEDS_FAST_MODE="true", URGENCY_KAFKA_ENABLED="false", BUILDX_NO_DEFAULT_ATTESTATIONS="1")
        self.private = private
        self.ports = {}

    def up(self):
        self.stack.up()
        self.stack.check_keys()
        self.stack.command("docker", "compose", "--profile", "official-qa", "up", "-d", "--no-deps", "--force-recreate",
                           "--wait", "--wait-timeout", "120", "beds-official", project=self.official, timeout=150)
        publish = [arg for port in ROUTES for arg in ("-p", f"127.0.0.1::{port}")]
        self.stack.command(
            "docker", "create", "--name", self.relay, "--user", "10001:10001", "--read-only", "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges", "--tmpfs", "/tmp", "--network", "bridge", *publish,
            "--env", "RELAY_CONF=" + RELAY_CONF, "--entrypoint", "sh", "urgency-web:local", "-c",
            'printf "%s" "$RELAY_CONF" > /tmp/relay.conf && exec nginx -c /tmp/relay.conf -g "daemon off;"')
        for network in (f"{self.stack.project}_simulation", f"{self.stack.project}_dispatch", f"{self.official}_official_qa"):
            self.stack.command("docker", "network", "connect", network, self.relay)
        self.stack.command("docker", "start", self.relay)
        for port, (_, name) in ROUTES.items():
            bound = self.stack.command("docker", "port", self.relay, f"{port}/tcp").stdout.split()[0]
            host, _, published = bound.rpartition(":")
            self.stack.assertEqual(host, "127.0.0.1")
            self.ports[name] = int(published)
        deadline = time.monotonic() + 60
        for name, port in self.ports.items():
            while not ready(port):
                if time.monotonic() > deadline:
                    raise AssertionError(f"relay to {name} not ready")
                time.sleep(1)

    def down(self):
        subprocess.run(["docker", "rm", "--force", self.relay], capture_output=True, timeout=60)
        for project in (self.official, self.stack.project):
            try:
                self.stack.down(project)
            except Exception as error:  # keep tearing down the other project
                print(f"newmanTest: teardown of a project failed: {type(error).__name__}", file=sys.stderr)

    def run(self):
        targets = dict(self.runs, unknownRun="qa-unknown-" + uuid.uuid4().hex[:12], origin=PUBLIC, api=PUBLIC + "/api/v1",
                       appUrl=self.url("app"), assignmentsUrl=self.url("assignments"), bedsUrl=self.url("beds"),
                       bedsOfficialUrl=self.url("official"))
        output = self.private / "results.json"
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.private), "NODE_PATH": MODULES,
               "QA_NEWMAN_TARGETS": json.dumps(targets), "QA_APP_TOKEN": self.stack.keys["app-token"],
               "QA_ASSIGNMENTS_TOKEN": self.stack.keys["assignments-token"], "QA_BEDS_TOKEN": self.stack.keys["beds-token"]}
        started = time.monotonic()
        result = subprocess.run(["node", str(ROOT / "qa" / "newman" / "run.cjs"), str(COLLECTIONS), str(output)],
                                env=env, capture_output=True, text=True, timeout=600, cwd=self.private)
        if result.returncode != 0 or not output.is_file():
            raise AssertionError(f"newman runner exit {result.returncode}: {self.clean(result.stderr)[-400:]}")
        print(f"newmanTest: collections ran in {time.monotonic() - started:.1f} s")
        return json.loads(output.read_text())

    def url(self, name):
        return f"http://127.0.0.1:{self.ports[name]}"

    def clean(self, text):
        return sanitize(text, self.secrets([]))

    def secrets(self, results):
        values = set(self.stack.keys.values())
        for record in results:
            for exchange in record["exchanges"]:
                for token in re.findall(r'"csrfToken"\s*:\s*"([^"]+)"', exchange.get("body") or ""):
                    values.add(token)
        return values


def ready(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=2) as connection:
            connection.sendall(b"GET /actuator/health/readiness HTTP/1.0\r\nHost: qa\r\n\r\n")
            return connection.recv(64).startswith(b"HTTP/1.1 200")
    except OSError:
        return False


def sanitize(text, values):
    for value in sorted(values, key=len, reverse=True):
        if value:
            text = text.replace(value, "[redacted]")
    for local in {str(ROOT), str(Path.home()), tempfile.gettempdir()}:
        text = text.replace(local, "[local]")
    return text


def mask(body):
    # Session tokens keep their length, so the contract can still check them.
    return re.sub(r'("csrfToken"\s*:\s*")([^"]+)(")', lambda m: m.group(1) + "x" * len(m.group(2)) + m.group(3), body)


def items(file):
    def walk(entries):
        for entry in entries:
            yield from walk(entry["item"]) if "item" in entry else [entry["name"]]
    return list(walk(json.loads((COLLECTIONS / file).read_text(encoding="utf-8"))["item"]))


def report(results, values, service_of):
    root = ET.Element("testsuites", name="newmanTest")
    failures = []
    for record in results:
        owner = "newmanTest." + record["collection"].split(".")[0]
        cases, seen = [], {}

        def case(name, problem, seconds=0.0):
            seen[name] = seen.get(name, 0) + 1
            unique = name if seen[name] == 1 else f"{name} ({seen[name]})"
            cases.append((sanitize(unique, values), sanitize(problem, values) if problem else None, seconds))

        for assertion in record["assertions"]:
            case(f"{assertion['item']} · {assertion['name']}", assertion["error"], assertion.get("seconds", 0.0))
        executed = {exchange["item"] for exchange in record["exchanges"]}
        missing = [name for name in items(record["collection"]) if name not in executed]
        case("Todas las solicitudes se ejecutaron", f"sin ejecutar: {missing}" if missing else None)
        unanswered = [exchange["item"] for exchange in record["exchanges"] if exchange["status"] is None]
        case("Todas las solicitudes obtuvieron respuesta", f"sin respuesta: {unanswered}" if unanswered else None)
        errors = [f"{error['item']}: {error['error']}" for error in record["errors"]]
        case("Sin errores de script ni del ejecutor", "; ".join(errors) if errors else None)
        exposed = [exchange["item"] for exchange in record["exchanges"]
                   if any(value and value in (exchange.get("body") or "") for value in service_of["credentials"])]
        case("Ninguna respuesta expone una credencial de servicio", f"expuesta en: {exposed}" if exposed else None)

        group = ET.SubElement(root, "testsuite", name=record["name"] or owner, tests=str(len(cases)),
                              failures=str(sum(1 for c in cases if c[1])), errors="0", skipped="0")
        for name, problem, seconds in cases:
            element = ET.SubElement(group, "testcase", classname=owner, name=name, time=f"{seconds:.3f}")
            if problem:
                ET.SubElement(element, "failure", message="assertion failed").text = problem
                failures.append(f"{record['collection']}: {name}: {problem}")
    return root, failures


def main():
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    EXCHANGES.parent.mkdir(parents=True, exist_ok=True)
    for stale in (REPORT, EXCHANGES):
        if stale.exists():
            stale.unlink()
    private = Path(tempfile.mkdtemp(prefix="newman-"))
    os.chmod(private, 0o700)
    suite = Suite(private)
    try:
        try:
            suite.up()
            results = suite.run()
        finally:
            suite.down()
        values = suite.secrets(results)
        service_of = {"credentials": set(suite.stack.keys.values())}
        root, failures = report(results, values, service_of)
        body = ET.tostring(root, encoding="utf-8", xml_declaration=True).decode("utf-8")
        ports = {port: name for name, port in suite.ports.items()}
        exchanges = []
        for record in results:
            for exchange in record["exchanges"]:
                service = ports.get(exchange["port"], "public" if exchange["port"] == 8080 else "unknown")
                exchanges.append({"collection": record["collection"], "service": service, "item": exchange["item"],
                                  "method": exchange["method"], "path": exchange["path"], "status": exchange["status"],
                                  "contentType": exchange["contentType"], "cacheControl": exchange["cacheControl"],
                                  "retryAfter": exchange["retryAfter"], "body": mask(exchange["body"] or "")})
        exchanges_text = sanitize(json.dumps(exchanges, ensure_ascii=False, indent=1), values)
        # The oracle of the sanitization: neither output may hold a credential, a session token or a local path.
        leaks = [label for label, text in (("report", body), ("exchanges", exchanges_text))
                 if any(value and value in text for value in values)
                 or any(local in text for local in (str(ROOT), str(Path.home()), str(private)))]
        if leaks:
            raise AssertionError(f"unsanitized output: {leaks}")
        REPORT.write_text(body, encoding="utf-8")
        EXCHANGES.write_text(exchanges_text + "\n", encoding="utf-8")
    finally:
        shutil.rmtree(private, ignore_errors=True)
    total = sum(len(group.findall("testcase")) for group in root.findall("testsuite"))
    print(f"newmanTest: {total - len(failures)} of {total} cases passed, {len(exchanges)} exchanges recorded")
    for failure in failures:
        print("newmanTest: FAILED " + failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
