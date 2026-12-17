"""Gate of the mutation suite.

Reads the PIT report of each service (build/reports/pitest/mutations.xml) and accepts it only when every mutant is
detected or listed in reviewed.tsv with the reason it cannot be detected. A reviewed entry that no longer matches
the count it states is stale and fails too, so a review never outlives the code it was written for. The outcome is
written as a JUnit report at build/suite-reports/mutationTest.xml, with the negative proofs of the gate itself.
"""

import csv
import sys
import time
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("app", "assignments", "beds")
REVIEWED = Path(__file__).resolve().parent / "reviewed.tsv"
REPORT = ROOT / "build" / "suite-reports" / "mutationTest.xml"

# PIT counts these as detected: the test run failed, ran out of time or of memory with the mutant in place.
DETECTED = {"KILLED", "TIMED_OUT", "MEMORY_ERROR", "RUN_ERROR"}
UNDETECTED = {"SURVIVED", "NO_COVERAGE"}
KNOWN = DETECTED | UNDETECTED | {"NON_VIABLE"}


def short(name: str) -> str:
    return name.rsplit(".", 1)[-1]


def mutants(body: bytes) -> list[dict[str, str]]:
    upper = body.upper()
    if b"<!DOCTYPE" in upper or b"<!ENTITY" in upper:
        raise ValueError("the report declares a document type")
    root = ET.fromstring(body)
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


def sample(status: str, method: str = "decide") -> bytes:
    return (
        f'<?xml version="1.0"?><mutations><mutation detected="false" status="{status}">'
        f"<mutatedClass>dev.urgencia.app.Rule</mutatedClass><mutatedMethod>{method}</mutatedMethod>"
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
    return proofs


def main() -> int:
    with REVIEWED.open(newline="", encoding="utf-8") as stream:
        entries = reviewed(list(csv.DictReader(stream, delimiter="\t", quoting=csv.QUOTE_NONE)))
    unknown = {key[0] for key in entries} - set(SERVICES)
    cases = []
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
        cases.append(("mutationTest.services", f"{module}: every mutant is detected or reviewed", problems,
                      time.monotonic() - started))
    if unknown:
        cases.append(("mutationTest.services", "reviews name only known services", [f"unknown {sorted(unknown)}"], 0.0))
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
