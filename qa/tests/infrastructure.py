"""SCN-015: private and reversible cloud publication, checked without network, account or credentials."""

import copy
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]
INFRA = ROOT / "infra"
TEMPLATES = ("foundation", "network", "services", "probe", "restore")
SERVICES = {"web": 8080, "app": 8080, "assignments": 8082, "beds": 8081}
BACKENDS = ("app", "assignments", "beds")
POSTGRES = "postgres:18@sha256:768da55bc59463b98ff61568830df30af8bd092a37cd58b96de65ce3ceb8b2a1"
PUBLIC_HOST = "abc123.execute-api.us-east-1.amazonaws.com"
DATABASE_HOST = "db.urgency.test"
DIGEST = "sha256:" + "a" * 64
REMOVED = object()


def edit(document, path, value):
    """Replace, add or remove the node at a path such as Resources.Api.Properties.Name."""
    *parents, last = path.split("|")
    for key in parents:
        document = document[int(key) if isinstance(document, list) else key]
    if isinstance(document, list):
        last = int(last)
    if value is REMOVED:
        del document[last]
    else:
        document[last] = value


class InfrastructureCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.validator = cls.bundle = None
        source = INFRA / "validate.py"
        if source.is_file():
            spec = importlib.util.spec_from_file_location("infrastructure_validator", source)
            cls.validator = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(cls.validator)
            cls.bundle = cls.validator.load()

    def setUp(self):
        self.assertIsNotNone(self.validator, "Missing offline validator infra/validate.py")

    def resource(self, template, name):
        return self.bundle[template]["Resources"][name]["Properties"]

    def assert_rejected(self, template, path, value, expected):
        bundle = copy.deepcopy(self.bundle)
        edit(bundle[template], path, value)
        found = self.validator.problems(bundle)
        self.assertTrue(any(expected in line for line in found),
                        f"{template}: {path} accepted, expected '{expected}' in {found}")


class DefinitionTest(InfrastructureCase):
    def test_scn_015_private_and_reversible_publication(self):
        self.assertEqual(self.validator.problems(self.bundle), [])
        resources = {name: self.bundle[name]["Resources"] for name in TEMPLATES}
        types = [item["Type"] for group in resources.values() for item in group.values()]
        # Only web receives traffic: one HTTPS API, closed by default, in front of a private balancer.
        self.assertEqual(types.count("AWS::ApiGatewayV2::Api"), 1)
        self.assertEqual(self.bundle["network"]["Parameters"]["PublicAccess"]["Default"], "disabled")
        self.assertEqual(self.resource("network", "LoadBalancer")["Scheme"], "internal")
        for kind in ("InternetGateway", "NatGateway", "EIP", "Lambda", "CloudFront"):
            self.assertFalse([item for item in types if kind in item], f"Public path through {kind}")
        services = [item["Properties"] for item in resources["services"].values() if item["Type"] == "AWS::ECS::Service"]
        self.assertEqual(len(services), 4)
        self.assertEqual([item["LoadBalancers"][0]["ContainerName"] for item in services if "LoadBalancers" in item], ["web"])
        for item in services:
            self.assertEqual(item["NetworkConfiguration"]["AwsvpcConfiguration"]["AssignPublicIp"], "DISABLED")
            # Reversible: an unhealthy revision goes back by itself to the last healthy one.
            self.assertEqual(item["DeploymentConfiguration"]["DeploymentCircuitBreaker"], {"Enable": True, "Rollback": True})
        # Restorable: the database is private, keeps copies and leaves a final one behind.
        database = resources["services"]["Database"]
        self.assertEqual((database["DeletionPolicy"], database["UpdateReplacePolicy"]), ("Snapshot", "Snapshot"))
        self.assertIs(database["Properties"]["PubliclyAccessible"], False)
        self.assertGreaterEqual(database["Properties"]["BackupRetentionPeriod"], 1)
        self.assertEqual(resources["restore"]["RestoredDatabase"]["Properties"]["DBSnapshotIdentifier"], {"Ref": "SnapshotId"})
        # Nothing is approved or published by this repository.
        plan = self.bundle["plan"]
        self.assertFalse([phase for phase in plan["phases"].values() if phase.keys() & {"approvedOn", "authorization"}])
        self.assertEqual({image["digest"] for image in plan["images"].values()}, {None})

    def test_scn_015_unsafe_definitions_are_rejected(self):
        resource = "Resources|{}|Properties|{}".format
        container = "Resources|{}TaskDefinition|Properties|ContainerDefinitions|1|{}".format
        cases = (
            ("network", "Parameters|PublicAccess|Default", "enabled", "public access"),
            ("network", resource("Api", "DisableExecuteApiEndpoint"), False, "public access"),
            ("network", resource("Api", "CorsConfiguration"), {"AllowOrigins": ["*"]}, "cross-origin"),
            ("network", "Resources|SecondApi", self.bundle["network"]["Resources"]["Api"], "single public API"),
            ("network", "Resources|Gateway", {"Type": "AWS::EC2::InternetGateway"}, "resource type"),
            ("network", resource("LoadBalancer", "Scheme"), "internet-facing", "internal balancer"),
            ("network", "Parameters|InternalTransport|Default", "http", "internal HTTPS"),
            ("network", "Rules", REMOVED, "certificate"),
            ("network", resource("Integration", "TlsConfig"), REMOVED, "certificate"),
            ("network", resource("PostRoute", "RouteKey"), "$default", "public routes"),
            ("network", resource("Stage", "DefaultRouteSettings|ThrottlingRateLimit"), 5000, "throttling"),
            ("network", resource("Stage", "AccessLogSettings|Format"), "$context.identity.sourceIp", "access log"),
            ("network", resource("AppFromWeb", "SourceSecurityGroupId"), {"Fn::GetAtt": ["LinkGroup", "GroupId"]}, "flow"),
            ("network", "Resources|DatabaseFromBeds", REMOVED, "flow"),
            ("network", resource("AppGroup", "SecurityGroupIngress"), [{"IpProtocol": "-1", "CidrIp": "0.0.0.0/0"}], "open rule"),
            ("network", resource("WebGroup", "SecurityGroupEgress"), REMOVED, "default egress"),
            ("network", resource("SubnetA", "MapPublicIpOnLaunch"), True, "public address"),
            ("network", resource("LoadBalancer", "SecurityGroups"), REMOVED, "properties"),
            ("network", resource("LoadBalancer", "SecurityGroups"), [{"Fn::GetAtt": ["WebGroup", "GroupId"]}], "security group"),
            ("network", resource("LoadBalancer", "LoadBalancerAttributes|1|Value"), "false", "published name"),
            ("services", resource("Database", "DBInstanceClass"), "db.r8g.large", "priced"),
            ("restore", resource("RestoredDatabase", "MultiAZ"), True, "priced"),
            ("network", "Outputs|BedsGroup|Value", {"Fn::GetAtt": ["AppGroup", "GroupId"]}, "security group"),
            ("network", resource("Link", "SecurityGroupIds"), [{"Fn::GetAtt": ["TaskGroup", "GroupId"]}], "security group"),
            ("network", resource("SecretsEndpoint", "SecurityGroupIds"), [{"Fn::GetAtt": ["AppGroup", "GroupId"]}], "security group"),
            ("network", resource("Listener", "SslPolicy"), {"Fn::If": ["InternalHttps", "ELBSecurityPolicy-2016-08", ""]}, "certificate"),
            ("network", resource("StorageEndpoint", "PolicyDocument|Statement|0|Resource"), "*", "storage endpoint"),
            ("network", resource("WebTargets", "HealthCheckPth"), "/", "properties"),
            ("services", resource("BedsService", "NetworkConfiguration|AwsvpcConfiguration|SecurityGroups|1"),
             {"Fn::ImportValue": "urgency-demo-AppGroup"}, "security group"),
            ("services", resource("Database", "VPCSecurityGroups"), [{"Fn::ImportValue": "urgency-demo-WebGroup"}], "security group"),
            ("restore", resource("RestoredDatabase", "VPCSecurityGroups"), [{"Fn::ImportValue": "urgency-demo-WebGroup"}], "security group"),
            ("services", resource("AppService", "LoadBalancers"), [], "only web"),
            ("services", resource("AppExecutionRole", "ManagedPolicyArns"), ["AdministratorAccess"], "properties"),
            ("services", resource("AppExecutionRole", "AssumeRolePolicyDocument|Statement|0|Principal"), {"AWS": "*"}, "assumed"),
            ("services", resource("Database", "DBParameterGroupName"), "default.postgres18", "database TLS"),
            ("services", resource("AppService", "NetworkConfiguration|AwsvpcConfiguration|AssignPublicIp"), "ENABLED", "public address"),
            ("services", resource("AppService", "DeploymentConfiguration|DeploymentCircuitBreaker|Rollback"), False, "automatic rollback"),
            ("services", resource("AppService", "EnableExecuteCommand"), True, "remote shell"),
            ("services", "Parameters|DesiredCount|Default", 1, "stopped by default"),
            ("services", "Parameters|AppImageDigest|AllowedPattern", ".*", "digest"),
            ("services", container("App", "Image"), "urgency-app:latest", "digest"),
            ("services", container("App", "User"), "0:0", "unprivileged"),
            ("services", container("Beds", "ReadonlyRootFilesystem"), False, "read-only"),
            ("services", container("Beds", "LinuxParameters|Capabilities"), {"Add": ["SYS_PTRACE"]}, "capabilities"),
            ("services", container("App", "Environment|0"), {"Name": "SERVICE_APP_TOKEN", "Value": "x"}, "credential"),
            ("services", container("App", "Secrets|0|ValueFrom"), {"Ref": "BedsDatabaseSecret"}, "secret access"),
            ("services", resource("BedsToken", "SecretString"), "fixed", "generated"),
            ("services", resource("Database", "PubliclyAccessible"), True, "private database"),
            ("services", resource("Database", "StorageEncrypted"), False, "encrypted"),
            ("services", resource("Database", "MasterUserPassword"), "fixed", "generated"),
            ("services", resource("Database", "BackupRetentionPeriod"), 0, "backups"),
            ("services", "Resources|Database|DeletionPolicy", "Delete", "final snapshot"),
            ("services", resource("DatabaseParameters", "Parameters|rds.force_ssl"), "0", "database TLS"),
            ("services", resource("AppLogs", "RetentionInDays"), REMOVED, "log retention"),
            ("services", resource("AppExecutionRole", "Policies|0|PolicyDocument|Statement|1|Resource"), "*", "least privilege"),
            ("services", resource("AppTaskDefinition", "TaskRoleArn"), "role", "cloud permissions"),
            ("services", resource("AppService", "Tags"), REMOVED, "tags"),
            ("services", resource("Cluster", "ClusterName"), "Example" + " Corp", "neutral name"),
            ("services", resource("AppTaskDefinition", "ExecutionRoleArn"), {"Fn::GetAtt": ["Missing", "Arn"]}, "unknown"),
            ("services", resource("AppService", "Cluster"), {"Fn::ImportValue": "urgency-demo-Missing"}, "export"),
            ("foundation", "Parameters|MonthlyLimitUsd|MaxValue", 500, "budget"),
            ("foundation", resource("Budget", "NotificationsWithSubscribers"), [], "budget alarm"),
            ("foundation", resource("AppRepository", "ImageScanningConfiguration|ScanOnPush"), False, "scan"),
            ("foundation", resource("AppRepository", "ImageTagMutability"), "MUTABLE", "immutable"),
            ("plan", "rates|0|units|ENT-04", 1, "usage"),
            ("plan", "phases|ENT-00|limitClp", 10, "estimate"),
            ("plan", "images|app|base", [], "base image"),
        )
        for template, path, value, expected in cases:
            with self.subTest(template=template, path=path):
                self.assert_rejected(template, path, value, expected)

    def test_scn_015_costs_have_a_limit_in_pesos(self):
        plan = self.bundle["plan"]
        limit = self.bundle["foundation"]["Parameters"]["MonthlyLimitUsd"]
        self.assertLessEqual(limit["MaxValue"] * plan["clpPerUsd"]["value"], plan["limitClp"])
        guide = (ROOT / "docs/aws.md")
        self.assertTrue(guide.is_file(), "Missing publication guide docs/aws.md")
        text = guide.read_text()
        for name, phase in plan["phases"].items():
            with self.subTest(phase=name):
                estimate = self.validator.estimate_clp(plan, name)
                # Independent sum, so that a formula error does not validate itself.
                usd = sum(rate["usd"] * rate["units"][name] *
                          {"hour": phase["hours"], "month": phase["hours"] / 730, "total": 1}[rate["basis"]]
                          for rate in plan["rates"])
                expected = usd * (1 + plan["taxPercent"]["value"] / 100) * plan["clpPerUsd"]["value"]
                self.assertAlmostEqual(estimate, expected, delta=1)
                self.assertLessEqual(estimate, phase["limitClp"])
                for figure in (round(estimate), phase["limitClp"]):
                    self.assertIn(f"{figure:,}".replace(",", "."), text, "The guide and the plan disagree")
        for rate in (*plan["rates"], plan["clpPerUsd"], plan["taxPercent"]):
            self.assertIs(rate["confirmed"], False, "A price without evidence is an assumption")
            self.assertTrue(rate["source"])

    def test_ent_00_needs_its_own_authorization(self):
        plan = self.bundle["plan"]

        def found(phase, approval, **changes):
            return self.validator.phase_problems(self.bundle, phase, approval and {**approval, **changes})
        approval = {"phase": "ENT-00", "approvedOn": "2030-01-02", "limitClp": plan["phases"]["ENT-00"]["limitClp"],
                    "startsAt": "2030-01-02T10:00:00-03:00", "retireAt": "2030-01-02T13:00:00-03:00",
                    "clpPerUsd": 950, "taxPercent": 19, "usd": {rate["item"]: rate["usd"] for rate in plan["rates"]}}
        self.assertEqual(found("ENT-00", approval), [])
        for phase in ("ENT-00", "ENT-04"):
            self.assertEqual(found(phase, None), [f"{phase} is not authorized"])
        # The connectivity trial must not authorize the publication.
        self.assertEqual(found("ENT-04", approval), ["ENT-04 is not authorized"])
        for changes, expected in (({"usd": {}}, "unconfirmed price"), ({"limitClp": 1}, "limit"), ({"limitClp": 10**9}, "limit"),
                                  ({"usd": {**approval["usd"], "load-balancer": 5}}, "limit"), ({"clpPerUsd": 1200}, "budget"),
                                  ({"approvedOn": "2030-01-03"}, "retirement"),
                                  ({"retireAt": "2030-02-02T13:00:00-03:00"}, "retirement"),
                                  ({"retireAt": "2030-01-02T09:00:00-03:00"}, "retirement")):
            with self.subTest(changes=changes):
                self.assertTrue(any(expected in line for line in found("ENT-00", approval, **changes)))

    def test_scn_015_release_needs_scans_and_a_way_back(self):
        names = (*SERVICES, "provision")
        digests = {name: f"sha256:{number:064x}" for number, name in enumerate(names, 1)}
        scan = {"status": "COMPLETE", "critical": 0, "high": 0}
        release = {"commit": "b" * 40, "images": {name: {"digest": digests[name], "scan": dict(scan)} for name in names},
                   "previous": {"commit": "c" * 40, "images": digests, "snapshot": "urgency-before-update"}}
        self.assertEqual(self.validator.release_problems(release), [])
        self.assertEqual(self.validator.release_problems({**release, "previous": None, "first": True}), [])
        cases = (("commit", "main", "commit"), ("previous", None, "previous"),
                 ("previous|images|app", REMOVED, "previous"), ("previous|snapshot", "", "snapshot"),
                 ("previous|commit", "b" * 40, "previous"),
                 ("images|beds", REMOVED, "images"), ("images|app|digest", "latest", "digest"),
                 ("images|app|digest", digests["web"], "digest"),
                 ("images|app|scan|status", "IN_PROGRESS", "scan"), ("images|app|scan|critical", 1, "critical"),
                 ("images|app|scan|high", 2, "high"))
        for path, value, expected in cases:
            with self.subTest(path=path, value=value):
                changed = copy.deepcopy(release)
                edit(changed, path, value)
                self.assertTrue(any(expected in line for line in self.validator.release_problems(changed)))
        release["images"]["app"]["scan"].update(high=2, highAccepted=True)
        self.assertEqual(self.validator.release_problems(release), [])

    def test_scn_015_published_texts_carry_no_identity(self):
        # Fragments are joined here so that this file does not contain what it forbids.
        samples = {"email": "someone" + "@" + "company.example", "account": "arn:aws:iam::" + "1234" * 3 + ":role/x",
                   "domain": "https://intranet." + "company.example/x", "legal name": "Example" + " SpA",
                   "host path": "/ho" + "me/someone/x", "key": "AK" + "IA" + "ABCDEFGH" * 2, "term": "a Private Term here"}
        for kind, sample in samples.items():
            with self.subTest(kind=kind):
                self.assertTrue(self.validator.identity_problems({"sample": sample}, ["private term"]))
        texts = {str(path.relative_to(ROOT)): path.read_text()
                 for path in sorted(INFRA.iterdir()) if path.is_file()}
        texts.update({name: (ROOT / name).read_text() for name in ("docs/aws.md", "docs/security/OPS-002-controls.md")})
        self.assertEqual(self.validator.identity_problems(texts, []), [])

    def test_guide_covers_rollback_restore_and_teardown(self):
        guide = ROOT / "docs/aws.md"
        self.assertTrue(guide.is_file(), "Missing publication guide docs/aws.md")
        headings = [line.lower() for line in guide.read_text().splitlines() if line.startswith("#")]
        for topic in ("ent-00", "costos", "escaneo", "reversión", "restauración", "desmontaje", "certificado"):
            self.assertTrue(any(topic in line for line in headings), f"No section about {topic}")


class ComposeParityTest(InfrastructureCase):
    """The cloud tasks run what was verified locally, except for the differences listed here."""

    LOCAL_ONLY = {"SPRING_CONFIG_IMPORT", "SPRING_KAFKA_BOOTSTRAP_SERVERS", "BEDS_TEST_RUN_ID"}
    CLOUD_ONLY = {"DATABASE_CA", "URGENCY_ALLOWED_ORIGINS", "PUBLIC_HOST", "APP_HOST"}
    ADDRESSES = {"SPRING_DATASOURCE_URL", "ASSIGNMENTS_BASE_URL", "URGENCY_BASE_URL", "BEDS_BASE_URL"}

    def test_cloud_tasks_match_the_verified_topology(self):
        result = subprocess.run(["docker", "compose", "--env-file", "/dev/null", "-f", str(ROOT / "compose.yaml"),
                                 "config", "--format", "json"], capture_output=True, text=True, timeout=25,
                                env={k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "URGENCY_", "BEDS_"))})
        self.assertEqual(result.returncode, 0, "Compose could not resolve the local topology")
        local = json.loads(result.stdout)["services"]
        self.assertEqual(local["db"]["image"], POSTGRES)
        for name, port in SERVICES.items():
            with self.subTest(service=name):
                task = self.resource("services", name.capitalize() + "TaskDefinition")["ContainerDefinitions"][1]
                cloud = {item["Name"]: item["Value"] for item in task.get("Environment", [])}
                expected = local[name].get("environment") or {}
                self.assertEqual(cloud.keys() - self.CLOUD_ONLY, expected.keys() - self.LOCAL_ONLY)
                for key in cloud.keys() - self.CLOUD_ONLY - self.ADDRESSES:
                    self.assertEqual(cloud[key], expected[key], key)
                mounted = {item["target"].upper().replace(".", "_").replace("-", "_")
                           for item in local[name].get("secrets", [])}
                self.assertEqual({item["Name"] for item in task.get("Secrets", [])}, mounted)
                self.assertEqual(task["PortMappings"], [{"ContainerPort": port}])
                self.assertEqual(task["User"], local[name]["user"])
                self.assertEqual(task["HealthCheck"]["Command"], local[name]["healthcheck"]["test"])


class RehearsalTest(InfrastructureCase):
    """Run the task definitions as written, in a closed network, with the public host and TLS to the database."""

    def setUp(self):
        super().setUp()
        self.project = "infra" + secrets.token_hex(6)
        self.environment = dict(os.environ)
        self.keys = {name: secrets.token_hex(32) for name in
                     ("AppDatabaseSecret", "AssignmentsDatabaseSecret", "BedsDatabaseSecret",
                      "AppToken", "AssignmentsToken", "BedsToken", "admin")}
        self.containers, self.volumes = [], []
        self.addCleanup(self.clean)
        self.docker("network", "create", "--internal", "--subnet", "10.42.0.0/24", self.project)

    def clean(self):
        for kind, names in (("container", self.containers), ("volume", self.volumes), ("network", [self.project])):
            for name in names:
                force = ["-fv"] if kind == "container" else []
                subprocess.run(["docker", kind, "rm", *force, name], capture_output=True, timeout=60)

    def docker(self, *args, data="", env=None, expect_error=False, timeout=60):
        result = subprocess.run(["docker", *args], input=data, capture_output=True, text=True, timeout=timeout,
                                env={**self.environment, **(env or {})})
        output = result.stdout + result.stderr
        self.assertFalse(any(key in output for key in self.keys.values()), "Credential disclosure")
        self.assertEqual(result.returncode != 0, expect_error, f"docker {args[0]}: {output[-1500:]}")
        return result.stdout

    def resolve(self, node):
        """Evaluate the few intrinsic functions used by the container definitions."""
        if isinstance(node, list):
            return [self.resolve(item) for item in node]
        if not isinstance(node, dict):
            return node
        if len(node) == 1:
            (name, value), = node.items()
            if name == "Ref":
                return self.values[value]
            if name == "Fn::ImportValue":
                return self.values[value]
            if name == "Fn::GetAtt":
                return self.values[".".join(value)]
            if name == "Fn::Join":
                return value[0].join(self.resolve(value[1]))
            if name == "Fn::If":
                return self.resolve(value[2])  # No optional parameter is set in the rehearsal.
            if name == "Fn::Sub":
                text, extra = value if isinstance(value, list) else (value, {})
                extra = {key: self.resolve(item) for key, item in extra.items()}
                return re.sub(r"\$\{([^}]+)\}", lambda match: str({**self.values, **extra}[match[1]]), text)
        return {key: self.resolve(item) for key, item in node.items()}

    def volume(self, name):
        self.volumes.append(f"{self.project}-{name}")
        self.docker("volume", "create", self.volumes[-1])
        return self.volumes[-1]

    def run_task(self, template, name, alias, image, wait=True):
        """Start the init container and then the service, as the task definition orders."""
        task = self.resolve(self.resource(template, name)["ContainerDefinitions"])
        volume = self.volume(alias)
        for container in task:
            essential = container["Essential"]
            label = f"{self.project}-{alias}" + ("" if essential else "-init")
            env = {item["Name"]: item["Value"] for item in container.get("Environment", [])}
            # The managed administrator secret is a document: the reference names its field.
            env.update({item["Name"]: item["ValueFrom"].removesuffix(":password::") for item in container.get("Secrets", [])})
            self.containers.append(label)
            # volume-nocopy leaves the empty directory owned by root that a Fargate task receives.
            detached = ["--detach"] if essential and wait else []
            self.docker("run", *detached, "--name", label, "--pull=never", "--user", container["User"],
                        *(["--read-only"] if container["ReadonlyRootFilesystem"] else []),
                        *[f"--cap-drop={item}" for item in container["LinuxParameters"]["Capabilities"]["Drop"]],
                        "--network", self.project, "--network-alias", alias + ".urgency.internal", "--memory", "1g",
                        "--mount", f"type=volume,src={volume},dst=/tmp,volume-nocopy",
                        *[part for key in env for part in ("--env", key)],
                        "--entrypoint", container["EntryPoint"][0], image,
                        *container["EntryPoint"][1:], *container["Command"], env=env, timeout=90)
        if not wait:
            for label in (f"{self.project}-{alias}", f"{self.project}-{alias}-init"):
                self.docker("container", "rm", "-fv", label)
            return
        probe = task[-1]["HealthCheck"]["Command"]
        self.assertEqual(probe[0], "CMD")
        self.await_success(f"{self.project}-{alias}", probe[1:])

    def await_success(self, container, command, limit=120):
        deadline = time.monotonic() + limit
        while True:
            result = subprocess.run(["docker", "exec", container, *command], capture_output=True, timeout=30)
            if result.returncode == 0:
                return
            running = self.docker("container", "inspect", "--format", "{{.State.Running}}", container).strip()
            if running != "true" or time.monotonic() > deadline:
                logs = subprocess.run(["docker", "logs", "--tail", "40", container], capture_output=True, text=True, timeout=30)
                text = logs.stdout + logs.stderr
                for key in self.keys.values():
                    text = text.replace(key, "[redacted]")
                self.fail(f"{container} is not healthy: {text}")
            time.sleep(1)

    def request(self, container, host, path, method="GET"):
        output = self.docker("exec", f"{self.project}-{container}", "curl", "-sS", "--max-time", "20", "-X", method,
                             "-H", "Host: " + host, "-w", "\n%{http_code}", "http://127.0.0.1:8080" + path)
        body, code = output.rsplit("\n", 1)
        return int(code), body

    def start_database(self):
        """A private server that only accepts TLS and an administrator without superuser, like the managed one."""
        certificates, name = self.volume("certificates"), f"{self.project}-db"
        self.docker("run", "--rm", "--pull=never", "--network=none", "--user", "0:0", "-v", certificates + ":/certs",
                    "--entrypoint", "sh", POSTGRES, "-ec",
                    "cd /certs && openssl req -x509 -newkey rsa:2048 -nodes -days 2 -keyout server.key -out server.crt "
                    f"-subj /CN={DATABASE_HOST} -addext subjectAltName=DNS:{DATABASE_HOST}"
                    " && chown postgres server.key server.crt && chmod 0600 server.key")
        authority = self.docker("run", "--rm", "--pull=never", "--network=none", "-v", certificates + ":/certs:ro",
                                "--entrypoint", "base64", POSTGRES, "-w0", "/certs/server.crt").strip()
        self.containers.append(name)
        self.docker("run", "--detach", "--name", name, "--pull=never", "--network", self.project,
                    "--network-alias", DATABASE_HOST, "-v", certificates + ":/certs:ro", "--env", "POSTGRES_PASSWORD",
                    POSTGRES, "-c", "ssl=on", "-c", "ssl_cert_file=/certs/server.crt", "-c", "ssl_key_file=/certs/server.key",
                    env={"POSTGRES_PASSWORD": self.keys["admin"]})
        self.await_success(name, ["pg_isready", "-h", "127.0.0.1", "-U", "postgres"])
        self.docker("exec", "-i", name, "sh", "-ec",
                    'sed -i "s/^host all all all/hostssl all all all/" "$PGDATA/pg_hba.conf"; '
                    'grep -q "^hostssl all all all scram-sha-256" "$PGDATA/pg_hba.conf"; '
                    'exec psql -Xq -v ON_ERROR_STOP=1 -U postgres',
                    data=f"SELECT pg_reload_conf() \\g /dev/null\n"
                         f"CREATE ROLE urgency_admin LOGIN CREATEROLE CREATEDB PASSWORD '{self.keys['admin']}';\n"
                         "CREATE DATABASE urgency OWNER urgency_admin;\n")
        return authority

    def sql(self, query):
        return self.docker("exec", f"{self.project}-db", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                           "-d", "urgency", "-c", query).split()

    def test_scn_015_rehearsal_of_the_published_tasks(self):
        built = subprocess.run(["bash", str(ROOT / "scripts/build-images.sh")], capture_output=True, text=True, timeout=300)
        self.assertEqual(built.returncode, 0, "The images could not be built")
        authority = self.start_database()
        self.values = {
            "AWS::Region": "us-east-1", "AWS::Partition": "aws", "AWS::URLSuffix": "amazonaws.com",
            "DatabaseCaCertificate": authority, "Database.Endpoint.Address": DATABASE_HOST,
            "Database.MasterUserSecret.SecretArn": self.keys["admin"], "urgency-demo-PublicHost": PUBLIC_HOST,
            "ProbeImageDigest": DIGEST, "ProvisionImageDigest": DIGEST,
            **{name.capitalize() + "ImageDigest": DIGEST for name in SERVICES},
            **{f"urgency-demo-{name}Repository": name for name in ("Web", "App", "Assignments", "Beds", "Postgres")},
            **{name: name for group in ("services", "probe") for name in self.bundle[group]["Resources"]
               if name not in self.keys},
            **self.keys,
        }

        for attempt in range(2):
            with self.subTest("Provision can be repeated", attempt=attempt):
                self.run_task("services", "ProvisionTaskDefinition", f"provision{attempt}", POSTGRES, wait=False)
        owners = self.sql("SELECT nspname || ':' || pg_get_userbyid(nspowner) FROM pg_namespace "
                          "WHERE nspname IN ('urgency','assignments','beds') ORDER BY 1")
        self.assertEqual(owners, ["assignments:assignments_app", "beds:beds_app", "urgency:urgency_app"])

        for name in (*BACKENDS, "web"):
            self.run_task("services", name.capitalize() + "TaskDefinition", name, f"urgency-{name}:local")
        # Every session of the services reached the database through a verified TLS connection.
        encrypted = self.sql("SELECT DISTINCT usename || ':' || ssl FROM pg_stat_ssl JOIN pg_stat_activity USING (pid) "
                             "WHERE usename LIKE '%\\_app' ORDER BY 1")
        self.assertEqual(encrypted, ["assignments_app:true", "beds_app:true", "urgency_app:true"])

        self.assertEqual(self.request("web", PUBLIC_HOST, "/api/v1/health"), (200, '{"status":"ok"}'))
        code, page = self.request("web", PUBLIC_HOST, "/")
        self.assertEqual(code, 200)
        self.assertIn("<html", page.lower())
        address = self.docker("container", "inspect", "--format",
                              "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", f"{self.project}-web").strip()
        self.assertEqual(self.request("web", f"{address}:8080", "/healthz")[0], 200, "Balancer health check")
        for host in ("localhost:8080", "rebind.example", "app.urgency.internal:8080", PUBLIC_HOST + ".rebind.example"):
            with self.subTest("Unpublished host", host=host):
                self.assertEqual(self.request("web", host, "/")[0], 421)
        for path in ("/actuator/health", "/internal/v1/assignments", "/estado"):
            with self.subTest("Private route", path=path):
                self.assertIn(self.request("web", PUBLIC_HOST, path)[0], (403, 404))

        self.run_task("probe", "ProbeTaskDefinition", "probe", "urgency-web:local")
        for method, path in (("GET", "/"), ("GET", "/api/v1/probe?x=1"), ("POST", "/api/v1/probe")):
            with self.subTest("Connectivity probe", method=method, path=path):
                code, body = self.request("probe", PUBLIC_HOST, path, method)
                self.assertEqual(code, 200)
                self.assertEqual(json.loads(body) | {"scheme": ""},
                                 {"probe": "urgency", "method": method, "uri": path, "host": PUBLIC_HOST, "scheme": ""})

        own = {}
        for name in SERVICES:
            repository, digest = self.bundle["plan"]["images"][name]["base"][0].split("@")
            base = self.metadata(repository.split(":")[0] + "@" + digest)
            added = self.metadata(f"urgency-{name}:local") - base
            self.assertTrue(base and added, f"No metadata to compare for {name}")
            own[name] = "\n".join(sorted(added))
        self.assertEqual(self.validator.identity_problems(own, []), [])

    def metadata(self, image):
        config = json.loads(self.docker("image", "inspect", image))[0]["Config"]
        history = self.docker("image", "history", "--no-trunc", "--format", "{{.CreatedBy}}", image)
        return {*(config.get("Env") or []), *(f"{k}={v}" for k, v in (config.get("Labels") or {}).items()),
                *history.splitlines()}


if __name__ == "__main__":
    unittest.main()
