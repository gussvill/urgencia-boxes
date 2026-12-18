"""The distributed faults of e2eTest, on a stack of their own (qa/e2e/distributed.test.mjs).

The build starts this runner in the background (startDistributedFaults) and e2eTest waits for it after the console
suite, then merges both JUnit reports. The stack is removed whatever happens, also when the build stops the runner.
Exits with the code of the Node suite, or 1 when the stack could not start, after writing a report that says so.
"""

import json
import os
from pathlib import Path
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
from report import Cases  # noqa: E402
from stack import ROOT, Stack, stop_on_terminate  # noqa: E402

OUTPUT = ROOT / "build" / "qa" / "isolated"
REPORT = OUTPUT / "distributed.xml"


def main():
    stop_on_terminate()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    if REPORT.exists():
        os.remove(REPORT)
    stack = Stack("faults")
    begun = time.monotonic()
    try:
        try:
            stack.up()
        except Exception as error:  # noqa: BLE001 - a stack that did not start is a failed case of the report
            cases = Cases("distributed", "qa.isolated.distributed")
            cases.record("the stack of the distributed faults started", time.monotonic() - begun,
                         f"{type(error).__name__}: {error}")
            cases.write(REPORT)
            print(cases.summary(), flush=True)
            return 1
        print(f"distributed faults: stack started in {stack.started_in:.1f} s", flush=True)
        env = {**os.environ, "URGENCY_ISOLATED_STACKS": json.dumps({"faults": stack.describe()})}
        command = ["node", "--test", "--test-concurrency=1", "--test-reporter=spec", "--test-reporter-destination=stdout",
                   "--test-reporter=junit", "--test-reporter-destination=" + str(REPORT), "qa/e2e/distributed.test.mjs"]
        code = subprocess.run(command, cwd=ROOT, env=env, timeout=1500, check=False).returncode
        print(f"distributed faults: node ended with exit code {code} after {time.monotonic() - begun:.1f} s", flush=True)
        return code
    finally:
        stack.down()


if __name__ == "__main__":
    sys.exit(main())
