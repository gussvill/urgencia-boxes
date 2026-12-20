"""Keep the published machine at the release that publish.py leaves in its store.

urgency-sync runs it as root on the machine: python3 infra/machine.py sync|reset FOLDER
sync     every five minutes: apply a new release, go back to the previous one or repair what does not answer,
         then answer the orders that wait in the store
reset    every day: start again from an empty database

The orders are fixed: verify restores a copy of the database in a separate container and compares its contents,
memory shows what each container uses and restart restarts Urgencia. The store gives only their names.
"""

import hashlib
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
LOADED = (*OWN, "POSTGRES")
IMAGES = (*LOADED, "DEPLOY")
# Loaded from the store under the name that infra/compose.cloud.yaml gives it: the machine cannot reach its origin.
POSTGRES = re.search(r"image: (urgency-postgres:\S+)", (ROOT / "infra/compose.cloud.yaml").read_text())[1]
# Fixed orders that the person leaves in the store. Nothing else can be asked.
ORDERS = ("verify", "memory", "restart")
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
        return {key: values[key] for key in ("HOST", *IMAGES)}

    def bucket(self, *arguments, data=None):
        """One request to the store, whose name urgency-sync reads from the labels of the machine. None if it fails."""
        store = dict(line.split("=", 1) for line in (self.folder / "labels").read_text().splitlines())["STORE"]
        arguments = [item.replace("s3://", f"s3://{store}/") for item in arguments]
        result = subprocess.run(["aws", "s3", *arguments, "--only-show-errors"], input=data, capture_output=True, text=True,
                                timeout=900, check=False)
        return result.stdout if result.returncode == 0 else None

    def fetch(self, release):
        """Each image comes from the store as a file, and is loaded only if its checksum is the one of the release.
        A file stays on the disk for the way back, with the identifier of what it loaded, so that it is loaded once."""
        files = self.folder / "files"
        files.mkdir(mode=0o700, exist_ok=True)
        for name in LOADED:
            path, tag = files / (release[name].removeprefix("sha256:") + ".tar.gz"), f"urgency-{name.lower()}:local"
            loaded = Path(str(path) + ".id")
            if loaded.is_file() and docker("image", "inspect", "--format", "{{.Id}}", tag, check=False) == loaded.read_text():
                continue
            if checksum(path) != release[name]:
                if self.bucket("cp", f"s3://files/{path.name}", str(path) + ".new") is None:
                    raise SystemExit(f"The store did not give the image of {name.lower()}")
                Path(str(path) + ".new").replace(path)
            if checksum(path) != release[name]:
                path.unlink()
                raise SystemExit(f"The image of {name.lower()} differs from its release")
            docker("load", "--quiet", "--input", str(path))
            loaded.write_text(docker("image", "inspect", "--format", "{{.Id}}", tag))

    def share(self, name, text):
        """Leave an answer in the store, where publish.py reads it."""
        if self.bucket("cp", "-", f"s3://state/{name}", data=text) is None:
            print(f"The store did not take the answer {name}", file=sys.stderr)
            return False
        return True

    def report(self):
        """The release that answers, as publish.py check release reads it. Again in the next round if the store failed."""
        text, shared = (self.folder / "healthy").read_text(), self.folder / "shared"
        if not (shared.is_file() and shared.read_text() == text) and self.share("healthy", text):
            shared.write_text(text)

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
        self.fetch(release)
        # Without CPU credits, as right after the first start, one term may not be enough.
        for _ in range(3):
            if self.runtime("up", release) and healthy():
                self.store("healthy", release)
                self.report()
                return
        raise SystemExit("The release is not healthy. It will be tried again in the next round")

    def sync(self):
        try:
            self.apply()
        finally:
            self.answer()

    def answer(self):
        """Run the orders that wait in the store, each one once, and leave the result next to them."""
        for name in ORDERS:
            order = self.bucket("cp", f"s3://orders/{name}", "-")
            # Taken once, and the order only carries the mark of whoever waits for the answer.
            if order is None or self.bucket("rm", f"s3://orders/{name}") is None or not re.fullmatch("[0-9a-f]{16}", order.strip()):
                continue
            try:
                text, result = getattr(self, name)(), "ok"
            except SystemExit as error:
                text, result = str(error), "failed"
            self.share(name, f"ORDER={order.strip()}\n{text}\nRESULT={result}\n")

    def memory(self):
        listed = docker("ps", "--quiet", "--filter", "label=com.docker.compose.project=" + PROJECT).split()
        return docker("stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}}", *listed) if listed else "No container is running"

    def restart(self):
        docker("restart", PROJECT + "-app-1")
        return "Urgencia restarted"

    def apply(self):
        wanted, last = self.load("wanted"), self.load("current")
        if wanted == last and healthy():
            # A slow start may answer after the wait of its own round.
            if self.load("healthy") != wanted:
                self.store("healthy", wanted)
            self.report()
            return
        # Every file is checked and loaded before anything stops: a store that fails leaves the demo as it was.
        self.fetch(wanted)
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
        return f"Restored copy correct: {len(expected)} tables with the same contents"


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


def checksum(path):
    if not path.is_file():
        return None
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return "sha256:" + digest.hexdigest()


def duplicate(source, target):
    """Replace the contents of a volume with those of another one. The database must be stopped."""
    docker("run", "--rm", "--network=none", "--user=0:0", "--volume", source + ":/from:ro", "--volume", target + ":/to",
           "--entrypoint=sh", POSTGRES, "-ec", "find /to -mindepth 1 -delete; cp -a /from/. /to/")


def contents(container):
    return docker("exec", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "urgency", "-c", CONTENTS).splitlines()


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in ("sync", "reset"):
        raise SystemExit("Usage: python3 infra/machine.py sync|reset FOLDER")
    try:
        getattr(Machine(Path(sys.argv[2])), sys.argv[1])()
    except (KeyError, OSError, subprocess.TimeoutExpired, ValueError) as error:
        raise SystemExit(f"Interrupted by {type(error).__name__}. It will be tried again in the next round") from None
