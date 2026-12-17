"""SCN-015: private and reversible cloud publication, checked without network, account or credentials."""

import copy
from datetime import datetime, timedelta, timezone
import importlib.util
import inspect
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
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

    def review(self, *arguments, files=None):
        """Use the command line as the guide does. FOLDER is a private directory that holds the given documents."""
        with tempfile.TemporaryDirectory(prefix="infra-") as private:
            for name, content in (files or {}).items():
                (Path(private) / name).write_text(content if isinstance(content, str) else json.dumps(content))
            result = subprocess.run([sys.executable, "-B", str(INFRA / "validate.py"),
                                     *[item.replace("FOLDER", private) for item in arguments]],
                                    capture_output=True, text=True, timeout=30)
        self.assertNotIn("Traceback", result.stderr, "An invalid document needs a message, not a trace")
        return result.returncode, result.stderr

    def setUp(self):
        self.assertIsNotNone(self.validator, "Missing offline validator infra/validate.py")

    def resource(self, template, name):
        return self.bundle[template]["Resources"][name]["Properties"]

    def assert_rejected(self, template, path, value, expected):
        bundle = copy.deepcopy(self.bundle)
        try:
            edit(bundle[template], path, value)
        except (KeyError, IndexError, TypeError):
            self.fail(f"{template}: {path} does not exist, so '{expected}' cannot be enforced")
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

        def rate(name, rest=""):
            return f"rates|{[*(item['item'] for item in self.bundle['plan']['rates']), name].index(name)}{rest}"
        url = self.resource("services", "AppTaskDefinition")["ContainerDefinitions"][1]["Environment"]
        place = [item["Name"] for item in url].index("SPRING_DATASOURCE_URL")
        address, sources = url[place]["Value"]["Fn::Sub"]
        database_url = container("App", f"Environment|{place}|Value")
        admin = [item["Name"] for item in
                 self.resource("services", "ProvisionTaskDefinition")["ContainerDefinitions"][1]["Environment"]]
        statement = resource("AppExecutionRole", "Policies|0|PolicyDocument|Statement|{}")
        grant = self.resource("services", "AppExecutionRole")["Policies"][0]["PolicyDocument"]["Statement"][1]
        command = self.resource("services", "AppTaskDefinition")["ContainerDefinitions"][1]["Command"][0]["Fn::Join"][1]
        cases = (
            # The budget follows the approved phase and the worst case of the public address fits in it.
            ("plan", "phases|ENT-00|budgetUsd", 45, "budget"),
            ("foundation", "Parameters|MonthlyLimitUsd|Default", 45, "budget"),
            ("network", resource("Stage", "RouteSettings|GET /assets/{proxy+}|ThrottlingRateLimit"), 25, "throttling"),
            ("network", resource("Stage", "RouteSettings|POST /api/v1/{proxy+}"), REMOVED, "throttling"),
            ("network", "Resources|Stage|DependsOn", REMOVED, "throttling"),
            ("plan", "traffic|routes|GET /api/v1/{proxy+}|requestsPerSecond", 25, "worst case"),
            ("plan", "traffic|routes|GET /assets/{proxy+}|responseKb", 9000, "worst case"),
            ("plan", rate("snapshot-gb-month", "|units|ENT-04"), 0, "usage"),
            ("plan", rate("restored-database-hour"), REMOVED, "leaves out"),
            ("plan", rate("certificate-dns-zone"), REMOVED, "leaves out"),
            ("services", resource("AppService", "NetworkConfiguration|AwsvpcConfiguration|Subnets"),
             [{"Fn::ImportValue": "urgency-demo-SubnetA"}, {"Fn::ImportValue": "urgency-demo-SubnetB"}], "one zone"),
            ("services", resource("Database", "AvailabilityZone"), "us-east-1b", "one zone"),
            # The published name can be adjusted only through its parameter.
            ("services", "Parameters|PublicHost|AllowedPattern", ".*", "published name"),
            ("services", "Parameters|PublicHost|Default", "anything.example", "published name"),
            ("services", container("Web", "Environment|0|Value"), "anything.example", "PUBLIC_HOST"),
            ("network", resource("Vpc", "CidrBlock"), "10.9.0.0/24", "health check"),
            # The server of the database is always verified against the given authority.
            *(("services", database_url, {"Fn::Sub": [address.replace("verify-full", mode), sources]}, "database TLS")
              for mode in ("require", "prefer", "verify-ca", "disable")),
            ("services", database_url, {"Fn::Sub": [address.split("&sslrootcert")[0], sources]}, "database TLS"),
            ("services", database_url, {"Fn::Sub": [address + "&sslfactory=org.postgresql.ssl.NonValidatingFactory", sources]},
             "database TLS"),
            ("services", container("Provision", f"Environment|{admin.index('PGSSLMODE')}|Value"), "require", "database TLS"),
            ("services", container("Provision", f"Environment|{admin.index('PGSSLROOTCERT')}"), REMOVED, "database TLS"),
            ("services", container("App", "Command|0|Fn::Join|1"), command[1:], "database TLS"),
            # Permissions: exact actions on exact resources, however they are written.
            ("services", statement.format("1|Action"), ["ecr:BatchGetImage", "ecr:*"], "least privilege"),
            ("services", statement.format("1|Resource"), [grant["Resource"], "*"], "least privilege"),
            ("services", statement.format("1"), {"Effect": "Allow", "NotAction": "iam:*", "Resource": grant["Resource"]},
             "least privilege"),
            ("services", statement.format("1"), {"Effect": "Allow", "Action": grant["Action"], "NotResource": "none"},
             "least privilege"),
            ("services", statement.format("1|Resource"), {"Fn::Sub": "arn:${AWS::Partition}:ecr:*:*:repository/*"}, "least privilege"),
            ("services", statement.format("3|Resource"), {"Fn::Join": ["", ["arn:aws:secretsmanager:", "*"]]}, "least privilege"),
            ("network", resource("StorageEndpoint", "PolicyDocument|Statement|0|NotPrincipal"), "none", "storage endpoint"),
            # Clear variables come from a closed list, whatever their name.
            *(("services", container("App", "Environment|0"), {"Name": name, "Value": "synthetic"}, "credential")
              for name in ("DB_PASS", "API_KEY", "SETTINGS")),
            ("services", container("Assignments", "Environment|0"),
             {"Name": "BEDS_BASE_URL", "Value": "http://user:synthetic" + "@" + "beds.urgency.internal:8081"}, "BEDS_BASE_URL"),
            ("services", database_url, {"Fn::Sub": [address + "&password=synthetic", sources]}, "database TLS"),
            ("services", container("App", "Command|0|Fn::Join|1"), [*command[:-1], "export DB_PASS=x", command[-1]], "start"),
            ("services", container("App", "Image|Fn::Sub|1|Repository"), "registry.example/urgency-app", "repository"),
            ("services", container("App", "Image|Fn::Sub|1|Repository"), {"Fn::ImportValue": "urgency-demo-BedsRepository"}, "repository"),
            ("services", resource("AppTaskDefinition", "RuntimePlatform|CpuArchitecture"), "ARM64", "platform"),
            # Nothing outside the reviewed sections, functions and copies.
            ("restore", "Resources|RestoredDatabase|Condition", REMOVED, "wait for a snapshot"),
            ("restore", "Resources|RestoredDatabase|Condition", "Unknown", "condition"),
            ("restore", resource("CheckExecutionRole", "Policies|0|PolicyDocument|Statement|3|Resource|0"),
             {"Fn::ImportValue": "urgency-demo-WebGroup"}, "least privilege"),
            ("services", "Transform", "AWS::Serverless-2016-10-31", "section"),
            ("network", "Mappings", {"Zones": {}}, "section"),
            ("services", resource("AppLogs", "Fn::Transform"), {"Name": "AWS::Include"}, "function"),
            ("services", resource("AppLogs", "LogGroupName"), "{{resolve:ssm:name}}", "dynamic"),
            ("services", resource("Database", "DBSnapshotIdentifier"), "copy", "snapshot"),
            ("network", resource("LogsEndpoint", "ServiceName"), {"Fn::Sub": "com.amazonaws.${AWS::Region}.sts"}, "endpoint"),
            ("services", "Resources|AppLogs|DeletionPolicy", "Retain", "left behind"),
            ("foundation", "Resources|WebRepository|UpdateReplacePolicy", "Retain", "left behind"),
            ("services", "Resources|AppLogs|Metadata", {"note": "x"}, "section"),
            ("sizes", "services", 51201, "too large"),
            ("recipes", "app", 'FROM x\nEXPOSE 8080\nENTRYPOINT java -jar service.jar\n', "start"),
            ("recipes", "beds", 'FROM x\nEXPOSE 8081\nCMD ["java"]\n', "start"),
            ("recipes", "web", 'FROM x\nEXPOSE 8080\nENTRYPOINT ["sh"]\n', "start"),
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
            ("network", resource("Stage", "DefaultRouteSettings|ThrottlingRateLimit"), 25, "throttling"),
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
            ("plan", rate("fargate-vcpu", "|units|ENT-04"), 1, "usage"),
            ("plan", "phases|ENT-00|limitClp", 10, "estimate"),
            ("plan", "images|app|base", [], "base image"),
        )
        for template, path, value, expected in cases:
            with self.subTest(template=template, path=path):
                self.assert_rejected(template, path, value, expected)

    def test_scn_015_costs_have_a_limit_in_pesos(self):
        plan = self.bundle["plan"]
        self.assertIn("traffic", plan, "The worst case of the public address is not estimated")
        guide = (ROOT / "docs/aws.md")
        self.assertTrue(guide.is_file(), "Missing publication guide docs/aws.md")
        rows = [[cell.strip() for cell in line.strip("|").split("|")] for line in guide.read_text().splitlines() if line.startswith("|")]
        rates = {rate["item"]: rate["usd"] for rate in plan["rates"]}
        for name, phase in plan["phases"].items():
            with self.subTest(phase=name):
                # Independent sums, so that a formula error does not validate itself.
                hours, pesos = phase["hours"], (1 + plan["taxPercent"]["value"] / 100) * plan["clpPerUsd"]["value"]
                usual = sum(rate["usd"] * rate["units"][name] * {"hour": hours, "month": hours / 730, "total": 1}[rate["basis"]]
                            for rate in plan["rates"])
                calls = sent = received = metered = 0
                for route in plan["traffic"]["routes"].values():
                    number = route["requestsPerSecond"] * hours * 3600 + route["burst"]
                    calls += number
                    sent += number * route["responseKb"] / 1e6
                    received += number * route["requestKb"] / 1e6
                    metered += number * max(1, math.ceil(route["requestKb"] / 512), math.ceil(route["responseKb"] / 512)) / 1e6
                units = {rate["item"]: rate["units"][name] for rate in plan["rates"]}
                worst = usual + rates["outbound-gb"] * (sent - units["outbound-gb"]) \
                    + rates["api-million-requests"] * (metered - units["api-million-requests"]) \
                    + rates["log-gb"] * calls * plan["traffic"]["logKb"] / 1e6 \
                    + rates["load-balancer-capacity"] * hours * (max(1, (sent + received) / hours) - 1)
                self.assertAlmostEqual(self.validator.estimate_clp(plan, name), usual * pesos, delta=1)
                self.assertAlmostEqual(self.validator.worst_clp(plan, name), worst * pesos, delta=1)
                self.assertLess(usual, worst)
                self.assertLessEqual(worst * pesos, phase["limitClp"])
                self.assertLessEqual(phase["budgetUsd"] * plan["clpPerUsd"]["value"], phase["limitClp"])
                row = next((cells for cells in rows if cells[0].startswith(name + ",") and len(cells) == 6), None)
                self.assertIsNotNone(row, f"No cost row for {name}")
                amounts = [f"{round(value * pesos):,} CLP".replace(",", ".") for value in (usual, worst)]
                self.assertEqual(row[1:], [f"{hours} horas", *amounts, f"{phase['limitClp']:,} CLP".replace(",", "."),
                                           f"{phase['budgetUsd']} USD"], "The guide and the plan disagree")
        for rate in (*plan["rates"], plan["clpPerUsd"], plan["taxPercent"], plan["internalNameUsd"]):
            self.assertIs(rate["confirmed"], False, "A price without evidence is an assumption")
            self.assertTrue(rate["source"])

    def approval(self, phase="ENT-00", **changes):
        start = datetime.now(timezone(timedelta(hours=-3))).replace(microsecond=0) + timedelta(hours=1)
        return {"phase": phase, "approvedOn": (start - timedelta(hours=1)).date().isoformat(),
                "limitClp": self.bundle["plan"]["phases"][phase]["limitClp"],
                "budgetUsd": self.bundle["plan"]["phases"][phase].get("budgetUsd"), "internalName": "owned",
                "startsAt": start.isoformat(), "retireAt": (start + timedelta(hours=3)).isoformat(), "clpPerUsd": 950,
                "taxPercent": 19, "usd": {rate["item"]: rate["usd"] for rate in self.bundle["plan"]["rates"]}, **changes}

    def phase(self, approval, phase=None, **changes):
        """Review an approval together with the parameters that would be applied."""
        phase = phase or approval["phase"]
        values = {
            "foundation": {"AlertAddress": "demo" + "@" + "example.test", "MonthlyLimitUsd": str(approval.get("budgetUsd"))},
            "network": {"AvailabilityZoneA": "us-east-1a", "AvailabilityZoneB": "us-east-1b", "StoragePrefixListId": "pl-0123abcd",
                        "InternalCertificateArn": "issued-certificate", "InternalServerName": "demo.example.test"},
            "probe": {"ProbeImageDigest": DIGEST},
            "services": {**{name + "ImageDigest": DIGEST for name in ("Web", "App", "Assignments", "Beds", "Provision")},
                         "DatabaseCaCertificate": "A" * 1200}}
        for stack in values.values():
            stack["RetireBy"] = str(approval.get("retireAt"))[:10]
        for name, value in changes.items():
            stack, key = name.split("_")
            values[stack][key] = value
        files = {name + ".json": [{"ParameterKey": key, "ParameterValue": value} for key, value in stack.items() if value is not None]
                 for name, stack in values.items() if name in self.bundle["plan"]["phases"][phase]["stacks"]}
        return self.review("--phase", phase, "--approval", "FOLDER/approval", "--parameters", "FOLDER",
                           files={**files, "approval": approval})

    def test_ent_00_needs_its_own_authorization(self):
        for name in ("ENT-00", "ENT-04"):
            self.assertEqual(self.phase(self.approval(name)), (0, ""), f"A complete approval of {name} must be enough")
            code, text = self.review("--phase", name)
            self.assertEqual((code, f"{name} is not authorized" in text), (1, True))
        # The connectivity trial must not authorize the publication.
        code, text = self.phase(self.approval(), "ENT-04")
        self.assertEqual((code, "ENT-04 is not authorized" in text), (1, True))

        usual = self.approval()
        later = (datetime.fromisoformat(usual["startsAt"]) + timedelta(days=30)).isoformat()
        past = (datetime.fromisoformat(usual["startsAt"]) - timedelta(days=3)).isoformat()
        ended = (datetime.fromisoformat(usual["startsAt"]) - timedelta(days=3, hours=-3)).isoformat()
        cases = [({"usd": {}}, "price"), ({"limitClp": 1}, "limit"), ({"limitClp": 10**9}, "limit"),
                 ({"usd": {**usual["usd"], "load-balancer": 5}}, "limit"),
                 # The budget belongs to the approved phase, also when the confirmed rate is higher.
                 ({"budgetUsd": 40}, "budget"), ({"clpPerUsd": 1200}, "budget"), ({"budgetUsd": None}, "budgetUsd"),
                 ({"approvedOn": "2020-01-02"}, "valid"), ({"approvedOn": later[:10]}, "valid"),
                 ({"approvedOn": past[:10], "startsAt": past, "retireAt": ended}, "valid"),
                 ({"retireAt": later}, "retirement"), ({"retireAt": past}, "retirement"),
                 ({"startsAt": usual["startsAt"][:19]}, "startsAt"), ({"retireAt": "soon"}, "retireAt"),
                 ({"internalName": None}, "internalName"), ({"internalName": "registered"}, "registrationClp"),
                 ({"limitClp": "5000"}, "limitClp"), ({"clpPerUsd": True}, "clpPerUsd"), ({"taxPercent": -1}, "taxPercent")]
        cases += [({"usd": {**usual["usd"], "fargate-vcpu": price}}, "fargate-vcpu")
                  for price in (0, -1, True, "0.04", None, float("nan"), float("inf"))]
        for changes, expected in cases:
            with self.subTest(changes=changes):
                code, text = self.phase({**usual, **changes})
                self.assertEqual((code, expected in text), (1, True), text)
        self.assertEqual(self.phase(self.approval(internalName="registered", registrationClp=20000)), (0, ""))
        self.assertEqual(self.phase(self.approval(internalName="http"), network_InternalTransport="http"), (0, ""))

    def test_parameters_must_match_the_approval(self):
        for changes, expected in (({"foundation_MonthlyLimitUsd": "40"}, "MonthlyLimitUsd"), ({"probe_RetireBy": "2099-01-01"}, "RetireBy"),
                                  ({"network_InternalTransport": "http"}, "InternalTransport"),
                                  ({"probe_ProbeImageDigest": None}, "ProbeImageDigest"), ({"probe_Extra": "x"}, "Extra"),
                                  ({"probe_ProbeImageDigest": "latest"}, "ProbeImageDigest")):
            with self.subTest(changes=changes):
                code, text = self.phase(self.approval(), **changes)
                self.assertEqual((code, expected in text), (1, True), text)
        code, text = self.phase(self.approval(), foundation_AlertAddress="private value")
        self.assertEqual((code, "AlertAddress" in text, "private value" in text), (1, True, False))
        code, text = self.review("--phase", "ENT-00", "--approval", "FOLDER/approval", files={"approval": self.approval()})
        self.assertEqual((code, "parameters" in text), (1, True))

    def test_invalid_documents_get_a_message(self):
        release = {"commit": "b" * 40, "images": {}, "first": True}
        for arguments, content in (
                (("--phase", "ENT-00", "--approval", "FOLDER/input"), "{"), (("--phase", "ENT-00", "--approval", "FOLDER/input"), "[]"),
                (("--phase", "ENT-00", "--approval", "FOLDER/input"), '"ENT-00"'), (("--phase", "ENT-00", "--approval", "FOLDER/missing"), ""),
                (("--phase", "ENT-00", "--approval", "FOLDER/input"), {**self.approval(), "usd": [1]}),
                (("--release", "FOLDER/input"), "[]"), (("--release", "FOLDER/missing"), ""), (("--release", "FOLDER/input"), b"\xff".decode("latin-1")),
                (("--release", "FOLDER/input"), {**release, "images": ["web"]}), (("--release", "FOLDER/input"), {**release, "images": {"web": "x"}}),
                (("--release", "FOLDER/input"), {**release, "images": {"web": {"digest": 1, "scan": []}}}),
                (("--release", "FOLDER/input"), {**release, "first": None, "previous": "x"}),
                (("--identity", "--terms", "FOLDER/missing"), "")):
            with self.subTest(arguments=arguments, content=content):
                code, text = self.review(*arguments, files={"input": content})
                self.assertEqual((code, bool(text.strip())), (1, True))
        # An option that would be ignored is an error: the reader would trust a check that never ran.
        for arguments in (("--approval", "FOLDER/input"), ("--parameters", "FOLDER"), ("--terms", "FOLDER/input")):
            with self.subTest(arguments=arguments):
                self.assertEqual(self.review(*arguments, files={"input": "{}"})[0], 2)
        for path, value in (("network|Resources|Stage|Properties", None), ("services|Resources", []), ("plan|phases", {}),
                            ("foundation|Parameters", {}), ("services|Resources|AppTaskDefinition|Properties|ContainerDefinitions", "x")):
            with self.subTest(path=path):
                bundle = copy.deepcopy(self.bundle)
                edit(bundle, path, value)
                try:
                    self.assertTrue(self.validator.problems(bundle))
                except (KeyError, IndexError, TypeError, AttributeError, ValueError) as error:
                    self.fail(f"A malformed definition stops the review with {type(error).__name__}")

    def test_scn_015_release_needs_scans_and_a_way_back(self):
        names = (*SERVICES, "provision")
        digests = {name: f"sha256:{number:064x}" for number, name in enumerate(names, 1)}
        scan = {"status": "COMPLETE", "critical": 0, "high": 0, "medium": 0}
        release = {"commit": "b" * 40,
                   "images": {name: {"digest": digests[name], "platform": "linux/amd64", "scan": dict(scan)} for name in names},
                   "previous": {"commit": "c" * 40, "images": digests, "snapshot": "urgency-before-update"}}
        self.assertEqual(self.validator.release_problems(release), [])
        self.assertEqual(self.validator.release_problems({**release, "previous": None, "first": True}), [])
        cases = (("commit", "main", "commit"), ("previous", None, "previous"),
                 ("previous|images|app", REMOVED, "previous"), ("previous|snapshot", "", "snapshot"),
                 ("previous|snapshot", True, "snapshot"), ("previous|commit", "b" * 40, "previous"),
                 ("images|beds", REMOVED, "images"), ("images|app|digest", "latest", "digest"),
                 ("images|app|digest", digests["web"], "digest"),
                 ("images|app|platform", "linux/arm64", "platform"), ("images|app|platform", REMOVED, "platform"),
                 ("images|app|scan|status", "IN_PROGRESS", "scan"), ("images|app|scan|critical", 1, "critical"),
                 # A count is a whole number: neither a logical value nor a missing one.
                 *((f"images|app|scan|{level}", value, level) for level in ("critical", "high", "medium")
                   for value in (False, None, "0", 0.0, -1, REMOVED)),
                 ("images|app|scan|high", 2, "high"), ("images|app|scan|medium", 3, "medium"))
        for path, value, expected in cases:
            with self.subTest(path=path, value=value):
                changed = copy.deepcopy(release)
                edit(changed, path, value)
                self.assertTrue(any(expected in line for line in self.validator.release_problems(changed)))
        for level in ("high", "medium"):
            with self.subTest("Recorded decision", level=level):
                changed = copy.deepcopy(release)
                changed["images"]["app"]["scan"].update({level: 2, level + "Accepted": True})
                self.assertEqual(self.validator.release_problems(changed), [])
                changed["images"]["app"]["scan"][level + "Accepted"] = "yes"
                self.assertTrue(self.validator.release_problems(changed))
        changed = copy.deepcopy(release)
        del changed["images"]["app"]["scan"]["high"]
        changed["images"]["app"]["scan"]["highAccepted"] = True
        self.assertTrue(self.validator.release_problems(changed), "A decision without its count")

    def test_scn_015_published_texts_carry_no_identity(self):
        # Fragments are joined here so that this file does not contain what it forbids.
        account, host = "1234" * 3, "company.example"
        samples = {
            "email address": ("someone" + "@" + host, "SOMEONE" + "@" + host.upper(), "x" + "@" + "users.noreply.github.com." + host),
            "account number": ("arn:aws:iam::" + account + ":role/x", account + ".dkr.ecr.us-east-1.amazonaws.com/web",
                               "logs-" + account, "-".join(["1234"] * 3)),
            "external domain": ("https://intranet." + host + "/x", "HTTPS://INTRANET." + host.upper(), "https://localhost." + host,
                                "https://127.0.0.1." + host, "https://docs.aws.amazon.com." + host, "https://localhost" + "@" + host,
                                "https://urgency.internal." + host),
            "legal name": ("Example" + " SpA", "EXAMPLE" + " SPA", "EXAMPLE" + " LTDA", "Example" + " S.A.", "Example, " + "Inc."),
            "host path": ("/ho" + "me/someone/x",), "access key": ("AK" + "IA" + "ABCDEFGH" * 2,),
            "private term 1": ("a Private Term here",)}
        for kind, values in samples.items():
            for sample in values:
                with self.subTest(kind=kind, sample=sample):
                    found = self.validator.identity_problems({"sample": f"one\n{sample} two"}, ["private term"])
                    self.assertIn(f"sample:2: {kind}", found)
                    self.assertNotIn(sample, " ".join(found), "The report must not repeat what it found")
        harmless = ("https://docs.aws.amazon.com/x http://127.0.0.1:8080/ http://localhost:8080 http://app.urgency.internal:8080 "
                    "1+x" + "@" + "users.noreply.github.com sha256:" + "1" * 64 + " 550e8400-e29b-41d4-a716-" + "4466" * 3 + " Una vista limitada")
        self.assertEqual(self.validator.identity_problems({"sample": harmless}, []), [])
        texts = {str(path.relative_to(ROOT)): path.read_text()
                 for path in sorted(INFRA.iterdir()) if path.is_file()}
        texts.update({name: (ROOT / name).read_text() for name in ("docs/aws.md", "docs/security/OPS-002-controls.md")})
        self.assertEqual(self.validator.identity_problems(texts, []), [])

    def commit(self, root, message, author="demo" + "@" + "users.noreply.github.com"):
        environment = {"PATH": os.environ["PATH"], "HOME": str(root), "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
                       **{f"GIT_{role}_{field}": value for role in ("AUTHOR", "COMMITTER")
                          for field, value in (("NAME", "Demo"), ("EMAIL", author))}}
        for arguments in (("init", "-q"), ("add", "."), ("commit", "-q", "--allow-empty", "-m", message)):
            result = subprocess.run(["git", "-C", str(root), *arguments], capture_output=True, text=True, env=environment, timeout=20)
            self.assertEqual(result.returncode, 0, f"git {arguments[0]}: {result.stderr}")

    def test_scn_015_history_carries_no_identity(self):
        private = "someone" + "@" + "company.example"
        noreply = "demo" + "@" + "users.noreply.github.com"

        def tracked(root):
            (root / "notes.txt").write_text("first line\n" + private + "\n")
            self.commit(root, "docs: add notes")

        def removed(root):
            tracked(root)
            (root / "notes.txt").unlink()
            self.commit(root, "docs: drop notes")

        def renamed(root):
            (root / "Secret-Place.txt").write_text("nothing\n")
            self.commit(root, "docs: add a file")
        cases = {"clean": (lambda root: None, None), "tracked file": (tracked, "notes.txt:2: email address"),
                 "removed file": (removed, "notes.txt:2: email address"),
                 "message": (lambda root: self.commit(root, "docs: write to " + private), "email address"),
                 "author": (lambda root: self.commit(root, "docs: note", private), "email address"),
                 "private term": (lambda root: self.commit(root, "docs: visit the secret-place"), "private term 1"),
                 "path": (renamed, "private term 1")}
        for name, (change, expected) in cases.items():
            with self.subTest(name), tempfile.TemporaryDirectory(prefix="infra-") as folder:
                root = Path(folder) / "demo"
                shutil.copytree(INFRA, root / "infra", ignore=shutil.ignore_patterns("__pycache__"))
                for service in SERVICES:
                    (root / service).mkdir()
                    shutil.copy(ROOT / service / "Dockerfile", root / service)
                self.commit(root, "chore: start")
                change(root)
                (Path(folder) / "terms").write_text("\nSecret-Place\n")
                result = subprocess.run([sys.executable, "-B", str(root / "infra/validate.py"), "--identity", "--terms",
                                         str(Path(folder) / "terms")], capture_output=True, text=True, timeout=30)
                self.assertNotIn("Traceback", result.stderr)
                self.assertEqual(result.returncode, 1 if expected else 0, result.stderr)
                self.assertIn(expected or "", result.stderr)
                self.assertNotIn(private, result.stderr)
                if name == "clean":
                    self.assertIn("root", inspect.signature(self.validator.published_texts).parameters, "Only this clone can be read")
                    texts = self.validator.published_texts(root)
                    self.assertTrue({"infra/plan.json", "app/Dockerfile"} <= texts.keys())
                    self.assertTrue(any(noreply in text and "chore: start" in text for text in texts.values()))

    def test_images_for_publication_have_a_fixed_platform(self):
        for platform in (None, "linux/amd64"):
            with self.subTest(platform=platform), tempfile.TemporaryDirectory(prefix="infra-") as folder:
                root = Path(folder)
                files = {"scripts/build-images.sh": (ROOT / "scripts/build-images.sh").read_text(), "web/Dockerfile": "FROM scratch\n",
                         "web/dist/index.html": "<html>", "web/dist/assets/index.js": "0;\n",
                         "bin/docker": '#!/bin/sh\necho "$*" >> "$CALLS"\n',
                         **{f"{service}/build/libs/{service}.jar": "jar" for service in BACKENDS}}
                for name, content in files.items():
                    (root / name).parent.mkdir(parents=True, exist_ok=True)
                    (root / name).write_text(content)
                (root / "bin/docker").chmod(0o700)
                environment = {"PATH": f"{root / 'bin'}:{os.environ['PATH']}", "CALLS": str(root / "calls"),
                               **({"URGENCY_IMAGE_PLATFORM": platform} if platform else {})}
                result = subprocess.run(["bash", str(root / "scripts/build-images.sh")], capture_output=True, text=True, timeout=25,
                                        env=environment)
                self.assertEqual(result.returncode, 0, result.stderr)
                builds = [line for line in (root / "calls").read_text().splitlines() if line.startswith("build ")]
                self.assertEqual(len(builds), 4)
                self.assertEqual([line for line in builds if "--platform" in line],
                                 [line for line in builds if platform and "--platform=" + platform in line.split()])
                self.assertEqual(any("--platform" in line for line in builds), bool(platform))

    def test_probe_only_repeats_safe_characters(self):
        command = json.dumps(self.resource("probe", "ProbeTaskDefinition")["ContainerDefinitions"][1]["Command"])
        answer = command[command.index("return 200 '"):]
        for variable in ("$http_", "$request_uri", "$uri", "$args"):
            self.assertNotIn(variable, answer, "The answer repeats text of the request without a filter")

    def test_guide_can_be_followed_in_order(self):
        guide = (ROOT / "docs/aws.md").read_text()
        for order in ("aws ecr get-login-password", "docker push", "aws ecr describe-image-scan-findings", "aws ecs run-task",
                      "aws ecs describe-tasks", "aws rds create-db-snapshot", "aws rds delete-db-snapshot",
                      "URGENCY_IMAGE_PLATFORM=linux/amd64", "aws cloudformation delete-stack", "python3 infra/validate.py --phase ENT-04"):
            with self.subTest(order=order):
                self.assertIn(order, guide)
        # One creation and one removal: the stack with the alarms outlives the review of the final cost.
        self.assertEqual(len(re.findall(r"^cambio foundation CREATE", guide, re.M)), 1)
        self.assertEqual(len(re.findall(r"^retirar foundation", guide, re.M)), 1)
        teardown = guide[guide.index("## Desmontaje"):]
        self.assertIn("72 horas", teardown)
        self.assertLess(teardown.index("72 horas"), teardown.index("retirar foundation"))
        self.assertLess(teardown.index("aws rds delete-db-snapshot"), teardown.index("retirar foundation"))
        for name in ("README.md", "docs/setup.md"):
            with self.subTest(document=name):
                text = (ROOT / name).read_text()
                self.assertIn("infrastructureTest", text)
                self.assertIn("aws.md", text)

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
        self.enabled = set()
        self.project = "infra" + secrets.token_hex(6)
        self.environment = dict(os.environ)
        self.keys = {name: secrets.token_hex(32) for name in
                     ("AppDatabaseSecret", "AssignmentsDatabaseSecret", "BedsDatabaseSecret",
                      "AppToken", "AssignmentsToken", "BedsToken", "admin")}
        self.containers, self.volumes = [], []
        self.addCleanup(self.clean)
        # Same range as the private network, because web recognizes the balancer by it.
        created = subprocess.run(["docker", "network", "create", "--internal", "--subnet", self.resource("network", "Vpc")["CidrBlock"],
                                  self.project], capture_output=True, text=True, timeout=60)
        self.assertEqual(created.returncode, 0, f"The range of the private network is in use here: {created.stderr}")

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
                return self.resolve(value[1 if value[0] in self.enabled else 2])
            if name == "Fn::Sub":
                text, extra = value if isinstance(value, list) else (value, {})
                extra = {key: self.resolve(item) for key, item in extra.items()}
                return re.sub(r"\$\{([^}]+)\}", lambda match: str({**self.values, **extra}[match[1]]), text)
        return {key: self.resolve(item) for key, item in node.items()}

    def volume(self, name):
        self.volumes.append(f"{self.project}-{name}")
        self.docker("volume", "create", self.volumes[-1])
        return self.volumes[-1]

    def run_task(self, template, name, alias, image, wait=True, fails=False):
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
            output = self.docker("run", *detached, "--name", label, "--pull=never", "--user", container["User"],
                        *(["--read-only"] if container["ReadonlyRootFilesystem"] else []),
                        *[f"--cap-drop={item}" for item in container["LinuxParameters"]["Capabilities"]["Drop"]],
                        "--network", self.project, "--network-alias", alias + ".urgency.internal", "--memory", "1g",
                        "--mount", f"type=volume,src={volume},dst=/tmp,volume-nocopy",
                        *[part for key in env for part in ("--env", key)],
                        "--entrypoint", container["EntryPoint"][0], image,
                        *container["EntryPoint"][1:], *container["Command"], env=env, timeout=90,
                        expect_error=fails and essential)
        if not wait:
            for label in (f"{self.project}-{alias}", f"{self.project}-{alias}-init"):
                self.docker("container", "rm", "-fv", label)
            return output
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

    def check_copy(self):
        """Mark the database, check it as a restored copy and prove that the check notices a difference."""
        self.assertIn("CheckTaskDefinition", self.bundle["restore"]["Resources"], "Nothing can look inside a restored copy")
        attempts = iter(range(9))

        def run(fails=False, **values):
            before = {key: self.values[key] for key in values}
            self.values.update(values)
            output = self.run_task("restore", "CheckTaskDefinition", f"check{next(attempts)}", POSTGRES, wait=False, fails=fails)
            self.values.update(before)
            return output
        self.enabled = {"SnapshotGiven"}
        with self.subTest("Unmarked copy"):
            self.assertIn("urgency: differs from the mark", run(fails=True))
        self.enabled = set()
        self.assertEqual(run().count("mark correct"), 3)
        self.enabled = {"SnapshotGiven"}
        self.assertEqual(run().count("check correct"), 3)
        with self.subTest("Another mark"):
            self.assertIn("urgency: differs from the mark", run(fails=True, Sentinel="another-mark"))
        with self.subTest("Altered history"):
            self.sql("UPDATE beds.flyway_schema_history SET checksum = checksum + 1 WHERE installed_rank = 1")
            self.assertIn("beds: differs from the mark", run(fails=True))
        self.enabled = set()

    def test_scn_015_rehearsal_of_the_published_tasks(self):
        built = subprocess.run(["bash", str(ROOT / "scripts/build-images.sh")], capture_output=True, text=True, timeout=300)
        self.assertEqual(built.returncode, 0, "The images could not be built")
        authority = self.start_database()
        self.values = {
            "DatabaseHost": DATABASE_HOST, "Sentinel": "synthetic-mark", "CheckImageDigest": DIGEST, "SnapshotId": "copy",
            "RestoredDatabase.Endpoint.Address": DATABASE_HOST, "urgency-demo-DatabaseHost": DATABASE_HOST,
            **{f"urgency-demo-{name}DatabaseSecret": self.keys[name + "DatabaseSecret"] for name in ("App", "Assignments", "Beds")},
            "AWS::Region": "us-east-1", "AWS::Partition": "aws", "AWS::URLSuffix": "amazonaws.com",
            "DatabaseCaCertificate": authority, "Database.Endpoint.Address": DATABASE_HOST,
            "Database.MasterUserSecret.SecretArn": self.keys["admin"], "urgency-demo-PublicHost": PUBLIC_HOST,
            "ProbeImageDigest": DIGEST, "ProvisionImageDigest": DIGEST,
            **{name.capitalize() + "ImageDigest": DIGEST for name in SERVICES},
            **{f"urgency-demo-{name}Repository": name for name in ("Web", "App", "Assignments", "Beds", "Postgres")},
            **{name: name for group in ("services", "probe", "restore") for name in self.bundle[group]["Resources"]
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

        # The largest files are inside the size assumed by the worst case of the estimate.
        self.assertIn("traffic", self.bundle["plan"], "The worst case of the public address is not estimated")
        routes = self.bundle["plan"]["traffic"]["routes"]
        for route, files in (("GET /", [ROOT / "web/dist/index.html"]), ("GET /assets/{proxy+}", (ROOT / "web/dist/assets").iterdir())):
            with self.subTest("Size of the answers", route=route):
                self.assertLessEqual(max(path.stat().st_size for path in files), routes[route]["responseKb"] * 1000)

        with self.subTest("Name observed by the connectivity probe"):
            self.enabled, self.values["PublicHost"] = {"ObservedHost"}, "observed.example.test"
            self.run_task("services", "WebTaskDefinition", "observed", "urgency-web:local")
            self.enabled = set()
            self.assertEqual(self.request("observed", "observed.example.test", "/")[0], 200)
            self.assertEqual(self.request("observed", PUBLIC_HOST, "/")[0], 421)

        self.check_copy()

        self.run_task("probe", "ProbeTaskDefinition", "probe", "urgency-web:local")
        for method, path in (("GET", "/"), ("GET", "/api/v1/probe?x=1"), ("POST", "/api/v1/probe")):
            with self.subTest("Connectivity probe", method=method, path=path):
                code, body = self.request("probe", PUBLIC_HOST, path, method)
                self.assertEqual(code, 200)
                self.assertEqual(json.loads(body) | {"scheme": ""},
                                 {"probe": "urgency", "method": method, "uri": path, "host": PUBLIC_HOST, "scheme": ""})
        for host, path in (('a"b', "/api/v1/probe"), (PUBLIC_HOST, '/api/v1/probe?x="y'), (PUBLIC_HOST, "/api/v1/probe?x=<b>")):
            with self.subTest("The answer stays a valid document", host=host, path=path):
                code, body = self.request("probe", host, path)
                if code == 200:  # The server may refuse the request before answering.
                    answer = json.loads(body)
                    self.assertEqual("unexpected", answer["host" if host != PUBLIC_HOST else "uri"])
                else:
                    self.assertEqual(code, 400)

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
