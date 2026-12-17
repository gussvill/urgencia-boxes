"""SCN-030: actual offline Compose lifecycle in disposable project namespaces."""

import json
import os
from pathlib import Path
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
FILES = {"db-admin", "db-app", "db-assignments", "db-beds",
         "app-token", "assignments-token", "beds-token"}
BASE = {"web", "db", "app", "assignments", "beds"}
RUN = "ops-startup"


class StartupTest(unittest.TestCase):
    def test_unprivileged_runner(self):
        self.assertNotEqual(os.geteuid(), 0, "Run startup verification as a regular user")

    def test_scn_030_repeatable_startup(self):
        self.assertTrue(Path("dev").is_file() and os.access("dev", os.X_OK),
                        "Missing executable ./dev for clean and repeated starts")
        self.assertTrue(Path("compose.yaml").is_file() or Path("compose.yml").is_file(),
                        "Missing service topology")
        self.assertNotEqual(os.geteuid(), 0)
        self.project = "ops" + secrets.token_hex(10)
        self.expect_reservations = os.environ.get("URGENCY_EXPECT_RESERVATIONS") == "true"
        with tempfile.TemporaryDirectory(prefix="ops-", dir="/tmp") as private:
            self.directory = Path(private) / "keys"
            self.env = {k: v for k, v in os.environ.items() if not k.startswith("COMPOSE_")}
            self.env.update(URGENCY_SECRETS_DIR=str(self.directory), BEDS_TEST_RUN_ID=RUN,
                            URGENCY_KAFKA_ENABLED="false", BUILDX_NO_DEFAULT_ATTESTATIONS="1")
            self.keys = {}
            try:
                self.up()
                self.check_keys()
                first = self.inventory(BASE)
                self.connectivity()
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
                self.official()
                self.env["URGENCY_KAFKA_ENABLED"] = "true"
                self.up()
                self.check_keys()
                self.assertEqual(self.volume(first), self.volume(self.inventory(BASE | {"kafka"})))
                self.assertEqual(versions, self.storage(create=False))
            finally:
                self.down(self.project)

    def command(self, *args, project=None, data="", expect_error=False, timeout=25):
        # Never send raw output, inspect metadata, or credential-bearing stdin to the test log.
        result = subprocess.run(args, env=dict(self.env, COMPOSE_PROJECT_NAME=project or self.project),
                                input=data, capture_output=True, text=True, timeout=timeout)
        self.assertEqual(result.returncode != 0, expect_error,
                         f"{args[0]} {args[1]} failed expectation (exit {result.returncode})")
        return result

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
            mounted = {m["Destination"].removeprefix("/run/secrets/") for m in c["Mounts"]
                       if m["Destination"].startswith("/run/secrets/")}
            self.assertEqual(mounted, MOUNTS.get(name, set()), name)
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
            histories[schema] = rows
            table = f"{schema}.{self.sentinel}"
            if create:
                self.sql(schema, f"BEGIN; CREATE TABLE {table} (id text PRIMARY KEY); "
                         f"INSERT INTO {table} VALUES ('{self.project}'); COMMIT;")
            self.assertEqual(self.sql(schema, f"SELECT id FROM {table};"), [self.project])
        return histories

    def denied_queries(self):
        for schema in OWNERS:
            for other in OWNERS.keys() - {schema}:
                table = f"{other}.{self.sentinel}"
                self.sql(schema, f"BEGIN; SELECT id FROM {table}; ROLLBACK;", denied=True)
                self.sql(schema, f"BEGIN; INSERT INTO {table} VALUES ('other'); ROLLBACK;", denied=True)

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
                             ("/estado", "GET"), ("/asignar", "POST"), ("/api/v1/health", "POST")):
            self.http(None, origin + path, (403, 404, 405), method)

    def shared(self):
        origin = "http://beds:8081"
        service_header = ": ".join(("X-Service-Token", self.keys["beds-token"])) + "\n"
        run = "X-Run-Id: " + RUN + "\n"
        for headers in ("", service_header, run, service_header + "X-Run-Id: other\n", run + "X-Service-Token: invalid\n"):
            for path, method in (("/estado", "GET"), ("/asignar", "POST")):
                body = self.http("assignments", origin + path, 403, method, headers)
                self.assertFalse("PAC-103" in body or RUN in body, "Unauthorized disclosure")
        self.reservation("assignments", origin, run + service_header)

    def reservation(self, source, origin, headers=""):
        def state():
            return json.loads(self.http(source, origin + "/estado", headers=headers))

        self.assertEqual(state(), [])
        if not self.expect_reservations:
            # OPS-001 cannot declare a successful assignment before the simulator contract.
            self.http(source, origin + "/asignar", 503, "POST", headers)
            self.assertEqual(state(), [])
            return
        result = json.loads(self.http(source, origin + "/asignar", 200, "POST", headers))
        self.assertEqual(set(result), {"paciente_id", "box"})
        self.assertEqual(result["paciente_id"], "PAC-103")
        self.assertTrue(isinstance(result["box"], str) and result["box"].strip())
        self.assertEqual(json.loads(self.http(source, origin + "/asignar", 200, "POST", headers)), result)
        self.assertEqual(state(), [result])

    def official(self):
        project = self.project + "qa"
        try:
            for _ in range(2):
                self.command("docker", "compose", "--profile", "official-qa", "up", "-d", "--no-deps",
                             "--force-recreate", "--wait", "--wait-timeout", "120", "beds-official",
                             project=project, timeout=150)
                container = self.inventory({"beds-official"}, project)["beds-official"]
                env = container["Config"]["Env"]
                self.assertTrue({"BEDS_SCOPE=isolated", "BEDS_STORE=ephemeral",
                                 "BEDS_SCENARIO=success"}.issubset(env))
                self.assertFalse(any(item.startswith(("SPRING_DATASOURCE_URL=", "BEDS_TEST_RUN_ID="))
                                     for item in env))
                self.reservation("official", "http://beds-official:8081")
        finally:
            self.down(project)


if __name__ == "__main__":
    unittest.main()
