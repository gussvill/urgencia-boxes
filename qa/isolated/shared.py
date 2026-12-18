"""The stack shared by accessibilityTest, loadTest and stressTest (SCN-039, SCN-040).

The build starts this runner in the background (startSharedStack) and the three suite tasks wait for it near the end.
One isolated Compose project of the whole product serves, one after another so that none disturbs the measure of the
next one:

  1. axe-core in Playwright on desktop and on a phone, in five states, with a negative control (qa/accessibility);
  2. k6 with ten readers over two isolated fictitious shifts of 300 events each: 15 s of warm-up and 60 s measured, the
     p95 of a read under 500 ms, every answer the snapshot of its own shift and none crossing to the other one; then
     the same script against a server that answers with the other shift, which must fail those thresholds;
  3. k6 with 10, 20 and 30 readers for 30 s each and a writer within the quotas, every 429 counted apart, then 60 s of
     ten readers that must hold the thresholds again; the history of the writer must hold each event once.

The snapshots that the readers compare with are checked first against the events this runner generated, so a wrong
answer shared by every read would not pass either. Each suite gets a JUnit report and a summary under build/qa/isolated.
The runner exits 0 once the reports are written, whatever their verdict; the suite tasks read the verdict from them.
Beside the reports it keeps the JSON of axe-core and the summaries of k6, which hold rules and metrics and no cookie.
"""

import json
import math
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, str(Path(__file__).resolve().parent))
from report import Cases  # noqa: E402
from stack import ROOT, Session, Stack, stop_on_terminate  # noqa: E402

OUTPUT = ROOT / "build" / "qa" / "isolated"
SUITES = ("accessibilityTest", "loadTest", "stressTest")
KEPT = ("axe.json", "load-summary.json", "control-summary.json", "stress-summary.json")
THRESHOLD_MS = 500
VISITS = 100


def day(prefix, hour):
    """300 fictitious events of one shift: 100 visits four minutes apart that arrive and are triaged, and the even ones
    also start their care in a box of their own and are discharged. The odd ones, 50, stay waiting."""
    events = []
    for number in range(VISITS):
        patient = f"PAC-{prefix}{number:03d}"
        start = hour * 60 + 4 * number

        def at(minutes):
            return f"2026-12-16T{minutes // 60:02d}:{minutes % 60:02d}"

        events.append({"event_id": f"qa{prefix}-{number}-1", "paciente_id": patient, "tipo": "llegada",
                       "fecha_hora": at(start)})
        events.append({"event_id": f"qa{prefix}-{number}-2", "paciente_id": patient, "tipo": "triage",
                       "fecha_hora": at(start + 1), "categoria": 1 + number % 5})
        if number % 2 == 0:
            events.append({"event_id": f"qa{prefix}-{number}-3", "paciente_id": patient, "tipo": "inicio_atencion",
                           "fecha_hora": at(start + 2), "box": f"BOX-{prefix}{number:03d}"})
            events.append({"event_id": f"qa{prefix}-{number}-4", "paciente_id": patient, "tipo": "alta",
                           "fecha_hora": at(start + 3)})
    return events


def waiting(events):
    started = {event["paciente_id"] for event in events if event["tipo"] == "inicio_atencion"}
    return sorted({event["paciente_id"] for event in events} - started)


def difference(found, expected):
    """The fields of a queue that differ from its snapshot and, in the first item that differs, its fields."""
    fields = sorted(key for key in set(found) | set(expected) if found.get(key) != expected.get(key))
    pairs = list(zip(found.get("items", []), expected.get("items", [])))
    place = next((index for index, (one, other) in enumerate(pairs) if one != other), None)
    if place is None:
        return f"fields {fields}"
    one, other = pairs[place]
    keys = sorted(key for key in set(one) | set(other) if one.get(key) != other.get(key))
    return f"fields {fields}, item {place}: {keys}"


def p95(values):
    """The nearest-rank 95th percentile, computed apart from k6."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(0.95 * len(ordered)) - 1)] if ordered else math.inf


class Runner:
    def __init__(self):
        self.suites = {name: Cases(name, "qa.isolated." + name) for name in SUITES}
        self.notes = {name: [] for name in self.suites}
        self.stack = Stack("qa")
        self.private = Path(self.stack.private.name)
        self.load = {}
        self.stress = {}

    # Accessibility

    def accessibility(self):
        cases, notes = self.suites["accessibilityTest"], self.notes["accessibilityTest"]
        target = self.private / "axe.json"
        started = time.monotonic()
        env = {**os.environ, "URGENCY_ISOLATED_STACKS": json.dumps({"shared": self.stack.describe()}),
               "QA_AXE_OUTPUT": str(target)}
        run = subprocess.run(["node", "qa/accessibility/axe.mjs"], cwd=ROOT, env=env, capture_output=True, text=True,
                             timeout=420, check=False)
        found = json.loads(target.read_text()) if target.is_file() else {"states": [], "controls": [], "errors": []}
        notes.append(f"axe-core ran in {time.monotonic() - started:.1f} s (exit {run.returncode})")
        if run.returncode != 0:
            notes.append("axe-core: " + (run.stderr.strip().splitlines() or ["no output"])[-1][:300])
        for error in found["errors"]:
            notes.append(f"{error['device']} · {error['state']}: {error['error'][:300]}")
        states = {(item["device"], item["state"]): item for item in found["states"]}
        names = ("empty queue", "active queue", "error", "alerts", "recovery")
        for device in ("desktop", "mobile"):
            for state in names:
                item = states.get((device, state))

                def clean(item=item, device=device, state=state):
                    assert item is not None, f"the {state} state was not reached on {device}"
                    grave = self.grave(item)
                    assert not grave, f"serious or critical violations: {grave}"

                cases.check(f"axe-core finds no serious or critical violation in the {state} on {device}", clean)
                if item:
                    notes.append(f"{device} · {state}: {item['rules']} rules, violations "
                                 f"{json.dumps(item['violations'], ensure_ascii=False)}")
            undecided = sorted({rule for (where, _), item in states.items() if where == device
                                for rule in item.get("incomplete", [])})
            notes.append(f"{device}: rules axe-core could not decide, for the manual review: "
                         f"{', '.join(undecided) or 'none'}")
            control = next((item for item in found["controls"] if item["device"] == device), None)
            cases.check(f"axe-core reports the button without a name of the negative control as critical on {device}",
                        lambda control=control: self.detected(control))

        def whole():
            missing = [(device, state) for device in ("desktop", "mobile") for state in names
                       if (device, state) not in states]
            grave = {f"{device} · {state}": item["violations"] for (device, state), item in states.items()
                     if self.grave(item)}
            assert not missing and not grave, f"missing {missing}, violations {grave}"
            for device in ("desktop", "mobile"):
                self.detected(next((item for item in found["controls"] if item["device"] == device), None))

        cases.check("SCN-039 the queue, alerts, errors and recovery have no serious or critical violation on desktop and "
                    "mobile, and the negative control is detected", whole)

    @staticmethod
    def grave(item):
        """The verdict on one analysis of axe-core, of a state or of the negative control: its serious and critical
        violations."""
        return {impact: rules for impact, rules in item["violations"].items() if impact in ("serious", "critical")}

    @staticmethod
    def detected(control):
        """The negative control fails the verdict of the states, with the button without a name as critical."""
        assert control is not None, "the negative control did not run"
        critical = Runner.grave(control).get("critical", [])
        assert any(rule.startswith("button-name ") for rule in critical), \
            f"negative control not reported as critical: {control['violations']}"

    # Load

    def shifts(self):
        """Two sessions, each with its own fictitious shift imported as a replay, and the snapshot of each queue."""
        shifts = []
        for prefix, hour in (("5", 1), ("6", 2)):
            events = day(prefix, hour)
            session = Session(self.stack.port)
            evidence = session.imported(events)
            queue = session.read("/queue")
            queue.pop("serverTime", None)
            shifts.append({"events": events, "session": session, "evidence": evidence, "snapshot": queue})
        return shifts

    def k6(self, script, data, summary, points, **settings):
        source = self.private / ("input-" + summary.stem + ".json")
        source.write_text(json.dumps(data))
        env = {**os.environ, "K6_NO_USAGE_REPORT": "true", "QA_LOAD_INPUT": str(source), "QA_SUMMARY": str(summary),
               **settings}
        started = time.monotonic()
        run = subprocess.run(["k6", "run", "--quiet", "--no-color", "--out", "json=" + str(points), script], cwd=ROOT,
                             env=env, capture_output=True, text=True, timeout=400, check=False)
        os.remove(source)
        found = json.loads(summary.read_text()) if summary.is_file() else {"metrics": {}}
        if run.returncode not in (0, 99) or not summary.is_file():
            # Only the last lines of k6 itself: they say which option or threshold failed, never a cookie.
            tail = [line[:200] for line in (run.stdout + run.stderr).strip().splitlines()[-6:]]
            self.notes["loadTest" if "load" in script else "stressTest"].append(
                f"k6 {script} exit {run.returncode}: " + " | ".join(tail))
        return run.returncode, found, time.monotonic() - started

    @staticmethod
    def durations(points):
        """The duration of every read and write, by phase, from the points k6 wrote: the oracle of the thresholds. The
        wrong answers come apart, by phase and reason, under the key "wrong"."""
        found = {"wrong": {}}
        with open(points, encoding="utf-8") as stream:
            for line in stream:
                point = json.loads(line)
                if point.get("type") != "Point":
                    continue
                tags = point["data"].get("tags") or {}
                if point.get("metric") == "http_req_duration":
                    found.setdefault(tags.get("phase", ""), []).append(point["data"]["value"])
                elif point.get("metric") == "wrong_answers" and point["data"]["value"]:
                    label = f"{tags.get('phase', '')}: {tags.get('reason', '')}"
                    found["wrong"][label] = found["wrong"].get(label, 0) + 1
        return found

    @staticmethod
    def threshold(found, metric, rule):
        return ((found["metrics"].get(metric) or {}).get("thresholds") or {}).get(rule, {}).get("ok")

    @staticmethod
    def count(found, metric):
        return ((found["metrics"].get(metric) or {}).get("values") or {}).get("count", 0)

    def loading(self):
        cases, notes = self.suites["loadTest"], self.notes["loadTest"]
        shifts = []

        def imported():
            shifts.extend(self.shifts())
            for shift in shifts:
                evidence = shift["evidence"]
                assert (evidence["status"], evidence.get("accepted"), evidence.get("rejected", 0)) == ("passed", 300, 0), \
                    f"import evidence {evidence['status']} {evidence.get('accepted')} {evidence.get('rejected')}"
            assert shifts[0]["session"].run != shifts[1]["session"].run

        cases.check("imports 300 fictitious events into each of two shifts of two sessions", imported)

        def snapshots():
            assert len(shifts) == 2, "the shifts were not imported"
            for shift, other in ((shifts[0], shifts[1]), (shifts[1], shifts[0])):
                queue = shift["snapshot"]
                assert (queue["runId"], queue["mode"]) == (shift["session"].run, "replay")
                assert sorted(item["patientId"] for item in queue["items"]) == waiting(shift["events"])
                assert not set(waiting(other["events"])) & {item["patientId"] for item in queue["items"]}

        cases.check("the snapshot of each queue holds the 50 visits its own file leaves waiting", snapshots)
        if len(shifts) != 2:
            return

        def stable():
            for shift in shifts:
                again = shift["session"].read("/queue")
                again.pop("serverTime", None)
                assert again == shift["snapshot"], "the queue changed after its snapshot: " + difference(again, shift["snapshot"])

        cases.check("a second read of each queue answers its snapshot", stable)
        port = self.stack.port
        data = {"base": f"http://127.0.0.1:{port}", "shifts": [
            {"cookie": shift["session"].cookie, "runId": shift["session"].run, "snapshot": shift["snapshot"],
             "patients": waiting(shift["events"])} for shift in shifts]}
        points = self.private / "load-points.json"
        code, found, seconds = self.k6("qa/load/load.js", data, self.private / "load-summary.json", points)
        reads = self.durations(points) if points.is_file() else {}
        measured = p95(reads.get("measure", []))
        self.load = {"code": code, "found": found, "p95": measured, "data": data}
        notes.append(f"k6 load ran {seconds:.1f} s, exit {code}; measured reads {len(reads.get('measure', []))}, "
                     f"p95 {measured:.1f} ms (k6: {self.trend(found, 'http_req_duration{phase:measure}')}); "
                     f"429 {self.count(found, 'quota_answers')}; wrong answers {reads.get('wrong', {})}")

        def fast():
            assert self.threshold(found, "http_req_duration{phase:measure}", "p(95)<500") is True, "k6 threshold of p95"
            assert self.threshold(found, "iterations{phase:measure}", "count>=540") is True, "the readers lost their pace"
            assert self.threshold(found, "right_answers{phase:measure}", "count>=540") is True, \
                f"{self.count(found, 'right_answers{phase:measure}')} measured reads answered their snapshot"
            assert measured < THRESHOLD_MS, f"p95 of the measured reads {measured:.1f} ms"

        cases.check("ten readers keep the p95 of a warm read under 500 ms for 60 s", fast)

        def right():
            assert self.threshold(found, "checks{phase:measure}", "rate==1") is True, "a measured read was wrong"
            assert self.threshold(found, "quota_answers{phase:measure}", "count==0") is True, \
                f"{self.count(found, 'quota_answers{phase:measure}')} measured reads refused by the quota"
            assert self.threshold(found, "wrong_answers", "count==0") is True, \
                f"{self.count(found, 'wrong_answers')} wrong answers"

        cases.check("every read answers the snapshot of its own shift", right)
        cases.check("no read crosses to the other shift",
                    lambda: self.expect(self.threshold(found, "crossings", "count==0") is True and code == 0,
                                        f"{self.count(found, 'crossings')} crossings, exit {code}"))
        cases.check("the thresholds fail when the server answers with the other shift", lambda: self.crossed(data))

    @staticmethod
    def expect(condition, message):
        assert condition, message

    @staticmethod
    def trend(found, metric):
        values = (found["metrics"].get(metric) or {}).get("values") or {}
        return f"p95 {values.get('p(95)', math.nan):.1f} ms, max {values.get('max', math.nan):.1f} ms"

    def crossed(self, data):
        """The negative control: a server that answers each session with the queue of the other shift."""
        answers = {}
        for index, shift in enumerate(data["shifts"]):
            other = dict(data["shifts"][1 - index]["snapshot"], serverTime="2026-12-16T15:00:00Z")
            answers["URGENCY_SESSION=" + shift["cookie"]] = json.dumps(other).encode("utf-8")

        class Crossed(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802 - the name http.server calls
                body = answers.get(self.headers.get("Cookie", ""), b"{}")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Crossed)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            wrong = dict(data, base=f"http://127.0.0.1:{server.server_address[1]}")
            code, found, _ = self.k6("qa/load/load.js", wrong, self.private / "control-summary.json",
                                     self.private / "control-points.json", QA_WARM="1s", QA_MEASURE="4s", QA_MIN_READS="1")
        finally:
            server.shutdown()
        self.notes["loadTest"].append(f"negative control: exit {code}, crossings {self.count(found, 'crossings')}, "
                                      f"wrong answers {self.count(found, 'wrong_answers')}")
        assert code == 99, f"k6 ended with exit code {code}, not with the code of failed thresholds"
        assert self.threshold(found, "crossings", "count==0") is False, "the crossings went unnoticed"
        assert self.threshold(found, "checks{phase:measure}", "rate==1") is False, "the wrong answers went unnoticed"

    # Stress

    def stressing(self):
        cases, notes = self.suites["stressTest"], self.notes["stressTest"]
        if not self.load:
            cases.check("the shifts of loadTest are ready for the stress", lambda: self.expect(False, "loadTest did not run"))
            return
        writer = Session(self.stack.port)
        writer.write("/scenarios", {"scenario": "empty"}, 201)
        prefix = "qa-w" + secrets.token_hex(4)
        data = dict(self.load["data"], writer={"cookie": writer.cookie, "csrf": writer.csrf, "prefix": prefix})
        points = self.private / "stress-points.json"
        code, found, seconds = self.k6("qa/load/stress.js", data, self.private / "stress-summary.json", points)
        reads = self.durations(points) if points.is_file() else {}
        recovered = p95(reads.get("recovery", []))
        levels = ", ".join(f"{phase} p95 {p95(reads.get(phase, [])):.1f} ms over {len(reads.get(phase, []))}"
                           for phase in ("stress10", "stress20", "stress30", "recovery"))
        quota = self.count(found, "quota_answers")
        notes.append(f"k6 stress ran {seconds:.1f} s, exit {code}; {levels}; 429 {quota}; writes applied "
                     f"{self.count(found, 'writes_applied')}; wrong answers {reads.get('wrong', {})}")
        self.stress = {"code": code, "found": found, "p95": recovered}

        def held():
            for phase in ("stress10", "stress20", "stress30"):
                assert reads.get(phase), f"no reads in {phase}"
            assert self.threshold(found, "crossings", "count==0") is True, f"{self.count(found, 'crossings')} crossings"
            assert self.threshold(found, "wrong_answers", "count==0") is True, \
                f"{self.count(found, 'wrong_answers')} wrong answers apart from the {quota} 429"

        cases.check("10, 20 and 30 readers for 30 s each get only their own snapshot, with every 429 counted apart", held)

        def kept():
            applied = self.count(found, "writes_applied")
            assert self.threshold(found, "checks{phase:writer}", "rate==1") is True, "a write and its repetition differ"
            assert applied >= 40, f"only {applied} writes in 150 s"
            history = writer.read("/history")
            seen = {}
            for change in history["transitions"]:
                if str(change.get("correlationId", "")).startswith(prefix + "-"):
                    seen[change["correlationId"]] = seen.get(change["correlationId"], 0) + 1
            sent = {f"{prefix}-{index}" for index in range(int(applied))}
            assert set(seen) == sent, f"lost {sorted(sent - set(seen))[:5]}, unexpected {sorted(set(seen) - sent)[:5]}"
            twice = sorted(key for key, times in seen.items() if times != 1)
            assert not twice, f"applied more than once: {twice[:5]}"
            queue = writer.read("/queue")
            assert len(queue["items"]) == int(applied) // 2, f"{len(queue['items'])} visits waiting"

        cases.check("the events written during the stress are applied once, none lost and none repeated", kept)

        def recovery():
            assert self.threshold(found, "http_req_duration{phase:recovery}", "p(95)<500") is True, "k6 threshold of p95"
            assert self.threshold(found, "checks{phase:recovery}", "rate==1") is True, "a read of the recovery was wrong"
            assert self.threshold(found, "iterations{phase:recovery}", "count>=540") is True, "the readers lost their pace"
            assert self.threshold(found, "quota_answers{phase:recovery}", "count==0") is True, \
                f"{self.count(found, 'quota_answers{phase:recovery}')} reads of the recovery refused by the quota"
            assert self.threshold(found, "right_answers{phase:recovery}", "count>=540") is True, \
                f"{self.count(found, 'right_answers{phase:recovery}')} reads of the recovery answered their snapshot"
            assert recovered < THRESHOLD_MS, f"p95 of the recovery {recovered:.1f} ms"
            assert code == 0, f"k6 ended with exit code {code}"

        cases.check("ten readers recover a p95 under 500 ms for 60 s after the stress", recovery)

        def whole():
            load, stress = self.load, self.stress
            assert load["code"] == 0 and load["p95"] < THRESHOLD_MS, f"nominal load: exit {load['code']}, p95 {load['p95']}"
            assert stress["code"] == 0 and stress["p95"] < THRESHOLD_MS, \
                f"recovery: exit {stress['code']}, p95 {stress['p95']}"
            for found_in in (load["found"], stress["found"]):
                assert self.threshold(found_in, "crossings", "count==0") is True
                assert self.threshold(found_in, "wrong_answers", "count==0") is True
            assert self.suites["loadTest"].items and not self.suites["loadTest"].failed, \
                f"loadTest failed: {self.suites['loadTest'].failed}"

        cases.check("SCN-040 a warm read keeps its p95 under 500 ms with no crossing or wrong answer in the nominal load "
                    "and again after the stress", whole)

    # Run

    def run(self):
        started = time.monotonic()
        try:
            self.stack.up()
            for name in self.notes:
                self.notes[name].append(f"shared stack started in {self.stack.started_in:.1f} s")
            for step in (self.accessibility, self.loading, self.stressing):
                begun = time.monotonic()
                try:
                    step()
                except Exception as error:  # noqa: BLE001 - the suite of the step reports it as a failed case
                    suite = {self.accessibility: "accessibilityTest", self.loading: "loadTest"}.get(step, "stressTest")
                    self.suites[suite].record(f"{step.__name__} ran to its end", time.monotonic() - begun,
                                              f"{type(error).__name__}: {error}")
        except Exception as error:  # noqa: BLE001 - without a stack every suite has a failed case
            for cases in self.suites.values():
                cases.record("the shared stack started", time.monotonic() - started, f"{type(error).__name__}: {error}")
        finally:
            try:
                for name in KEPT:
                    if (self.private / name).is_file():
                        shutil.copyfile(self.private / name, OUTPUT / name)
            finally:
                self.stack.down()
        total = time.monotonic() - started
        for name, cases in self.suites.items():
            cases.write(OUTPUT / (name + ".xml"))
            text = "\n".join([*self.notes[name], cases.summary(), f"shared stack total {total:.1f} s"])
            (OUTPUT / (name + ".txt")).write_text(text + "\n", encoding="utf-8")


if __name__ == "__main__":
    stop_on_terminate()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    # What an earlier run left never stands for this one.
    for left in [*(name + suffix for name in SUITES for suffix in (".xml", ".txt")), *KEPT]:
        (OUTPUT / left).unlink(missing_ok=True)
    Runner().run()
