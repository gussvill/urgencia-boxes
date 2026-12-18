"""Gate of the mutation suite.

Reads the PIT report of each service (build/reports/pitest/mutations.xml) and accepts it only when every mutant is
detected or listed in reviewed.tsv with the reason it cannot be detected. A reviewed entry that no longer matches
the count it states is stale and fails too, so a review never outlives the code it was written for. Each rule of
SCN-038 (R3, R4, R5 and R7) must have mutants of its own in the report.

The controlled changes of controls.json are the semantic changes PIT does not make exactly (an inverted order, a
rise on equality, a fourth send, an alert with four C3). Gradle runs the tests of each rule against a copy of the
service with the change applied; the gate requires that at least one of them failed on an assertion, or on a check
that a double of the test makes of the invariant (a store double that refuses a fourth attempt, for instance).

The outcome is written as a JUnit report at build/suite-reports/mutationTest.xml, with the negative proofs of the
gate itself.
"""

import json

import csv
import sys
import time
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("app", "assignments", "beds")
REVIEWED = Path(__file__).resolve().parent / "reviewed.tsv"
CONTROLS = Path(__file__).resolve().parent / "controls.json"
REPORT = ROOT / "build" / "suite-reports" / "mutationTest.xml"

# PIT counts these as detected: the test run failed, ran out of time or of memory with the mutant in place.
DETECTED = {"KILLED", "TIMED_OUT", "MEMORY_ERROR", "RUN_ERROR"}
UNDETECTED = {"SURVIVED", "NO_COVERAGE"}
KNOWN = DETECTED | UNDETECTED | {"NON_VIABLE"}

# SCN-038: the classes that decide each rule. Their mutants must be in the report of the service.
RULES = {
    "R3 order of the queue": ("app", ("dev.urgencia.app.QueueView",)),
    "R4 rise of a visit": ("app", ("dev.urgencia.app.QueueRules",)),
    "R5 budget of sends": ("assignments", ("dev.urgencia.assignments.Assignments",)),
    "R7 saturation of C3": ("app", ("dev.urgencia.app.QueueEngine",)),
}

# A failure of one of these types, or caused by one, is a test that saw the change: an assertion, or the check() of an
# invariant in a double of the test. Anything else, a linkage error for instance, may be a broken copy.
DETECTIONS = ("org.opentest4j.AssertionFailedError", "java.lang.AssertionError", "org.opentest4j.MultipleFailuresError",
              "java.lang.IllegalStateException")


def detects(failure: ET.Element) -> bool:
    if failure.get("type", "") in DETECTIONS:
        return True
    trace = failure.text or ""
    return any(f"Caused by: {kind}" in trace for kind in DETECTIONS)


def short(name: str) -> str:
    return name.rsplit(".", 1)[-1]


def mutants(body: bytes) -> list[dict[str, str]]:
    root = safe_xml(body)
    if root.tag != "mutations":
        raise ValueError("not a PIT mutations report")
    found = []
    for item in root.findall("mutation"):
        status = item.get("status", "")
        if status not in KNOWN:
            raise ValueError("unknown status " + status)
        found.append(dict(
            status=status,
            klass=item.findtext("mutatedClass", ""),
            method=item.findtext("mutatedMethod", ""),
            mutator=short(item.findtext("mutator", "")),
            description=item.findtext("description", ""),
            line=item.findtext("lineNumber", ""),
        ))
    return found


def safe_xml(body: bytes) -> ET.Element:
    upper = body.upper()
    if b"<!DOCTYPE" in upper or b"<!ENTITY" in upper:
        raise ValueError("the report declares a document type")
    return ET.fromstring(body)


def owned(klass: str, owners: tuple[str, ...]) -> bool:
    return any(klass == owner or klass.startswith(owner + "$") for owner in owners)


def rule_tally(rule: str, found: list[dict[str, str]], owners: tuple[str, ...]) -> tuple[list[str], str]:
    """The mutants of the classes of one rule: there must be some. Undetected ones are judged with the service."""
    mine = [m for m in found if owned(m["klass"], owners)]
    if not mine:
        return [f"{rule}: the report holds no mutant of {', '.join(short(o) for o in owners)}"], ""
    detected = sum(1 for m in mine if m["status"] in DETECTED)
    return [], f"{len(mine)} mutants, {detected} detected"


def control_results(bodies: list[bytes]) -> tuple[int, int]:
    """Tests run, and tests that failed on an assertion or a checked invariant, in the reports of one controlled change."""
    tests = asserted = 0
    for body in bodies:
        root = safe_xml(body)
        if root.tag != "testsuite":
            raise ValueError("not a JUnit test suite")
        for case in root.findall("testcase"):
            if case.find("skipped") is not None:
                continue
            tests += 1
            failures = case.findall("failure") + case.findall("error")
            if any(detects(f) for f in failures):
                asserted += 1
    return tests, asserted


def judge_control(name: str, tests: int, asserted: int) -> list[str]:
    if tests == 0:
        return [f"{name}: no test ran against the change"]
    if asserted == 0:
        return [f"{name}: the change survived the {tests} tests of its rule"]
    return []


def reviewed(rows: list[dict[str, str]]) -> dict[tuple[str, str, str, str, str], tuple[int, str]]:
    entries = {}
    for row in rows:
        key = (row["module"], row["class"], row["method"], row["mutator"], row["description"])
        if key in entries:
            raise ValueError("reviewed twice: " + " ".join(key))
        if not row["reason"].strip():
            raise ValueError("reviewed without a reason: " + " ".join(key))
        entries[key] = (int(row["count"]), row["reason"])
    return entries


def judge(module: str, found: list[dict[str, str]], entries) -> list[str]:
    """The problems of one service: undetected mutants without a review, and reviews that no longer apply."""
    if not found:
        return [f"{module}: the report holds no mutant"]
    problems = []
    open_ = Counter(
        (module, m["klass"], m["method"], m["mutator"], m["description"]) for m in found if m["status"] in UNDETECTED
    )
    lines = {}
    for m in found:
        if m["status"] in UNDETECTED:
            lines.setdefault((module, m["klass"], m["method"], m["mutator"], m["description"]), []).append(m["line"])
    for key, count in sorted(open_.items()):
        expected = entries.get(key, (0, ""))[0]
        if expected != count:
            where = ",".join(sorted(set(lines[key])))
            problems.append(f"{key[1]}.{key[2]} line {where}: {key[3]} '{key[4]}' undetected {count}, reviewed {expected}")
    for key, (count, _) in sorted(entries.items()):
        if key[0] == module and key not in open_:
            problems.append(f"stale review: {key[1]}.{key[2]} {key[3]} '{key[4]}' expected {count}, found 0")
    return problems


SCENARIO = ("SCN-038: each of R3, R4, R5 and R7 has mutants in its report, the tests of each rule detect its controlled "
            "change and no mutant survives without a review")


def scenario_problems(services: dict[str, list[str]], rules: dict[str, list[str]],
                      controls: dict[str, tuple[str, list[str]]]) -> list[str]:
    """SCN-038 as one proof, from what the gate found: the problems of each service, of each rule and of each controlled
    change (named by its rule code, R3 for instance). Every service is judged and every rule has a report of its own
    and at least one controlled change."""
    problems = []
    for module in SERVICES:
        problems += services.get(module, [f"{module}: not judged"])
    for rule in RULES:
        problems += rules.get(rule, [f"{rule}: no report"])
        code = rule.split()[0]
        changes = [found for owner, found in controls.values() if owner == code]
        if not changes:
            problems.append(f"{rule}: no controlled change")
        for found in changes:
            problems += found
    return problems


def sample(status: str, method: str = "decide", klass: str = "dev.urgencia.app.Rule") -> bytes:
    return (
        f'<?xml version="1.0"?><mutations><mutation detected="false" status="{status}">'
        f"<mutatedClass>{klass}</mutatedClass><mutatedMethod>{method}</mutatedMethod>"
        "<lineNumber>7</lineNumber><mutator>org.pitest.mutationtest.engine.gregor.mutators.NegateConditionalsMutator"
        "</mutator><description>negated conditional</description></mutation></mutations>"
    ).encode()


def negative_proofs() -> list[tuple[str, list[str]]]:
    """Each proof returns the problems it expected and did not see; an empty list is a pass."""
    entry = reviewed([dict(module="app", **{"class": "dev.urgencia.app.Rule"}, method="decide",
                           mutator="NegateConditionalsMutator", description="negated conditional",
                           count="1", reason="equivalent in the proof")])
    proofs = []

    def expect(name, problems, fragment):
        missing = [] if any(fragment in p for p in problems) else [f"expected a problem with '{fragment}', got {problems}"]
        proofs.append((name, missing))

    expect("rejects a surviving mutant without a review", judge("app", mutants(sample("SURVIVED")), {}), "reviewed 0")
    expect("rejects an uncovered mutant without a review", judge("app", mutants(sample("NO_COVERAGE")), {}), "reviewed 0")
    expect("rejects a review once its mutant is killed", judge("app", mutants(sample("KILLED")), entry), "stale review")
    expect("rejects a review of another method", judge("app", mutants(sample("SURVIVED", "other")), entry), "reviewed 0")
    expect("rejects a report without mutants", judge("app", [], {}), "no mutant")
    accepted = judge("app", mutants(sample("SURVIVED")), entry)
    proofs.append(("accepts a surviving mutant with its review", [f"unexpected: {p}" for p in accepted]))
    try:
        mutants(b'<?xml version="1.0"?><!DOCTYPE m [<!ENTITY e "x">]><mutations/>')
        proofs.append(("rejects a report with a document type", ["accepted"]))
    except ValueError:
        proofs.append(("rejects a report with a document type", []))
    try:
        reviewed([dict(module="app", **{"class": "C"}, method="m", mutator="X", description="d", count="1", reason=" ")])
        proofs.append(("rejects a review without a reason", ["accepted"]))
    except ValueError:
        proofs.append(("rejects a review without a reason", []))

    owners = ("dev.urgencia.app.Other",)
    expect("rejects a rule without mutants of its classes", rule_tally("R0", mutants(sample("KILLED")), owners)[0], "no mutant")
    proofs.append(("counts the nested classes of a rule",
                   rule_tally("R0", mutants(sample("KILLED", klass="dev.urgencia.app.Rule$Inner")), ("dev.urgencia.app.Rule",))[0]))

    def suite(*cases: str) -> bytes:
        return ('<?xml version="1.0"?><testsuite name="S" tests="1">' + "".join(cases) + "</testsuite>").encode()

    passed = '<testcase name="a"/>'
    asserted = '<testcase name="b"><failure type="org.opentest4j.AssertionFailedError" message="m">x</failure></testcase>'
    crashed = '<testcase name="c"><failure type="java.lang.NoSuchMethodError" message="m">x</failure></testcase>'
    skipped = '<testcase name="d"><skipped/></testcase>'
    checked = ('<testcase name="e"><failure type="java.util.concurrent.ExecutionException" message="m">x\n'
               'Caused by: java.lang.IllegalStateException: repeated attempt</failure></testcase>')
    linked = ('<testcase name="f"><failure type="java.lang.ExceptionInInitializerError" message="m">x\n'
              'Caused by: java.lang.NoClassDefFoundError: C</failure></testcase>')
    expect("rejects a controlled change that every test passed", judge_control("C", *control_results([suite(passed)])), "survived")
    expect("rejects a controlled change without tests", judge_control("C", *control_results([])), "no test ran")
    expect("rejects a controlled change whose tests were all skipped",
           judge_control("C", *control_results([suite(skipped)])), "no test ran")
    expect("rejects a controlled change that only broke the copy",
           judge_control("C", *control_results([suite(passed, crashed)])), "survived")
    expect("rejects a controlled change whose only failure is a linkage error",
           judge_control("C", *control_results([suite(passed, linked)])), "survived")
    proofs.append(("accepts a controlled change that a test failed on an assertion",
                   judge_control("C", *control_results([suite(passed, asserted)]))))
    proofs.append(("accepts a controlled change that a double refused through a checked invariant",
                   judge_control("C", *control_results([suite(passed, checked)]))))

    # The rules, controlled changes and services of the scenario as one proof: a sound gate, then one fault each.
    services = {module: [] for module in SERVICES}
    rules = {rule: [] for rule in RULES}
    controls = {rule.split()[0] + " change": (rule.split()[0], []) for rule in RULES}
    proofs.append(("accepts the scenario when every rule, controlled change and service holds",
                   scenario_problems(services, rules, controls)))
    expect("rejects the scenario when a rule has no mutants",
           scenario_problems(services, dict(rules, **{"R4 rise of a visit": ["R4: no mutant"]}), controls), "no mutant")
    expect("rejects the scenario when a controlled change survived",
           scenario_problems(services, rules, dict(controls, **{"R5 change": ("R5", ["fourthSend: survived"])})), "survived")
    expect("rejects the scenario when a rule has no controlled change",
           scenario_problems(services, rules, {k: v for k, v in controls.items() if v[0] != "R7"}), "no controlled change")
    expect("rejects the scenario when a mutant survives without a review",
           scenario_problems(dict(services, assignments=["undetected 1, reviewed 0"]), rules, controls), "reviewed 0")
    expect("rejects the scenario when a service was not judged",
           scenario_problems({"app": [], "beds": []}, rules, controls), "not judged")
    return proofs


def main() -> int:
    with REVIEWED.open(newline="", encoding="utf-8") as stream:
        entries = reviewed(list(csv.DictReader(stream, delimiter="\t", quoting=csv.QUOTE_NONE)))
    unknown = {key[0] for key in entries} - set(SERVICES)
    cases = []
    judged, tallied, detected = {}, {}, {}
    for module in SERVICES:
        started = time.monotonic()
        path = ROOT / module / "build" / "reports" / "pitest" / "mutations.xml"
        try:
            found = mutants(path.read_bytes())
            problems = judge(module, found, entries)
            tally = Counter(m["status"] for m in found)
            summary = f"{len(found)} mutants: " + ", ".join(f"{s.lower()} {n}" for s, n in sorted(tally.items()))
        except (OSError, ValueError, ET.ParseError) as error:
            problems, summary = [f"{module}: {type(error).__name__}"], ""
        print(f"mutationTest: {module}: {summary}")
        judged[module] = problems
        cases.append(("mutationTest.services", f"{module}: every mutant is detected or reviewed", problems,
                      time.monotonic() - started))
    if unknown:
        judged["reviews"] = [f"unknown {sorted(unknown)}"]
        cases.append(("mutationTest.services", "reviews name only known services", [f"unknown {sorted(unknown)}"], 0.0))
    for rule, (module, owners) in RULES.items():
        path = ROOT / module / "build" / "reports" / "pitest" / "mutations.xml"
        try:
            problems, summary = rule_tally(rule, mutants(path.read_bytes()), owners)
        except (OSError, ValueError, ET.ParseError) as error:
            problems, summary = [f"{rule}: {type(error).__name__}"], ""
        print(f"mutationTest: {rule}: {summary}")
        tallied[rule] = problems
        cases.append(("mutationTest.rules", f"{rule}: the report holds mutants of the rule", problems, 0.0))
    for control in json.loads(CONTROLS.read_text(encoding="utf-8"))["controls"]:
        name = f"{control['rule']} {control['name']}: {control['change']}"
        results = ROOT / control["module"] / "build" / "qa" / "controlled" / control["name"] / "results"
        try:
            tests, asserted = control_results([p.read_bytes() for p in sorted(results.glob("TEST-*.xml"))])
            problems = judge_control(control["name"], tests, asserted)
            print(f"mutationTest: {control['name']}: {asserted} of {tests} tests detected the change")
        except (OSError, ValueError, ET.ParseError) as error:
            problems = [f"{control['name']}: {type(error).__name__}"]
        detected[control["name"]] = (control["rule"], problems)
        cases.append(("mutationTest.controls", name, problems, 0.0))
    # SCN-038 as one case: the outcome of every rule, controlled change and service above, together.
    problems = scenario_problems(judged, tallied, detected) + judged.get("reviews", [])
    print(f"mutationTest: {SCENARIO}: {'failed' if problems else 'passed'}")
    cases.append(("mutationTest.scenarios", SCENARIO, problems, 0.0))
    for name, problems in negative_proofs():
        cases.append(("mutationTest.gate", name, problems, 0.0))

    suite = ET.Element("testsuite", name="mutationTest", tests=str(len(cases)),
                       failures=str(sum(1 for c in cases if c[2])), errors="0", skipped="0")
    for owner, name, problems, seconds in cases:
        case = ET.SubElement(suite, "testcase", classname=owner, name=name, time=f"{seconds:.3f}")
        if problems:
            ET.SubElement(case, "failure", message=f"{len(problems)} problem(s)").text = "\n".join(problems)
            for problem in problems:
                print(f"mutationTest: {name}: {problem}", file=sys.stderr)
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(REPORT, encoding="utf-8", xml_declaration=True)
    failed = [c for c in cases if c[2]]
    print(f"mutationTest: {len(cases) - len(failed)} of {len(cases)} cases passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
