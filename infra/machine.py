"""Keep the published machine at the release that its stack asks for.

urgency-sync runs it as root on the machine: python3 infra/machine.py sync|reset|verify FOLDER
sync     every five minutes: apply a new release, go back to the previous one or repair what does not answer
reset    every day: start again from an empty database
verify   on request: restore a copy of the database in a separate container and compare its contents
"""

import http.client
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "urgency-demo")
DATA, COPY, TRIAL = (f"{PROJECT}_{name}" for name in ("pgdata", "previous", "trial"))
OWN = ("WEB", "APP", "ASSIGNMENTS", "BEDS")
IMAGES = (*OWN, "DEPLOY")
POSTGRES = re.search(r"image: (postgres:\S+)", (ROOT / "compose.yaml").read_text())[1]
CONTENTS = ("SELECT schemaname || '.' || tablename || ' ' || md5(query_to_xml(format('SELECT * FROM %I.%I AS t ORDER BY t::text', "
            "schemaname, tablename), true, true, '')::text) FROM pg_tables "
            "WHERE schemaname IN ('urgency', 'assignments', 'beds') ORDER BY 1")


def docker(*arguments, check=True):
    result = subprocess.run(["docker", *arguments], capture_output=True, text=True, timeout=600, check=False)
    if check and result.returncode:
        raise SystemExit(f"docker {arguments[0]} failed: {result.stderr[-500:]}")
    return result.stdout if result.returncode == 0 else None


class Machine:
    def __init__(self, folder):
        self.folder = folder

    def load(self, name):
        """Read what matters to the containers. The retirement and the tools are up to urgency-sync."""
        path = self.folder / name
        if not path.is_file():
            return None
        values = dict(line.split("=", 1) for line in path.read_text().splitlines())
        return {key: values[key] for key in ("HOST", "REGISTRY", *IMAGES)}

    def store(self, name, release):
        temporary = self.folder / (name + ".new")
        temporary.write_text("".join(f"{key}={value}\n" for key, value in release.items()))
        temporary.replace(self.folder / name)

    def runtime(self, action, release):
        environment = {**os.environ, "COMPOSE_PROJECT_NAME": PROJECT, "URGENCY_PUBLISHED": "true",
                       "URGENCY_PUBLIC_HOST": release["HOST"], "URGENCY_SECRETS_DIR": str(self.folder / "keys")}
        return subprocess.run([sys.executable, "-I", "-B", "scripts/runtime.py", action], cwd=ROOT, env=environment,
                              timeout=900, check=False).returncode == 0

    def stop(self, release):
        if not self.runtime("down", release):
            raise SystemExit("The containers could not be stopped")

    def start(self, release):
        for name in OWN:
            image = f"{release['REGISTRY']}/urgency-{name.lower()}@{release[name]}"
            docker("pull", "--quiet", image)
            docker("tag", image, f"urgency-{name.lower()}:local")
        # Without CPU credits, as right after the first start, one term may not be enough.
        for _ in range(3):
            if self.runtime("up", release) and healthy():
                self.store("healthy", release)
                return
        raise SystemExit("The release is not healthy. It will be tried again in the next round")

    def sync(self):
        wanted, last = self.load("wanted"), self.load("current")
        if wanted == last and healthy():
            return
        if last:
            self.stop(last)
        if last and images(wanted) != images(last):
            previous = self.load("previous")
            if self.load("healthy") == last and images(wanted) != images(previous):
                duplicate(DATA, COPY)
                self.store("previous", last)
            elif previous:
                # Back to the previous release, or away from one that never worked: its data comes back too.
                duplicate(COPY, DATA)
            else:
                docker("volume", "rm", "--force", DATA)
        self.store("current", wanted)
        self.start(wanted)

    def reset(self):
        release = self.load("current")
        if release:
            self.stop(release)
            docker("volume", "rm", "--force", DATA)
            self.start(release)

    def verify(self):
        release, trial = self.load("current"), PROJECT + "-trial"
        if not release or not healthy():
            raise SystemExit("There is no healthy release to copy")
        service = docker("ps", "--quiet", "--filter", "label=com.docker.compose.project=" + PROJECT,
                         "--filter", "label=com.docker.compose.service=db").strip()
        expected = contents(service)
        self.stop(release)
        try:
            duplicate(DATA, TRIAL)
        finally:
            self.start(release)
        try:
            docker("run", "--detach", "--name", trial, "--network=none", "--volume", TRIAL + ":/var/lib/postgresql", POSTGRES)
            deadline = time.monotonic() + 60
            while docker("exec", trial, "pg_isready", "--quiet", "--username=postgres", check=False) is None:
                if time.monotonic() > deadline:
                    raise SystemExit("The restored copy does not start")
                time.sleep(1)
            restored = contents(trial)
        finally:
            docker("rm", "--force", "--volumes", trial, check=False)
            docker("volume", "rm", "--force", TRIAL, check=False)
        if not expected or restored != expected:
            raise SystemExit("The restored copy differs from the database")
        print(f"Restored copy correct: {len(expected)} tables with the same contents")


def images(release):
    return release and [release[name] for name in IMAGES]


def healthy():
    try:
        for path in ("/healthz", "/api/v1/health"):
            with urllib.request.urlopen("http://127.0.0.1:8080" + path, timeout=10):
                pass
    except (OSError, http.client.HTTPException):
        return False
    return True


def duplicate(source, target):
    """Replace the contents of a volume with those of another one. The database must be stopped."""
    docker("run", "--rm", "--network=none", "--user=0:0", "--volume", source + ":/from:ro", "--volume", target + ":/to",
           "--entrypoint=sh", POSTGRES, "-ec", "find /to -mindepth 1 -delete; cp -a /from/. /to/")


def contents(container):
    return docker("exec", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "urgency", "-c", CONTENTS).splitlines()


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in ("sync", "reset", "verify"):
        raise SystemExit("Usage: python3 infra/machine.py sync|reset|verify FOLDER")
    try:
        getattr(Machine(Path(sys.argv[2])), sys.argv[1])()
    except (KeyError, OSError, subprocess.TimeoutExpired, ValueError) as error:
        raise SystemExit(f"Interrupted by {type(error).__name__}. It will be tried again in the next round") from None
