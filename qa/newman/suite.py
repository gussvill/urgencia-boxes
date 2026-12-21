"""newmanTest: the Postman collections of qa/newman/collections against the services of this build.

The directory holds the seven collections of the plan (urgencia-api, urgencia-e2e, urgencia-operacion and
internal/assignments, beds, camas-oficial and operations), copied byte for byte and checked by their SHA-256, and four
collections of this task. Brings up a disposable Compose stack in one start: the shared simulator in fast mode with
three test turns, the isolated Camas instance of the official-qa profile and the Kafka broker. The three services of the
stack talk to each other through an observer (compose.qa.yaml): it records every call of Asignaciones to Camas, can
pause the automatic delivery of Urgencia to Asignaciones, can hold the result of one operation and can lose the replies
of Camas to one turn. The private networks stay internal: a relay container joins them and publishes each service port
on the loopback address only, so Newman runs on this host. When the measurement hands the files of the official
package (URGENCY_OFFICIAL_EVENTS and URGENCY_OFFICIAL_EXAMPLES), the day is mounted read-only in Urgencia for the case
jornada and the private reference reaches the operation collection in memory, as its own runner, run-operation.cjs, does.
Without them the operation collection is blocked and the suite fails: a blocked or incomplete day never passes.

The collections run once each, in stages:
  1. with the delivery of Urgencia on, side by side: the own live collections and the simulator of the plan (shared
     and official Camas, the service credentials and X1 and X2 through the public API), urgencia-api, urgencia-operacion
     and urgencia-e2e, which stops after 01:30 of its outage; then the isolation of two new sessions (SCN-008), the
     first reads of Kafka real and X1, one restart of Urgencia (the restart of SCN-011 at 01:30, of X1 and of SCN-008),
     the reads after it, and urgencia-e2e goes on to 03:00 while one turn loses the replies of Camas (SCN-011);
  2. with the delivery paused: Asignaciones alone, on two operations prepared in Urgencia beforehand (one turn with
     fail_twice, another offline) and one that Urgencia does not know;
  3. the operations between Urgencia and Asignaciones, on a third operation that Asignaciones reserved while its
     results were held, so Urgencia has not been told;
  4. the public flow, last, because it spends the openings of the client.
The record of the observer is the oracle of the connector: at most three sends with one key, the same patient and turn
on each, no call for the unknown operation or the other patient, both routes of Camas, the pause and the hold.

The JUnit report holds one case per assertion, the checks of each collection (all requests ran and were answered,
each one with its checks, no script error, no exposed credential), the oracle of the connector, of Kafka and X1, of
the isolation of two sessions, of the day, of SCN-011 and of SCN-035, the set of collections, the integrity of the
seven collections of the plan, and the negative proofs of these checks. Four cases name their scenario: SCN-008 the
isolation, SCN-011 the outage of two hours with its restart and its lost reply, SCN-013 the seven collections of the
plan (each one complete, checked and unblocked against the services of this build, the day passed, the copies intact,
the negative proofs met and nothing exported with a secret) and SCN-035 the transitions of the operations. The
exchanges are kept for contractTest. Both are sanitized: no credential, session token or local path, and nothing of
the official day.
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
# Where Urgencia finds the day of the official package, when the measurement hands it.
DAY_TARGET = "/run/urgency-day/eventos.jsonl"
REPORT = ROOT / "build" / "suite-reports" / "newmanTest.xml"
EXCHANGES = ROOT / "build" / "qa" / "newman" / "exchanges.json"
MODULES = os.environ.get("QA_NODE_MODULES", "/opt/qa/node_modules")
PUBLIC = "http://127.0.0.1:8080"
# Relay port inside the container, the service behind it and the name of that service in the record.
ROUTES = {18080: ("app:8080", "app"), 18082: ("assignments:8082", "assignments"),
          18081: ("beds:8081", "beds"), 18091: ("beds-official:8081", "official")}
# The seven collections of the plan, copied byte for byte: the name of the copy, the file in the plan and
# its SHA-256. An altered copy is an altered reference.
API = "urgencia-api.postman_collection.json"
E2E = "urgencia-e2e.postman_collection.json"
OPERATION = "urgencia-operacion.postman_collection.json"
ASSIGNMENTS = "asignaciones.postman_collection.json"
BEDS = "beds.postman_collection.json"
OFFICIAL = "camas-oficial.postman_collection.json"
OPERATIONS = "operaciones.postman_collection.json"
PLAN = {
    API: ("urgencia-api.postman_collection.json", "fdccb2d4639acdec61a64b9356a5c0e90c7dec2a5156a53a1e05265b8881cbd7"),
    E2E: ("urgencia-e2e.postman_collection.json", "ca1406e5e149bd7d4c65b6333320aa73d19fab2b065afefddffdf397252c3565"),
    OPERATION: ("urgencia-operacion.postman_collection.json", "b946fec93f954ff1d606389ebbc95489a315e503393079881b6761d6d17976e9"),
    ASSIGNMENTS: ("internal/assignments.postman_collection.json", "0c8279f261110928382aa907b656890f7d4f91debc9dcf7cf586769f902815f6"),
    BEDS: ("internal/beds.postman_collection.json", "005d167625a98a9aa918fbaf02774e76d1d9c37bbb89c333f0c092e3df1ebf91"),
    OFFICIAL: ("internal/camas-oficial.postman_collection.json", "fa96adf39eb8550a3876d7c63cb2c8d470c54f1e0bca2e9ef72c5102d2cca8c2"),
    OPERATIONS: ("internal/operations.postman_collection.json", "abdc4939bd7ea0279f1dc47f82e3b5039d1b06a3109675381a6774d3bdffece1"),
}
SEVEN = tuple(PLAN)
# The collections of this task, beside those of the plan.
ACCEPTANCE = "urgencia-aceptacion.postman_collection.json"
PUBLIC_FLOW = "urgencia-publica.postman_collection.json"
OWN = ("camas-compartido.postman_collection.json", "credenciales-servicio.postman_collection.json", ACCEPTANCE, PUBLIC_FLOW)
COLLECTED = SEVEN + OWN
# The first stage, in one Newman process: the simulator of the plan and the shared Camas both use the turn simRun.
LIVE = ("camas-compartido.postman_collection.json", "credenciales-servicio.postman_collection.json", OFFICIAL, ACCEPTANCE, BEDS)
# SCN-011: urgencia-e2e stops after this item, at 01:30 of its outage, until Urgencia has restarted.
HOLD_AFTER = "44 · Avanzar a la 01:30"
# The item of urgencia-operacion that reads the evidence of the day, and the one that reads it again.
DAY_ITEMS = ("26 · Ejecutar jornada", "27 · Comprobar evidencia · jornada", "27a · Releer ambos cortes sin reimportar")
PATIENT = "PAC-103"
STRANGER = "PAC-104"
IDENTIFIER = re.compile(r"^[A-Za-z0-9_-]{1,128}$")


def event(identifier, patient, kind, time, **extra):
    return {"event_id": identifier, "paciente_id": patient, "tipo": kind, "fecha_hora": f"2026-12-16T{time}:00-03:00", **extra}


# The day of the stage of Kafka and X1, as (receipt, event): two visits that close by discharge and by hospitalization,
# a premature discharge and a repeated arrival. The same list goes over HTTP and over the topic of the stack.
STREAM = (
    ("rcpt-1", event("qa-k1", "PAC-201", "llegada", "10:00")),
    ("rcpt-2", event("qa-k2", "PAC-201", "triage", "10:05", categoria=3)),
    ("rcpt-3", event("qa-k3", "PAC-201", "alta", "10:10")),
    ("rcpt-4", event("qa-k1", "PAC-201", "llegada", "10:00")),
    ("rcpt-5", event("qa-k4", "PAC-202", "llegada", "10:15")),
    ("rcpt-6", event("qa-k5", "PAC-202", "triage", "10:16", categoria=2)),
    ("rcpt-7", event("qa-k6", "PAC-202", "inicio_atencion", "10:20", box="BOX-K1")),
    ("rcpt-8", event("qa-k7", "PAC-202", "hospitalizacion", "10:30")),
    ("rcpt-9", event("qa-k8", "PAC-201", "inicio_atencion", "10:40", box="BOX-K2")),
    ("rcpt-10", event("qa-k9", "PAC-201", "alta", "10:50")),
)
# After the restart: an arrival that comes later, so the topic is known to be delivering again.
LATE = ("rcpt-11", event("qa-k10", "PAC-203", "llegada", "11:00"))
# SCN-008: the same arrival and triage of PAC-103, with the same identifiers, in two sessions.
SHARED_DAY = (event("qa-iso-1", PATIENT, "llegada", "09:00"), event("qa-iso-2", PATIENT, "triage", "09:05", categoria=2))
# What an order reads while Asignaciones still works on it.
UNSETTLED = ("transport_pending", "processing")
SCN008 = ("SCN-008: A y B contienen PAC-103, la caída de B no afecta a A, la reserva de A no aparece en B aunque "
          "Urgencia se reinicie y un recurso ajeno es indistinguible de uno inexistente")
SCN013 = ("SCN-013: las siete colecciones del plan corrieron una vez contra los servicios de este build, completas, "
          "comprobadas y sin bloqueo, con la jornada aprobada, las copias intactas, las pruebas negativas cumplidas y sin "
          "secretos exportados")
SCN011 = ("SCN-011: PAC-103 C2 de las 01:00 sigue visible tras reiniciar a las 01:30 y recibir PAC-902 C5 a las 02:00, a "
          "las 03:00 pasaron 7200 s, GET /estado vacío mantiene duda, aviso y pausa, y tras perder una respuesta solo se "
          "reconoce al titular inequívoco, sin cuarto envío")
SCN035 = ("SCN-035: CA5 y CA6 en turnos propios, con transiciones de operación sin duplicados e iguales tras reenviar "
          "el resultado y recargar")
TOPIC = "urgency.events"
CHANGE = ("runId", "visitId", "sequence", "at", "subject", "fromState", "toState", "reason", "correlationId")
# ./dev up with the observer and the isolated Camas of the official-qa profile in the same start: the launcher of the
# product, given the Compose files of the QA stack.


def launch(files):
    named = [arg for path in files for arg in ("-f", str(path))]
    return ("import sys; sys.path.insert(0, 'scripts'); import runtime; "
            f"runtime.COMPOSE += {named!r} + ['--profile', 'official-qa']; runtime.main()")



RELAY_CONF = ("worker_processes 1; pid /tmp/relay.pid; error_log stderr warn; events { worker_connections 128; } "
              "stream { " + " ".join(f"server {{ listen {port}; proxy_pass {target}; }}"
                                     for port, (target, _) in ROUTES.items()) + " }")


class Suite:
    def __init__(self, private: Path):
        self.stack = startup.StartupTest()
        self.stack.project = "nm" + secrets.token_hex(10)
        self.relay = self.stack.project + "-relay"
        self.stack.directory = private / "keys"
        self.stack.keys = {}
        self.runs = {name: f"qa-{name.lower()}-{uuid.uuid4().hex[:12]}" for name in ("publicRun", "otherRun", "simRun")}
        self.stack.env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "BEDS_"))}
        # The stack runs with its Kafka broker: the stage of the stream sends events through its topic.
        self.stack.env.update(URGENCY_SECRETS_DIR=str(self.stack.directory), BEDS_TEST_RUN_ID=",".join(self.runs.values()),
                              BEDS_FAST_MODE="true", URGENCY_KAFKA_ENABLED="true", BUILDX_NO_DEFAULT_ATTESTATIONS="1")
        self.private = private
        self.ports = {}
        self.observer = None
        self.paused_at = 0
        self.prepared = {}
        self.calls = {}
        self.streamed = {}
        self.isolation = {}
        self.isolated = {}
        self.files = list(COMPOSE)
        self.hold = {}
        self.restarted = {}
        self.lost = {}
        self.outage = {}
        # One session that turn() opened and one that stream() opened: the real leaks of the oracle of the outputs.
        self.witness = {}

    def compose(self, *args, timeout=60):
        files = [arg for path in self.files for arg in ("-f", str(path))]
        return self.stack.command("docker", "compose", *files, *args, timeout=timeout)

    def day(self):
        """The day of the official package, mounted read-only in Urgencia for the case jornada, when the measurement
        hands it. The override lives in the private directory of this run, so the path never reaches the repository."""
        events = os.environ.get("URGENCY_OFFICIAL_EVENTS", "")
        if not events or not Path(events).is_file():
            return
        override = self.private / "compose.day.yaml"
        mount = {"type": "bind", "source": str(Path(events).resolve()), "target": DAY_TARGET, "read_only": True}
        override.write_text(json.dumps({"services": {"app": {"environment": {"URGENCY_JORNADA_FILE": DAY_TARGET},
                                                             "volumes": [mount]}}}), encoding="utf-8")
        self.files.append(override)

    def up(self):
        self.day()
        result = self.stack.command("python3", "-I", "-B", "-c", launch(self.files), "up", timeout=300)
        self.stack.start_log = result.stdout + result.stderr
        self.stack.check_keys()
        self.observer = self.stack.command(
            "docker", "ps", "-q", "--filter", f"label=com.docker.compose.project={self.stack.project}",
            "--filter", "label=com.docker.compose.service=observer").stdout.split()[0]
        publish = [arg for port in ROUTES for arg in ("-p", f"127.0.0.1::{port}")]
        self.stack.command(
            "docker", "create", "--name", self.relay, "--user", "10001:10001", "--read-only", "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges", "--tmpfs", "/tmp", "--network", "bridge", *publish,
            "--env", "RELAY_CONF=" + RELAY_CONF, "--entrypoint", "sh", "urgency-web:local", "-c",
            'printf "%s" "$RELAY_CONF" > /tmp/relay.conf && exec nginx -e stderr -c /tmp/relay.conf -g "daemon off;"')
        for network in ("simulation", "dispatch", "official_qa"):
            network = f"{self.stack.project}_{network}"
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
        self.stack.down(self.stack.project)

    def run(self):
        laps = [("", time.monotonic())]

        def lap(label):
            laps.append((label, time.monotonic()))

        # Stage 1, side by side while the delivery of Urgencia is on. urgencia-e2e stops at 01:30 of its outage.
        marker, resume = self.private / "e2e.held", self.private / "e2e.resume"
        group = [self.launch(LIVE), self.launch((API,)), self.launch((OPERATION,))]
        self.hold = {"marker": marker, "resume": resume,
                     "handle": self.launch((E2E,), hold={E2E: {"after": HOLD_AFTER, "marker": str(marker), "resume": str(resume)}})}
        results = [record for handle in group for record in self.collect(handle)]
        lap("live")
        # SCN-008 while Urgencia still delivers its orders; the two sessions read each other again after the restart.
        self.isolate()
        lap("isolation")
        self.stream()
        self.isolation["after"] = self.cross_reads()
        resume.touch()
        lap("stream")
        # SCN-011: one turn loses the replies of Camas while urgencia-e2e goes on from 01:30 to 03:00.
        try:
            self.lose()
        except (AssertionError, OSError, KeyError, TypeError) as error:
            # The oracle of SCN-011 fails on it; the other stages still run and report.
            self.lost = {"error": self.clean(str(error))[:200]}
        results += self.collect(self.hold["handle"])
        self.outage = self.outage_reads(results)
        lap("e2e")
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
        lap("assignments")
        # Stage 3: an operation that Asignaciones reserved after three sends while its results were held.
        held = self.turn()
        self.hold_result(held["operationId"])
        self.simulate(held, "fail_twice")
        box = self.reserve(held)
        self.prepared.update(held=held)
        results += self.newman((OPERATIONS,), {
            "runId": held["runId"], "visitId": held["visitId"], "patientId": PATIENT, "operationId": held["operationId"],
            "box": box, "otherBox": "QA-OTHER-BOX"})
        lap("operations")
        self.calls = {name: self.observed(name) for name in ("beds.log", "assignments.log", "app.log")}
        results += self.newman((PUBLIC_FLOW,))
        lap("public")
        print("newmanTest: stages " + ", ".join(f"{label} {now - before:.1f} s" for (_, before), (label, now) in zip(laps, laps[1:])))
        return results

    def restart(self):
        """The one restart of Urgencia in the run, once urgencia-e2e stands at 01:30 of its outage (SCN-011): the
        stream reads its histories again after it (X1) and the two sessions of SCN-008 read each other after it."""
        process = self.hold["handle"]["process"]
        self.wait(lambda: self.hold["marker"].exists() or process.poll() is not None, 240,
                  "urgencia-e2e did not stop at 01:30")
        started = time.time()
        self.compose("restart", "app", timeout=150)
        self.wait(lambda: healthy(PUBLIC + "/api/v1/health"), 150, "Urgencia did not come back after its restart")
        self.restarted = {"started": started * 1000, "ended": time.time() * 1000}
        print(f"newmanTest: Urgencia restarted in {time.time() - started:.1f} s")

    def stream(self):
        """Kafka real and X1 through the public API: the same day over HTTP and over the topic of the stack, both
        histories read again after the restart of Urgencia, and a repeated event and a later one after it."""
        sessions = {"http": Public(PUBLIC), "kafka": Public(PUBLIC)}
        self.witness.setdefault("stream()", sessions["kafka"])
        runs = {name: session.write("/scenarios", {"scenario": "empty"}, 201)["runId"] for name, session in sessions.items()}
        for _, body in STREAM:
            sessions["http"].write("/events", body, 200)
        self.produce(runs["kafka"], STREAM)
        target = len(sessions["http"].read("/history")["transitions"])
        self.wait(lambda: len(sessions["kafka"].read("/history")["transitions"]) >= target)
        first = {name: {path: text(session.read(path)) for path in ("/history", "/queue", "/alerts")}
                 for name, session in sessions.items()}
        self.restart()
        restarted = {name: text(session.read("/history")) for name, session in sessions.items()}
        # Again: the repeated arrival under a new receipt over HTTP, under its own receipt over the topic.
        sessions["http"].write("/events", STREAM[0][1], 200)
        sessions["http"].write("/events", LATE[1], 200)
        self.produce(runs["kafka"], (STREAM[0], LATE))
        self.wait(lambda: LATE[1]["event_id"] in [change["correlationId"] for change in
                                                  sessions["kafka"].read("/history")["transitions"]])
        again = {name: text(session.read("/history")) for name, session in sessions.items()}
        self.streamed = {"runs": runs, "first": first, "restarted": restarted, "again": again}

    def lose(self):
        """SCN-011, the reply that Camas loses: a turn of its own with PAC-103 in C2 and Camas in lost_reply, whose
        replies to /asignar the observer drops after Camas has them. Asignaciones has to read /estado and recognize
        the holder of its key without a fourth send."""
        session = Public(PUBLIC)
        run = session.write("/scenarios", {"scenario": "empty"}, 201)["runId"]
        self.stack.assertTrue(IDENTIFIER.match(run), "unexpected run")
        for body in (event("qa-lost-1", PATIENT, "llegada", "00:55"), event("qa-lost-2", PATIENT, "triage", "01:00", categoria=2)):
            self.stack.assertEqual(session.write("/events", body, 200)["outcome"], "accepted")
        self.stack.command("docker", "exec", self.observer, "touch", "/tmp/qa/lose/" + run)
        self.stack.assertEqual(session.write("/simulation", {"mode": "lost_reply"}, 200)["mode"], "lost_reply")
        revision = session.read("/queue")["revision"]
        operation = session.write("/dispatches", {"expectedRunId": run, "expectedRevision": revision}, 202)["operationId"]
        self.stack.assertTrue(IDENTIFIER.match(operation), "unexpected operation")
        self.settle(session, operation)
        self.lost = {"runId": run, "operationId": operation, "order": session.read("/dispatches/" + operation),
                     "estado": self.estado(run)}

    def estado(self, run):
        """What the shared Camas lists for [run] on GET /estado, read directly. The normal mode fails one call in five,
        so a 503 is read again."""
        headers = {"X-Run-Id": run, "X-Service-Token": self.stack.keys["beds-token"]}
        for _ in range(10):
            status, document, _ = exchange("GET", self.url("beds") + "/estado", None, headers)
            if status == 200:
                return document
            time.sleep(0.3)
        return None

    def outage_reads(self, results):
        """The turn and the order of CA6 in urgencia-e2e, and what Camas lists for that turn once it is over."""
        record = next((record for record in results if record["collection"] == E2E), None)
        run = answer(record, "35 · Preparar caída de camas", "runId")
        operation = answer(record, "37 · Solicitar box en CA6", "operationId")
        if not (run and operation and IDENTIFIER.match(run) and IDENTIFIER.match(operation)):
            return {}
        return {"runId": run, "operationId": operation, "estado": self.estado(run)}

    def produce(self, run, lines):
        """Sends the events to the topic of the stack as a producer would: the run is the key, the receipt a header."""
        self.stack.assertTrue(IDENTIFIER.match(run), "unexpected run")
        kafka = self.stack.command(
            "docker", "ps", "-q", "--filter", f"label=com.docker.compose.project={self.stack.project}",
            "--filter", "label=com.docker.compose.service=kafka").stdout.split()[0]
        records = "".join(f"Idempotency-Key:{receipt}\t{run}\t{json.dumps(body)}\n" for receipt, body in lines)
        self.stack.command("docker", "exec", "-i", kafka, "/opt/kafka/bin/kafka-console-producer.sh",
                           "--bootstrap-server", "kafka:9092", "--topic", TOPIC, "--property", "parse.key=true",
                           "--property", "parse.headers=true", data=records, timeout=90)

    @staticmethod
    def wait(condition, seconds=90, failure="the topic did not deliver the events in time"):
        deadline = time.monotonic() + seconds
        while not condition():
            if time.monotonic() > deadline:
                raise AssertionError(failure)
            time.sleep(1)

    def isolate(self):
        """SCN-008, before the pause: two new sessions load PAC-103 in turns of their own. B takes its turn of Camas
        offline and orders a box that never comes; then A orders one and gets it. Each one reads what is the other's."""
        sessions = {"a": Public(PUBLIC), "b": Public(PUBLIC)}
        runs, operations = {}, {}
        for name, session in sessions.items():
            runs[name] = session.write("/scenarios", {"scenario": "empty"}, 201)["runId"]
            for body in SHARED_DAY:
                self.stack.assertEqual(session.write("/events", body, 200)["outcome"], "accepted")
        for name, mode in (("b", "offline"), ("a", "success")):
            session = sessions[name]
            self.stack.assertEqual(session.write("/simulation", {"mode": mode}, 200)["mode"], mode)
            revision = session.read("/queue")["revision"]
            asked = {"expectedRunId": runs[name], "expectedRevision": revision}
            operations[name] = session.write("/dispatches", asked, 202)["operationId"]
            self.settle(session, operations[name])
        self.stack.assertTrue(all(IDENTIFIER.match(value) for value in (*runs.values(), *operations.values())),
                              "unexpected identifiers")
        self.isolated = sessions
        self.isolation = {"runs": runs, "operations": operations}
        self.isolation["before"] = self.cross_reads()

    @staticmethod
    def settle(session, operation):
        """Reads the order of a session until Asignaciones is done with it, for 45 seconds at most."""
        route = "/dispatches/" + operation
        deadline = time.monotonic() + 45
        while session.read(route)["status"] in UNSETTLED and time.monotonic() < deadline:
            time.sleep(0.5)

    def cross_reads(self):
        """What each session of SCN-008 reads of its own and of the other, and of a turn and an order nobody has."""
        sessions, runs, operations = self.isolated, self.isolation["runs"], self.isolation["operations"]
        a, b = sessions["a"], sessions["b"]
        own = {name: {path: session.read(path) for path in ("/queue", "/history", "/alerts")}
               for name, session in sessions.items()}
        turn_of_b, turn_of_nobody = "/runs/" + runs["b"] + "/evidence", "/runs/run-" + str(uuid.uuid4()) + "/evidence"
        order_of_a, order_of_b = "/dispatches/" + operations["a"], "/dispatches/" + operations["b"]
        order_of_nobody = "/dispatches/op-" + str(uuid.uuid4())
        return {
            "own": own,
            "orders": {"a": a.read(order_of_a), "b": b.read(order_of_b)},
            "foreign": {"A lee el turno de B": a.get(turn_of_b), "B lee la operación de A": b.get(order_of_a),
                        "A lee la operación de B": a.get(order_of_b)},
            "absent": {"A lee el turno de B": a.get(turn_of_nobody), "B lee la operación de A": b.get(order_of_nobody),
                       "A lee la operación de B": a.get(order_of_nobody)},
        }

    def newman(self, files, values=None):
        return self.collect(self.launch(files, values))

    def launch(self, files, values=None, hold=None):
        """Starts one Newman process for [files], in order. The private reference of the day goes to it by its path,
        and only the operation collection reads it."""
        targets = dict(self.runs, unknownRun="qa-unknown-" + uuid.uuid4().hex[:12], origin=PUBLIC, api=PUBLIC + "/api/v1",
                       baseUrl=PUBLIC, appUrl=self.url("app"), assignmentsUrl=self.url("assignments"),
                       bedsUrl=self.url("beds"), bedsOfficialUrl=self.url("official"))
        output = self.private / f"results-{uuid.uuid4().hex[:12]}.json"
        reference = os.environ.get("URGENCY_OFFICIAL_EXAMPLES", "")
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.private), "NODE_PATH": MODULES,
               "QA_NEWMAN_TARGETS": json.dumps(targets), "QA_NEWMAN_ORDER": json.dumps(list(files)),
               "QA_NEWMAN_VALUES": json.dumps({files[0]: values} if values else {}),
               "QA_NEWMAN_HOLD": json.dumps(hold or {}),
               "QA_OFFICIAL_REFERENCE": reference if reference and Path(reference).is_file() else "",
               "QA_APP_TOKEN": self.stack.keys["app-token"], "QA_ASSIGNMENTS_TOKEN": self.stack.keys["assignments-token"],
               "QA_BEDS_TOKEN": self.stack.keys["beds-token"]}
        process = subprocess.Popen(["node", str(ROOT / "qa" / "newman" / "run.cjs"), str(COLLECTIONS), str(output)],
                                   env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, cwd=self.private)
        return {"process": process, "output": output}

    def collect(self, handle):
        try:
            _, errors = handle["process"].communicate(timeout=600)
        except subprocess.TimeoutExpired:
            handle["process"].kill()
            raise AssertionError("newman runner did not end in 600 s")
        output = handle["output"]
        if handle["process"].returncode != 0 or not output.is_file():
            raise AssertionError(f"newman runner exit {handle['process'].returncode}: {self.clean(errors)[-400:]}")
        return json.loads(output.read_text())

    # The preparation of the private collections, through the same routes a browser and the services use.

    def turn(self):
        """A new turn of a new public session with PAC-103 waiting and one dispatch, which Urgencia keeps."""
        session = Public(PUBLIC)
        self.witness.setdefault("turn()", session)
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

    def hold_result(self, operation):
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
        """Every credential and session token of the run: the service keys, the cookie and CSRF token of every public
        session this suite opened, and the CSRF tokens that the collections received."""
        values = set(self.stack.keys.values()) | {value for session in Public.opened for value in (session.cookie, session.csrf)}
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

    # Every session the suite opened: their cookies and tokens are secrets of the run.
    opened = []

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
        Public.opened.append(self)

    def read(self, route):
        address = self.origin + "/api/v1" + route
        status, document, _ = exchange("GET", address, None, {"Cookie": "URGENCY_SESSION=" + self.cookie})
        if status != 200:
            raise AssertionError(f"GET {route} answered {status}")
        return document

    def get(self, route):
        """Any answer to a read of this session: its status, its JSON body and its content type."""
        address = self.origin + "/api/v1" + route
        status, document, headers = exchange("GET", address, None, {"Cookie": "URGENCY_SESSION=" + self.cookie})
        return status, document, headers.get("Content-Type")

    def write(self, route, body, expected):
        self.keys += 1
        address = self.origin + "/api/v1" + route
        status, document, _ = exchange("POST", address, body, {
            "Origin": self.origin, "Cookie": "URGENCY_SESSION=" + self.cookie, "X-CSRF-Token": self.csrf,
            "Idempotency-Key": f"qa-prep-{self.keys}"})
        if status != expected:
            raise AssertionError(f"POST {route} answered {status}: {(document or {}).get('code')}")
        return document


def healthy(address):
    """True once the public route answers 200; the proxy answers with a page of its own while Urgencia is away."""
    try:
        with urllib.request.urlopen(address, timeout=5) as response:
            return response.status == 200
    except (OSError, ValueError):
        return False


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


def items(file, folder=None):
    """The names of the requests of a collection, in order; with [folder], only those of the folder whose name starts
    with it."""
    def walk(entries, inside):
        for entry in entries:
            if "item" in entry:
                yield from walk(entry["item"], inside or folder is None or entry["name"].startswith(folder))
            elif inside:
                yield entry["name"]
    return list(walk(json.loads((COLLECTIONS / file).read_text(encoding="utf-8"))["item"], folder is None))


def answer(record, item, field):
    """A field of the last answer to [item] in the record of a run, or None."""
    found = [exchange for exchange in (record or {}).get("exchanges", []) if exchange["item"] == item]
    return ((found[-1].get("fields") or {}).get(field)) if found else None


def collection_cases(record, credentials):
    """The checks of one run of a collection besides its assertions. A run that a collection blocked, cut short or
    left without checks fails here even when every assertion it made passed, and so does one that the runner did not
    start because its private reference was missing (the exit code 2 of run-operation.cjs)."""
    if record.get("blocked"):
        return [("La colección corrió", f"bloqueada: {record['blocked']}")]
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
    """The seven collections of the plan and the four of this task are the files of the directory, and each one ran
    once."""
    expected = sorted(COLLECTED)
    missing = sorted(set(SEVEN) - set(ran))
    return [
        ("Las siete colecciones del plan y las cuatro propias están en el directorio",
         None if sorted(present) == expected else f"encontradas: {sorted(present)}"),
        ("Las siete colecciones del plan corrieron", f"sin correr: {missing}" if missing else None),
        ("Cada colección corrió una vez", None if sorted(ran) == expected else f"corridas: {sorted(ran)}"),
    ]


def reference_cases(directory):
    """The seven collections of the plan are still byte for byte its files."""
    cases = []
    for name, (origin, digest) in sorted(PLAN.items()):
        path = directory / name
        actual = hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
        cases.append((f"Copia intacta de {origin}", None if actual == digest else "la copia no es el original del plan"))
    return cases


def day_cases(results):
    """The day of urgencia-operacion, as run-operation.cjs requires it: the collection ran with its private reference,
    reached the three items of the day, and the evidence it read is passed. A blocked day fails with its reason, also
    when the collection could not even start."""
    record = next((record for record in results if record["collection"] == OPERATION), None)
    if record is None:
        return [("Jornada: urgencia-operacion corrió", "sin ejecución")]
    if record.get("blocked"):
        return [("Jornada: urgencia-operacion corrió", f"bloqueada: {record['blocked']}")]
    reached = {exchange["item"] for exchange in record["exchanges"]}
    missing = [item for item in DAY_ITEMS if item not in reached]
    status = answer(record, DAY_ITEMS[1], "status")
    problem = (f"jornada incompleta, sin: {missing}" if missing else
               f"jornada bloqueada: {answer(record, DAY_ITEMS[1], 'reason')}" if status == "blocked" else
               f"jornada {status}" if status != "passed" else None)
    failed = sorted({assertion["item"] for assertion in record["assertions"] if assertion["error"] and assertion["item"] in DAY_ITEMS})
    return [("Jornada: urgencia-operacion corrió", None),
            ("Jornada: la evidencia del día es passed, completa y releída", problem),
            ("Jornada: las comprobaciones de la colección contra la referencia privada", f"fallidas en {failed}" if failed else None)]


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


def outage_cases(results, calls, outage, lost, restarted):
    """The oracle of SCN-011. The outage of two hours is the CA6 folder of urgencia-e2e: PAC-103 in C2 at 01:00, Camas
    down, the pause, 01:30, PAC-902 in C5 at 02:00, 03:00 with 7200 s of wait, the restore and the reconciliation
    that keeps the doubt, the alert and the pause. The suite restarts Urgencia while the collection stands at 01:30,
    reads in the record of the observer the sends and the reading of /estado of that order, and asks Camas what it
    holds for that turn. The lost reply is a turn of its own whose replies the observer dropped after Camas had
    them. The last case is the scenario: it fails when any other one does."""
    record = next((record for record in results if record["collection"] == E2E), None)
    if record is None or record.get("blocked"):
        return [(SCN011, "urgencia-e2e no corrió")]
    beds = calls.get("beds.log", [])
    sent = sends(calls)
    names = items(E2E, "CA6")
    reached = {exchange["item"] for exchange in record["exchanges"]}
    missing = [name for name in names if name not in reached]
    failed = sorted({assertion["item"] for assertion in record["assertions"] if assertion["error"] and assertion["item"] in names})
    cases = [("Caída: la de dos horas de urgencia-e2e, completa y comprobada de 01:00 a 03:00",
              f"sin ejecutar: {missing}" if missing else f"comprobaciones fallidas en {failed}" if failed else None)]
    held = record.get("held") or {}
    problem = ("no se detuvo a las 01:30" if held.get("after") != HOLD_AFTER else
               "Urgencia no se reinició" if not restarted else
               "el reinicio no ocurrió mientras esperaba a las 01:30"
               if not held.get("at", 0) <= restarted["started"] <= restarted["ended"] <= (held.get("resumed") or 0) else None)
    cases.append(("Caída: Urgencia se reinició a las 01:30, antes de avanzar a las 02:00", problem))
    run, operation = outage.get("runId"), outage.get("operationId")
    mine = [(patient, turn) for key, patient, turn in sent if operation and key == operation]
    problem = ("sin la orden de la caída" if not operation else f"{len(mine)} envíos" if len(mine) != 3 else
               "otro paciente u otro turno" if any(item != (PATIENT, run) for item in mine) else None)
    cases.append(("Caída: la orden usó tres envíos con su clave y PAC-103, sin un cuarto", problem))
    reads = [line for line in beds if (line.get("method"), line.get("path")) == ("GET", "/estado") and run and line.get("run") == run]
    problem = ("sin el turno de la caída" if not run else "nadie leyó /estado para el turno" if not reads else
               f"Camas lista {len(outage.get('estado') or [])} reservas" if outage.get("estado") != [] else None)
    cases.append(("Caída: GET /estado vacío en la conciliación de su turno", problem))
    order, key, turn = lost.get("order") or {}, lost.get("operationId"), lost.get("runId")
    mine = [(patient, run) for k, patient, run in sent if key and k == key]
    dropped = [line for line in beds if (line.get("method"), line.get("path"), line.get("status")) == ("POST", "/asignar", "502")
               and turn and line.get("run") == turn]
    reads = [line for line in beds if (line.get("method"), line.get("path")) == ("GET", "/estado") and turn and line.get("run") == turn]
    problem = (f"la preparación falló: {lost['error']}" if lost.get("error") else
               "sin el turno de la respuesta perdida" if not key else
               "ninguna respuesta se perdió" if not dropped else
               f"la orden terminó {order.get('status')} con {order.get('resolution')}"
               if (order.get("status"), order.get("resolution")) != ("reserved", "confirmed") else
               f"{len(mine)} envíos para {order.get('attempts')} intentos"
               if not (1 <= len(mine) <= 3 and len(mine) == order.get("attempts")) else
               "otro paciente u otro turno" if any(item != (PATIENT, turn) for item in mine) else
               "nadie leyó /estado para el turno" if not reads else
               "el box no es el del titular que lista Camas"
               if lost.get("estado") != [{"paciente_id": PATIENT, "box": order.get("box")}] else None)
    cases.append(("Respuesta perdida: solo se reconoce al titular inequívoco de la clave, sin cuarto envío", problem))
    unmet = [f"{name}: {problem}" for name, problem in cases if problem]
    cases.append((SCN011, "; ".join(unmet) if unmet else None))
    return cases


# SCN-035: the reads of the history of CA5 and CA6 in the acceptance collection, each pair before and after the result
# was sent again (CA5) or the history was read again (CA6).
OPERATION_READS = (("CA5", "26 · X2b · Métricas de CA5", "29 · X2b · Métricas de CA5 tras el reenvío"),
                   ("CA6", "38 · X2b · Métricas de CA6", "40 · X2b · Releer CA6"))


def operation_cases(results):
    """The oracle of SCN-035 on the transitions of the operations that the acceptance collection read: each turn has
    its operation, no pair (operationId, toState) appears twice, and sending the result again or reading again changes
    none of them. The last case is the scenario."""
    record = next((record for record in results if record["collection"] == ACCEPTANCE), None)
    if record is None:
        return [(SCN035, "urgencia-aceptacion no corrió")]

    def changes(item):
        found = [exchange for exchange in record["exchanges"] if exchange["item"] == item and exchange["status"] == 200]
        try:
            document = json.loads(found[-1]["body"]) if found else None
        except ValueError:
            document = None
        if not isinstance(document, dict):
            return None
        return [change for change in document.get("transitions", []) if change.get("subject") == "operation"]

    cases = []
    for case, before, after in OPERATION_READS:
        first, second = changes(before), changes(after)
        pairs = Counter((change.get("operationId"), change.get("toState")) for change in first or [])
        twice = sorted(f"{operation}>{state}" for (operation, state), count in pairs.items() if count > 1)
        problem = ("sin lecturas del historial" if first is None or second is None else
                   "sin transiciones de operación" if not first else
                   f"transiciones repetidas: {twice}" if twice else
                   f"{len({change.get('operationId') for change in first})} operaciones" if len({change.get("operationId") for change in first}) != 1 else
                   "las transiciones cambiaron al releer" if second != first else None)
        cases.append((f"Operaciones: {case} tiene transiciones de operación sin duplicados e iguales al releer", problem))
    unmet = [f"{name}: {problem}" for name, problem in cases if problem]
    cases.append((SCN035, "; ".join(unmet) if unmet else None))
    return cases


def text(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False)


def neutral(value, run):
    """A document of the API as two runs can be compared: without the run, the instants of the server and the operations."""
    value = value.replace(run, "<run>") if run else value
    value = re.sub(r"\d{4}-\d{2}-\d{2}T[0-9:.]+Z", "<time>", value)
    return re.sub(r"op-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<operation>", value)


def stream_cases(streamed):
    """The oracle of Kafka real and X1, from the documents that the stage of the stream read through the public API."""
    runs, first = streamed.get("runs", {}), streamed.get("first", {})
    restarted, again = streamed.get("restarted", {}), streamed.get("again", {})

    def history(value):
        loaded = json.loads(value) if value else {}
        return loaded.get("transitions", []), loaded.get("items", [])

    if not (runs and first and restarted and again):
        return [("Kafka real y X1: la etapa del flujo de eventos corrió", "sin lecturas")]
    sent, _ = history(first["http"]["/history"])
    delivered, _ = history(first["kafka"]["/history"])
    cases = [("Kafka real: el tópico del stack entregó los eventos a Urgencia",
              None if delivered and len(delivered) == len(sent) else f"{len(delivered)} de {len(sent)} cambios")]
    differing = [path for path in sorted(first["http"])
                 if neutral(first["http"][path], runs["http"]) != neutral(first["kafka"].get(path, ""), runs["kafka"])]
    cases.append(("Kafka real: historia, cola y alertas iguales por el tópico y por HTTP",
                  f"difieren: {differing}" if differing else None))
    for name, label in (("http", "HTTP"), ("kafka", "Kafka")):
        transitions, items = history(first[name]["/history"])
        sequences = [change.get("sequence") for change in transitions]
        incomplete = [change.get("correlationId") for change in transitions if any(change.get(field) in (None, "") for field in CHANGE)]
        closures = {"discharged", "hospitalized"} - {change.get("toState") for change in transitions}
        problem = ("sin cambios" if not transitions else f"cambios sin campos: {incomplete}" if incomplete else
                   "secuencia no creciente" if sequences != sorted(set(sequences)) or sequences[0] < 1 else
                   f"faltan cierres: {sorted(closures)}" if closures else
                   f"{len(transitions)} cambios" if len(transitions) != 8 else None)
        cases.append((f"X1 por {label}: ocho cambios en secuencia creciente, con sus campos y ambos cierres", problem))
        correlations = Counter(change.get("correlationId") for change in transitions)
        kinds = sorted((item.get("kind"), item.get("eventId")) for item in items)
        problem = ("transición ficticia del alta prematura" if correlations["qa-k3"] else
                   "la llegada repetida cambió el estado" if correlations["qa-k1"] != 1 else
                   f"registros: {kinds}" if kinds != [("duplicate", "qa-k1"), ("rejected", "qa-k3")] else None)
        cases.append((f"X1 por {label}: el rechazo y el duplicado tienen registro propio, sin transición ficticia", problem))
        cases.append((f"X1 por {label}: tras reiniciar Urgencia la historia se relee idéntica",
                      None if restarted.get(name) == first[name]["/history"] else "la historia cambió con el reinicio"))
        later, logged = history(again.get(name))
        added = [change.get("correlationId") for change in later[len(transitions):]]
        repeated = [(item.get("kind"), item.get("eventId")) for item in logged[len(items):]]
        # Over HTTP the arrival came again under a new receipt: a duplicate. Over the topic, under its own: nothing.
        expected = [("duplicate", "qa-k1")] if name == "http" else []
        problem = ("cambios previos alterados" if later[:len(transitions)] != transitions or logged[:len(items)] != items else
                   f"cambios añadidos: {added}" if added != [LATE[1]["event_id"]] else
                   f"registros añadidos: {repeated}" if repeated != expected else None)
        cases.append((f"X1 por {label}: tras el reinicio un evento repetido no añade cambios y el siguiente sí", problem))
    return cases


def isolation_cases(isolation):
    """The oracle of SCN-008, from what two sessions read through the public API before and after the restart of
    Urgencia. The last case is the scenario: it fails when any other one does."""
    runs, operations = isolation.get("runs", {}), isolation.get("operations", {})
    before, after = isolation.get("before"), isolation.get("after")
    if not (runs and operations and before and after):
        return [(SCN008, "sin lecturas de las dos sesiones")]

    def row(reads, name):
        """The row of PAC-103 in the queue of one session, or an empty one."""
        items = reads["own"][name]["/queue"].get("items", [])
        return next((item for item in items if item.get("patientId") == PATIENT), {})

    def outcome(order):
        return [order.get(key) for key in ("status", "resolution", "reservations", "attempts", "box")]

    cases = []
    lacking = [name.upper() for name in ("a", "b") if not row(before, name)]
    cases.append(("Aislamiento: A y B contienen PAC-103, cada una en su turno",
                  "el mismo turno" if runs["a"] == runs["b"] else f"sin PAC-103: {lacking}" if lacking else None))
    mine, other = before["orders"]["a"], before["orders"]["b"]
    queues = {name: before["own"][name]["/queue"] for name in ("a", "b")}
    modes = [queues[name].get("simulationMode") for name in ("a", "b")]
    problem = (f"modos de Camas de A y B: {modes}" if modes != ["success", "offline"] else
               f"la orden de B terminó {outcome(other)}" if other.get("status") != "pending" or other.get("box") is not None else
               f"la orden de A terminó {outcome(mine)}" if outcome(mine)[:3] != ["reserved", "confirmed", 1] or not mine.get("box") else
               f"PAC-103 de A muestra el box {row(before, 'a').get('box')}" if row(before, "a").get("box") != mine.get("box") else
               "la protección de A se abrió" if queues["a"].get("circuitOpen") is not False else None)
    cases.append(("Aislamiento: con Camas caída para B, A obtuvo su box", problem))
    for label, reads in (("antes", before), ("después", after)):
        seen = [path for path, document in sorted(reads["own"]["b"].items()) if operations["a"] in text(document)]
        problem = (f"la operación de A aparece en {seen} de B" if seen else
                   "PAC-103 falta en B" if not row(reads, "b") else
                   f"PAC-103 de B muestra el box {row(reads, 'b').get('box')}" if row(reads, "b").get("box") is not None else None)
        cases.append((f"Aislamiento: la reserva de A no aparece al consultar B {label} del reinicio", problem))
    kept = after["orders"]["a"]
    problem = (f"la orden de A pasó de {outcome(mine)} a {outcome(kept)}" if outcome(kept) != outcome(mine) else
               f"PAC-103 de A muestra el box {row(after, 'a').get('box')}" if row(after, "a").get("box") != mine.get("box") else None)
    cases.append(("Aislamiento: A conserva su reserva tras reiniciar Urgencia", problem))
    for label, reads in (("antes", before), ("después", after)):
        apart = sorted(read for read, answer in reads["foreign"].items()
                       if answer != reads["absent"].get(read) or answer[0] != 404)
        cases.append((f"Aislamiento: un recurso de la otra sesión responde como uno inexistente {label} del reinicio",
                      f"distinguibles: {apart}" if apart else None))
    failed = [f"{name}: {problem}" for name, problem in cases if problem]
    cases.append((SCN008, "; ".join(failed) if failed else None))
    return cases


def withhold(results):
    """Nothing of the official day leaves the run: the evidence that urgencia-operacion read of it keeps its status and
    media type without its body, and a failed check of it keeps its name without what it compared."""
    for record in results:
        if record["collection"] != OPERATION:
            continue
        for exchange in record["exchanges"]:
            if exchange["item"] in DAY_ITEMS[1:]:
                exchange.update(body=None, withheld=True)
        for assertion in record["assertions"]:
            if assertion["item"] in DAY_ITEMS[1:] and assertion["error"]:
                assertion["error"] = "no coincide con la referencia privada de la jornada"
        for error in record["errors"]:
            if error["item"] in DAY_ITEMS[1:]:
                error["error"] = "error de script en la jornada"
    return results


def collections_case(results, inventory, credentials, targets, proven, exported, day=()):
    """The case of SCN-013. Fails unless the seven collections of the plan ran and their copies are intact
    (inventory: the cases of set_cases and reference_cases), every run is complete, answered, checked, free of
    blocks and of exposed credentials, every check passed, the day passed (day: the cases of day_cases), every
    exchange went to a service of this build (targets: the service of each exchange), every negative proof held and
    no output carries a secret (exported: the outputs that do)."""
    problems = [f"{name}: {problem}" for name, problem in inventory if problem]
    problems += [f"{name}: {problem}" for name, problem in day if problem]
    ran = {record["collection"] for record in results}
    problems += [f"sin correr: {sorted(set(SEVEN) - ran)}"] if set(SEVEN) - ran else []
    for record in results:
        label = record["collection"]
        problems += [f"{label}: {name}: {problem}" for name, problem in collection_cases(record, credentials) if problem]
        failed = sorted({assertion["item"] for assertion in record["assertions"] if assertion["error"]})
        problems += [f"{label}: comprobaciones fallidas en {failed}"] if failed else []
    foreign = sorted(set(targets) - {name for _, name in ROUTES.values()} - {"public"})
    problems += [f"destinos fuera de los servicios de este build: {foreign}"] if foreign else []
    unmet = [name for name, problem in proven if problem]
    problems += [f"pruebas negativas incumplidas: {unmet}"] if unmet else []
    problems += [f"secretos o rutas locales en: {exported}"] if exported else []
    return SCN013, "; ".join(problems) if problems else None


# What a credential or a session looks like wherever it comes from, so the oracle of the outputs does not depend on the
# list of values that sanitize() replaces: a cookie or a header with its value, and a CSRF token that is not masked.
LEAKS = (re.compile(r"URGENCY_(?:SESSION|RECOVERY)=(?!\[redacted\])[^;\s\"'<]+"), re.compile(r"(?i)\bset-cookie\s*:"),
         re.compile(r"(?i)\bx-service-token\s*[:=]\s*(?!\[redacted\])\S"), re.compile(r'"csrfToken"\s*:\s*"(?!x+")[^"]+"'),
         re.compile(r"\\\"csrfToken\\\"\s*:\s*\\\"(?!x+\\\")[^\\\"]+"))


def exposed(outputs, values, private):
    """The outputs that hold a credential, a session token or a local path: one of the values of the run, or anything
    that looks like a session or a credential (LEAKS), whether the run knew its value or not."""
    return [label for label, text in outputs
            if any(value and value in text for value in values)
            or any(pattern.search(text) for pattern in LEAKS)
            or any(local in text for local in (str(ROOT), str(Path.home()), str(private)) if local != "/")]


def leak_cases(witness, values, private):
    """The oracle of the outputs against real leaks of this run: the cookie and the CSRF token of a session that turn()
    and one that stream() opened are caught by their value and, without the list of values, by their form."""
    if set(witness) != {"turn()", "stream()"}:
        return [("Detecta las credenciales reales de las sesiones de turn() y stream()", "sin sesiones de ambas")]
    cases = []
    for origin, session in sorted(witness.items()):
        for label, value, text in (("la cookie", session.cookie, f"Cookie: URGENCY_SESSION={session.cookie}"),
                                   ("el token CSRF", session.csrf, json.dumps({"csrfToken": session.csrf}))):
            by_value = exposed([("salida", f"antes {value} después")], values, private)
            by_form = exposed([("salida", text)], set(), private)
            cases.append((f"Detecta {label} real de la sesión de {origin} por su valor y por su forma",
                          None if by_value and by_form else "una fuga real pasó"))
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
    expect("rechaza una colección cortada por un error del ejecutor", collection_cases(dict(
        sound, exchanges=sound["exchanges"][:1], assertions=sound["assertions"][:1],
        errors=[{"item": names[1], "error": "Destino de QA fuera de la red permitida."}]), set()))
    expect("rechaza una colección incompleta", collection_cases(dict(
        sound, exchanges=sound["exchanges"][:-1], assertions=sound["assertions"][:-1]), set()))
    expect("rechaza una colección que el ejecutor bloqueó sin la referencia privada",
           collection_cases(dict(sound, blocked="private reference of the day missing or not the original"), set()))
    expect("rechaza una evidencia vacía", collection_cases(dict(sound, assertions=[]), set()))
    expect("rechaza una solicitud sin comprobaciones", collection_cases(dict(sound, assertions=sound["assertions"][1:]), set()))
    expect("rechaza una respuesta que expone una credencial", collection_cases(dict(
        sound, exchanges=[dict(sound["exchanges"][0], body="credencial-de-prueba")] + sound["exchanges"][1:]),
        {"credencial-de-prueba"}))
    expect("acepta las siete colecciones del plan y las propias", set_cases(COLLECTED, COLLECTED), rejected=False)
    without = tuple(name for name in COLLECTED if name != OPERATION)
    expect("rechaza el conjunto sin una de las siete colecciones del plan", set_cases(without, without))
    expect("rechaza una colección del plan que no corrió", set_cases(COLLECTED, without))
    with tempfile.TemporaryDirectory() as directory:
        copies = Path(directory)
        for name in PLAN:
            shutil.copyfile(COLLECTIONS / name, copies / name)
        expect("acepta las copias originales del plan", reference_cases(copies), rejected=False)
        altered = copies / ASSIGNMENTS
        altered.write_text(altered.read_text(encoding="utf-8").replace("PAC-103", "PAC-113", 1), encoding="utf-8")
        expect("rechaza una copia alterada del plan", reference_cases(copies))

    # The day of urgencia-operacion: passed, then blocked by the service, cut short, failed and not started.
    def operation(status="passed", reached=DAY_ITEMS, error=None, **changed):
        exchanges = [{"item": item, "status": 200, "body": None,
                      "fields": {"status": status, "reason": "Falta el archivo de jornada."} if item == DAY_ITEMS[1] else {}}
                     for item in reached]
        assertions = [{"item": item, "name": "check", "error": error if item == DAY_ITEMS[1] else None} for item in reached]
        return [dict({"collection": OPERATION, "name": "", "errors": [], "exchanges": exchanges, "assertions": assertions}, **changed)]

    expect("acepta una jornada aprobada", day_cases(operation()), rejected=False)
    expect("rechaza una jornada bloqueada por el servicio", day_cases(operation("blocked")))
    expect("rechaza una jornada incompleta", day_cases(operation(reached=DAY_ITEMS[:2])))
    expect("rechaza una jornada fallida", day_cases(operation("failed")))
    expect("rechaza una jornada que no coincide con la referencia privada", day_cases(operation(error="Noon position 1")))
    expect("rechaza una jornada sin la referencia privada", day_cases(operation(blocked="private reference missing")))
    expect("rechaza una jornada que no corrió", day_cases([]))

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

    steps = [("PAC-201", "none", "waiting_triage", "qa-k1"), ("PAC-201", "waiting_triage", "waiting", "qa-k2"),
             ("PAC-202", "none", "waiting_triage", "qa-k4"), ("PAC-202", "waiting_triage", "waiting", "qa-k5"),
             ("PAC-202", "waiting", "in_care", "qa-k6"), ("PAC-202", "in_care", "hospitalized", "qa-k7"),
             ("PAC-201", "waiting", "in_care", "qa-k8"), ("PAC-201", "in_care", "discharged", "qa-k9")]
    logged = [{"kind": "rejected", "eventId": "qa-k3"}, {"kind": "duplicate", "eventId": "qa-k1"}]
    late = ("PAC-203", "none", "waiting_triage", "qa-k10")

    def day(run, changes=steps, items=logged):
        return text({"transitions": [{"runId": run, "visitId": f"{run}-{visit}", "sequence": n, "at": "2026-12-16T10:00:00-03:00",
                                      "subject": "visit", "fromState": before, "toState": after, "reason": "event",
                                      "correlationId": cause} for n, (visit, before, after, cause) in enumerate(changes, 1)],
                     "items": items, "readAt": "2026-12-18T09:00:00Z"})

    def streamed(**changed):
        sound = {"runs": {"http": "run-h", "kafka": "run-k"},
                 "first": {name: {"/history": day(run), "/queue": text({"runId": run, "waiting": []}), "/alerts": text({"items": []})}
                           for name, run in (("http", "run-h"), ("kafka", "run-k"))},
                 "restarted": {"http": day("run-h"), "kafka": day("run-k")},
                 "again": {"http": day("run-h", steps + [late], logged + [{"kind": "duplicate", "eventId": "qa-k1"}]),
                           "kafka": day("run-k", steps + [late])}}
        for path, value in changed.items():
            stage, name = path.split("_")
            sound[stage][name] = value
        return sound

    expect("acepta Kafka y X1 coherentes", stream_cases(streamed()), rejected=False)
    expect("rechaza una etapa de Kafka sin lecturas", stream_cases({}))
    expect("rechaza un tópico que no entregó un evento", stream_cases(streamed(
        first_kafka={"/history": day("run-k", steps[:-1]), "/queue": text({"runId": "run-k", "waiting": []}), "/alerts": text({"items": []})})))
    expect("rechaza una cola distinta por el tópico", stream_cases(streamed(
        first_kafka={"/history": day("run-k"), "/queue": text({"runId": "run-k", "waiting": ["x"]}), "/alerts": text({"items": []})})))
    expect("rechaza una transición ficticia del rechazo", stream_cases(streamed(
        first_http={"/history": day("run-h", steps + [("PAC-201", "waiting", "discharged", "qa-k3")]),
                    "/queue": text({"runId": "run-h", "waiting": []}), "/alerts": text({"items": []})})))
    expect("rechaza una historia que cambió con el reinicio", stream_cases(streamed(restarted_http=day("run-h", steps[:-1]))))
    expect("rechaza un evento repetido que añade un cambio tras el reinicio", stream_cases(streamed(
        again_kafka=day("run-k", steps + [steps[0], late]))))

    # The isolation of two sessions: what each one of a sound pair reads of its own and of the other, then one fault each.
    reserved = {"status": "reserved", "resolution": "confirmed", "reservations": 1, "box": "BOX-1", "attempts": 1}
    lost = {"status": "pending", "resolution": "uncertain", "reservations": 0, "box": None, "attempts": 3}
    missing = {"turn": (404, {"code": "run_not_found"}, "application/json"),
               "order": (404, {"code": "not_found"}, "application/json")}
    absent = {"A lee el turno de B": missing["turn"], "B lee la operación de A": missing["order"],
              "A lee la operación de B": missing["order"]}

    def reads(mine=reserved, a_box="BOX-1", b_box=None, b_patient=PATIENT, b_history=(), foreign=None):
        rows = {"a": (PATIENT, "success", a_box), "b": (b_patient, "offline", b_box)}
        return {"own": {name: {"/queue": {"simulationMode": mode, "circuitOpen": name == "b",
                                          "items": [{"patientId": patient, "box": box}]},
                               "/history": {"items": list(b_history) if name == "b" else []}, "/alerts": {"items": []}}
                        for name, (patient, mode, box) in rows.items()},
                "orders": {"a": mine, "b": lost}, "foreign": dict(absent, **(foreign or {})), "absent": absent}

    def isolated(**changed):
        return {"runs": {"a": "run-a", "b": "run-b"}, "operations": {"a": "op-a", "b": "op-b"},
                "before": reads(), "after": reads(), **changed}

    expect("acepta dos sesiones aisladas", isolation_cases(isolated()), rejected=False)
    expect("rechaza una etapa de dos sesiones sin lecturas", isolation_cases({}))
    expect("rechaza dos sesiones en el mismo turno", isolation_cases(isolated(runs={"a": "run-a", "b": "run-a"})))
    expect("rechaza una sesión sin PAC-103", isolation_cases(isolated(before=reads(b_patient="PAC-113"))))
    expect("rechaza una caída de B que dejó a A sin box", isolation_cases(isolated(before=reads(mine=lost, a_box=None))))
    expect("rechaza un box de A en la fila de B", isolation_cases(isolated(before=reads(b_box="BOX-1"))))
    expect("rechaza una operación de A visible en B tras el reinicio",
           isolation_cases(isolated(after=reads(b_history=[{"operationId": "op-a"}]))))
    expect("rechaza una reserva de A perdida tras el reinicio", isolation_cases(isolated(after=reads(mine=lost, a_box=None))))
    expect("rechaza un recurso de otra sesión distinguible de uno inexistente", isolation_cases(isolated(
        after=reads(foreign={"A lee el turno de B": (403, {"code": "forbidden"}, "application/json")}))))

    # The seven collections as one proof: a sound run, then one fault each.
    # The seven collections of the plan as one proof: a sound run, then one fault each.
    def complete(name):
        steps = items(name)
        return {"collection": name, "name": "", "errors": [], "exchanges": [{"item": step, "status": 200, "body": ""} for step in steps],
                "assertions": [{"item": step, "name": "HTTP 200", "error": None} for step in steps]}

    seven = [complete(name) for name in SEVEN]
    inventory = set_cases(COLLECTED, COLLECTED) + [("Copia intacta", None)]
    stopped = dict(seven[0], exchanges=seven[0]["exchanges"][:1], assertions=seven[0]["assertions"][:1],
                   errors=[{"item": seven[0]["exchanges"][1]["item"], "error": "Destino de QA fuera de la red permitida."}])
    failing = dict(seven[0], assertions=[dict(seven[0]["assertions"][0], error="esperado 200")] + seven[0]["assertions"][1:])

    def collections(**changed):
        given = {"results": seven, "inventory": inventory, "credentials": {"credencial-de-prueba"},
                 "targets": ["beds", "public"], "proven": [("prueba", None)], "exported": [], "day": day_cases(operation()),
                 **changed}
        return [collections_case(**given)]

    expect("acepta las siete colecciones del plan completas contra este build", collections(), rejected=False)
    expect("rechaza las colecciones sin una de las siete", collections(inventory=set_cases(without, without)))
    expect("rechaza las colecciones si una de las siete no corrió", collections(results=seven[1:]))
    expect("rechaza las colecciones con una corrida cortada", collections(results=[stopped] + seven[1:]))
    expect("rechaza las colecciones con la jornada bloqueada", collections(day=day_cases(operation("blocked"))))
    expect("rechaza las colecciones con la jornada sin referencia privada",
           collections(results=seven[:2] + [dict(seven[2], blocked="private reference missing")] + seven[3:]))
    expect("rechaza las colecciones con evidencia vacía", collections(results=[dict(seven[0], assertions=[])] + seven[1:]))
    expect("rechaza las colecciones con una comprobación fallida", collections(results=[failing] + seven[1:]))
    expect("rechaza las colecciones con una copia alterada",
           collections(inventory=inventory + [("Copia intacta: otra", "la copia no es el original del plan")]))
    expect("rechaza las colecciones con un destino ajeno al stack", collections(targets=["beds", "unknown"]))
    expect("rechaza las colecciones con una prueba negativa incumplida", collections(proven=[("prueba", "aceptó")]))
    expect("rechaza las colecciones con un secreto exportado", collections(exported=["exchanges"]))

    # SCN-011: a sound outage and a sound lost reply, then one fault each.
    ca6 = items(E2E, "CA6")
    e2e = {"collection": E2E, "name": "", "errors": [], "held": {"after": HOLD_AFTER, "at": 1000, "resumed": 5000},
           "exchanges": [{"item": step, "status": 200, "body": ""} for step in ca6],
           "assertions": [{"item": step, "name": "check", "error": None} for step in ca6]}
    restart = {"started": 2000, "ended": 4000}
    down = {"runId": "run-d", "operationId": "op-d", "estado": []}
    box = {"paciente_id": PATIENT, "box": "BOX-1"}
    lost = {"runId": "run-l", "operationId": "op-l", "estado": [box],
            "order": {"status": "reserved", "resolution": "confirmed", "attempts": 1, "box": "BOX-1"}}

    def lines(down_sends=3, lost_sends=1, dropped="502", reads=("run-d", "run-l")):
        found = [send("op-d", run="run-d")] * down_sends + [dict(send("op-l", run="run-l"), status=dropped)] * lost_sends
        return {"beds.log": found + [{"method": "GET", "path": "/estado", "run": run, "body": "", "status": "200"} for run in reads]}

    expect("acepta la caída de dos horas y la respuesta perdida", outage_cases([e2e], lines(), down, lost, restart), rejected=False)
    expect("rechaza urgencia-e2e sin correr", outage_cases([], lines(), down, lost, restart))
    expect("rechaza la caída con una comprobación fallida", outage_cases(
        [dict(e2e, assertions=[dict(e2e["assertions"][0], error="7200")] + e2e["assertions"][1:])], lines(), down, lost, restart))
    expect("rechaza la caída sin el reinicio a las 01:30", outage_cases([e2e], lines(), down, lost, {}))
    expect("rechaza un reinicio fuera de la espera de las 01:30",
           outage_cases([e2e], lines(), down, lost, {"started": 6000, "ended": 7000}))
    expect("rechaza un cuarto envío en la caída", outage_cases([e2e], lines(down_sends=4), down, lost, restart))
    expect("rechaza una conciliación sin GET /estado", outage_cases([e2e], lines(reads=("run-l",)), down, lost, restart))
    expect("rechaza un GET /estado con reservas en la caída", outage_cases([e2e], lines(), dict(down, estado=[box]), lost, restart))
    expect("rechaza una respuesta que no se perdió", outage_cases([e2e], lines(dropped="200"), down, lost, restart))
    expect("rechaza un cuarto envío tras perder la respuesta", outage_cases(
        [e2e], lines(lost_sends=4), down, dict(lost, order=dict(lost["order"], attempts=4)), restart))
    expect("rechaza una duda sin titular reconocido", outage_cases(
        [e2e], lines(), down, dict(lost, order={"status": "pending", "resolution": "uncertain", "attempts": 1, "box": None}), restart))
    expect("rechaza un titular ambiguo", outage_cases([e2e], lines(), down, dict(lost, estado=[box, dict(box, box="BOX-2")]), restart))

    # SCN-035: the history of CA5 and CA6 before and after, sound and then with a duplicated or a changed transition.
    def history(*steps):
        return json.dumps({"transitions": [{"subject": "operation", "operationId": operation, "toState": state, "sequence": n}
                                           for n, (operation, state) in enumerate(steps, 1)]})

    ca5 = (("op-5", "processing"), ("op-5", "reserved"))
    ca6 = (("op-6", "processing"), ("op-6", "pending"))

    def accepted(reads):
        return [{"collection": ACCEPTANCE, "name": "", "errors": [], "assertions": [],
                 "exchanges": [{"item": item, "status": 200, "body": body} for item, body in reads]}]

    sound_reads = [(OPERATION_READS[0][1], history(*ca5)), (OPERATION_READS[0][2], history(*ca5)),
                   (OPERATION_READS[1][1], history(*ca6)), (OPERATION_READS[1][2], history(*ca6))]
    expect("acepta CA5 y CA6 con transiciones únicas y estables", operation_cases(accepted(sound_reads)), rejected=False)
    expect("rechaza una transición de operación duplicada",
           operation_cases(accepted([(OPERATION_READS[0][1], history(*ca5, ca5[1]))] + sound_reads[1:])))
    expect("rechaza una transición añadida por el reenvío del resultado",
           operation_cases(accepted(sound_reads[:1] + [(OPERATION_READS[0][2], history(*ca5, ("op-5", "released")))] + sound_reads[2:])))
    expect("rechaza un historial sin la lectura posterior", operation_cases(accepted(sound_reads[:3])))

    # The oracle of the outputs: a value of the run, and a session or a credential it never knew, both caught.
    clean = '{"csrfToken": "xxxx", "note": "URGENCY_SESSION=[redacted]"}'
    expect("acepta una salida sanitizada", [("salida", None if not exposed([("salida", clean)], {"valor"}, ROOT) else "expuesta")],
           rejected=False)
    for label, leak in (("un valor conocido", "valor"), ("una cookie de sesión desconocida", "Cookie: URGENCY_SESSION=c2VjcmV0bw"),
                        ("una cookie de recuperación desconocida", "Cookie: URGENCY_RECOVERY=c2VjcmV0bw"),
                        ("una cabecera Set-Cookie", "Set-Cookie: otra"), ("un token CSRF sin máscara", '{"csrfToken": "Zm9vYmFy"}'),
                        ("una credencial de servicio", "X-Service-Token: Zm9vYmFy")):
        expect(f"rechaza una salida con {label}", [("salida", "expuesta" if exposed([("salida", clean + leak)], {"valor"}, ROOT) else None)])
    return found


def report(results, values, service_of, groups=(), scrub=None):
    """The JUnit report. Every name and problem goes through sanitize(), unless [scrub] replaces it: the oracle of the
    outputs reads the report as it would be without that, so a secret that sanitize() hides still fails the run."""
    scrub = scrub or sanitize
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
            cases.append((scrub(unique, values), scrub(problem, values) if problem else None, seconds))

        for assertion in record["assertions"]:
            case(f"{assertion['item']} · {assertion['name']}", assertion["error"], assertion.get("seconds", 0.0))
        for name, problem in collection_cases(record, service_of["credentials"]):
            case(name, problem)
        add(record["name"] or owner, owner, cases, record["collection"])
    for title, owner, checks in groups:
        add(title, "newmanTest." + owner, [(scrub(n, values), scrub(p, values) if p else None, 0.0) for n, p in checks], owner)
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
        clock = [time.monotonic()]
        try:
            suite.up()
            clock.append(time.monotonic())
            results = withhold(suite.run())
        finally:
            clock.append(time.monotonic())
            suite.down()
            clock.append(time.monotonic())
            steps = ", ".join(f"{label} {after - before:.1f} s" for label, before, after in zip(("start", "run", "teardown"), clock, clock[1:]))
            print(f"newmanTest: {steps}")
        values = suite.secrets(results)
        proven += leak_cases(suite.witness, values, private)
        service_of = {"credentials": set(suite.stack.keys.values())}
        official = next((record for record in results if record["collection"] == OFFICIAL), None)
        ran = [record["collection"] for record in results if not record.get("blocked")]
        inventory = set_cases([path.name for path in COLLECTIONS.glob("*.json")], ran) + reference_cases(COLLECTIONS)
        day = day_cases(results)
        groups = [
            ("Siete colecciones del plan, colecciones propias y copias intactas", "colecciones", inventory),
            ("Jornada oficial de urgencia-operacion", "jornada", day),
            ("Conector de Asignaciones con Camas y entrega de Urgencia", "conector",
             connector_cases(suite.calls, suite.prepared, suite.paused_at, official)),
            ("Kafka real y X1 por la API pública", "flujo", stream_cases(suite.streamed)),
            ("Aislamiento de dos sesiones por la API pública", "aislamiento", isolation_cases(suite.isolation)),
            ("Caída de dos horas, reinicio y respuesta perdida", "caida",
             outage_cases(results, suite.calls, suite.outage, suite.lost, suite.restarted)),
            ("Transiciones de las operaciones de CA5 y CA6", "operaciones", operation_cases(results)),
            ("Pruebas negativas de las comprobaciones", "pruebas", proven),
        ]
        ports = {port: name for name, port in suite.ports.items()}
        exchanges = []
        for record in results:
            for exchange in record["exchanges"]:
                service = ports.get(exchange["port"], "public" if exchange["port"] == 8080 else "unknown")
                exchanges.append({"collection": record["collection"], "service": service, "item": exchange["item"],
                                  "method": exchange["method"], "path": exchange["path"], "status": exchange["status"],
                                  "contentType": exchange["contentType"], "cacheControl": exchange["cacheControl"],
                                  "retryAfter": exchange["retryAfter"],
                                  **({"body": None, "withheld": True} if exchange.get("withheld") else {"body": mask(exchange["body"] or "")})})
        raw_exchanges = json.dumps(exchanges, ensure_ascii=False, indent=1)
        exchanges_text = sanitize(raw_exchanges, values)
        # SCN-013 judges the outputs before sanitize(), without its own case: anything that sanitize() would have to hide
        # is a leak. Then the case joins the group of the collections.
        draft, _ = report(results, values, service_of, groups, scrub=lambda text, _: text)
        drafted = ET.tostring(draft, encoding="utf-8", xml_declaration=True).decode("utf-8")
        groups[0] = groups[0][:2] + (inventory + [collections_case(
            results, inventory, service_of["credentials"], [exchange["service"] for exchange in exchanges], proven,
            exposed((("report", drafted), ("exchanges", raw_exchanges)), values, private), day)],)
        root, failures = report(results, values, service_of, groups)
        body = ET.tostring(root, encoding="utf-8", xml_declaration=True).decode("utf-8")
        # The oracle of the sanitization: neither output may hold a credential, a session token or a local path.
        leaks = exposed((("report", body), ("exchanges", exchanges_text)), values, private)
        if leaks:
            raise AssertionError(f"unsanitized output: {leaks}")
        REPORT.write_text(body, encoding="utf-8")
        EXCHANGES.write_text(exchanges_text + "\n", encoding="utf-8")
    finally:
        shutil.rmtree(private, ignore_errors=True)
    total = sum(len(group.findall("testcase")) for group in root.findall("testsuite"))
    print(f"newmanTest: {total - len(failures)} of {total} cases passed, {len(exchanges)} exchanges recorded")
    for case in root.iter("testcase"):
        if case.get("name", "").startswith("SCN-"):
            outcome = "failed" if case.find("failure") is not None else "passed"
            print(f"newmanTest: {outcome} {case.get('classname')}::{case.get('name')}")
    for failure in failures:
        print("newmanTest: FAILED " + failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
