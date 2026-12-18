"""JUnit XML reports of the suites that run in the background of the build: written from the cases of a Python runner,
or merged from the reports that Node wrote for one suite.

  python3 -B qa/isolated/report.py merge <target> <report>...

merges every testsuite of the reports into one testsuites document and fails when a report is missing, holds no case
or holds a failed one, so a merged report never hides a run that did not happen.
"""

import sys
import time
import xml.etree.ElementTree as ET


class Cases:
    """The cases of one suite, each with its time and, when it failed, the reason."""

    def __init__(self, suite, owner):
        self.suite = suite
        self.owner = owner
        self.items = []

    def check(self, name, proof):
        """Runs a proof and records it as a case: an AssertionError or any other exception fails only this case."""
        started = time.monotonic()
        try:
            proof()
            failure = None
        except Exception as error:  # noqa: BLE001 - every failure of a proof is the verdict of its case
            failure = f"{type(error).__name__}: {error}"
        self.items.append((name, time.monotonic() - started, failure))
        return failure is None

    def record(self, name, seconds, failure=None):
        self.items.append((name, seconds, failure))

    @property
    def failed(self):
        return [name for name, _, failure in self.items if failure]

    def write(self, path):
        root = ET.Element("testsuite", name=self.suite, tests=str(len(self.items)), failures=str(len(self.failed)),
                          errors="0", skipped="0", time=f"{sum(seconds for _, seconds, _ in self.items):.3f}")
        for name, seconds, failure in self.items:
            case = ET.SubElement(root, "testcase", classname=self.owner, name=name, time=f"{seconds:.3f}")
            if failure:
                ET.SubElement(case, "failure", message=failure[:300]).text = failure
        ET.indent(root)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b'<?xml version="1.0" encoding="UTF-8"?>\n' + ET.tostring(root, encoding="utf-8") + b"\n")

    def summary(self):
        lines = [f"{'PASSED' if not failure else 'FAILED'} {name} ({seconds:.1f} s)" + (f"\n    {failure}" if failure else "")
                 for name, seconds, failure in self.items]
        lines.append(f"{self.suite}: {len(self.items)} cases, {len(self.failed)} failed")
        return "\n".join(lines)


def merge(target, sources):
    root = ET.Element("testsuites")
    total = failed = 0
    for source in sources:
        document = ET.parse(source).getroot()
        groups = [document] if document.tag == "testsuite" else document.findall("testsuite")
        cases = [case for group in groups for case in group.findall("testcase")]
        if not cases:
            raise SystemExit(f"{source}: the report holds no case")
        total += len(cases)
        failed += sum(1 for case in cases if case.find("failure") is not None or case.find("error") is not None)
        root.extend(groups)
    with open(target, "wb") as stream:
        stream.write(b'<?xml version="1.0" encoding="UTF-8"?>\n' + ET.tostring(root, encoding="utf-8") + b"\n")
    print(f"e2eTest: {total} cases in {len(sources)} reports, {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    if len(sys.argv) < 4 or sys.argv[1] != "merge":
        raise SystemExit("Usage: report.py merge <target> <report>...")
    sys.exit(merge(sys.argv[2], sys.argv[3:]))
