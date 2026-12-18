"""newmanTest: the seven Postman collections of qa/newman/collections against the services of this build.

Brings up a disposable Compose stack (the shared simulator in fast mode with three test turns) and, in a second
project, the isolated Camas instance of the official-qa profile. The three services of the stack talk to each other
through an observer (compose.qa.yaml): it records every call of Asignaciones to Camas, can pause the automatic
delivery of Urgencia to Asignaciones and can hold the result of one operation. The private networks stay internal: a
relay container joins them and publishes each service port on the loopback address only, so Newman runs on this host.

The collections run once each, in stages:
  1. with the delivery of Urgencia on: the shared and official Camas, the service credentials and the acceptance of X1
     and X2 through the public API (CA1, CA5 and CA6 in their own turns);
  2. with the delivery paused: Asignaciones alone, on two operations prepared in Urgencia beforehand (one turn with
     fail_twice, another offline) and one that Urgencia does not know;
  3. the operations between Urgencia and Asignaciones, on a third operation that Asignaciones reserved while its
     results were held, so Urgencia has not been told;
  4. the public flow, last, because it spends the openings of the client.
Then the record of the observer is the oracle of the connector: at most three sends with one key, the same patient
and turn on each, no call for the unknown operation or the other patient, both routes of Camas, the pause and the hold.

The JUnit report holds one case per assertion, the checks of each collection (all requests ran and were answered,
each one with its checks, no script error, no exposed credential), the oracle of the connector, the set of seven
collections, the integrity of the collections copied from the challenge, and the negative proofs of these checks. The
exchanges are kept for contractTest. Both are sanitized: no credential, session token or local path.
"""

from collections import Counter
import hashlib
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
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "qa" / "tests"))
import startup  # noqa: E402

COLLECTIONS = ROOT / "qa" / "newman" / "collections"
COMPOSE = (ROOT / "compose.yaml", ROOT / "qa" / "newman" / "compose.qa.yaml")
REPORT = ROOT / "build" / "suite-reports" / "newmanTest.xml"
EXCHANGES = ROOT / "build" / "qa" / "newman" / "exchanges.json"
MODULES = os.environ.get("QA_NODE_MODULES", "/opt/qa/node_modules")
PUBLIC = "http://127.0.0.1:8080"
# Relay port inside the container, the service behind it and the name of that service in the record.
ROUTES = {18080: ("app:8080", "app"), 18082: ("assignments:8082", "assignments"),
          18081: ("beds:8081", "beds"), 18091: ("beds-official:8081", "official")}
# The seven collections, by stage. The files of the directory must be exactly these.
LIVE = ("camas-compartido.postman_collection.json", "credenciales-servicio.postman_collection.json",
        "camas-oficial.postman_collection.json", "urgencia-aceptacion.postman_collection.json")
ASSIGNMENTS = "asignaciones.postman_collection.json"
OPERATIONS = "operaciones.postman_collection.json"
PUBLIC_FLOW = "urgencia-publica.postman_collection.json"
SEVEN = LIVE + (ASSIGNMENTS, OPERATIONS, PUBLIC_FLOW)
# Collections copied byte for byte from the challenge (postman/internal): an altered copy is an altered reference.
REFERENCES = {
    "camas-oficial.postman_collection.json": "fa96adf39eb8550a3876d7c63cb2c8d470c54f1e0bca2e9ef72c5102d2cca8c2",
    ASSIGNMENTS: "0c8279f261110928382aa907b656890f7d4f91debc9dcf7cf586769f902815f6",
    OPERATIONS: "abdc4939bd7ea0279f1dc47f82e3b5039d1b06a3109675381a6774d3bdffece1",
}
PATIENT = "PAC-103"
STRANGER = "PAC-104"
IDENTIFIER = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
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
        self.observer = None
        self.paused_at = 0
        self.prepared = {}
        self.calls = {}

    def compose(self, *args, timeout=60):
        files = [arg for path in COMPOSE for arg in ("-f", str(path))]
        return self.stack.command("docker", "compose", *files, *args, timeout=timeout)

    def up(self):
        self.stack.up()
        self.stack.check_keys()
        # The services of the stack, again, with the observer between them.
        self.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "180", "observer", "app", "assignments", timeout=240)
        self.observer = self.stack.command(
            "docker", "ps", "-q", "--filter", f"label=com.docker.compose.project={self.stack.project}",
            "--filter", "label=com.docker.compose.service=observer").stdout.split()[0]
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
        started = time.monotonic()
        results = self.newman(LIVE)
        # Stage 2: Asignaciones alone. The automatic delivery of Urgencia waits, so the operations that Urgencia
        # creates now reach Asignaciones only through the collection.
        self.pause()
        reserve, pending = self.turn(), self.turn()
        self.simulate(reserve, "fail_twice")
        self.simulate(pending, "offline")
        unknown = "op-" + str(uuid.uuid4())
        self.prepared.update(reserve=reserve, pending=pending, unknown=unknown)
        results += self.newman((ASSIGNMENTS,), {
            "runId": reserve["runId"], "visitId": reserve["visitId"], "reserveOp": reserve["operationId"],
            "pendingRunId": pending["runId"], "pendingVisitId": pending["visitId"], "pendingOp": pending["operationId"],
            "patientId": PATIENT, "pendingPatientId": PATIENT, "unknownOp": unknown})
        # Stage 3: an operation that Asignaciones reserved after three sends while its results were held.
        held = self.turn()
        self.hold(held["operationId"])
        self.simulate(held, "fail_twice")
        box = self.reserve(held)
        self.prepared.update(held=held)
        results += self.newman((OPERATIONS,), {
            "runId": held["runId"], "visitId": held["visitId"], "patientId": PATIENT, "operationId": held["operationId"],
            "box": box, "otherBox": "QA-OTHER-BOX"})
        results += self.newman((PUBLIC_FLOW,))
        print(f"newmanTest: collections ran in {time.monotonic() - started:.1f} s")
        self.calls = {name: self.observed(name) for name in ("beds.log", "assignments.log", "app.log")}
        return results

    def newman(self, files, values=None):
        targets = dict(self.runs, unknownRun="qa-unknown-" + uuid.uuid4().hex[:12], origin=PUBLIC, api=PUBLIC + "/api/v1",
                       appUrl=self.url("app"), assignmentsUrl=self.url("assignments"), bedsUrl=self.url("beds"),
                       bedsOfficialUrl=self.url("official"))
        output = self.private / "results.json"
        if output.exists():
            output.unlink()
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.private), "NODE_PATH": MODULES,
               "QA_NEWMAN_TARGETS": json.dumps(targets), "QA_NEWMAN_ORDER": json.dumps(list(files)),
               "QA_NEWMAN_VALUES": json.dumps({files[0]: values} if values else {}),
               "QA_APP_TOKEN": self.stack.keys["app-token"], "QA_ASSIGNMENTS_TOKEN": self.stack.keys["assignments-token"],
               "QA_BEDS_TOKEN": self.stack.keys["beds-token"]}
        result = subprocess.run(["node", str(ROOT / "qa" / "newman" / "run.cjs"), str(COLLECTIONS), str(output)],
                                env=env, capture_output=True, text=True, timeout=600, cwd=self.private)
        if result.returncode != 0 or not output.is_file():
            raise AssertionError(f"newman runner exit {result.returncode}: {self.clean(result.stderr)[-400:]}")
        return json.loads(output.read_text())

    # The preparation of the private collections, through the same routes a browser and the services use.

    def turn(self):
        """A new turn of a new public session with PAC-103 waiting and one dispatch, which Urgencia keeps."""
        session = Public(PUBLIC)
        run = session.write("/scenarios", {"scenario": "empty"}, 201)["runId"]
        for event in ({"event_id": "qa-arrival", "paciente_id": PATIENT, "tipo": "llegada", "fecha_hora": "2026-12-16T10:00:00-03:00"},
                      {"event_id": "qa-triage", "paciente_id": PATIENT, "tipo": "triage", "fecha_hora": "2026-12-16T10:05:00-03:00",
                       "categoria": 2}):
            outcome = session.write("/events", event, 200)["outcome"]
            self.stack.assertEqual(outcome, "accepted")
        revision = session.read("/queue")["revision"]
        operation = session.write("/dispatches", {"expectedRunId": run, "expectedRevision": revision}, 202)["operationId"]
        self.stack.assertTrue(IDENTIFIER.match(run) and IDENTIFIER.match(operation), "unexpected identifiers")
        route = f"/internal/v1/operations/{operation}/eligibility?runId={run}"
        known = self.private_call("app", "GET", route, expected=200)
        self.stack.assertEqual((known["operationId"], known["patientId"], known["eligible"]), (operation, PATIENT, True))
        return {"runId": run, "visitId": known["visitId"], "operationId": operation}

    def simulate(self, turn, mode):
        answer = self.private_call("assignments", "POST", "/internal/v1/simulation", {"runId": turn["runId"], "mode": mode}, expected=200)
        self.stack.assertEqual(answer["mode"], mode)

    def reserve(self, turn):
        """Asks Asignaciones for the operation and waits for its reservation. Returns the box."""
        identity = dict(turn, patientId=PATIENT)
        self.private_call("assignments", "POST", "/internal/v1/assignments", identity, expected=202,
                          headers={"Idempotency-Key": turn["operationId"]})
        route = f"/internal/v1/assignments/{turn['operationId']}?runId={turn['runId']}"
        deadline = time.monotonic() + 45
        while True:
            state = self.private_call("assignments", "GET", route, expected=200)
            if state["status"] != "processing" or time.monotonic() > deadline:
                break
            time.sleep(0.5)
        self.stack.assertEqual((state["status"], state["attempts"], state["reservations"]), ("reserved", 3, 1))
        self.stack.assertTrue(IDENTIFIER.match(state["box"] or ""), "unexpected box")
        return state["box"]

    def pause(self):
        self.paused_at = len(self.observed("assignments.log"))
        self.stack.command("docker", "exec", self.observer, "touch", "/tmp/qa/pause")

    def hold(self, operation):
        self.stack.assertTrue(IDENTIFIER.match(operation), "unexpected operation")
        self.stack.command("docker", "exec", self.observer, "touch", "/tmp/qa/hold/" + operation)

    def observed(self, name):
        """The calls the observer wrote in /tmp/qa/[name], one JSON object per line."""
        text = self.stack.command("docker", "exec", self.observer, "cat", "/tmp/qa/" + name).stdout
        return [json.loads(line) for line in text.splitlines() if line.strip()]

    def private_call(self, service, method, route, body=None, expected=200, headers=None):
        token = self.stack.keys[f"{service}-token"]
        address = self.url(service) + route
        status, document, _ = exchange(method, address, body, dict(headers or {}, **{"X-Service-Token": token}))
        self.stack.assertEqual(status, expected, f"{method} {service} answered {status}")
        return document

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


def exchange(method, address, body=None, headers=None):
    """One HTTP exchange. Returns the status, the JSON body (or None) and the headers."""
    data = None if body is None else json.dumps(body).encode("utf-8")
    request = urllib.request.Request(address, data=data, method=method)
    request.add_header("Accept", "application/json")
    if data is not None:
        request.add_header("Content-Type", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            status, text, answer = response.status, response.read().decode("utf-8"), response.headers
    except urllib.error.HTTPError as error:
        status, text, answer = error.code, error.read().decode("utf-8"), error.headers
    return status, json.loads(text) if text.strip() else None, answer


class Public:
    """A session of the public API, opened through the published proxy as a browser opens it."""

    def __init__(self, origin):
        self.origin = origin
        self.keys = 0
        status, opening, _ = exchange("GET", origin + "/api/v1/bootstrap")
        if status != 200:
            raise AssertionError(f"bootstrap answered {status}")
        status, document, headers = exchange("POST", origin + "/api/v1/sessions", {},
                                             {"Origin": origin, "X-CSRF-Token": opening["csrfToken"]})
        cookie = re.match(r"URGENCY_SESSION=([^;]+)", headers.get("Set-Cookie") or "")
        if status != 201 or not cookie:
            raise AssertionError(f"opening a session answered {status}")
        self.cookie = cookie.group(1)
        self.csrf = document["csrfToken"]

    def read(self, route):
        address = self.origin + "/api/v1" + route
        status, document, _ = exchange("GET", address, None, {"Cookie": "URGENCY_SESSION=" + self.cookie})
        if status != 200:
            raise AssertionError(f"GET {route} answered {status}")
        return document

    def write(self, route, body, expected):
        self.keys += 1
        address = self.origin + "/api/v1" + route
        status, document, _ = exchange("POST", address, body, {
            "Origin": self.origin, "Cookie": "URGENCY_SESSION=" + self.cookie, "X-CSRF-Token": self.csrf,
            "Idempotency-Key": f"qa-prep-{self.keys}"})
        if status != expected:
            raise AssertionError(f"POST {route} answered {status}: {(document or {}).get('code')}")
        return document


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


def collection_cases(record, credentials):
    """The checks of one run of a collection besides its assertions. A run that a collection blocked, cut short or
    left without checks fails here even when every assertion it made passed."""
    executed = {exchange["item"] for exchange in record["exchanges"]}
    missing = [name for name in items(record["collection"]) if name not in executed]
    unanswered = [exchange["item"] for exchange in record["exchanges"] if exchange["status"] is None]
    checked = {assertion["item"] for assertion in record["assertions"]}
    unchecked = sorted(executed - checked)
    errors = [f"{error['item']}: {error['error']}" for error in record["errors"]]
    exposed = [exchange["item"] for exchange in record["exchanges"]
               if any(value and value in (exchange.get("body") or "") for value in credentials)]
    return [
        ("Todas las solicitudes se ejecutaron", f"sin ejecutar: {missing}" if missing else None),
        ("Todas las solicitudes obtuvieron respuesta", f"sin respuesta: {unanswered}" if unanswered else None),
        ("La colección aportó evidencia", None if record["exchanges"] and record["assertions"] else "sin solicitudes o sin comprobaciones"),
        ("Cada solicitud tiene comprobaciones", f"sin comprobaciones: {unchecked}" if unchecked else None),
        ("Sin errores de script ni del ejecutor", "; ".join(errors) if errors else None),
        ("Ninguna respuesta expone una credencial de servicio", f"expuesta en: {exposed}" if exposed else None),
    ]


def set_cases(present, ran):
    """The seven collections are the files of the directory, and each one ran once."""
    expected = sorted(SEVEN)
    return [
        ("Las siete colecciones están en el directorio", None if sorted(present) == expected else f"encontradas: {sorted(present)}"),
        ("Cada colección corrió una vez", None if sorted(ran) == expected else f"corridas: {sorted(ran)}"),
    ]


def reference_cases(directory):
    """The collections copied from the challenge are still byte for byte the originals."""
    cases = []
    for name, digest in sorted(REFERENCES.items()):
        path = directory / name
        actual = hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
        cases.append((f"Referencia intacta: {name}", None if actual == digest else "la copia no es el original del desafío"))
    return cases


def sends(calls):
    """The sends of Asignaciones to Camas that the observer saw: (key, patient, turn) in order."""
    found = []
    for line in calls.get("beds.log", []):
        if (line.get("method"), line.get("path")) != ("POST", "/asignar"):
            continue
        try:
            body = json.loads(line.get("body") or "{}")
        except ValueError:
            body = {}
        found.append((body.get("clave"), body.get("paciente_id"), line.get("run")))
    return found


def connector_cases(calls, prepared, paused_at, official):
    """The oracle of the connector, from the record of the observer and the run of the official collection."""
    beds = calls.get("beds.log", [])
    sent = sends(calls)
    over = {key: count for key, count in Counter(key for key, _, _ in sent).items() if count > 3}
    cases = [("Conector: una misma clave llega a Camas tres veces como máximo",
              "sin envíos observados" if not sent else f"claves con más de tres envíos: {sorted(over)}" if over else None)]
    for label, name in (("reservada", "reserve"), ("pendiente", "pending")):
        turn = prepared.get(name)
        mine = [(patient, run) for key, patient, run in sent if turn and key == turn["operationId"]]
        problem = ("sin preparación" if not turn else f"{len(mine)} envíos" if len(mine) != 3 else
                   "otro paciente u otro turno" if any(item != (PATIENT, turn["runId"]) for item in mine) else None)
        cases.append((f"Conector: la operación {label} usó tres envíos con su clave, PAC-103 y su turno", problem))
    unknown = prepared.get("unknown")
    touched = [line for line in beds if unknown and (unknown in line.get("path", "") or unknown in (line.get("body") or ""))]
    cases.append(("Conector: una operación desconocida no contacta Camas",
                  "sin preparación" if not unknown else f"{len(touched)} llamadas" if touched else None))
    strange = [line for line in beds if STRANGER in (line.get("body") or "")]
    cases.append(("Conector: un paciente ajeno no contacta Camas", f"{len(strange)} llamadas" if strange else None))
    routes = {(line.get("method"), line.get("path")) for line in beds}
    absent = [route for route in (("POST", "/asignar"), ("GET", "/estado")) if route not in routes]
    cases.append(("Conector: se observaron las dos rutas de Camas", f"faltan: {absent}" if absent else None))
    after = calls.get("assignments.log", [])[paused_at:]
    passed = [line for line in after if line.get("status") != "503"]
    cases.append(("Urgencia: la entrega automática quedó en pausa mientras Asignaciones corría aislada",
                  "ningún intento de entrega durante la pausa" if not after else f"{len(passed)} entregas pasaron" if passed else None))
    held = prepared.get("held")
    route = f"/internal/v1/operations/{held['operationId']}/results" if held else None
    results = [line for line in calls.get("app.log", []) if route and line.get("path") == route]
    cases.append(("Urgencia: no recibió el resultado retenido de la operación preparada",
                  "sin resultados retenidos" if not results else "un resultado llegó a Urgencia"
                  if any(line.get("status") != "409" for line in results) else None))
    paths = {exchange["path"].split("?")[0] for exchange in (official or {}).get("exchanges", [])}
    absent = [path for path in ("/asignar", "/estado") if path not in paths]
    cases.append(("Camas oficial en escenario privado vacío: se recorrieron /asignar y /estado", f"faltan: {absent}" if absent else None))
    return cases


def proofs():
    """Negative proofs: each check above rejects what it exists to reject, and accepts a sound run."""
    found = []

    def expect(name, cases, rejected=True):
        failed = [case for case, problem in cases if problem]
        right = bool(failed) if rejected else not failed
        found.append((name, None if right else f"casos con fallo: {failed}"))

    sample = "camas-oficial.postman_collection.json"
    names = items(sample)
    sound = {"collection": sample, "name": "", "errors": [],
             "exchanges": [{"item": name, "status": 200, "body": "", "path": "/asignar" if i % 2 else "/estado"}
                           for i, name in enumerate(names)],
             "assertions": [{"item": name, "name": "HTTP 200", "error": None} for name in names]}
    expect("acepta una colección completa y comprobada", collection_cases(sound, {"credencial-de-prueba"}), rejected=False)
    expect("rechaza una jornada bloqueada", collection_cases(dict(
        sound, exchanges=sound["exchanges"][:1], assertions=sound["assertions"][:1],
        errors=[{"item": names[1], "error": "Destino de QA fuera de la red permitida."}]), set()))
    expect("rechaza una jornada incompleta", collection_cases(dict(
        sound, exchanges=sound["exchanges"][:-1], assertions=sound["assertions"][:-1]), set()))
    expect("rechaza una evidencia vacía", collection_cases(dict(sound, assertions=[]), set()))
    expect("rechaza una solicitud sin comprobaciones", collection_cases(dict(sound, assertions=sound["assertions"][1:]), set()))
    expect("rechaza una respuesta que expone una credencial", collection_cases(dict(
        sound, exchanges=[dict(sound["exchanges"][0], body="credencial-de-prueba")] + sound["exchanges"][1:]),
        {"credencial-de-prueba"}))
    expect("acepta las siete colecciones", set_cases(SEVEN, SEVEN), rejected=False)
    expect("rechaza el conjunto sin una de las siete colecciones", set_cases(SEVEN[:-1], SEVEN[:-1]))
    with tempfile.TemporaryDirectory() as directory:
        copies = Path(directory)
        for name in REFERENCES:
            shutil.copyfile(COLLECTIONS / name, copies / name)
        expect("acepta las referencias originales", reference_cases(copies), rejected=False)
        altered = copies / ASSIGNMENTS
        altered.write_text(altered.read_text(encoding="utf-8").replace("PAC-103", "PAC-113", 1), encoding="utf-8")
        expect("rechaza una referencia alterada", reference_cases(copies))

    def send(key, patient="PAC-103", run="run-a"):
        return {"method": "POST", "path": "/asignar", "run": run, "status": "200",
                "body": json.dumps({"paciente_id": patient, "clave": key})}

    prepared = {"reserve": {"operationId": "op-a", "runId": "run-a"}, "pending": {"operationId": "op-b", "runId": "run-b"},
                "unknown": "op-x", "held": {"operationId": "op-c", "runId": "run-c"}}
    calls = {"beds.log": [send("op-a")] * 3 + [send("op-b", run="run-b")] * 3 + [{"method": "GET", "path": "/estado", "run": "run-b", "body": "", "status": "200"}],
             "assignments.log": [{"method": "POST", "path": "/internal/v1/assignments", "status": "202"},
                                 {"method": "POST", "path": "/internal/v1/assignments", "status": "503"}],
             "app.log": [{"method": "POST", "path": "/internal/v1/operations/op-c/results", "status": "409"}]}
    official = {"exchanges": [{"path": "/asignar"}, {"path": "/estado"}]}
    expect("acepta un conector dentro del presupuesto", connector_cases(calls, prepared, 1, official), rejected=False)
    expect("rechaza un cuarto envío con la misma clave", connector_cases(
        dict(calls, **{"beds.log": calls["beds.log"] + [send("op-a")]}), prepared, 1, official))
    expect("rechaza un envío con otro paciente", connector_cases(
        dict(calls, **{"beds.log": [send("op-a", "PAC-104")] + calls["beds.log"][1:]}), prepared, 1, official))
    expect("rechaza un contacto de la operación desconocida", connector_cases(
        dict(calls, **{"beds.log": calls["beds.log"] + [send("op-x")]}), prepared, 1, official))
    expect("rechaza una entrega que pasó durante la pausa", connector_cases(calls, prepared, 0, official))
    expect("rechaza un resultado retenido que llegó a Urgencia", connector_cases(
        dict(calls, **{"app.log": [dict(calls["app.log"][0], status="204")]}), prepared, 1, official))
    expect("rechaza la colección oficial sin /estado", connector_cases(calls, prepared, 1, {"exchanges": [{"path": "/asignar"}]}))
    return found


def report(results, values, service_of, groups=()):
    root = ET.Element("testsuites", name="newmanTest")
    failures = []

    def add(title, owner, cases, label):
        group = ET.SubElement(root, "testsuite", name=title, tests=str(len(cases)),
                              failures=str(sum(1 for c in cases if c[1])), errors="0", skipped="0")
        for name, problem, seconds in cases:
            element = ET.SubElement(group, "testcase", classname=owner, name=name, time=f"{seconds:.3f}")
            if problem:
                ET.SubElement(element, "failure", message="assertion failed").text = problem
                failures.append(f"{label}: {name}: {problem}")

    for record in results:
        owner = "newmanTest." + record["collection"].split(".")[0]
        cases, seen = [], {}

        def case(name, problem, seconds=0.0):
            seen[name] = seen.get(name, 0) + 1
            unique = name if seen[name] == 1 else f"{name} ({seen[name]})"
            cases.append((sanitize(unique, values), sanitize(problem, values) if problem else None, seconds))

        for assertion in record["assertions"]:
            case(f"{assertion['item']} · {assertion['name']}", assertion["error"], assertion.get("seconds", 0.0))
        for name, problem in collection_cases(record, service_of["credentials"]):
            case(name, problem)
        add(record["name"] or owner, owner, cases, record["collection"])
    for title, owner, checks in groups:
        add(title, "newmanTest." + owner, [(sanitize(n, values), sanitize(p, values) if p else None, 0.0) for n, p in checks], owner)
    return root, failures


def main():
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    EXCHANGES.parent.mkdir(parents=True, exist_ok=True)
    for stale in (REPORT, EXCHANGES):
        if stale.exists():
            stale.unlink()
    # The checks of the run are proved first: a check that accepts a blocked run, a fourth send or an altered
    # reference would make the run worthless.
    proven = proofs()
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
        official = next((record for record in results if record["collection"] == "camas-oficial.postman_collection.json"), None)
        groups = (
            ("Siete colecciones y referencias del desafío", "colecciones",
             set_cases([path.name for path in COLLECTIONS.glob("*.json")], [record["collection"] for record in results])
             + reference_cases(COLLECTIONS)),
            ("Conector de Asignaciones con Camas y entrega de Urgencia", "conector",
             connector_cases(suite.calls, suite.prepared, suite.paused_at, official)),
            ("Pruebas negativas de las comprobaciones", "pruebas", proven),
        )
        root, failures = report(results, values, service_of, groups)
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
