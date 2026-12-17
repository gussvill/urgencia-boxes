"""SCN-030: actual offline Compose lifecycle in disposable project namespaces."""

import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import unittest


OWNERS = {"urgency": "urgency_app", "assignments": "assignments_app", "beds": "beds_app"}
NETWORKS = {
    "web": {"edge", "api"},
    "db": {"app_data", "assignments_data", "beds_data"},
    "app": {"api", "app_data", "dispatch", "events"},
    "assignments": {"dispatch", "assignments_data", "simulation"},
    "beds": {"simulation", "beds_data"},
    "beds-official": {"official_qa"},
    "kafka": {"events"},
}
DB_KEY = "spring.datasource.password"
MOUNTS = {
    "app": {DB_KEY, "service.app-token", "service.assignments-token"},
    "assignments": {DB_KEY, "service.app-token", "service.assignments-token", "service.beds-token"},
    "beds": {DB_KEY, "service.beds-token"},
}
DB_FILES = {"app": "db-app", "assignments": "db-assignments", "beds": "db-beds"}
FILES = {"db-admin", "db-app", "db-assignments", "db-beds",
         "app-token", "assignments-token", "beds-token"}
BASE = {"web", "db", "app", "assignments", "beds"}
IMAGES = ("web", "app", "assignments", "beds")
RUN = "ops-startup"
OTHER_RUN = "ops-startup-b"
BEDS_DEFAULTS = {"BEDS_SEED=20261216", "BEDS_FAST_MODE=false", "BEDS_CAPACITY=10"}


class StartupTest(unittest.TestCase):
    def test_unprivileged_runner(self):
        self.assertNotEqual(os.geteuid(), 0, "Run startup verification as a regular user")

    def assert_base_images_pinned(self, service):
        pinned = re.compile(r"[^\s@$]+:[^\s@:/$]*\d[^\s@:/$]*@sha256:[0-9a-f]{64}")
        dockerfile = Path(service) / "Dockerfile"
        self.assertTrue(dockerfile.is_file(), f"Missing {dockerfile}")
        stages, bases = set(), 0
        for line in dockerfile.read_text().splitlines():
            words = line.split()
            if not words or words[0].upper() != "FROM":
                continue
            words = [word for word in words[1:] if not word.startswith("--")]
            self.assertTrue(words, f"FROM without an image in {dockerfile}")
            if words[0].lower() not in stages:
                self.assertTrue(pinned.fullmatch(words[0]),
                                f"Base image without version tag and digest in {dockerfile}")
                bases += 1
            if len(words) == 3 and words[1].upper() == "AS":
                stages.add(words[2].lower())
        self.assertGreater(bases, 0, f"No external base image in {dockerfile}")

    def test_scn_030_web_base_images_are_pinned(self):
        self.assert_base_images_pinned("web")

    def test_scn_030_app_base_images_are_pinned(self):
        self.assert_base_images_pinned("app")

    def test_scn_030_assignments_base_images_are_pinned(self):
        self.assert_base_images_pinned("assignments")

    def test_scn_030_beds_base_images_are_pinned(self):
        self.assert_base_images_pinned("beds")

    def test_failed_image_build_keeps_previous_tags(self):
        # The last build fails after the others succeed: no local tag may have moved by then.
        with tempfile.TemporaryDirectory(prefix="ops-") as private:
            root = Path(private)
            files = {"scripts/build-images.sh": Path("scripts/build-images.sh").read_text(),
                     "web/Dockerfile": "FROM scratch\n", "web/dist/index.html": "<html>",
                     "web/dist/assets/index.js": "0;\n",
                     "bin/docker": '#!/bin/sh\necho "$*" >> "$CALLS"\n'
                                   'case "$*" in "build "*" web") exit 9 ;; esac\n'}
            files.update({f"{service}/build/libs/{service}.jar": "jar" for service in IMAGES if service != "web"})
            for name, content in files.items():
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                (root / name).write_text(content)
            (root / "bin/docker").chmod(0o700)
            result = subprocess.run(["bash", str(root / "scripts/build-images.sh")], capture_output=True, timeout=25,
                                    env={"PATH": f"{root / 'bin'}:{os.environ['PATH']}", "CALLS": str(root / "calls")})
            calls = (root / "calls").read_text().splitlines()
        self.assertEqual(result.returncode, 9)
        self.assertEqual([call.split()[-1] for call in calls if call.startswith("build ")],
                         ["app", "assignments", "beds", "web"])
        self.assertEqual([call for call in calls if ":local" in call], [], "Local tags replaced by a partial build")

    def test_scn_030_repeatable_startup(self):
        self.assertTrue(Path("dev").is_file() and os.access("dev", os.X_OK),
                        "Missing executable ./dev for clean and repeated starts")
        self.assertTrue(Path("compose.yaml").is_file() or Path("compose.yml").is_file(),
                        "Missing service topology")
        self.assertNotEqual(os.geteuid(), 0)
        self.project = "ops" + secrets.token_hex(10)
        with tempfile.TemporaryDirectory(prefix="ops-", dir="/tmp") as private:
            self.directory = Path(private) / "keys"
            # The simulator settings of the caller must not leak in: the suite checks the defaults of the stack.
            self.env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "BEDS_"))}
            self.env.update(URGENCY_SECRETS_DIR=str(self.directory), BEDS_TEST_RUN_ID=",".join((RUN, OTHER_RUN)),
                            URGENCY_KAFKA_ENABLED="false", BUILDX_NO_DEFAULT_ATTESTATIONS="1")
            self.keys = {}
            try:
                self.up()
                self.check_keys()
                first = self.inventory(BASE)
                self.assertTrue(BEDS_DEFAULTS.issubset(first["beds"]["Config"]["Env"]), "Simulator settings not propagated")
                self.connectivity()
                self.published_hosts()
                self.isolation(first)
                self.image_metadata()
                self.sentinel = "probe_" + secrets.token_hex(6)
                versions = self.storage(create=True)
                self.denied_queries()
                self.shared()
                self.up()
                self.check_keys()
                second = self.inventory(BASE)
                self.assertEqual(self.volume(first), self.volume(second))
                self.assertEqual(versions, self.storage(create=False))
                self.connectivity()
                self.missing_key(first)
                self.stop_and_resume(first, versions)
                # The reservations live in the database: both turns still hold them after a real restart.
                for turn, reserved in self.reserved.items():
                    headers = f"X-Run-Id: {turn}\nX-Service-Token: {self.keys['beds-token']}\n"
                    state = json.loads(self.http("assignments", "http://beds:8081/estado", headers=headers))
                    self.assertEqual(state, [reserved], f"Reservation lost by the restart in {turn}")
                self.official()
                self.env["URGENCY_KAFKA_ENABLED"] = "true"
                self.up()
                self.check_keys()
                self.assertEqual(self.volume(first), self.volume(self.inventory(BASE | {"kafka"})))
                self.assertEqual(versions, self.storage(create=False))
                self.app_without_dependencies()
                self.proxy_without_app()
            finally:
                self.down(self.project)

    def probe(self, source, address, connects):
        result = self.command("docker", "compose", "exec", "-T", source, "curl", "-s", "-o", "/dev/null",
                              "--connect-timeout", "3", "--max-time", "5", "-w", "%{time_connect}",
                              "http://" + address, expect_error=not connects)
        if not connects:
            # Only resolution, connection or timeout failures count: a broken probe proves nothing.
            self.assertIn(result.returncode, (6, 7, 28), f"Inconclusive probe {source} -> {address}")
        established = float(result.stdout) > 0
        self.assertEqual(established, connects, f"{source} -> {address}")

    def isolation(self, stack):
        # Positive controls: each source must be able to connect before its failures are trusted.
        for source, address in (("web", "app:8080"), ("app", "assignments:8082"), ("beds", "assignments:8082")):
            self.probe(source, address, connects=True)
        # beds -> assignments is not denied: both belong to `simulation` (needed by assignments -> beds).
        for source, target, port in (("web", "assignments", 8082), ("web", "beds", 8081), ("web", "db", 5432),
                                     ("app", "beds", 8081), ("beds", "app", 8080)):
            self.probe(source, f"{target}:{port}", connects=False)
            attachments = stack[target]["NetworkSettings"]["Networks"].values()
            self.assertTrue(attachments, f"No addresses to probe for {target}")
            for attachment in attachments:
                self.assertTrue(attachment["IPAddress"], f"Empty address for {target}")
                self.probe(source, f'{attachment["IPAddress"]}:{port}', connects=False)
        for network in ("assignments_data", "beds_data"):
            address = stack["db"]["NetworkSettings"]["Networks"][f"{self.project}_{network}"]["IPAddress"]
            self.assertTrue(address, f"Empty database address on {network}")
            self.probe("app", f"{address}:5432", connects=False)

    def image_metadata(self):
        for service in IMAGES:
            image = f"urgency-{service}:local"
            history = self.command("docker", "image", "history", "--no-trunc",
                                   "--format", "{{.CreatedBy}}", image).stdout
            self.assertTrue(history.strip(), f"Empty history for {image}")
            self.assert_redacted(history)
            self.assert_redacted(self.command("docker", "image", "inspect", image).stdout)
            self.assertFalse(any("/run/secrets" in line and ("COPY" in line or "ADD" in line)
                                 for line in history.splitlines()), f"Secret path copied into {image}")
            with self.subTest("No secrets inside the image", image=image):
                # Keep the listing status: an unreadable directory is not an empty one.
                self.command("docker", "run", "--rm", "--pull=never", "--network=none", "--read-only",
                             "--cap-drop=ALL", "--entrypoint", "sh", image, "-ec",
                             'test ! -e /run/secrets || '
                             '{ entries=$(ls -A /run/secrets) && test -z "$entries"; }')

    def stop_and_resume(self, initial, versions):
        stopped = self.command("./dev", "down", timeout=120)
        self.assert_redacted(stopped.stdout + stopped.stderr)
        self.inventory_empty()
        self.command("docker", "volume", "inspect", self.volume(initial))
        self.up()
        self.check_keys()
        self.assertEqual(self.volume(initial), self.volume(self.inventory(BASE)))
        self.assertEqual(versions, self.storage(create=False))

    def inventory_empty(self):
        ids = self.command("docker", "ps", "-a", "-q", "--filter",
                           f"label=com.docker.compose.project={self.project}").stdout.split()
        self.assertEqual(ids, [], "Containers left behind by ./dev down")

    def app_without_dependencies(self):
        self.stop("assignments", "beds", "kafka")
        body = self.http("web", "http://app:8080/actuator/health/readiness")
        self.assertEqual(json.loads(body)["status"], "UP")
        self.assertEqual(json.loads(self.http(None, "http://127.0.0.1:8080/api/v1/health")), {"status": "ok"})

    def proxy_without_app(self):
        # With no upstream left, only the proxy itself can deny a method on the public route.
        self.stop("app")
        health = "http://127.0.0.1:8080/api/v1/health"
        self.http(None, health, (502, 504))
        for method in ("POST", "DELETE"):
            with self.subTest("Denied by the proxy", method=method):
                self.http(None, health, 404, method)

    def stop(self, *services):
        self.command("docker", "compose", "--profile", "kafka", "stop", *services, timeout=90)
        for service in services:
            running = self.command("docker", "ps", "-q", "--filter",
                                   f"label=com.docker.compose.project={self.project}", "--filter",
                                   f"label=com.docker.compose.service={service}").stdout.split()
            self.assertEqual(running, [], f"{service} is still running")

    def command(self, *args, project=None, data="", expect_error=False, timeout=25):
        # Never send raw output, inspect metadata, or credential-bearing stdin to the test log: only a diagnosis.
        try:
            result = subprocess.run(args, env=dict(self.env, COMPOSE_PROJECT_NAME=project or self.project),
                                    input=data, capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired as expired:
            self.fail(f"{args[0]} {args[1]} did not finish in {timeout} s" + self.diagnosis(expired))
        if (result.returncode != 0) != expect_error:
            self.fail(f"{args[0]} {args[1]} failed expectation (exit {result.returncode})" + self.diagnosis(result))
        return result

    def diagnosis(self, result):
        """What a command printed and how the containers of this test were, bounded and without credentials."""
        def docker(*args):
            try:
                return subprocess.run(["docker", *args], env=self.env, capture_output=True, text=True, timeout=20).stdout
            except (OSError, subprocess.TimeoutExpired):
                return ""

        def safe(output, size):
            # Hide first and cut later, so that no part of a credential is left. Its known values, and any text as long
            # as a key, a session or a digest. An interrupted command returns bytes.
            output = output.decode("utf-8", "replace") if isinstance(output, bytes) else output or ""
            output = output.replace(self.project, "project")
            for key in self.keys.values():
                output = output.replace(key, "[hidden]")
            return re.sub("[A-Za-z0-9_-]{40,}", "[hidden]", output).strip()[-size:]

        states = []
        ids = docker("ps", "-a", "-q", "--filter", "name=" + self.project).split()
        for container in json.loads(docker("inspect", *ids) or "[]") if ids else []:
            state = container["State"]
            health = state.get("Health") or {}
            probe = (health.get("Log") or [{}])[-1].get("Output", "")
            states.append(safe(f'{container["Name"]}: {state["Status"]}, exit {state["ExitCode"]}, out of memory {state["OOMKilled"]}, '
                               f'health {health.get("Status")}, error {state["Error"]!r}, probe ', 300) + " " + safe(probe, 200))
        return "\n".join(["", "stdout: " + safe(result.stdout, 1500), "stderr: " + safe(result.stderr, 1500),
                          "containers:", *(states or ["none"])])

    def test_failed_commands_are_explained_without_credentials(self):
        key, session = secrets.token_hex(32), secrets.token_urlsafe(32)
        self.project, self.keys = "ops" + secrets.token_hex(10), {"db-app": "known-short-key"}
        state = {"Status": "running", "ExitCode": 0, "OOMKilled": False, "Error": "",
                 "Health": {"Status": "unhealthy", "Log": [{"Output": f"connection refused {key}"}]}}
        with tempfile.TemporaryDirectory(prefix="ops-") as private:
            docker = Path(private) / "docker"
            docker.write_text('#!/bin/sh\ncase "$1" in\nps) echo 1 ;;\ninspect) cat "$0.json" ;;\n'
                              'sleep) echo started; exec sleep 5 ;;\n*) cat "$0.out"; cat "$0.err" >&2; exit 125 ;;\nesac\n')
            docker.chmod(0o700)
            Path(private, "docker.json").write_text(json.dumps([{"Name": f"/{self.project}-app-1", "State": state}]))
            # The cut of 1500 characters falls inside the session: cutting before hiding would leave its last 20 characters.
            Path(private, "docker.out").write_text("early line\n" + "filler\n" * 1000 + f"known-short-key\nURGENCY_SESSION={session}\n"
                                                   + "filler line\n" * 123 + "end")
            Path(private, "docker.err").write_text(f"network {self.project}qa_official_qa not found {key}\n")
            self.env = {"PATH": f"{private}:{os.environ['PATH']}"}
            with self.assertRaises(self.failureException) as refused:
                self.command("docker", "run")
            with self.assertRaises(self.failureException) as interrupted:
                self.command("docker", "sleep", timeout=1)
        message = str(refused.exception)
        for expected in ("docker run failed expectation (exit 125)", "network projectqa_official_qa not found [hidden]",
                         "/project-app-1: running, exit 0, out of memory False, health unhealthy", "connection refused [hidden]"):
            self.assertIn(expected, message)
        self.assertFalse([value for value in (key, session, session[-20:], "known-short-key", "early line") if value in message])
        self.assertLess(len(message), 4000)
        self.assertIn("docker sleep did not finish in 1 s\nstdout: started", str(interrupted.exception))

    def up(self):
        result = self.command("./dev", "up", timeout=200)
        self.start_log = result.stdout + result.stderr

    def down(self, project):
        # Only random, per-test namespaces created here are eligible for teardown.
        self.command("docker", "compose", "--project-name", project, "--profile", "*",
                     "down", "--volumes", "--remove-orphans", project=project, timeout=90)

    def check_keys(self):
        self.assertTrue(self.directory.is_dir() and not self.directory.is_symlink())
        self.assertEqual(self.directory.stat().st_mode & 0o077, 0)
        self.assertEqual({p.name for p in self.directory.iterdir()}, FILES)
        for name in FILES:
            path = self.directory / name
            self.assertTrue(path.is_file() and not path.is_symlink())
            key = path.read_text().strip()
            self.assertTrue(len(key) >= 24 and key.isprintable(), "Missing or weak credential")
            self.assertTrue(key == self.keys.setdefault(name, key), "Credential changed on restart")
        self.assertEqual(len(set(self.keys.values())), len(FILES))
        self.assert_redacted(self.start_log)

    def assert_redacted(self, value):
        self.assertFalse(any(key in value for key in self.keys.values()), "Credential disclosure")

    def inventory(self, expected, project=None):
        project = project or self.project
        ids = self.command("docker", "ps", "-q", "--filter",
                           f"label=com.docker.compose.project={project}").stdout.split()
        self.assertEqual(len(ids), len(expected), "Unexpected service count")
        containers = json.loads(self.command("docker", "inspect", *ids).stdout)
        by_name = {c["Config"]["Labels"]["com.docker.compose.service"]: c for c in containers}
        self.assertEqual(set(by_name), expected)
        networks = set()
        for name, c in by_name.items():
            self.assertEqual(c["State"]["Health"]["Status"], "healthy", name)
            config, host = c["Config"], c["HostConfig"]
            self.assert_redacted(json.dumps(config))
            expected_ports = {"8080/tcp": [{"HostIp": "127.0.0.1", "HostPort": "8080"}]}
            self.assertEqual(host["PortBindings"] or {}, expected_ports if name == "web" else {}, name)
            attached = set(c["NetworkSettings"]["Networks"])
            self.assertEqual(attached, {project + "_" + n for n in NETWORKS[name]}, name)
            networks.update(attached)
            if name in ("db", "kafka"):
                continue
            self.assertEqual(config["User"].split(":")[0], "10001", name)
            self.assertTrue(host["ReadonlyRootfs"] and "ALL" in host["CapDrop"], name)
            self.assertFalse(host["CapAdd"] or host["Privileged"], name)
            # Docker reports short-syntax tmpfs in HostConfig.Tmpfs and long-syntax tmpfs as a mount.
            tmpfs = set(host.get("Tmpfs") or {}) | {m["Destination"] for m in c["Mounts"] if m["Type"] == "tmpfs"}
            self.assertEqual(tmpfs, {"/tmp"}, name)
            writable = {m["Destination"] for m in c["Mounts"] if m["Type"] != "tmpfs" and m["RW"]}
            self.assertEqual(writable, set(), name)
            secret_mounts = [m for m in c["Mounts"] if m["Destination"].startswith("/run/secrets/")]
            self.assertFalse(any(m["RW"] for m in secret_mounts), name)
            mounted = {m["Destination"].removeprefix("/run/secrets/") for m in secret_mounts}
            self.assertEqual(mounted, MOUNTS.get(name, set()), name)
            if name in DB_FILES:
                # D4: each service logs in with its own role, never with the administrator key.
                sources = [m["Source"] for m in secret_mounts if m["Destination"] == "/run/secrets/" + DB_KEY]
                with self.subTest("Datasource key source", service=name):
                    self.assertEqual(sources, [str(self.directory.resolve() / DB_FILES[name])])
            if mounted:
                self.command("docker", "exec", c["Id"], "sh", "-ec",
                             'for file do test -r "/run/secrets/$file"; done', "sh", *sorted(mounted))
        for net in json.loads(self.command("docker", "network", "inspect", *sorted(networks)).stdout):
            self.assertEqual(net["Internal"], net["Name"] != project + "_edge")
        if "app" in by_name:
            enabled = str("kafka" in expected).lower()
            self.assertTrue(f"URGENCY_KAFKA_ENABLED={enabled}" in by_name["app"]["Config"]["Env"])
        return by_name

    def volume(self, stack):
        volumes = [m["Name"] for m in stack["db"]["Mounts"]
                   if m["Destination"] == "/var/lib/postgresql" and m["Type"] == "volume"]
        self.assertEqual(volumes, [self.project + "_pgdata"])
        return volumes[0]

    def missing_key(self, initial):
        path = self.directory / "db-app"
        backup = self.directory.parent / "backup"
        path.replace(backup)
        try:
            failed = self.command("./dev", "up", expect_error=True, timeout=60)
            self.assert_redacted(failed.stdout + failed.stderr)
            self.assertFalse(path.exists(), "Refuse to regenerate credentials for an existing volume")
            self.command("docker", "volume", "inspect", self.volume(initial))
        finally:
            backup.replace(path)

    def sql(self, schema, query, denied=False):
        user = OWNERS[schema]
        key = self.keys["db-" + ("app" if schema == "urgency" else schema)]
        result = self.command(
            "docker", "compose", "exec", "-T", "db", "sh", "-ec",
            'IFS= read -r PGPASSWORD; export PGPASSWORD; '
            'exec psql -XqAt -v ON_ERROR_STOP=1 -v VERBOSITY=verbose -h 127.0.0.1 -d urgency -U "$1"',
            "sh", user, data=key + "\n" + query + "\n", expect_error=denied)
        if denied:
            self.assertTrue("42501" in result.stderr, "Expected SQLSTATE insufficient_privilege")
        return result.stdout.splitlines()

    def storage(self, create):
        histories = {}
        for schema in OWNERS:
            history = f"{schema}.flyway_schema_history"
            self.assertEqual(self.sql(schema, f"SELECT COUNT(*) FROM {history} WHERE NOT success;"), ["0"])
            rows = self.sql(schema, f"SELECT version,checksum FROM {history} "
                            "WHERE version IS NOT NULL ORDER BY installed_rank;")
            self.assertTrue(rows, "Missing versioned migration")
            self.assertEqual(len(rows), len({row.split("|")[0] for row in rows}))
            # D4: migrations run as the owning role, never as the administrator.
            self.assertEqual(self.sql(schema, f"SELECT DISTINCT installed_by FROM {history} "
                                      "WHERE version IS NOT NULL;"), [OWNERS[schema]])
            histories[schema] = rows
            table = f"{schema}.{self.sentinel}"
            if create:
                self.sql(schema, f"BEGIN; CREATE TABLE {table} (id text PRIMARY KEY); "
                         f"INSERT INTO {table} VALUES ('{self.project}'); COMMIT;")
            self.assertEqual(self.sql(schema, f"SELECT id FROM {table};"), [self.project])
        return histories

    def denied_queries(self):
        for schema in OWNERS:
            self.sql(schema, f"BEGIN; CREATE TABLE public.{self.sentinel} (id text); ROLLBACK;", denied=True)
            for other in OWNERS.keys() - {schema}:
                table = f"{other}.{self.sentinel}"
                self.sql(schema, f"BEGIN; SELECT id FROM {table}; ROLLBACK;", denied=True)
                self.sql(schema, f"BEGIN; INSERT INTO {table} VALUES ('other'); ROLLBACK;", denied=True)
                self.sql(schema, f"BEGIN; CREATE TABLE {table}_new (id text); ROLLBACK;", denied=True)

    def http(self, source, url, status=200, method="GET", headers=""):
        args = ["curl", "-sS", "--max-time", "9", "-i", "-w", "\n%{http_code}", "-X", method]
        if source == "official":
            args = ["docker", "run", "--rm", "--pull=never", "--read-only", "--cap-drop=ALL",
                    "--user", "10001:10001", "--network", self.project + "qa_official_qa",
                    "--entrypoint", "curl", "urgency-web:local", *args[1:]]
        elif source:
            args = ["docker", "compose", "exec", "-T", source, *args]
        if headers:
            args.extend(["--header", "@-"])
        if method == "POST":
            args.extend(["--header", "Content-Type: application/json",
                         "--data", '{"paciente_id":"PAC-103","clave":"op-21"}'])
        response = self.command(*args, url, data=headers).stdout
        self.assert_redacted(response)
        content, code = response.rsplit("\n", 1)
        self.assertIn(int(code), status if isinstance(status, tuple) else (status,), f"{method} {url}")
        response_headers, _, body = content.partition("\n\n")
        self.assertFalse(any(h in response_headers.lower() for h in ("x-run-id:", "x-service-token:")))
        return body

    def connectivity(self):
        for source, target in (("web", "app:8080"), ("app", "assignments:8082"),
                               ("assignments", "app:8080"), ("assignments", "beds:8081")):
            body = self.http(source, f"http://{target}/actuator/health/readiness")
            self.assertEqual(json.loads(body)["status"], "UP")
        origin = "http://127.0.0.1:8080"
        self.http(None, origin + "/healthz")
        self.assertIn("<html", self.http(None, origin + "/").lower())
        self.assertEqual(json.loads(self.http(None, origin + "/api/v1/health")), {"status": "ok"})
        for path, method in (("/internal/v1/assignments", "GET"), ("/actuator/health", "GET"),
                             ("/actuator/health/readiness", "GET"),
                             ("/estado", "GET"), ("/asignar", "POST"),
                             ("/api/v1/health", "POST"), ("/api/v1/health", "DELETE")):
            self.http(None, origin + path, (403, 404, 405), method)

    def published_hosts(self):
        # A rebound DNS name reaches the loopback port with its own Host: serve only the published names.
        origin = "http://127.0.0.1:8080"
        for path in ("/", "/healthz", "/api/v1/health"):
            self.http(None, origin + path, headers="Host: localhost:8080\n")
            for host in ("rebind.example:8080", "rebind.example", "127.0.0.1.rebind.example:8080", "app:8080"):
                with self.subTest("Unpublished host", path=path, host=host):
                    self.http(None, origin + path, 421, headers=f"Host: {host}\n")

    def shared(self):
        origin = "http://beds:8081"
        service_header = ": ".join(("X-Service-Token", self.keys["beds-token"])) + "\n"
        run = "X-Run-Id: " + RUN + "\n"
        for headers in ("", service_header, run, service_header + "X-Run-Id: other\n", run + "X-Service-Token: invalid\n"):
            for path, method in (("/estado", "GET"), ("/asignar", "POST")):
                body = self.http("assignments", origin + path, 403, method, headers)
                self.assertFalse("PAC-103" in body or RUN in body, "Unauthorized disclosure")
        # Every turn starts empty although another one already holds the same patient.
        self.reserved = {}
        for turn in (RUN, OTHER_RUN):
            self.reserved[turn] = self.reservation("assignments", origin, f"X-Run-Id: {turn}\n" + service_header)
        for turn, reserved in self.reserved.items():
            headers = f"X-Run-Id: {turn}\n" + service_header
            self.assertEqual(json.loads(self.http("assignments", origin + "/estado", headers=headers)), [reserved])

    def reservation(self, source, origin, headers=""):
        def state():
            return json.loads(self.http(source, origin + "/estado", headers=headers))

        self.assertEqual(state(), [])
        result = json.loads(self.http(source, origin + "/asignar", 200, "POST", headers))
        self.assertEqual(set(result), {"paciente_id", "box"})
        self.assertEqual(result["paciente_id"], "PAC-103")
        self.assertTrue(isinstance(result["box"], str) and result["box"].strip())
        self.assertEqual(json.loads(self.http(source, origin + "/asignar", 200, "POST", headers)), result)
        self.assertEqual(state(), [result])
        return result

    def official(self):
        project = self.project + "qa"
        try:
            # The scenario is chosen at deployment and defaults to success; an offline instance is still healthy.
            for scenario in ("offline", None, None):
                if scenario:
                    self.env["BEDS_SCENARIO"] = scenario
                else:
                    self.env.pop("BEDS_SCENARIO", None)
                self.command("docker", "compose", "--profile", "official-qa", "up", "-d", "--no-deps",
                             "--force-recreate", "--wait", "--wait-timeout", "120", "beds-official",
                             project=project, timeout=150)
                container = self.inventory({"beds-official"}, project)["beds-official"]
                env = container["Config"]["Env"]
                self.assertTrue({"BEDS_SCOPE=isolated", "BEDS_STORE=ephemeral",
                                 "BEDS_SCENARIO=" + (scenario or "success")}.issubset(env))
                self.assertTrue(BEDS_DEFAULTS.issubset(env), "Simulator settings not propagated")
                self.assertFalse(any(item.startswith(("SPRING_DATASOURCE_URL=", "BEDS_TEST_RUN_ID="))
                                     for item in env))
                if scenario == "offline":
                    self.http("official", "http://beds-official:8081/estado", 503)
                else:
                    self.reservation("official", "http://beds-official:8081")
        finally:
            self.down(project)


if __name__ == "__main__":
    unittest.main()
