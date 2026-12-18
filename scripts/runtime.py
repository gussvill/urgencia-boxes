"""Local Compose entry point. Never pass a password through argv or Compose interpolation."""

import fcntl
import os
import re
import secrets
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path.cwd().resolve()
ROLES = {"app": "urgency", "assignments": "assignments", "beds": "beds"}
FILES = {"db-admin"} | {key for app in ROLES for key in ("db-" + app, app + "-token")}
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "urgency-demo")
COMPOSE = ["docker", "compose", "--project-name", PROJECT]
PREBUILT = os.environ.get("URGENCY_PREBUILT") == "true"
# The published machine runs images that were built and checked elsewhere.
PUBLISHED = os.environ.get("URGENCY_PUBLISHED") == "true"
KAFKA = os.environ.get("URGENCY_KAFKA_ENABLED", "false")
IMAGES_WAIT = 600


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def run(args, *, data=None, quiet=False, timeout=180):
    result = subprocess.run(args, text=True, input=data, capture_output=quiet, check=False, timeout=timeout)
    require(result.returncode == 0, f"Failed at {args[0]} {args[1]}. Check the local services and credentials.")
    return result.stdout


def load_keys(directory, existing):
    missing = FILES - {file.name for file in directory.iterdir()}
    require(not missing or not existing,
            "Existing database volume has missing credentials. Restore the original files before retrying.")
    require(not missing or missing == FILES, "Incomplete credentials. Restore the complete key set.")
    keys = {}
    for name in sorted(FILES):
        path = directory / name
        if name in missing:
            # Files are mounted individually into different UIDs. Only the owner can traverse the host directory.
            with path.open("x", encoding="ascii") as stream:
                stream.write(secrets.token_hex(32))
                os.fchmod(stream.fileno(), 0o444)
        meta = path.lstat()
        require(stat.S_ISREG(meta.st_mode) and meta.st_nlink == 1 and meta.st_uid == os.getuid()
                and stat.S_IMODE(meta.st_mode) == 0o444 and meta.st_size == 64, "Invalid credential file.")
        value = path.read_text("ascii")
        require(re.fullmatch("[0-9a-f]{64}", value) and value not in keys.values(), "Invalid credential.")
        keys[name] = value
    return keys


def provision(keys):
    # The local server uses SCRAM. Create roles only on first use and never reset existing logins.
    sql = [
        "BEGIN;",
        "SET LOCAL log_statement = 'none';",
        "SET LOCAL log_min_error_statement = 'panic';",
        "REVOKE ALL ON DATABASE urgency FROM PUBLIC;",
        "REVOKE ALL ON SCHEMA public FROM PUBLIC;",
    ]
    for service, schema in ROLES.items():
        role = schema + "_app"
        key = keys["db-" + service]
        sql.extend([
            f"SELECT format('CREATE ROLE {role} LOGIN NOINHERIT PASSWORD %L', '{key}')",
            f"WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '{role}')",
            r"\gexec",
            f"GRANT CONNECT ON DATABASE urgency TO {role};",
            f"CREATE SCHEMA IF NOT EXISTS {schema} AUTHORIZATION {role};",
            f"REVOKE ALL ON SCHEMA {schema} FROM PUBLIC;",
            f"ALTER ROLE {role} IN DATABASE urgency SET search_path TO {schema};",
        ])
    sql.append("COMMIT;")
    run([*COMPOSE, "exec", "-T", "db", "sh", "-ec",
         ('export PGPASSWORD; IFS= read -r PGPASSWORD < /run/secrets/db_admin || test -n "$PGPASSWORD"; '
         'exec psql -Xq -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d urgency')],
        data="\n".join(sql) + "\n", quiet=True, timeout=35)


def build_images():
    # Every start rebuilds the images and moves the local tags, which all Compose projects share. Projects that start
    # at the same time, as the suites of the build do, take turns: a build in the middle of another one would remove
    # the :next tags that the other one is about to move. The lock is a file of the user, and a start waits for it for
    # IMAGES_WAIT seconds at most.
    lock = Path(tempfile.gettempdir()) / f"urgency-images-{os.getuid()}.lock"
    fd = os.open(lock, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        require(os.fstat(fd).st_uid == os.getuid(), f"{lock} belongs to another user.")
        deadline = time.monotonic() + IMAGES_WAIT
        while True:
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                break
            except BlockingIOError:
                require(time.monotonic() < deadline,
                        f"Another start kept building the images for {IMAGES_WAIT} s. Try again when it ends.")
                time.sleep(1)
        run(["bash", "scripts/build-images.sh"], timeout=480)
    finally:
        os.close(fd)


def start(directory):
    volumes = run(["docker", "volume", "ls", "--format", "{{.Name}}"], quiet=True).splitlines()
    keys = load_keys(directory, PROJECT + "_pgdata" in volumes)
    if not PREBUILT and not PUBLISHED:
        run(["./gradlew", ":app:bootJar", ":assignments:bootJar", ":beds:bootJar", "webCheck"], timeout=900)
    if not PUBLISHED:
        build_images()
    wait = ["up", "-d", "--wait", "--wait-timeout", "120"]
    run([*COMPOSE, *wait, "db"])
    provision(keys)
    profile = ["--profile", "kafka"] if KAFKA == "true" else []
    run([*COMPOSE, *profile, *wait])
    print("Ready at http://127.0.0.1:8080")


def main():
    require(sys.argv[1:] in (["up"], ["down"]), "Usage: ./dev up | down")
    require(re.fullmatch("[a-z0-9][a-z0-9_-]*", PROJECT), "Invalid Compose project.")
    require(KAFKA in ("true", "false"), "Expected true or false for URGENCY_KAFKA_ENABLED.")
    os.umask(0o077)
    files = ["compose.yaml", *(["infra/compose.cloud.yaml"] if PUBLISHED else [])]
    os.environ.update(COMPOSE_DISABLE_ENV_FILE="1", COMPOSE_FILE=os.pathsep.join(str(ROOT / name) for name in files))
    directory = Path(os.environ.get("URGENCY_SECRETS_DIR", Path.home() / ".config/urgency-demo"))
    require(directory.is_absolute() and not directory.is_symlink()
            and not directory.resolve().is_relative_to(ROOT), "Use a private absolute directory outside the checkout.")
    directory = directory.resolve()
    os.environ["URGENCY_SECRETS_DIR"] = str(directory)
    if sys.argv[1] == "down":
        run([*COMPOSE, "--profile", "*", "down"])
        return
    directory.mkdir(parents=True, mode=0o700, exist_ok=True)
    meta = directory.stat()
    require(meta.st_uid == os.getuid() and stat.S_IMODE(meta.st_mode) == 0o700,
            "Credential directory must be private (0700).")
    fd = os.open(directory, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        start(directory)
    finally:
        os.close(fd)


if __name__ == "__main__":
    try:
        main()
    except (OSError, UnicodeError, subprocess.TimeoutExpired) as error:
        raise SystemExit(f"Startup interrupted ({type(error).__name__}). Volumes preserved.") from None
