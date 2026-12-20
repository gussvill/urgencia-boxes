"""SCN-015: one closed and reversible machine in the cloud, checked without network, account or credentials."""

import ast
import contextlib
import copy
from datetime import datetime, timedelta, timezone
import gzip
import hashlib
import http.client
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

import provider


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "qa/isolated"))

from report import Cases  # noqa: E402

REPORT = ROOT / "build/suite-reports/infrastructureTest.xml"
INFRA = ROOT / "infra"
TEMPLATES = ("foundation", "demo")
SERVICES = {"web": 8080, "app": 8080, "assignments": 8082, "beds": 8081}
BACKENDS = ("app", "assignments", "beds")
IMAGES = (*SERVICES, "postgres", "deploy")
PUBLIC_HOST = provider.PUBLIC_HOST
DIGESTS = {name: f"sha256:{number:064x}" for number, name in enumerate(IMAGES, 1)}
REMOVED = object()


def edit(document, path, value):
    """Replace, add or remove the node at a path such as Resources|Machine|Properties."""
    *parents, last = path.split("|")
    for key in parents:
        document = document[int(key) if isinstance(document, list) else key]
    if isinstance(document, list):
        last = int(last)
    if value is REMOVED:
        del document[last]
    else:
        document[last] = value


def module(name):
    """Load a file of infra/ without leaving compiled copies in the tree."""
    spec = importlib.util.spec_from_file_location("infrastructure_" + name, INFRA / f"{name}.py")
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


class InfrastructureCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.validator = module("validate") if (INFRA / "validate.py").is_file() else None
        cls.bundle = cls.validator and cls.validator.load()

    def setUp(self):
        self.assertEqual(getattr(self.validator, "TEMPLATES", None), TEMPLATES, "The definition of a single machine is missing")

    def review(self, *arguments, files=None):
        """Use the command line as the guide does. FOLDER is a private directory that holds the given documents."""
        with tempfile.TemporaryDirectory(prefix="infra-") as private:
            for name, content in (files or {}).items():
                (Path(private) / name).write_text(content if isinstance(content, str) else json.dumps(content))
            result = subprocess.run([sys.executable, "-B", str(INFRA / "validate.py"),
                                     *[item.replace("FOLDER", private) for item in arguments]],
                                    capture_output=True, text=True, timeout=30)
        self.assertNotIn("Traceback", result.stderr, "An invalid document needs a message, not a trace")
        return result.returncode, result.stderr.splitlines()

    def resource(self, name, template="demo"):
        return self.bundle[template]["Resources"][name]["Properties"]

    def approval(self, phase="ENT-04", **changes):
        # Inside one UTC month, whatever the day of the test.
        start = datetime.now(timezone.utc).replace(microsecond=0)
        following = (start.replace(day=1) + timedelta(days=32)).replace(day=1, hour=0, minute=0, second=0)
        retirement = min(start + timedelta(hours=5), following - timedelta(seconds=1))
        plan = self.bundle["plan"]
        return {"phase": phase, "approvedOn": start.date().isoformat(), "limitClp": plan["phases"][phase]["limitClp"],
                "budgetUsd": plan["phases"][phase]["budgetUsd"], "originLeg": "http", "startsAt": start.isoformat(),
                "retireAt": retirement.isoformat(), "clpPerUsd": 950, "taxPercent": 19,
                "usd": {rate["item"]: rate["usd"] for rate in plan["rates"]}, **changes}

    def release_text(self, digests=None, compose=""):
        """The release that publish.py leaves in the store: the public name and the checksum of each file that the machine loads."""
        values = {"HOST": PUBLIC_HOST, **{name.upper(): digest for name, digest in (digests or DIGESTS).items()},
                  "COMPOSE_SHA256": hashlib.sha256(compose.encode()).hexdigest()}
        return "".join(f"{key}={value}\n" for key, value in values.items())


class DefinitionTest(InfrastructureCase):
    def test_scn_015_one_closed_and_reversible_machine(self):
        self.assertEqual(self.validator.problems(self.bundle), [])
        demo = self.bundle["demo"]
        types = [item["Type"] for name in TEMPLATES for item in self.bundle[name]["Resources"].values()]
        # One machine, off and closed by default, and nothing that is billed by the hour apart from it.
        self.assertEqual(types.count("AWS::EC2::Instance"), 1)
        self.assertEqual((demo["Parameters"]["Power"]["Default"], demo["Parameters"]["PublicAccess"]["Default"]), ("off", "disabled"))
        for kind in ("NatGateway", "EIP", "LoadBalancing", "RDS", "ECS", "Lambda", "SecretsManager", "ECR", "SSM"):
            self.assertFalse([item for item in types if kind in item], f"{kind} is not part of the single machine")
        # The only way in is the port of web, and only from the content network. The only way out is the free gateway of the store.
        rules = self.resource("MachineGroup")["SecurityGroupIngress"]
        self.assertEqual([(rule["FromPort"], rule["ToPort"], rule["SourcePrefixListId"]) for rule in rules], [(8080, 8080, {"Ref": "OriginPrefixList"})])
        rules = self.resource("MachineGroup")["SecurityGroupEgress"]
        self.assertEqual([(rule["FromPort"], rule["ToPort"], rule["DestinationPrefixListId"]) for rule in rules], [(443, 443, {"Ref": "StorePrefixList"})])
        self.assertEqual([item["Properties"]["VpcEndpointType"] for item in demo["Resources"].values() if item["Type"] == "AWS::EC2::VPCEndpoint"], ["Gateway"])
        # It retires without anyone, in two ways, and the date is always a decision.
        self.assertEqual(self.resource("Retirement")["ScheduleExpression"], {"Fn::Sub": "at(${RetireAt})"})
        self.assertEqual(self.resource("Machine")["InstanceInitiatedShutdownBehavior"], "terminate")
        self.assertNotIn("Default", demo["Parameters"]["RetireAt"])
        # Nothing is approved or published by this repository.
        plan = self.bundle["plan"]
        self.assertFalse([phase for phase in plan["phases"].values() if phase.keys() & {"approvedOn", "authorization"}])
        self.assertEqual({image["digest"] for image in plan["images"].values()}, {None})

    def test_scn_015_unsafe_definitions_are_rejected(self):
        resource = "Resources|{}|Properties|{}".format
        config = "Resources|Distribution|Properties|DistributionConfig|{}".format
        rates = [item["item"] for item in self.bundle["plan"]["rates"]]
        statement = resource("MachineRole", "Policies|0|PolicyDocument|Statement|{}").format
        extra = copy.deepcopy(self.bundle["demo"]["Resources"]["Machine"])
        machine, way = "demo: the permissions of MachineRole differ from the reviewed ones", \
            "demo: the content network must reach only the machine, in the decided way"
        closed = "demo: the machine and its public address must be off until they are requested"
        ingress = "demo: only the content network may reach the machine, and only on port 8080"
        imds = "demo: the containers could read the credentials of the machine"
        egress = "demo: the machine may only start HTTPS connections to the store, through its gateway"
        described = "demo: each rule of the machine must say why it exists"
        gateway = "demo: the gateway must lead only to the files, the release, the orders and the answers of the demo, and to the packages"
        flows = "demo: every connection of the network must be recorded in the bucket of the logs"
        visits = "demo: the free plan does not admit a log of the visits"
        key = "foundation: the key of the store must be its own, rotate and go a week after its removal"
        store = "foundation: the store must be private, encrypted with its key, versioned and logged"
        logs = "foundation: the logs must be private, encrypted and expire at the shortest term with their versions and markers, so that none stays more than four days"
        started = "demo: the machine must read its date and its release from the store, check each file and retire without them"
        deploy = "plan: deploy must not run anything, nor as root"
        bucket = {"Type": "AWS::S3::Bucket", "Properties": copy.deepcopy(self.resource("Store", "foundation"))}
        disk = "demo: the disk must be encrypted, priced and deleted with the machine"
        retirement = "demo: the machine must be deleted on the approved date without anyone"
        private = "demo: the private origin must be the machine, and only when it was decided"
        budget = "foundation: the budget must be chosen for the approved phase and never exceed the largest one"
        scope = "foundation: whether the budget counts the whole account or only the demo must be decided, not assumed"
        shared = "foundation: in a shared account the budget must count only the resources of the demo"
        cases = (
            # Exposure: closed, with HTTPS and only through the content network.
            ("demo", "Parameters|PublicAccess|Default", "enabled", closed),
            ("demo", "Parameters|Power|Default", "on", closed),
            ("demo", "Conditions|Open", {"Fn::Equals": ["a", "a"]}, closed),
            ("demo", config("Enabled"), True, "demo: the public address must be closed until it is requested"),
            ("demo", resource("MachineGroup", "SecurityGroupIngress|0|CidrIp"), "0.0.0.0/0", ingress),
            ("demo", resource("MachineGroup", "SecurityGroupIngress|0|FromPort"), 22, ingress),
            ("demo", resource("MachineGroup", "SecurityGroupIngress"), [], ingress),
            # The only way out: the free gateway of the store, with a reason for each rule.
            ("demo", resource("MachineGroup", "SecurityGroupEgress|0|IpProtocol"), "-1", egress),
            ("demo", resource("MachineGroup", "SecurityGroupEgress|0|DestinationPrefixListId"), REMOVED, egress),
            ("demo", resource("MachineGroup", "SecurityGroupEgress|0|CidrIp"), "0.0.0.0/0", egress),
            ("demo", resource("MachineGroup", "SecurityGroupEgress"), [*self.resource("MachineGroup")["SecurityGroupEgress"], {
                "IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0", "Description": "Updates of the system"}], egress),
            ("demo", resource("MachineGroup", "SecurityGroupEgress|0|Description"), "", described),
            ("demo", resource("MachineGroup", "SecurityGroupIngress|0|Description"), REMOVED, described),
            ("demo", "Parameters|StorePrefixList|Default", "pl-0456cdef", "demo: the list of the store must be read in the account, not assumed"),
            ("demo", resource("StoreGateway", "PolicyDocument|Statement|0|Resource"), "*", gateway),
            ("demo", resource("StoreGateway", "PolicyDocument|Statement|1|Action"), "s3:*", gateway),
            ("demo", resource("StoreGateway", "VpcEndpointType"), "Interface", gateway),
            ("demo", "Resources|StoreGateway", REMOVED, "demo: there must be exactly one EC2::VPCEndpoint"),
            ("demo", resource("NetworkLog", "TrafficType"), "REJECT", flows),
            ("demo", resource("NetworkLog", "LogDestinationType"), "cloud-watch-logs", flows),
            ("demo", "Resources|NetworkLog", REMOVED, "demo: there must be exactly one EC2::FlowLog"),
            ("demo", resource("Subnet", "MapPublicIpOnLaunch"), True, "demo: the subnet gives public addresses by itself"),
            ("demo", resource("Machine", "NetworkInterfaces|0|GroupSet"), [], "demo: the machine must use only the reviewed network interface"),
            ("demo", resource("Machine", "KeyName"), "operator", "demo: Machine has an unexpected KeyName"),
            ("demo", config("DefaultCacheBehavior|ViewerProtocolPolicy"), "allow-all", "demo: the visitors must use HTTPS"),
            ("demo", config("CacheBehaviors|0|ViewerProtocolPolicy"), "allow-all", "demo: the visitors must use HTTPS"),
            ("demo", config("DefaultCacheBehavior|CachePolicyId"), "658327ea-f89d-4fab-a63d-7e88639e58f6", "demo: only the static files can be cached"),
            ("demo", config("CacheBehaviors|0|PathPattern"), "/*", "demo: only the static files can be cached"),
            ("demo", config("DefaultCacheBehavior|OriginRequestPolicyId"), REMOVED, "demo: web needs the published name and the session of each visitor"),
            ("demo", config("CustomErrorResponses"), [], "demo: the error of one visitor would be shown to the others"),
            ("demo", config("CustomErrorResponses|1|ErrorCachingMinTTL"), 10, "demo: the error of one visitor would be shown to the others"),
            # A range that a visitor asks for and cannot be served.
            ("demo", config("CustomErrorResponses|5"), REMOVED, "demo: the error of one visitor would be shown to the others"),
            ("demo", config("Logging"), {"Bucket": {"Fn::ImportValue": "urgency-demo-LogsDomain"}, "IncludeCookies": False}, visits),
            ("demo", config("IPV6Enabled"), True, "demo: the public address must be the one of the provider, with its certificate"),
            ("demo", config("Aliases"), ["demo.example"], "demo: the public address must be the one of the provider, with its certificate"),
            ("demo", config("WebACLId"), REMOVED, "demo: the free plan requires the access list of the address"),
            ("demo", resource("Firewall", "Scope"), "REGIONAL", "demo: the free plan requires the access list of the address"),
            # The leg towards the machine is a decision with two reviewed forms.
            ("demo", "Parameters|OriginLeg|Default", "http", "demo: how the content network reaches the machine must be decided, not assumed"),
            ("demo", config("Origins|0|DomainName"), "other.example", way),
            ("demo", config("Origins|0|CustomOriginConfig|Fn::If|2|OriginProtocolPolicy"), "match-viewer", way),
            ("demo", "Resources|PrivateOrigin|Condition", REMOVED, private),
            ("demo", resource("PrivateOrigin", "VpcOriginEndpointConfig|Arn"), "other", private),
            ("demo", "Rules|OpenNeedsMachine", REMOVED, "demo: the rule of the public address differs from the reviewed one"),
            ("demo", "Rules|OpenNeedsMachine|Assertions", [], "demo: the rule of the public address differs from the reviewed one"),
            # The machine: priced, without credentials within reach and gone on its date.
            ("demo", "Resources|Second", extra, "demo: there must be exactly one EC2::Instance"),
            ("demo", resource("Machine", "InstanceType"), "t3a.xlarge", "demo: the machine is not the priced one"),
            ("demo", resource("Machine", "CreditSpecification|CPUCredits"), "unlimited",
             "demo: without standard credits a busy processor has no spending limit"),
            ("demo", resource("Machine", "InstanceInitiatedShutdownBehavior"), "stop", "demo: the machine must disappear when it shuts itself down"),
            ("demo", resource("MachineDefaults", "LaunchTemplateData|MetadataOptions|HttpTokens"), "optional", imds),
            ("demo", resource("MachineDefaults", "LaunchTemplateData|MetadataOptions|HttpPutResponseHopLimit"), 2, imds),
            ("demo", resource("Machine", "LaunchTemplate"), {}, imds),
            ("demo", resource("MachineDefaults", "LaunchTemplateData|MetadataOptions|InstanceMetadataTags"), "disabled",
             "demo: the machine reads its date and its store from its own labels"),
            ("demo", "Resources|Machine|DependsOn", ["Route", "SubnetRoutes"], "demo: the machine would start before its only way to the store"),
            ("demo", resource("Machine", "BlockDeviceMappings|0|Ebs|VolumeSize"), 100, disk),
            ("demo", resource("Machine", "BlockDeviceMappings|0|Ebs|Encrypted"), False, disk),
            ("demo", resource("Machine", "BlockDeviceMappings|0|Ebs|DeleteOnTermination"), False, disk),
            ("demo", resource("Machine", "UserData|Fn::Base64|Fn::Join|1|0"), {"Ref": "RetireAt"},
             "demo: the start of the machine must be a fixed text: a change of its data stops it"),
            ("demo", "Resources|Machine|Condition", REMOVED, "demo: Machine must exist only while the machine is on"),
            ("demo", "Resources|Retirement|Condition", "Open", "demo: Retirement must exist only while the machine is on"),
            ("demo", resource("Retirement", "State"), "DISABLED", retirement),
            ("demo", resource("Retirement", "ScheduleExpression"), "at(2099-01-01T00:00:00)", retirement),
            ("demo", resource("Retirement", "Target|Arn"), "arn:aws:scheduler:::aws-sdk:ec2:stopInstances", retirement),
            ("demo", "Parameters|RetireAt|Default", "2026-12-31T23:00:00", "demo: the retirement needs an explicit date"),
            ("demo", resource("Machine", "UserData|Fn::Base64|Fn::Join|1"), ["#!/bin/bash", "shutdown -h +600"], started),
            # Permissions: each role whole, however the change is written.
            ("demo", statement("0|Resource|0"), "*", machine),
            ("demo", statement("1|Action"), ["s3:PutObject", "s3:PutObjectAcl"], machine),
            ("demo", statement("0"), {"Effect": "Allow", "NotAction": "iam:*", "Resource": "*"}, machine),
            ("demo", statement("2|Resource"), {"Fn::ImportValue": "urgency-demo-StoreArn"}, machine),
            ("demo", statement("3|Action|0"), "kms:*", machine),
            ("demo", resource("MachineRole", "AssumeRolePolicyDocument|Statement|0|Principal"), {"AWS": "*"}, machine),
            ("demo", resource("MachineRole", "ManagedPolicyArns"), ["AdministratorAccess"], machine),
            ("demo", resource("RetirementRole", "AssumeRolePolicyDocument|Statement|0|Condition"), REMOVED,
             "demo: the permissions of RetirementRole differ from the reviewed ones"),
            ("demo", resource("RetirementRole", "Policies|0|PolicyDocument|Statement|0|Resource"), "*",
             "demo: the permissions of RetirementRole differ from the reviewed ones"),
            ("foundation", "Resources|Extra", {"Type": "AWS::IAM::Role", "Properties": {}}, "demo: the permissions of Extra differ from the reviewed ones"),
            ("demo", resource("MachineProfile", "Roles"), ["Administrator"], "demo: the machine must use only its own role"),
            # Nothing outside the reviewed sections, types and functions.
            ("demo", "Transform", "AWS::Serverless-2016-10-31", "demo: the section Transform is not allowed"),
            ("demo", "Resources|Machine|DeletionPolicy", "Retain", "demo: the section DeletionPolicy of Machine is not allowed"),
            ("demo", "Resources|Address", {"Type": "AWS::EC2::EIP"}, "demo: resource type EC2::EIP of Address is not allowed"),
            ("demo", resource("Firewall", "Fn::Transform"), {"Name": "AWS::Include"}, "demo: the function Fn::Transform is not allowed"),
            ("demo", resource("Firewall", "Name"), "{{resolve:ssm:name}}", "demo: a dynamic reference hides its value from this review"),
            ("demo", resource("Machine", "ImageId"), {"Ref": "Missing"}, "demo: unknown reference Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::GetAtt": ["Network", "Missing"]}, "demo: unknown attribute Network.Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::If": ["Missing", 1, 2]}, "demo: unknown condition Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::ImportValue": "urgency-demo-Missing"}, "demo: missing export urgency-demo-Missing"),
            ("demo", resource("Gateway", "Tags"), [{"Key": "x", "Value": {"Ref": "Subnet"}}], "demo: Gateway must carry exactly the reviewed tags"),
            ("demo", resource("Machine", "Tags|2"), REMOVED, "demo: Machine must carry exactly the reviewed tags"),
            ("demo", resource("MachineGroup", "GroupDescription"), {"Ref": "Machine"},
             "demo: circular references between Distribution, Machine, MachineGroup, PrivateOrigin, Retirement, RetirementRole"),
            ("demo", "Parameters|Subnet", {"Type": "String"}, "demo: Subnet names a parameter and a resource"),
            ("demo", "Parameters|Spare", {"Type": "String"}, "demo: unused parameter Spare"),
            ("demo", resource("Subnet", "CidrBlock"), REMOVED, "demo: Subnet has no CidrBlock"),
            ("sizes", "demo", 51201, "demo: the template is too large to be sent without an intermediate bucket"),
            ("demo", resource("Firewall", "Name"), "Example" + " Corp", "demo: Firewall needs a neutral name"),
            # Spending: every phase inside its limit and the limit inside the total.
            ("plan", "phases|ENT-04|hours", 744, "plan: the worst case of ENT-04 exceeds its limit"),
            ("plan", "phases|ENT-04|limitClp", 40000, "plan: the phases exceed the total limit"),
            ("plan", "phases|ENT-00|budgetUsd", 10, "plan: the budget of ENT-00 exceeds its limit"),
            ("plan", "contentPlan|tier", "BUSINESS", "plan: only the free plan of the content network bounds the cost of the visits"),
            ("plan", "lateHours", 0, "plan: the worst case must include a day of late retirement"),
            ("plan", f"rates|{rates.index('machine') if rates else 0}", REMOVED, "plan: the estimate leaves out or adds machine"),
            ("plan", f"rates|{rates.index('store-gb') if rates else 0}|units|ENT-04|worst", 1, "plan: the worst case of store-gb must be bounded by something"),
            ("plan", "rates|0|control", "", "plan: the worst case of machine must be bounded by something"),
            ("plan", "phases|ENT-00|stacks", ["demo"], "plan: the phases or their stacks differ from the reviewed ones"),
            ("foundation", "Parameters|MonthlyLimitUsd|Default", 20, budget),
            ("foundation", "Parameters|MonthlyLimitUsd|MaxValue", 500, budget),
            ("foundation", resource("Budget", "Budget|BudgetLimit|Amount"), 500, "foundation: there must be one budget with the approved limit"),
            ("foundation", resource("Budget", "NotificationsWithSubscribers|1|Subscribers"), [], "foundation: missing the actual alarm at 80 %"),
            ("foundation", resource("Budget", "NotificationsWithSubscribers|3"), REMOVED, "foundation: missing the forecasted alarm at 100 %"),
            # An account of its own counts everything. A shared one counts only the label of the demo, and that is a decision.
            ("foundation", "Parameters|BudgetScope|Default", "account", scope),
            ("foundation", "Parameters|BudgetScope|AllowedValues", ["account", "project", "service"], scope),
            ("foundation", "Conditions|Tagged", {"Fn::Equals": ["a", "a"]}, scope),
            ("foundation", resource("Budget", "Budget|CostFilters"), REMOVED, shared),
            ("foundation", resource("Budget", "Budget|CostFilters"), {"TagKeyValue": ["user:project$urgency-demo"]}, shared),
            ("foundation", resource("Budget", "Budget|CostFilters|Fn::If|1|TagKeyValue"), ["user:project$"], shared),
            # The store and its logs: private, encrypted, versioned and, for the logs, gone three or four days after they arrive.
            ("foundation", resource("Key", "EnableKeyRotation"), False, key),
            ("foundation", resource("Key", "KeyPolicy|Statement|0|Principal"), "*", key),
            ("foundation", resource("Store", "BucketEncryption|ServerSideEncryptionConfiguration|0|ServerSideEncryptionByDefault"), {"SSEAlgorithm": "AES256"}, store),
            ("foundation", resource("Store", "PublicAccessBlockConfiguration|RestrictPublicBuckets"), False, store),
            ("foundation", resource("Store", "VersioningConfiguration|Status"), "Suspended", store),
            ("foundation", resource("Store", "LoggingConfiguration"), REMOVED, store),
            ("foundation", resource("Logs", "LifecycleConfiguration|Rules|0|ExpirationInDays"), 30, logs),
            ("foundation", resource("Logs", "AccessControl"), "PublicRead", logs),
            ("foundation", resource("Logs", "BucketEncryption|ServerSideEncryptionConfiguration|0|ServerSideEncryptionByDefault|SSEAlgorithm"), "none", logs),
            ("foundation", resource("Logs", "PublicAccessBlockConfiguration|BlockPublicAcls"), False, logs),
            ("foundation", resource("LogsPolicy", "PolicyDocument|Statement|0|Principal"), "*", "foundation: the policy LogsPolicy differs from the reviewed one"),
            ("foundation", "Resources|StorePolicy", REMOVED, "foundation: the policy StorePolicy differs from the reviewed one"),
            ("demo", "Resources|Copy", bucket, "foundation: only the store, the bucket of the logs and the key of the store"),
            # Images: pinned, scanned and carried as files of the store, never through a registry.
            ("foundation", "Resources|Registry", {"Type": "AWS::ECR::Repository", "Properties": {}}, "foundation: resource type ECR::Repository of Registry is not allowed"),
            ("plan", "images|postgres", REMOVED, "plan: unexpected image inventory"),
            ("plan", "images|postgres|base", ["postgres:17@sha256:" + "1" * 64], "plan: postgres must be the image pinned in compose.yaml"),
            ("pinned", "infra/compose.cloud.yaml", [], "plan: the machine must run the loaded copy of postgres"),
            ("recipes", "deploy", "FROM scratch\nUSER 0\nHEALTHCHECK NONE\n", deploy),
            ("recipes", "deploy", "FROM scratch\nUSER 65534:65534\n", deploy),
            ("recipes", "deploy", "FROM scratch\nUSER 65534:65534\nHEALTHCHECK NONE\nCMD [\"sh\"]\n", deploy),
            ("plan", "compose|version", "latest", "plan: the version of Compose must be fixed, with its source"),
            ("plan", "scanner", "ghcr.io/aquasecurity/trivy:latest", "plan: the scanner of the images must be fixed by version and digest"),
            ("plan", "images|app|base", [], "plan: app needs a base image with version and digest"),
            ("plan", "images|web|digest", DIGESTS["web"], "plan: web declares a published digest. Keep it in the release record"),
            ("recipes", "beds", "FROM other\nEXPOSE 8081\n", "plan: the base image of beds differs from its Dockerfile"),
            ("recipes", "web", "FROM other\nEXPOSE 80\n", "plan: the port of web differs from its Dockerfile"),
            ("recipes", "deploy", "FROM other\n", "plan: the base image of deploy differs from its Dockerfile"),
        )
        for template, path, value, expected in cases:
            with self.subTest(template=template, path=path, expected=expected):
                bundle = copy.deepcopy(self.bundle)
                edit(bundle[template], path, value)
                self.assertIn(expected, self.validator.problems(bundle))

    def test_malformed_definitions_are_reported(self):
        for path, value in (("demo|Resources|Machine|Properties", None), ("demo|Resources", []), ("plan|phases", {}),
                            ("foundation|Parameters", {}), ("demo|Resources|Distribution|Properties|DistributionConfig", "x")):
            with self.subTest(path=path):
                bundle = copy.deepcopy(self.bundle)
                edit(bundle, path, value)
                self.assertTrue(self.validator.problems(bundle))

    def test_scn_015_costs_have_a_limit_in_pesos(self):
        plan, guide = self.bundle["plan"], (ROOT / "docs/aws.md").read_text()
        rows = [[cell.strip() for cell in line.strip("|").split("|")] for line in guide.splitlines() if line.startswith("|")]
        pesos, totals = (1 + plan["taxPercent"]["value"] / 100) * plan["clpPerUsd"]["value"], [0, 0]
        for name, phase in plan["phases"].items():
            with self.subTest(phase=name):
                # Independent sums, so that a formula error does not validate itself.
                amounts = []
                for case, hours in (("usual", phase["hours"]), ("worst", phase["hours"] + plan["lateHours"])):
                    amounts.append(pesos * sum(rate["usd"] * rate["units"][name][case] * {"hour": hours, "month": hours / 730, "total": 1}[rate["basis"]]
                                               for rate in plan["rates"]))
                    self.assertAlmostEqual(self.validator.amount_clp(plan, name, case), amounts[-1], delta=1)
                self.assertLess(amounts[0], amounts[1])
                self.assertLessEqual(amounts[1], phase["limitClp"])
                totals = [total + round(amount) for total, amount in zip(totals, amounts)]
                row = next(cells for cells in rows if cells[0].startswith(name + ",") and len(cells) == 6)
                self.assertEqual(row[1:], [f"{phase['hours']} horas", *map(clp, (*amounts, phase["limitClp"])), f"{phase['budgetUsd']} USD"])
        self.assertEqual(next(cells for cells in rows if cells[0] == "Total")[2:5], [*map(clp, totals), clp(plan["limitClp"])])
        self.assertLessEqual(totals[1], plan["limitClp"])
        # An account outside the free plan would pay each visit. The guide shows that case and it stays closed.
        visits = totals[1] + pesos * sum(rate["usd"] * sum(rate["units"].values()) for rate in plan["withoutContentPlan"]["rates"])
        self.assertAlmostEqual(sum(self.validator.without_plan_clp(plan, name) for name in plan["phases"]), visits, delta=2)
        self.assertEqual(next(cells for cells in rows if cells[0].startswith("Total sin el plan gratuito"))[3:5], [clp(visits), clp(plan["limitClp"])])
        # A price without a consulted page is an assumption, and the guide lists it as one.
        assumed = {rate["item"] for rate in plan["rates"] if rate["confirmed"] is False}
        self.assertEqual(assumed, {"store-gb", "store-requests-thousand", "network-logs-gb", "key-month", "key-requests-10k", "threat-logs-gb",
                                   "threat-events-million"})
        for rate in (*plan["rates"], plan["contentPlan"]):
            consulted = bool(re.fullmatch("[0-9]{4}-[0-9]{2}-[0-9]{2}", rate.get("consultedOn") or ""))
            self.assertEqual((rate["confirmed"], consulted), (False, False) if rate.get("item") in assumed else (True, True))
            self.assertTrue(rate["source"].startswith("https://"))
        for item in assumed:
            self.assertTrue([cells for cells in rows if f"`{item}`" in cells[0] and "supuesto" in cells[-1].lower()], item)
        for rate in (*plan["withoutContentPlan"]["rates"], plan["clpPerUsd"], plan["taxPercent"]):
            self.assertIs(rate["confirmed"], False)
            self.assertTrue(rate["source"])


def clp(value):
    return f"{round(value):,} CLP".replace(",", ".")


class AuthorizationTest(InfrastructureCase):
    """What is applied must be what was approved, built and scanned."""

    def documents(self, approval, **changes):
        """A complete private folder. A change such as demo_RetireAt replaces or removes one parameter."""
        retirement = str(self.validator.moment(approval.get("retireAt")) and self.validator.utc(approval["retireAt"]))
        values = {"foundation": {"AlertAddress": "demo" + "@" + "example.test", "MonthlyLimitUsd": str(approval.get("budgetUsd")), "RetireAt": retirement,
                                 "BudgetScope": "account"},
                  "demo": {"RetireAt": retirement, "OriginLeg": "http", "Power": "on", "PublicAccess": "disabled", "OriginPrefixList": "pl-0123abcd",
                           "StorePrefixList": "pl-0456cdef", "AvailabilityZone": "us-east-1a", "MachineImage": "ami-0123abcd"}}
        for name, value in changes.items():
            stack, key = name.split("_")
            values[stack][key] = value
        return {approval.get("phase"): approval, "release": self.release(),
                **{stack: [{"ParameterKey": key, "ParameterValue": value} for key, value in listed.items() if value is not None]
                   for stack, listed in values.items()}}

    def release(self):
        scan = {"status": "COMPLETE", "critical": 0, "high": 0, "medium": 0}
        return {"commit": "b" * 40, "previous": None, "first": True, "compose": {"version": "v2.40.3", "sha256": "c" * 64},
                "images": {name: {"digest": digest, "platform": "linux/amd64", "scan": dict(scan) if name in SERVICES else None}
                           for name, digest in DIGESTS.items()}}

    def change(self, documents, phase="ENT-04", stack="demo"):
        return self.validator.change_problems(self.bundle, phase, stack, documents)

    def test_ent_00_needs_its_own_authorization(self):
        for phase in ("ENT-00", "ENT-04"):
            for stack in TEMPLATES:
                with self.subTest(phase=phase, stack=stack):
                    files = {f"{name}.json": value for name, value in self.documents(self.approval(phase)).items()}
                    arguments = ("--phase", phase, "--stack", stack, "--folder", "FOLDER")
                    self.assertEqual(self.review(*arguments, files=files), (0, []), "A complete approval must be enough")
                    del files[phase + ".json"]
                    self.assertEqual(self.review(*arguments, files=files), (1, [f"{phase} is not authorized"]))
        # The trial must not authorize the publication, whatever the name of its file.
        trial = self.documents(self.approval("ENT-00"))
        self.assertEqual(self.change(trial), ["ENT-04 is not authorized"])
        self.assertEqual(self.change({**trial, "ENT-04": trial["ENT-00"]}), ["ENT-04 is not authorized"])

    def test_approvals_are_read_strictly(self):
        usual = self.approval()
        start = datetime.fromisoformat(usual["startsAt"])
        at = lambda **delta: (start + timedelta(**delta)).isoformat()
        price = "approval: the confirmed price of machine must be a number between 0.0188 and 0.0752. Outside it, review the plan"
        late = "ENT-04: the retirement must follow the approved start within 240 hours"
        stale = "ENT-04: the approval is not valid now: it lasts until the retirement and must start within 7 days"
        clp_range, tax_range = ("approval: clpPerUsd must be a number between 700 and 1400", "approval: taxPercent must be a number between 0 and 25")
        cases = [({"limitClp": 1}, "ENT-04: the approved limit does not cover the worst case"),
                 ({"limitClp": 36001}, "ENT-04: the approved limit exceeds the planned one"),
                 ({"limitClp": "36000"}, "approval: limitClp must be a positive number"),
                 ({"budgetUsd": None}, "approval: budgetUsd must be a positive number"),
                 ({"budgetUsd": 40}, "ENT-04: the budget starts again each month and 1 of them exceed the approved limit"),
                 ({"retireAt": at(hours=241)}, late), ({"retireAt": at(hours=-1)}, late),
                 ({"approvedOn": "2020-01-02"}, stale), ({"startsAt": at(days=-3), "retireAt": at(days=-2), "approvedOn": at(days=-3)[:10]}, stale),
                 ({"approvedOn": at(days=2)[:10]}, stale),
                 ({"startsAt": usual["startsAt"][:19]}, "approval: startsAt must be a date and time with its offset"),
                 ({"retireAt": "soon"}, "approval: retireAt must be a date and time with its offset"),
                 ({"approvedOn": "today"}, "approval: approvedOn must be a date"),
                 ({"originLeg": None}, "approval: originLeg must record how the content network reaches the machine"),
                 ({"originLeg": "private"}, "approval: the free plan of the content network does not admit a private origin. originLeg must be http"),
                 ({"usd": [1]}, price), ({"usd": {**usual["usd"], "spare": 1}}, "approval: unknown price spare")]
        # Figures far from the plan are a mistake or a different plan: both need a review, not an approval.
        cases += [({"clpPerUsd": value}, clp_range) for value in (0, 1, 699, 1401, True, "950", float("nan"), None)]
        cases += [({"taxPercent": value}, tax_range) for value in (-1, 26, False, "19", None)]
        cases += [({"usd": {**usual["usd"], "machine": value}}, price) for value in (0, -1, 0.018, 0.076, True, "0.04", None, float("nan"), float("inf"))]
        for changes, expected in cases:
            with self.subTest(changes=changes):
                self.assertIn(expected, self.change(self.documents({**usual, **changes})))

    def test_budget_counts_every_month_of_a_phase(self):
        approval = self.approval(budgetUsd=20, limitClp=36000, startsAt="2026-12-25T10:00:00-03:00", retireAt="2027-01-02T10:00:00-03:00",
                                 approvedOn="2026-12-24", clpPerUsd=1000)
        now = datetime(2026, 12, 25, 15, tzinfo=timezone.utc)
        plan = self.bundle["plan"]
        self.assertEqual(self.validator.phase_problems(plan, "ENT-04", approval, now),
                         ["ENT-04: the budget starts again each month and 2 of them exceed the approved limit"])
        self.assertEqual(self.validator.phase_problems(plan, "ENT-04", {**approval, "budgetUsd": 18}, now), [])
        # The decided dates of the demo, and the reason of the hour that the guide suggests.
        decided = {**approval, "startsAt": "2026-12-21T20:00:00-03:00", "retireAt": "2026-12-31T20:00:00-03:00", "approvedOn": "2026-12-20"}
        self.assertEqual(self.validator.phase_problems(plan, "ENT-04", decided, now), [])
        self.assertEqual(self.validator.utc(decided["retireAt"]), "2026-12-31T23:00:00")
        # The price of the access list changes in February, after the decided retirement.
        firewall, = [rate for rate in plan["rates"] if rate["item"] == "firewall-month"]
        self.assertEqual(firewall["validUntil"], "2027-01-31")
        self.assertLess(decided["retireAt"][:10], firewall["validUntil"])
        # After that day the estimate has no known price for it.
        later = {**approval, "startsAt": "2027-01-25T10:00:00-03:00", "retireAt": "2027-02-02T10:00:00-03:00", "approvedOn": "2027-01-25", "budgetUsd": 15}
        self.assertEqual(self.validator.phase_problems(plan, "ENT-04", later, datetime(2027, 1, 25, 14, tzinfo=timezone.utc)),
                         ["ENT-04: the price of firewall-month is only known until 2027-01-31"])

    def test_the_hours_of_a_phase_count_from_the_moment_the_machine_starts(self):
        """Its limit was computed for its window. Turned on before it, the machine runs longer than that."""
        plan = self.bundle["plan"]
        pesos = plan["clpPerUsd"]["value"]

        def change(stack, now, documents, phase="ENT-00"):
            return self.validator.change_problems(self.bundle, phase, stack, documents, now)
        trial = self.approval("ENT-00", approvedOn="2026-12-18", startsAt="2026-12-25T10:00:00-03:00", retireAt="2026-12-25T16:00:00-03:00",
                              clpPerUsd=pesos)
        early, on_time = datetime(2026, 12, 18, 12, tzinfo=timezone.utc), datetime(2026, 12, 25, 13, tzinfo=timezone.utc)
        self.assertEqual(change("demo", early, self.documents(trial)),
                         ["ENT-00: turned on now, the machine would run 175 hours until its retirement, more than the 6 of the phase"])
        self.assertEqual(change("demo", on_time, self.documents(trial)), [])
        # Before the window the budget and the repositories can be prepared, and a machine can always be removed.
        self.assertEqual(change("foundation", early, self.documents(trial)), [])
        self.assertEqual(change("demo", early, self.documents(trial, demo_Power="off")), [])
        publication = self.approval(approvedOn="2026-12-20", startsAt="2026-12-27T20:00:00-03:00", retireAt="2026-12-31T20:00:00-03:00",
                                    clpPerUsd=pesos)
        evening = datetime(2026, 12, 20, 23, tzinfo=timezone.utc)
        self.assertEqual(change("demo", evening, self.documents(publication), "ENT-04"),
                         ["ENT-04: turned on now, the machine would run 264 hours until its retirement, more than the 240 of the phase"])
        # A day early fits in the hours of the phase, and the limit must cover those hours too.
        start = datetime.fromisoformat("2026-12-21T20:00:00-03:00")
        window = {"startsAt": start.isoformat(), "retireAt": (start + timedelta(hours=216)).isoformat()}
        needed = math.ceil(self.validator.amount_clp(plan, "ENT-04", "worst", 216))
        tight = self.approval(approvedOn="2026-12-20", clpPerUsd=pesos, limitClp=needed, **window)
        self.assertEqual(change("demo", start + timedelta(hours=1), self.documents(tight), "ENT-04"), [])
        self.assertEqual(change("demo", evening, self.documents(tight), "ENT-04"), ["ENT-04: the approved limit does not cover the worst case"])
        self.assertEqual(change("demo", evening, self.documents({**tight, "limitClp": 36000}), "ENT-04"), [])

    def test_each_phase_runs_in_a_single_window(self):
        approval = self.approval()
        usual, used = self.documents(approval), {"startsAt": approval["startsAt"], "retireAt": approval["retireAt"]}
        other = {**used, "retireAt": (datetime.fromisoformat(approval["retireAt"]) - timedelta(minutes=1)).isoformat()}
        self.assertEqual(self.change({**usual, "windows": {"ENT-04": used, "ENT-00": other}}), [])
        self.assertEqual(self.change({**usual, "windows": {"ENT-04": other}}),
                         ["ENT-04: the machine was already on in another window of this phase. Another window is a new decision of the owner"])
        for value in ([], {"ENT-04": []}, {"ENT-04": {"startsAt": approval["startsAt"]}}):
            with self.subTest(value=value):
                self.assertEqual(self.change({**usual, "windows": value}), ["windows: the record of the windows already used cannot be read"])
        # Removing the machine never reads it.
        self.assertEqual(self.change({**self.documents(approval, demo_Power="off"), "windows": {"ENT-04": other}}), [])
        # With one window each, what the phases may spend together stays within the total limit.
        plan = self.bundle["plan"]
        self.assertLessEqual(sum(item["limitClp"] for item in plan["phases"].values()), plan["limitClp"])

    def test_parameters_must_match_the_template_and_the_approval(self):
        refused = "demo: the value of {} is not accepted by the template".format
        cases = ((("demo_RetireAt", "2099-01-01T00:00:00"), "demo: RetireAt differs from the approved value"),
                 (("demo_OriginLeg", "private"), "demo: OriginLeg differs from the approved value"),
                 (("demo_OriginLeg", None), "demo: missing parameter OriginLeg"), (("demo_RetireAt", None), "demo: missing parameter RetireAt"),
                 (("demo_Extra", "x"), "demo: unknown parameter Extra"), (("demo_RetireAt", "31/12"), refused("RetireAt")),
                 (("demo_Power", "yes"), refused("Power")), (("demo_OriginPrefixList", "None"), refused("OriginPrefixList")),
                 (("demo_StorePrefixList", "0.0.0.0/0"), refused("StorePrefixList")), (("demo_StorePrefixList", None), "demo: missing parameter StorePrefixList"),
                 (("demo_AppDigest", DIGESTS["app"]), "demo: unknown parameter AppDigest"),
                 (("demo_AvailabilityZone", "sa-east-1a"), refused("AvailabilityZone")), (("demo_MachineImage", "latest"), refused("MachineImage")),
                 (("foundation_MonthlyLimitUsd", "19"), "foundation: MonthlyLimitUsd differs from the approved value"),
                 (("foundation_MonthlyLimitUsd", "21"), "foundation: the value of MonthlyLimitUsd is not accepted by the template"),
                 (("foundation_MonthlyLimitUsd", "1e1"), "foundation: the value of MonthlyLimitUsd is not accepted by the template"),
                 (("foundation_AlertAddress", "private value"), "foundation: the value of AlertAddress is not accepted by the template"),
                 (("foundation_BudgetScope", None), "foundation: missing parameter BudgetScope"),
                 (("foundation_BudgetScope", "service"), "foundation: the value of BudgetScope is not accepted by the template"))
        for (name, value), expected in cases:
            with self.subTest(name=name, value=value):
                self.assertEqual(self.change(self.documents(self.approval(), **{name: value}), stack=name.split("_")[0]), [expected])
        usual = self.documents(self.approval())
        self.assertEqual(self.change({**usual, "demo": [*usual["demo"], usual["demo"][0]]}), ["demo: repeated parameter"])
        for value in (None, "x", [1], [{"ParameterKey": "RetireAt", "ParameterValue": 1}]):
            self.assertEqual(self.change({**usual, "demo": value}), ["demo: the parameters must be a list of ParameterKey and ParameterValue texts"])
        self.assertEqual(self.change(self.documents(self.approval(), demo_Power="off", demo_PublicAccess="enabled"))[0],
                         "demo: the public address cannot be open without a machine")

    def test_removing_the_machine_never_waits_for_an_approval(self):
        documents = self.documents(self.approval(), demo_Power="off")
        del documents["ENT-04"], documents["release"]
        self.assertEqual(self.change(documents), [])

    def test_scn_015_release_is_tied_to_what_is_applied(self):
        usual = self.documents(self.approval())
        self.assertEqual(self.change(usual), [])
        self.assertIn("release: the commit must be complete", self.change({**usual, "release": None}))
        previous = {"commit": "c" * 40, "images": {name: f"sha256:{number:064x}" for number, name in enumerate(IMAGES, 101)}}
        release = {**self.release(), "previous": previous, "first": False}
        problems = lambda record: self.validator.release_problems(record, self.bundle["plan"])
        self.assertEqual(problems(release), [])
        digest, incomplete = "release: each image needs its own digest", "release: the previous images are incomplete"
        compose = "release: the Compose of the machine needs the planned version and its checksum"
        cases = [("commit", "main", "release: the commit must be complete"), ("previous", None, "release: missing previous images to go back to"),
                 ("previous|images|app", REMOVED, incomplete), ("previous|images|app", "sha256:" + "0" * 64, incomplete),
                 ("previous|commit", "b" * 40, incomplete), ("previous", "x", incomplete),
                 ("images|beds", REMOVED, "release: the images must be exactly those of the inventory"), ("images|app|digest", "latest", digest),
                 ("images|app|digest", DIGESTS["web"], digest), ("images|app|digest", "sha256:" + "0" * 64, digest),
                 ("images|app|platform", "linux/arm64", "release: app needs the platform linux/amd64, the one of the machine"),
                 ("images|deploy|platform", REMOVED, "release: deploy needs the platform linux/amd64, the one of the machine"),
                 ("images|app|scan|status", "IN_PROGRESS", "release: the scan of app is not complete"),
                 ("images|app|scan", [], "release: the scan of app is not complete"),
                 ("images|app|scan|critical", 1, "release: app has critical findings"),
                 ("images|app|scan|high", 2, "release: app has high findings without a recorded decision"),
                 ("images|app|scan|medium", 3, "release: app has medium findings without a recorded decision"),
                 ("images|postgres|platform", "linux/arm64", "release: postgres needs the platform linux/amd64, the one of the machine"),
                 ("previous|images|postgres", REMOVED, incomplete),
                 ("compose", REMOVED, compose), ("compose|version", "v2.0.0", compose), ("compose|sha256", "c" * 63, compose)]
        # A count is a whole number: neither a logical value nor a missing one.
        cases += [(f"images|app|scan|{level}", value, f"release: the scan of app has no count of {level} findings")
                  for level in ("critical", "high", "medium") for value in (False, None, "0", 0.0, -1, REMOVED)]
        for path, value, expected in cases:
            with self.subTest(path=path, value=value):
                changed = copy.deepcopy(release)
                edit(changed, path, value)
                self.assertIn(expected, problems(changed))
        for level in ("high", "medium"):
            with self.subTest("Recorded decision", level=level):
                changed = copy.deepcopy(release)
                changed["images"]["app"]["scan"].update({level: 2, level + "Accepted": True})
                self.assertEqual(problems(changed), [])
                changed["images"]["app"]["scan"][level + "Accepted"] = "yes"
                self.assertEqual(problems(changed), [f"release: app has {level} findings without a recorded decision"])

    def test_invalid_documents_get_a_message(self):
        folder = ("--phase", "ENT-04", "--stack", "demo", "--folder", "FOLDER")
        for name, content, expected in (
                ("demo.json", "{", "demo: the document cannot be read, JSONDecodeError"),
                ("demo.json", '{"a": 1, "a": 2}', "demo: the document cannot be read, ValueError"),
                ("demo.json", "[" * 200000, "demo: the document cannot be read, RecursionError"),
                ("release.json", b"\xff".decode("latin-1") + "{", "release: the document cannot be read, JSONDecodeError")):
            with self.subTest(name=name, content=content[:20]):
                files = {f"{key}.json": value for key, value in self.documents(self.approval()).items()}
                self.assertEqual(self.review(*folder, files={**files, name: content}), (1, [expected]))
        self.assertEqual(self.review("--identity", "--terms", "FOLDER/missing"), (1, ["identity: the search could not be completed, FileNotFoundError"]))
        # An option that would be ignored is an error: the reader would trust a check that never ran.
        for arguments in (("--folder", "FOLDER"), ("--phase", "ENT-04"), ("--stack", "demo", "--folder", "FOLDER"), ("--terms", "FOLDER/input")):
            with self.subTest(arguments=arguments):
                self.assertEqual(self.review(*arguments)[0], 2)


def execute(arguments, **options):
    return subprocess.run(arguments, capture_output=True, text=True, timeout=options.pop("timeout", 60), **options)


def program(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)
    path.chmod(0o700)


class Repository:
    """A repository of its own with the files of the publication. Its history is as synthetic as its author."""

    def __init__(self, root, author="demo" + "@" + "users.noreply.github.com"):
        self.root, self.author = root, author
        self.environment = {"PATH": os.environ["PATH"], "HOME": str(root.parent), "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
                            **{f"GIT_{role}_{field}": value for role in ("AUTHOR", "COMMITTER")
                               for field, value in (("NAME", "Demo"), ("EMAIL", author))}}
        shutil.copytree(INFRA, root / "infra", ignore=shutil.ignore_patterns("__pycache__"))
        for name in ("compose.yaml", ".gitignore", "docs/aws.md", "scripts/build-images.sh", "scripts/runtime.py",
                     *[f"{service}/Dockerfile" for service in SERVICES]):
            (root / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / name, root / name)
        self.git("init", "-q", "-b", "main")
        self.commit("chore: start")

    def git(self, *arguments, author=None):
        result = execute(["git", "-C", str(self.root), *arguments],
                         env={**self.environment, **({"GIT_AUTHOR_EMAIL": author} if author else {})})
        if result.returncode:
            raise AssertionError(f"git {arguments[0]}: {result.stderr}")
        return result.stdout.strip()

    def commit(self, message, author=None):
        self.git("add", ".")
        self.git("commit", "-q", "--allow-empty", "-m", message, author=author)


class IdentityTest(InfrastructureCase):
    def test_footer_links_are_exact_and_scoped(self):
        footer = "web/src/components/CoverFooter.tsx"
        scan = self.validator.identity_problems
        link = "https://" + "www.docker.com/"
        self.assertEqual(scan({footer: repr(link)}), [])
        self.assertTrue(scan({"other.tsx": repr(link)}))
        self.assertTrue(scan({footer: repr(link + "other")}))
        self.assertTrue(scan({footer: repr(link)}, ["docker"]))

    def test_only_verified_asset_matches_are_neutral(self):
        link = "https://" + "company.example"
        namespace = 'xmlns="http://' + 'www.w3.org/2000/svg"'
        scan = self.validator.identity_problems
        self.assertEqual(scan({"image.svg": f"<svg {namespace}/>"}), [])
        self.assertEqual(scan({"image.svg": f'<svg {namespace}><image href="{link}"/></svg>'}), ["image.svg:1: external domain"])
        for path, kind in self.validator.REVIEWED_ASSETS:
            asset = (ROOT / path).read_text(errors="replace")
            self.assertEqual(scan({path: asset}), [])
            changed = scan({path: asset + "\n" + link})
            self.assertTrue(any(item.endswith(": " + kind) for item in changed))
            self.assertTrue(any(item.endswith(": external domain") for item in changed))
            self.assertTrue(scan({path: asset}, [asset[:10]]))

    def test_scn_015_published_texts_carry_no_identity(self):
        # Fragments are joined here so that this file does not contain what it forbids.
        account, host = "1234" * 3, "company.example"
        samples = {
            "email address": ("someone" + "@" + host, "SOMEONE" + "@" + host.upper(), "x" + "@" + "users.noreply.github.com." + host),
            "account number": ("arn:aws:iam::" + account + ":role/x", account + ".dkr.ecr.us-east-1.amazonaws.com/web",
                               "logs-" + account, "-".join(["1234"] * 3)),
            "external domain": ("https://intranet." + host + "/x", "HTTPS://INTRANET." + host.upper(), "https://localhost." + host,
                                "https://127.0.0.1." + host, "https://docs.aws.amazon.com." + host, "https://localhost" + "@" + host,
                                "https://urgency.internal." + host, "https://urgency.example." + host, "https://other.invalid." + host,
                                "https://elsewhere.example." + host, "https://169.254.169.254." + host,
                                "https://evil.example." + host, "https://schema.getpostman.com." + host,
                                "https://registry.npmjs.org." + host, "https://other" + ".getpostman.com", "https://npmjs" + ".org",
                                "https://github" + ".com/someone", "https://github" + ".com/docker/other"),
            "legal name": ("Example" + " SpA", "EXAMPLE" + " SPA", "EXAMPLE" + " LTDA", "Example" + " S.A.", "Example, " + "Inc."),
            "host path": ("/ho" + "me/someone/x",), "access key": ("AK" + "IA" + "ABCDEFGH" * 2,),
            "private term 1": ("a Private Term here",)}
        for kind, values in samples.items():
            for sample in values:
                with self.subTest(kind=kind, sample=sample):
                    found = self.validator.identity_problems({"sample": f"one\n{sample} two"}, ["private term"])
                    self.assertIn(f"sample:2: {kind}", found)
                    self.assertNotIn(sample, " ".join(found), "The report must not repeat what it found")
        harmless = ("https://docs.aws.amazon.com/x http://127.0.0.1:8080/ http://localhost:8080 https://urgency.example https://other.invalid "
                    "https://elsewhere.example http://169.254.169.254/latest/api/token http://evil.example "
                    "https://schema.getpostman.com/json/collection/v2.1.0/collection.json https://registry.npmjs.org/x "
                    "1+x" + "@" + "users.noreply.github.com sha256:" + "1" * 64 + " 550e8400-e29b-41d4-a716-" + "4466" * 3 + " Una vista limitada")
        self.assertEqual(self.validator.identity_problems({"sample": harmless}, []), [])
        # The sources of every module, because the guide stops at the first identity that it finds in any of them.
        kinds = {".conf", ".json", ".kt", ".md", ".properties", ".py", ".sh", ".sql", ".ts", ".tsx", ".yaml"}
        texts = {str(path.relative_to(ROOT)): path.read_text()
                 for folder in ("app/src", "assignments/src", "beds/src", "contracts", "docs", "infra", "qa", "scripts", "web/src", "web/tests")
                 for path in sorted((ROOT / folder).rglob("*")) if path.suffix in kinds}
        self.assertLessEqual({"infra/demo.json", "docs/aws.md", "qa/tests/security.py"}, texts.keys())
        self.assertEqual(self.validator.identity_problems(texts, []), [])

    def test_scn_015_no_reference_carries_identity(self):
        private, earlier = "someone" + "@" + "company.example", "[0-9a-f]{12} "

        def tracked(repository):
            (repository.root / "notes.txt").write_text("first line\n" + private + "\n")
            repository.commit("docs: add notes")

        def removed(repository):
            tracked(repository)
            (repository.root / "notes.txt").unlink()
            repository.commit("docs: drop notes")

        def elsewhere(repository):
            repository.git("switch", "-q", "-c", "other")
            removed(repository)
            repository.git("switch", "-q", "main")

        def renamed(repository):
            (repository.root / "Secret-Place.txt").write_text("nothing\n")
            repository.commit("docs: add a file")
        cases = {"clean": (lambda repository: None, None),
                 "tracked file": (tracked, "notes.txt:2: email address"),
                 "removed file": (removed, earlier + "notes.txt:2: email address"),
                 "another branch": (elsewhere, earlier + "notes.txt:2: email address"),
                 "message": (lambda repository: repository.commit("docs: write to " + private), "commit [0-9a-f]{12}:3: email address"),
                 "author": (lambda repository: repository.commit("docs: note", private), "commit [0-9a-f]{12}:1: email address"),
                 "private term": (lambda repository: repository.commit("docs: visit the secret-place"), "commit [0-9a-f]{12}:3: private term 1"),
                 "path": (renamed, "paths:[0-9]+: private term 1"),
                 "message of a tag": (lambda repository: repository.git("tag", "-a", "v1", "-m", "for " + private), earlier + "v1:[0-9]+: email address"),
                 "name of a tag": (lambda repository: repository.git("tag", "secret-place"), "references:[0-9]+: private term 1"),
                 "name of a branch": (lambda repository: repository.git("branch", "for/secret-place"), "references:[0-9]+: private term 1")}
        for name, (change, expected) in cases.items():
            with self.subTest(name), tempfile.TemporaryDirectory(prefix="infra-") as folder:
                repository = Repository(Path(folder) / "demo")
                change(repository)
                (Path(folder) / "terms").write_text("\nSecret-Place\n")
                result = execute([sys.executable, "-B", str(repository.root / "infra/validate.py"), "--identity", "--terms",
                                  str(Path(folder) / "terms")])
                self.assertEqual(result.returncode, 1 if expected else 0, result.stderr)
                self.assertNotIn(private, result.stderr)
                if expected:
                    self.assertTrue([line for line in result.stderr.splitlines() if re.fullmatch(expected, line)], result.stderr)
                else:
                    texts = self.validator.published_texts(repository.root)
                    self.assertTrue({"infra/plan.json", "app/Dockerfile"} <= texts.keys())
                    self.assertTrue(any(repository.author in text and "chore: start" in text for text in texts.values()))


class ImageTest(InfrastructureCase):
    def build(self, platform=None, built="linux/amd64"):
        with tempfile.TemporaryDirectory(prefix="infra-") as folder:
            root = Path(folder)
            files = {"scripts/build-images.sh": (ROOT / "scripts/build-images.sh").read_text(), "web/Dockerfile": "FROM scratch\n",
                     "web/dist/index.html": "<html>", "web/dist/assets/index.js": "0;\n",
                     **{f"{service}/build/libs/{service}.jar": "jar" for service in BACKENDS}}
            for name, content in files.items():
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                (root / name).write_text(content)
            program(root / "bin/docker", '#!/bin/sh\necho "$*" >> "$CALLS"\ncase "$*" in "image inspect --format"*) echo "$BUILT";; esac\n')
            result = execute(["bash", str(root / "scripts/build-images.sh")], env={
                "PATH": f"{root / 'bin'}:{os.environ['PATH']}", "CALLS": str(root / "calls"), "BUILT": built,
                **({"URGENCY_IMAGE_PLATFORM": platform} if platform else {})})
            return result, (root / "calls").read_text().splitlines()

    def test_images_for_publication_have_the_platform_of_the_machine(self):
        for platform in (None, "linux/amd64"):
            with self.subTest(platform=platform):
                result, calls = self.build(platform)
                self.assertEqual(result.returncode, 0, result.stderr)
                builds = [line for line in calls if line.startswith("build ")]
                self.assertEqual([("--platform=linux/amd64" in line.split(), "--platform" in line) for line in builds], [(bool(platform),) * 2] * 4)
                self.assertEqual("The :local tags are now for linux/amd64" in result.stderr, bool(platform))
                self.assertEqual(len([line for line in calls if line.endswith(":local")]), 4)
        with self.subTest("Another architecture"):
            result, calls = self.build("linux/amd64", "linux/arm64")
            self.assertEqual((result.returncode, result.stderr), (1, "Image build aborted: urgency-app was built for linux/arm64\n"))
            self.assertFalse([line for line in calls if line.startswith("image tag")], "The :local tags must not move")


class MachineStartTest(InfrastructureCase):
    """The fixed text that the machine runs on its first start, with its programs replaced."""

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory(prefix="infra-")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        boot = "\n".join(self.resource("Machine")["UserData"]["Fn::Base64"]["Fn::Join"][1]) + "\n"
        for path in ("/etc/systemd", "/usr/local/", "/opt/urgency-demo", "/var/lib/urgency-demo"):
            self.assertIn(path, boot)
            boot = boot.replace(path, str(self.root) + path)
        (self.root / "boot.sh").write_text(boot)
        log = '#!/bin/bash\necho "${0##*/} $*" >> "$CALLS"\n'
        for name, answer in {
                # The labels of the machine come from its metadata, which is always within reach. A label without its file is missing.
                "curl": 'case "$*" in *169.254.169.254/latest/api/token) echo token;; *169.254.169.254/latest/meta-data/tags/instance/*) '
                        'last=${@: -1}; cat "$BOX/labels/${last##*/}";; *) exit 7;; esac',
                # The store, only through its gateway, unless it does not answer.
                "aws": '[[ ! -e $BOX/unreachable && "$1 $2 $3" == "s3 cp --only-show-errors" && $4 == s3://store/* ]] && cp "$BOX/store/${4#s3://store/}" "$5"',
                "docker": 'case "$1" in create) echo box;; cp) mkdir -p "$3/infra";; esac',
                "dnf": "", "systemctl": "", "shutdown": "", "sleep": "", "python3": ""}.items():
            program(self.root / "bin" / name, log + answer + "\n")
        self.plugin = self.root / "usr/local/lib/docker/cli-plugins/docker-compose"
        result = self.run_script(str(self.root / "boot.sh"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.start = self.calls()
        self.labels()

    def run_script(self, *arguments):
        return execute(["bash", *arguments], env={"PATH": f"{self.root / 'bin'}:{os.environ['PATH']}", "BOX": str(self.root),
                                                  "CALLS": str(self.root / "calls")})

    def calls(self):
        path = self.root / "calls"
        lines = path.read_text().splitlines() if path.exists() else []
        path.write_text("")
        return [line for line in lines if not line.startswith("curl ")]

    def labels(self, hours=1, **missing):
        """The labels that the stack gives to the machine: its store and its date."""
        retirement = (datetime.now(timezone.utc) + timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M:%S")
        for name, value in {"store": "store", "retire-at": retirement}.items():
            path = self.root / "labels" / name
            path.parent.mkdir(exist_ok=True)
            path.unlink(missing_ok=True)
            if not missing.get(name.replace("-", "_")):
                path.write_text(value)

    def put(self, key, content):
        path = self.root / "store" / key
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def release(self, plugin="plugin", deploy="deploy", compose=None, archive=None):
        """What publish.py leaves in the store: the release, and each file under its checksum. Another content is a changed file."""
        digest = hashlib.sha256(deploy.encode()).hexdigest()
        self.put("release/wanted", self.release_text({**DIGESTS, "deploy": "sha256:" + digest}, plugin))
        self.put(f"files/compose-{hashlib.sha256(plugin.encode()).hexdigest()}", compose or plugin)
        self.put(f"files/{digest}.tar.gz", archive or deploy)
        return digest

    def sync(self, action="sync"):
        result = self.run_script(str(self.root / "usr/local/sbin/urgency-sync"), action)
        return result, self.calls()

    def test_first_start_leaves_the_scheduled_tasks(self):
        # The rounds start before Docker: they retire the machine even if Docker never arrives.
        self.assertEqual(self.start, ["systemctl daemon-reload", "systemctl enable --now urgency-sync.timer urgency-reset.timer",
                                      "dnf install -y docker", "systemctl enable --now docker"])
        units = {path.name: path.read_text().splitlines() for path in (self.root / "etc/systemd/system").iterdir()}
        self.assertEqual(units.keys(), {"urgency-sync.service", "urgency-sync.timer", "urgency-reset.service", "urgency-reset.timer"})
        self.assertIn("OnUnitInactiveSec=5min", units["urgency-sync.timer"])
        self.assertIn("OnCalendar=*-*-* 05:00:00 America/Santiago", units["urgency-reset.timer"])
        for task in ("sync", "reset"):
            self.assertIn(f"ExecStart={self.root}/usr/local/sbin/urgency-sync {task}", units[f"urgency-{task}.service"])
        self.assertEqual(stat.S_IMODE((self.root / "var/lib/urgency-demo").stat().st_mode), 0o700)

    def test_each_round_hands_over_to_the_files_of_the_release(self):
        result, calls = self.sync()
        self.assertEqual((result.returncode, result.stdout), (0, "There is no release yet\n"))
        self.assertEqual(calls, ["aws s3 cp --only-show-errors s3://store/release/wanted wanted.new"])
        digest = self.release()
        home = f"{self.root}/opt/urgency-demo/{digest}"
        hand = f"python3 -B {home}/infra/machine.py {{}} {self.root}/var/lib/urgency-demo"
        result, calls = self.sync()
        self.assertEqual(result.returncode, 0, result.stderr)
        plugin = f"{self.plugin}.new"
        self.assertEqual(calls[:5], [
            "aws s3 cp --only-show-errors s3://store/release/wanted wanted.new",
            f"aws s3 cp --only-show-errors s3://store/files/compose-{hashlib.sha256(b'plugin').hexdigest()} {plugin}",
            f"aws s3 cp --only-show-errors s3://store/files/{digest}.tar.gz deploy.tar.gz", "docker load --quiet --input deploy.tar.gz",
            "docker create urgency-deploy:local none"])
        self.assertTrue(calls[5].startswith(f"docker cp box:/urgency {home}."), calls)
        self.assertEqual(calls[6:], ["docker rm box", hand.format("sync")])
        self.assertTrue(os.access(self.plugin, os.X_OK))
        self.assertFalse((self.root / "var/lib/urgency-demo/deploy.tar.gz").exists(), "The file of the deploy image is not kept")
        # Nothing is downloaded twice, and the daily task uses the same files.
        result, calls = self.sync("reset")
        self.assertEqual((result.returncode, calls), (0, ["aws s3 cp --only-show-errors s3://store/release/wanted wanted.new", hand.format("reset")]))

    def test_a_changed_file_is_never_used(self):
        for changes, reached in (({"compose": "another plugin"}, "aws"), ({"archive": "another deploy"}, "docker")):
            with self.subTest(changes=changes):
                self.release(**changes)
                result, calls = self.sync()
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse([line for line in calls if line.startswith(("docker", "python3"))])
                self.assertEqual(self.plugin.exists(), reached == "docker")
                self.assertFalse(list((self.root / "opt/urgency-demo").iterdir()))

    def test_the_machine_retires_itself(self):
        # The date is a label of the machine: it retires even if the store does not answer.
        self.labels(hours=-1)
        for unreachable in (False, True):
            with self.subTest(unreachable=unreachable):
                if unreachable:
                    (self.root / "unreachable").touch()
                result, calls = self.sync()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual([line for line in calls if not line.startswith("aws")], ["shutdown -h now"])

    def test_the_machine_retires_before_the_schedule(self):
        # A quarter of an hour earlier, so that each way of retiring leaves its own trace.
        self.release()
        for minutes, retired in ((10, True), (20, False)):
            with self.subTest(minutes=minutes):
                self.labels(hours=minutes / 60)
                result, calls = self.sync()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual("shutdown -h now" in calls, retired)

    def test_the_machine_retires_without_its_release_or_its_date(self):
        # Without them the machine does not know what to run or when to go: an hour after its start it retires.
        earlier = time.time() - 70 * 60
        for missing, said in (({}, "There is no release yet\n"), ({"retire_at": True}, "There is no date yet\n"), ({"store": True}, "There is no date yet\n")):
            with self.subTest(missing=missing):
                self.labels(**missing)
                (self.root / "var/lib/urgency-demo/labels").unlink(missing_ok=True)
                os.utime(self.root / "var/lib/urgency-demo/started")
                result, calls = self.sync()
                self.assertEqual((result.returncode, result.stdout, [line for line in calls if line.startswith("shutdown")]), (0, said, []))
                os.utime(self.root / "var/lib/urgency-demo/started", (earlier, earlier))
                result, calls = self.sync()
                self.assertEqual((result.returncode, result.stdout), (0, "No release in an hour: retiring\n"))
                self.assertEqual([line for line in calls if not line.startswith("aws")], ["shutdown -h now"])

    def test_the_retirement_does_not_need_docker(self):
        program(self.root / "bin/dnf", '#!/bin/bash\necho "dnf $*" >> "$CALLS"\nexit 1\n')
        result = self.run_script(str(self.root / "boot.sh"))
        self.assertEqual(self.calls(), ["systemctl daemon-reload", "systemctl enable --now urgency-sync.timer urgency-reset.timer",
                                        *["dnf install -y docker", "sleep 20"] * 5, "systemctl enable --now docker"], result.stderr)


class World:
    """The volumes, containers, images and store of a machine. Each version of the demo leaves its mark in the data."""

    def __init__(self, machine, folder):
        self.machine, self.folder, self.volumes, self.running, self.broken, self.actions = machine, folder, {}, None, set(), []
        self.store, self.versions, self.tags, self.loaded = {}, {}, {}, []

    def docker(self, *arguments, check=True):
        if arguments[:3] == ("volume", "rm", "--force"):
            assert self.running is None or arguments[3] != self.machine.DATA, "The volume is in use"
            self.volumes.pop(arguments[3], None)
        if arguments[:3] == ("load", "--quiet", "--input"):
            name, version = Path(arguments[3]).read_text().split()
            self.tags[f"urgency-{name.lower()}:local"] = f"id-{name}-{version}"
            self.loaded.append(f"{name.lower()} {version}")
        if arguments[:2] == ("image", "inspect"):
            return self.tags.get(arguments[-1], "")
        return ""

    def bucket(self, action, *arguments, data=None):
        """The store as aws s3 reaches it: a missing object is a failure."""
        key = next(item.removeprefix("s3://") for item in arguments if item.startswith("s3://"))
        if action == "rm":
            return None if self.store.pop(key, None) is None else ""
        if arguments[0] == "-":
            self.store[key] = data
            return ""
        if key not in self.store:
            return None
        if arguments[1] == "-":
            return self.store[key]
        Path(arguments[1]).write_text(self.store[key])
        return ""

    def publish(self, version, changed=(), missing=()):
        """The files of a version, each under its checksum, as publish.py push leaves them. A changed one keeps the name."""
        digests = {}
        for name in self.machine.LOADED:
            content = f"{name} {version}"
            digests[name] = "sha256:" + hashlib.sha256(content.encode()).hexdigest()
            self.versions[digests[name]] = version
            if name not in missing:
                self.store[f"files/{digests[name][7:]}.tar.gz"] = content + (" changed" if name in changed else "")
        return {**digests, "DEPLOY": "sha256:" + hashlib.sha256(version.encode()).hexdigest()}

    def duplicate(self, source, target):
        assert self.running is None, "The database must be stopped"
        self.volumes[target] = self.volumes[source]
        self.actions.append("copy" if target == self.machine.COPY else "restore")

    def runtime(self, action, release):
        self.running = release if action == "up" else None
        version = self.running and self.versions[release["APP"]]
        assert not self.running or self.tags["urgency-app:local"] == f"id-APP-{version}", "The containers would start other images"
        if self.running and version not in self.volumes.get(self.machine.DATA, ()):
            self.volumes[self.machine.DATA] = (*self.volumes.get(self.machine.DATA, ()), version)
        self.actions.append(action)
        return True

    def healthy(self):
        return self.running is not None and self.versions[self.running["APP"]] not in self.broken

    def write(self, text):
        self.volumes[self.machine.DATA] += (text,)

    def data(self):
        return " ".join(self.volumes.get(self.machine.DATA, ()))

    def round(self, version=None, action="sync", host=PUBLIC_HOST, **files):
        """Run one task and return what it did. A version that does not become healthy ends with a message."""
        if version:
            (self.folder / "wanted").write_text("".join(f"{key}={value}\n" for key, value in {
                "HOST": host, **self.publish(version, **files), "COMPOSE_SHA256": "c" * 64}.items()))
        self.actions, machine, failed = [], self.machine.Machine(self.folder), ""
        with mock.patch.multiple(self.machine, docker=self.docker, duplicate=self.duplicate, healthy=self.healthy), \
                mock.patch.multiple(machine, runtime=self.runtime, bucket=self.bucket):
            try:
                getattr(machine, action)()
            except SystemExit as error:
                failed = str(error)
        return self.actions, failed


class MachineTest(InfrastructureCase):
    UNHEALTHY = "The release is not healthy. It will be tried again in the next round"

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory(prefix="infra-")
        self.addCleanup(folder.cleanup)
        self.world = World(module("machine"), Path(folder.name))

    def test_updates_keep_the_data_and_going_back_recovers_it(self):
        world = self.world
        self.assertEqual(world.round("A"), (["up"], ""))
        self.assertEqual(world.round(), ([], ""), "A healthy machine is left alone")
        world.write("visit")
        self.assertEqual(world.round("B"), (["down", "copy", "up"], ""))
        world.write("later")
        self.assertEqual(world.data(), "A visit B later")
        self.assertEqual(world.round("A"), (["down", "restore", "up"], ""))
        self.assertEqual(world.data(), "A visit", "Going back returns to the data from before the update")
        self.assertEqual(world.round("A", host="other.example"), (["down", "up"], ""), "Another name does not touch the data")
        self.assertEqual(world.data(), "A visit")

    def test_a_release_that_takes_longer_than_its_start_is_reported_later(self):
        # A new machine starts slowly: the wait ends before the demo answers, and a later round finds it healthy.
        world = self.world
        world.broken = {"A"}
        self.assertEqual(world.round("A"), (["up"] * 3, self.UNHEALTHY))
        self.assertNotIn("state/healthy", world.store)
        world.broken = set()
        self.assertEqual(world.round(), ([], ""), "It already runs: nothing starts again")
        self.assertEqual(world.store["state/healthy"], (world.folder / "current").read_text())
        world.write("visit")
        self.assertEqual(world.round("B"), (["down", "copy", "up"], ""), "Its data is kept like that of any healthy release")
        self.assertEqual(world.round("A"), (["down", "restore", "up"], ""))
        self.assertEqual(world.data(), "A visit")

    def test_each_image_is_checked_and_loaded_once_before_anything_stops(self):
        world = self.world
        loaded = lambda version, *names: [f"{name.lower()} {version}" for name in names or world.machine.LOADED]
        self.assertEqual(world.round("A"), (["up"], ""))
        self.assertEqual(world.loaded, loaded("A"))
        world.write("visit")
        # A changed file, or one that the store does not give, leaves the demo as it was. The changed one is not kept.
        self.assertEqual(world.round("B", changed={"APP"}), ([], "The image of app differs from its release"))
        self.assertFalse((world.folder / "files" / f"{world.publish('B')['APP'][7:]}.tar.gz").exists())
        self.assertEqual(world.round("C", missing={"BEDS"}), ([], "The store did not give the image of beds"))
        self.assertTrue(world.healthy())
        self.assertEqual(world.data(), "A visit")
        # Back to the release that runs. When it stops answering, its files come again from the disk, without the store.
        self.assertEqual(world.round("A"), ([], ""))
        world.loaded, world.running = [], None
        world.store.clear()
        self.assertEqual(world.round(), (["down", "up"], ""))
        self.assertEqual(world.loaded, loaded("A", "WEB", "APP", "ASSIGNMENTS"))
        world.loaded = []
        self.assertEqual(world.round(action="reset"), (["down", "up"], ""))
        self.assertEqual(world.loaded, [], "A daily reset loads nothing")

    def test_orders_from_the_store_are_answered_once(self):
        world = self.world
        world.round("A")
        self.assertEqual(world.store["state/healthy"], (world.folder / "healthy").read_text())
        world.store.update({"orders/memory": "0123456789abcdef\n", "orders/restart": "not a mark\n"})
        self.assertEqual(world.round(), ([], ""))
        self.assertEqual(world.store["state/memory"], "ORDER=0123456789abcdef\nNo container is running\nRESULT=ok\n")
        self.assertFalse([key for key in world.store if key.startswith("orders/")], "Each order is taken once")
        self.assertNotIn("state/restart", world.store, "An order without its mark is dropped")
        # An order that fails says why, and the next round does not run it again.
        world.store["orders/verify"] = "fedcba9876543210\n"
        world.running = None
        world.broken = {"A"}
        self.assertEqual(world.round()[1], self.UNHEALTHY)
        self.assertEqual(world.store["state/verify"], "ORDER=fedcba9876543210\nThere is no healthy release to copy\nRESULT=failed\n")
        self.assertNotIn("orders/verify", world.store)

    def test_a_broken_release_never_replaces_the_good_copy(self):
        world = self.world
        world.round("A")
        world.write("visit")
        world.broken = {"B"}
        self.assertEqual(world.round("B"), (["down", "copy", "up", "up", "up"], self.UNHEALTHY))
        world.write("damage")
        self.assertEqual(world.round(), (["down", "up", "up", "up"], self.UNHEALTHY), "The copy is not made again")
        self.assertEqual(world.round("C"), (["down", "restore", "up"], ""))
        self.assertEqual(world.data(), "A visit C", "The next release starts from the data of the last good one")
        self.assertEqual(world.round("A"), (["down", "restore", "up"], ""))
        self.assertEqual(world.data(), "A visit")

    def test_a_release_that_never_worked_leaves_nothing(self):
        self.world.broken = {"A"}
        self.assertEqual(self.world.round("A")[1], self.UNHEALTHY)
        self.assertEqual(self.world.round("B"), (["down", "up"], ""))
        self.assertEqual(self.world.data(), "B")

    def test_the_watch_repairs_what_does_not_answer(self):
        self.world.round("A")
        self.world.write("visit")
        self.world.running = None
        self.assertEqual(self.world.round(), (["down", "up"], ""))
        self.assertEqual(self.world.data(), "A visit")

    def test_the_daily_reset_only_empties_the_database(self):
        self.assertEqual(self.world.round(action="reset"), ([], ""), "Nothing to reset yet")
        self.world.round("A")
        self.world.round("B")
        self.world.write("visit")
        self.assertEqual(self.world.round(action="reset"), (["down", "up"], ""))
        self.assertEqual(self.world.data(), "B")
        self.assertEqual(self.world.volumes[self.world.machine.COPY], ("A",), "The way back is kept")

    def test_a_different_copy_is_noticed(self):
        for copied, expected in ((["beds.x 1"], "Restored copy correct: 1 tables with the same contents\nRESULT=ok"),
                                 (["beds.x 2"], "The restored copy differs from the database\nRESULT=failed"),
                                 ([], "The restored copy differs from the database\nRESULT=failed")):
            with self.subTest(copied=copied), mock.patch.object(self.world.machine, "contents", side_effect=[["beds.x 1"], copied]):
                self.world.round("A")
                self.world.store["orders/verify"] = "0123456789abcdef\n"
                self.assertEqual(self.world.round()[1], "")
                self.assertEqual(self.world.store["state/verify"], f"ORDER=0123456789abcdef\n{expected}\n")
                self.assertTrue(self.world.healthy(), "The demo must be running again")

    def test_the_files_of_the_machine_run_on_its_python(self):
        # Amazon Linux 2023 brings Python 3.9.
        for name in ("infra/machine.py", "scripts/runtime.py"):
            with self.subTest(name):
                ast.parse((ROOT / name).read_text(), feature_version=(3, 9))


class GuideTest(InfrastructureCase):
    """Follow docs/aws.md from beginning to end, as written, against the simulated provider."""

    ACCOUNT = "4" * 12  # Built here, so that no text of the repository holds an account number.
    LOGS = ("The bucket of the logs still has records, which the provider deletes three or four days after they arrive. "
            "Nothing was removed: wait at least three days without using the store, then try again")

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory(prefix="infra-")
        self.addCleanup(folder.cleanup)
        home, simulated = Path(folder.name), Path(provider.__file__).read_text()
        self.repository, self.events, self.orders = Repository(home / "demo"), home / "events", home / "docker"
        for name in ("aws", "docker", "curl"):
            program(home / "bin" / name, simulated)
        program(self.repository.root / "gradlew", simulated)
        self.repository.commit("build: add the wrapper")
        # What a terminal of the person holds. Nothing that one block sets reaches the next one.
        self.environment = {"PATH": f"{home / 'bin'}:{os.environ['PATH']}", "HOME": str(home), "SIMULATED": str(home), "AWS_PROFILE": "demo"}
        self.private = home / "urgencia-publicacion"
        self.private.mkdir(mode=0o700)
        for phase in self.bundle["plan"]["phases"]:
            (self.private / f"{phase}.json").write_text(json.dumps(self.approval(phase)))
        (self.private / "terminos.txt").write_text("Secret-Place\n")
        self.blocks, opened = [], None
        for line in (ROOT / "docs/aws.md").read_text().splitlines():
            if line.startswith("```"):
                self.blocks += [(section, opened[0], "\n".join(opened[1:]))] if opened else []
                opened = None if opened else [line[3:]]
            elif opened:
                opened.append(line)
            elif line.startswith("#"):
                section = line.lstrip("# ")

    def done(self):
        return self.events.read_text().splitlines() if self.events.exists() else []

    def commit(self):
        return self.repository.git("rev-parse", "HEAD")[:7]

    def block(self, text, answers="", **changes):
        # Each block in a shell of its own, where the person confirms each change.
        return execute(["bash", "-euo", "pipefail", "-c", 'python3() { command python3 "$@" <<< aplicar; }\n' + text],
                       cwd=self.repository.root, env={**self.environment, **changes}, input=answers, timeout=240)

    def wait(self):
        """Days later, as the guide asks before removing foundation: the provider has deleted every record of the logs."""
        path = self.events.parent / "state.json"
        state = json.loads(path.read_text())
        state["logs"] = []
        path.write_text(json.dumps(state))

    def publish(self, *arguments, answer="aplicar\n", **changes):
        result = execute([sys.executable, "-B", "infra/publish.py", *arguments], cwd=self.repository.root, input=answer,
                         env={**self.environment, "PRIVADO": str(self.private), **changes})
        self.assertNotIn("Traceback", result.stderr)
        return result

    def test_scn_015_guide_can_be_followed_in_order(self):
        self.follow("now", "plan FREE", "account")

    def test_guide_also_works_in_a_shared_account_and_if_the_plan_ends_later(self):
        # The documents of the provider contradict each other about when a cancelled plan ends.
        self.follow("later", "plan kept", "project")

    def follow(self, cancellation, recovered, scope):
        answers = {"Autorizaciones": self.ACCOUNT + "\n", "ENT-00": "demo" + "@" + "example.test\n" + scope + "\n"}
        first, second, printed = self.commit(), None, []
        for section, language, text in self.blocks:
            if language != "sh" or scope == "account" and text.startswith("# Solo en una cuenta compartida"):
                continue
            if section == "Actualización" and second is None:
                # The person publishes a second commit, already verified.
                self.repository.git("commit", "-q", "--allow-empty", "-m", "fix: second version")
                second = self.commit()
            if "publish.py remove foundation" in text:
                self.wait()
            result = self.block(text, answers.get(section.split(":")[0], ""), SIMULATED_CANCELLATION=cancellation)
            self.assertEqual(result.returncode, 0, "\n".join([section, *self.done()[-3:], result.stderr[-1500:]]))
            printed.append(result.stdout)
        self.assertNotEqual(first, second)
        # Each file of a commit goes to the store once, Compose last, and the machine only learns of it through its release.
        uploads = lambda commit: [*(f"upload urgency-{name} {commit}" for name in IMAGES), "upload compose"]
        visits = lambda *items: [f"visit {item}" for item in items]
        opening = "POST /api/v1/sessions"
        checked = [*visits("GET / 200", "GET /api/v1/health 200", opening + " 403", "GET /actuator/health 404"), "direct http://simulated-Machine-PublicIp:8080/"]
        released = ["state healthy", "visit GET /api/v1/health 200"]
        self.assertEqual(self.done(), [
            # ENT-00: an account that can join the plan and where nothing else charges per resource, alarms and the store, the
            # label of a shared account, files, machine with its release, plan and restore check. Only then the address opens.
            "account PAID", "services", f"foundation CREATE 5 {scope}", *(["label Active"] if scope == "project" else []), *uploads(first),
            "demo CREATE on disabled", f"release {first}", "plan FREE", "order verify", "demo UPDATE on enabled", f"release {first}", *checked,
            # Thirty openings from here reach the limit, and thirty more that each claim another address do not escape it.
            *visits(*[opening + " 403"] * 9, *[opening + " 429"] * 51), "order memory",
            # After the date both ways of retiring are seen, and the address closes the same day without a release.
            "machines", "trail", "demo UPDATE off disabled", "release removed",
            # The cancellation is tried with the address closed and the plan has to come back.
            "plan cancelled", recovered,
            # ENT-04: the services again, its own budget, the files that were already uploaded and the address closed until checked.
            "services", f"foundation UPDATE 20 {scope}", "demo UPDATE on disabled", f"release {first}", "order verify",
            "demo UPDATE on enabled", f"release {first}", *checked,
            # Two browsers, a restart of Urgencia and the internal routes.
            *visits("GET /api/v1/bootstrap 200", opening + " 201") * 2, "order restart",
            *visits("GET /api/v1/health 200", "GET /api/v1/bootstrap 200", "GET /healthz 404", "GET /actuator/health 404", "GET /internal/v1/assignments 404"),
            # Update and way back without touching the stacks, each one seen on the machine.
            *uploads(second), f"release {second}", *released, f"release {first}", *released,
            # Removal. The store is emptied once the machine is gone, the alarms are the last to go and nothing of the demo is left.
            "demo UPDATE off disabled", "release removed", "machines", "plan cancelled", "demo DELETE", "store emptied", "foundation DELETE", "leftovers"])
        self.assertEqual(printed[-1].splitlines()[-3:], ["Being deleted by the provider: kms key/simulated-Key, on 2027-01-08",
                                                         "With the same label but not created by these stacks, so left alone: 1",
                                                         "The demo left nothing behind"])
        self.assertEqual(json.loads((self.private / "windows.json").read_text()).keys(), {"ENT-00", "ENT-04"})
        for name in ("windows.json", "session-1.txt", "session-2.json"):
            self.assertEqual(stat.S_IMODE((self.private / name).stat().st_mode), 0o600, name)
        self.assertEqual((self.private / "cuenta.txt").read_text(), self.ACCOUNT + "\n")
        self.assertEqual(self.repository.git("status", "--porcelain"), "", "Publishing must not change the tree")

    def test_each_block_starts_in_the_authorized_account(self):
        used = [text for _, language, text in self.blocks if language == "sh" and re.search(r"publish\.py|\baws ", text)]
        self.assertGreater(len(used), 15)
        for text in used:
            self.assertIn(". infra/session.sh", re.split(r"python3 infra/publish\.py|\baws ", text)[0], text)
        self.assertFalse(stat.S_IMODE((INFRA / "session.sh").stat().st_mode) & 0o111, "It is read by each block, never run")
        (self.private / "cuenta.txt").write_text(self.ACCOUNT + "\n")
        result = self.block(". infra/session.sh\necho reached")
        self.assertEqual((result.returncode, result.stdout), (0, "The credentials belong to the authorized account\nreached\n"), result.stderr)
        for changes, expected in (({"AWS_PROFILE": ""}, "Choose the profile of the authorized account first: export AWS_PROFILE=<perfil-autorizado>"),
                                  ({"SIMULATED_IDENTITY": "5" * 12}, "These credentials belong to another account. Nothing was done")):
            with self.subTest(expected):
                result = self.block(". infra/session.sh\necho reached", **changes)
                self.assertEqual((result.returncode, result.stdout), (1, ""))
                self.assertIn(expected, result.stderr.splitlines())

    def test_blocks_ask_in_a_way_that_zsh_also_understands(self):
        # In zsh, read -p reads from a coprocess instead of showing the question, and the block stops there.
        blocks = [text for _, language, text in self.blocks if language == "sh"]
        self.assertEqual(len([line for text in blocks for line in text.splitlines() if re.search(r"; read -r [A-Z]+$", line)]), 3)
        for text in blocks:
            self.assertNotRegex(text, r"\bread\b[^\n]*\s-[A-Za-z]*p", text)

    def test_orders_stop_before_changing_anything(self):
        private = str(self.private)
        (self.private / "cuenta.txt").write_text(self.ACCOUNT + "\n")

        def ready(*arguments, **changes):
            result = self.publish(*arguments, **changes)
            self.assertEqual(result.returncode, 0, result.stderr)

        def refused(expected, *arguments, **changes):
            before = self.done()
            with self.subTest(expected):
                result = self.publish(*arguments, **changes)
                self.assertEqual(result.returncode, 1)
                self.assertIn(expected, result.stderr.splitlines())
                self.assertEqual(self.done(), before)
        # The private folder and the account of the credentials come before any call to the provider.
        open_folder = "Only its owner may open the private folder: chmod 0700"
        refused("The private folder must be an existing absolute path. See Autorizaciones in docs/aws.md", "phase", "ENT-00", "urgencia-publicacion")
        refused("The private folder cannot be inside the repository", "phase", "ENT-00", str(self.repository.root / "infra"))
        self.private.chmod(0o750)
        refused(open_folder, "phase", "ENT-00", private)
        refused(open_folder, "eligible")
        self.private.chmod(0o700)
        refused("These credentials belong to another account. Nothing was done", "eligible", SIMULATED_IDENTITY="5" * 12)
        result = self.publish("eligible", SIMULATED_ACCOUNT="FREE")
        self.assertEqual((result.returncode, result.stderr), (1, "This account is in the plan FREE of the provider and cannot join the free plan of the "
                                                                 "content network. Do not go on: see Cuenta en el plan gratuito de AWS in docs/aws.md\n"))
        # Read only, and every service that would charge per resource is named.
        result = self.publish("services", SIMULATED_SERVICES="processes,disks,store,inspector-ec2,inspector-ecr,config,securityhub,backup")
        self.assertEqual((result.returncode, result.stderr), (1, "Stop: GuardDuty S3_DATA_EVENTS reads each request to the store; GuardDuty "
                                                                 "EBS_MALWARE_PROTECTION scans its disk; GuardDuty RUNTIME_MONITORING watches the processes of "
                                                                 "the machine; Inspector scans EC2; Config records each resource; Security Hub checks each "
                                                                 "resource; Backup has plans that may copy the disk. The estimate leaves it out: exclude the "
                                                                 "demo from it, or add its price to infra/plan.json and approve again\n"))
        # The demo has no registry: images scanned there charge nothing for it.
        self.assertEqual(self.publish("services", SIMULATED_SERVICES="inspector-ecr").returncode, 0)
        self.assertEqual(self.publish("services").stdout.splitlines()[-1], "Nothing else of the account charges for the resources of the demo")
        ready("phase", "ENT-00", private)
        ready("set", private, "foundation", "AlertAddress=demo" + "@" + "example.test", "BudgetScope=project")
        refused("Nothing was applied", "change", "ENT-00", private, "foundation", answer="no\n")
        refused("aws --region us-east-1 failed", "push", private)
        ready("change", "ENT-00", private, "foundation")
        note = self.repository.root / "note.txt"
        note.write_text("not in the commit")
        refused("The tree has changes. The images must come from one commit", "push", private)
        self.assertFalse(self.orders.exists(), "Nothing must be built from a tree with changes")
        note.unlink()
        (self.private / "terminos.txt").write_text("urgency\n")
        refused("Nothing was uploaded. Identity found, as validate.py --identity shows:", "push", private)
        self.assertFalse(self.orders.exists(), "Nothing must be built while the search finds identity")
        (self.private / "terminos.txt").write_text("Secret-Place\n")
        refused("Image build aborted: urgency-app was built for linux/arm64", "push", private, SIMULATED_APP="linux/arm64")
        refused("urgency-deploy is for linux/arm64 and the machine needs linux/amd64. Nothing was uploaded", "push", private,
                SIMULATED_DEPLOY="linux/arm64")
        refused("urgency-postgres is for linux/arm64 and the machine needs linux/amd64. Nothing was uploaded", "push", private,
                SIMULATED_POSTGRES="linux/arm64")
        refused("The downloaded Compose differs from the checksum of its project. Nothing was uploaded", "push", private, SIMULATED_COMPOSE="changed")
        ready("push", private)
        # A commit is uploaded once: its files are kept and nothing is uploaded again.
        before = self.done()
        self.assertEqual(self.publish("push", private).stdout.splitlines()[0], "This commit was already uploaded, its files are kept")
        self.assertEqual(self.done(), before)
        ready("set", private, "demo", "MachineImage=ami-0123abcd", "OriginPrefixList=pl-0123abcd", "StorePrefixList=pl-0456cdef",
              "AvailabilityZone=us-east-1a", "Power=on")
        # In a shared account the machine waits until the budget counts its label.
        label = "The budget counts the label project, which is not an active cost label yet. See La cuenta in docs/aws.md"
        refused(label, "change", "ENT-00", private, "demo")
        refused(label, "label")
        activated = execute(["aws", "ce", "update-cost-allocation-tags-status", "--cost-allocation-tags-status", "TagKey=project,Status=Active"],
                            env={**self.environment, "AWS_DEFAULT_REGION": "us-east-1"})
        self.assertEqual(activated.returncode, 0, activated.stderr)
        ready("label")
        refused("demo: its creation failed and was undone. Remove it with publish.py remove demo and apply again", "change", "ENT-00", private, "demo",
                SIMULATED_ROLLBACK="urgency-demo-demo")
        ready("change", "ENT-00", private, "demo")
        # The trial ran in its window. Another window of the same phase is another decision.
        approval = (self.private / "ENT-00.json").read_text()
        moved = {**json.loads(approval), "retireAt": (datetime.fromisoformat(json.loads(approval)["retireAt"]) - timedelta(minutes=1)).isoformat()}
        (self.private / "ENT-00.json").write_text(json.dumps(moved))
        refused("ENT-00: the machine was already on in another window of this phase. Another window is a new decision of the owner",
                "change", "ENT-00", private, "demo")
        (self.private / "ENT-00.json").write_text(approval)
        # Open, without the free plan first and then with a plan that is still pending.
        closed = "The public address stays closed: the free plan is not active, and without it the traffic has no limit"
        ready("set", private, "demo", "PublicAccess=enabled")
        refused(closed, "change", "ENT-00", private, "demo")
        ready("plan", SIMULATED_PLAN="PENDING_APPROVAL")
        refused(closed, "change", "ENT-00", private, "demo")
        # A plan that is active but already has an end does not cover the visits either. Cancelling twice changes nothing.
        ready("leave")
        ready("plan")
        for _ in range(2):
            self.assertEqual(self.publish("leave", SIMULATED_CANCELLATION="later").stdout, "The plan is still ACTIVE until 2027-01-01T00:00:00Z\n")
        refused(closed, "change", "ENT-00", private, "demo")
        # A plan without its status is looked at in the console.
        path = self.events.parent / "state.json"
        state = json.loads(path.read_text())
        del state["plan"]["status"]
        path.write_text(json.dumps(state))
        refused("The provider did not give the status of the plan. Look at it in the console before going on", "leave")
        # The approval of the trial does not open the publication.
        (self.private / "ENT-04.json").unlink()
        refused("ENT-04 is not authorized", "change", "ENT-04", private, "demo")
        refused("There are no previous images to go back to", "back", private)
        # A release needs a machine that is on, and the store is only emptied once the machine is gone.
        ready("set", private, "demo", "Power=off", "PublicAccess=disabled")
        refused("demo: there is no machine to receive the images. Turn it on with publish.py change", "release", "ENT-00", private)
        refused("Remove demo first: its machine reads the store", "empty")
        # The records of the requests to the store come first, and only once they are gone the store itself.
        refused(self.LOGS, "remove", "foundation")
        self.wait()
        refused("The store still has files. Nothing was removed: empty it with publish.py empty", "remove", "foundation")
        self.assertEqual(self.done()[-4:], ["plan FREE", "plan cancelled", "plan FREE", "plan cancelled"])

    def test_checks_report_what_differs(self):
        """The orders that look at the published demo fail when it does not answer as the guide expects."""
        (self.private / "cuenta.txt").write_text(self.ACCOUNT + "\n")
        (self.private / "demo.json").write_text(json.dumps([{"ParameterKey": "RetireAt", "ParameterValue": "2026-12-25T19:00:00"}]))
        outputs = {"PublicUrl": "https://" + PUBLIC_HOST, "MachineId": "simulated-Machine", "MachineAddress": "simulated-Machine-PublicIp"}
        stacks = {"demo": {"parameters": {"Power": "on", "PublicAccess": "enabled"}, "outputs": outputs, "keys": []},
                  "foundation": {"parameters": {}, "outputs": {"Store": "simulated-Store", "Logs": "simulated-Logs"}, "keys": ["Key"]}}
        state = {"stacks": stacks, "changes": {}, "objects": {}, "keys": {"simulated-Key": "Enabled"}, "plan": None, "label": None, "clock": 0,
                 "limits": {}, "openings": [], "sessions": {}}
        path = self.events.parent / "state.json"
        path.write_text(json.dumps(state))

        def check(*arguments, **changes):
            result = self.publish(*arguments, **changes)
            return result.returncode, result.stderr.strip()
        limit, private = "The limit of openings does not count the real address of each visitor", str(self.private)
        self.assertEqual(check("check", "open"), (0, ""))
        self.assertEqual(check("check", "private"), (0, ""))

        def limited(**changes):
            rested = json.loads(path.read_text())
            rested["clock"] += 60000  # A minute later the limit is full again.
            path.write_text(json.dumps(rested))
            result = self.publish("check", "limit", **changes)
            return result.returncode, result.stdout.splitlines()[1], result.stderr.strip()
        # Without a limit, and with one that an invented address escapes, none of those reaches 429. With the limit, one opening
        # comes back every three seconds, so sent one every half second a few pass. Slower than one a second more than ten
        # pass, and the check can no longer vouch for the limit.
        for changes, code, forged in (({"SIMULATED_LIMIT": "none"}, 1, "30 x 403"), ({"SIMULATED_LIMIT": "first"}, 1, "30 x 403"),
                                      ({"SIMULATED_PACE": "500"}, 0, "5 x 403, 25 x 429"), ({"SIMULATED_PACE": "1000"}, 0, "10 x 403, 20 x 429"),
                                      ({"SIMULATED_PACE": "1100"}, 1, "11 x 403, 19 x 429")):
            with self.subTest(**changes):
                self.assertEqual(limited(**changes), (code, "Claiming other addresses: " + forged, limit if code else ""))
        # An order that the machine could not run is reported with its answer.
        self.assertEqual(check("inside", "verify"), (0, ""))
        self.assertEqual(check("inside", "verify", SIMULATED_ORDER="failed"), (1, "The machine could not run verify"))
        (self.private / "session-1.txt").write_text("# Netscape HTTP Cookie File\n")
        (self.private / "session-1.json").write_text(json.dumps({"csrfToken": "csrf-session-9"}))
        self.assertEqual(check("check", "resumed", private), (1, "The session was lost"))
        # Each way of retiring leaves its own trace, and one alone is reported.
        trace = "One of the two ways did not act. The other one is then the only one: see G4 in docs/security/OPS-002-controls.md"
        self.assertEqual(check("retired", private), (0, ""))
        for way in ("itself", "schedule", "none"):
            with self.subTest(way=way):
                self.assertEqual(check("retired", private, SIMULATED_RETIREMENT=way), (1, trace))
        self.assertEqual(check("machines"), (0, ""))
        self.assertEqual(check("machines", SIMULATED_RETIREMENT="none"), (1, "A machine of the demo is still there: 1"))
        # What the stacks left is listed by service and name, never with the account. A resource of others is only counted.
        result = self.publish("leftovers")
        self.assertEqual((result.returncode, result.stderr), (1, "The demo left something behind\n"))
        self.assertEqual(result.stdout.splitlines(), ["Left by the demo: ec2 vpc/simulated-Network", "Left by the demo: s3 simulated-Store",
                                                      "Left by the demo: kms key/simulated-Key",
                                                      "Stack still there: urgency-demo-demo", "Stack still there: urgency-demo-foundation",
                                                      "With the same label but not created by these stacks, so left alone: 1"])
        # Each request to the store leaves a record that lives three or four days. A refusal looks only at the logs, so asking
        # again every day never leaves the record that the next attempt would find.
        records = len(json.loads(path.read_text())["logs"])
        self.assertGreater(records, 0, "The orders above used the store")
        for _ in range(2):
            self.assertEqual(check("remove", "foundation"), (1, self.LOGS))
        state = json.loads(path.read_text())
        self.assertIn("foundation", state["stacks"])
        self.assertEqual(len(state["logs"]), records, "A refusal must not use the store")
        # Every record, version and marker of the bucket is listed: none may be older than four days.
        for age, code in ((timedelta(days=3, hours=23), 0), (timedelta(days=4, hours=1), 1)):
            state["logs"].append({"at": (datetime.now(timezone.utc) - age).isoformat(timespec="seconds"), "order": 0})
            path.write_text(json.dumps(state))
            self.assertEqual(check("logs"), (code, "The logs are kept longer than the guide says: see E7 in docs/security/OPS-002-controls.md" if code else ""))

    def test_documents_lead_to_the_guide(self):
        example, = [json.loads(text) for _, language, text in self.blocks if language == "json"]
        evening = datetime(2026, 12, 21, 23, 30, tzinfo=timezone.utc)
        self.assertEqual(self.validator.phase_problems(self.bundle["plan"], "ENT-04", example, evening), [], "The example must be acceptable")
        for name in ("README.md", "docs/setup.md"):
            with self.subTest(document=name):
                text = (ROOT / name).read_text()
                self.assertIn("infrastructureTest", text)
                self.assertIn("aws.md", text)
        self.assertIn("05:00", (ROOT / "README.md").read_text(), "A visitor must know when the data is reset")


class ComposeParityTest(InfrastructureCase):
    """The published containers are the verified ones, except for the differences listed here."""

    COMMON = {"restart", "logging"}
    CHANGES = {"db": COMMON | {"image", "mem_limit", "cpus", "pids_limit", "security_opt"}, "app": COMMON | {"environment"}, "assignments": COMMON,
               "beds": COMMON, "web": COMMON | {"mem_limit", "ports", "environment", "entrypoint", "command"}}

    def config(self, *files):
        environment = {key: value for key, value in os.environ.items() if not key.startswith(("COMPOSE_", "URGENCY_", "BEDS_"))}
        result = execute(["docker", "compose", "--env-file", "/dev/null", *[part for name in files for part in ("-f", str(ROOT / name))],
                          "config", "--format", "json"], env={**environment, "URGENCY_PUBLIC_HOST": PUBLIC_HOST, "URGENCY_SECRETS_DIR": "/keys"})
        self.assertEqual(result.returncode, 0, f"Compose could not resolve the topology: {result.stderr}")
        return json.loads(result.stdout)

    def test_scn_015_published_containers_keep_the_verified_isolation(self):
        local, cloud = self.config("compose.yaml"), self.config("compose.yaml", "infra/compose.cloud.yaml")
        self.assertEqual(cloud["services"].keys(), self.CHANGES.keys(), "The messaging stays off")
        for name, expected in self.CHANGES.items():
            with self.subTest(service=name):
                before, after = local["services"][name], cloud["services"][name]
                self.assertEqual({key for key in before.keys() | after.keys() if before.get(key) != after.get(key)}, expected)
                self.assertEqual(after["restart"], "unless-stopped")
                self.assertEqual(after["logging"], {"driver": "local", "options": {"max-size": "10m", "max-file": "3"}})
                self.assertGreater(int(after["mem_limit"]), 0)
                self.assertIn("no-new-privileges:true", after["security_opt"])
                added = {key: value for key, value in (after.get("environment") or {}).items() if key not in (before.get("environment") or {})}
                self.assertEqual(added, {"app": {"URGENCY_ALLOWED_ORIGINS": "https://" + PUBLIC_HOST}, "web": {"PUBLIC_HOST": PUBLIC_HOST}}.get(name, {}))
                self.assertEqual([(port.get("host_ip"), port["target"], port["published"]) for port in after.get("ports", [])],
                                 [(None, 8080, "8080")] if name == "web" else [])
        self.assertEqual(cloud["networks"]["edge"].pop("driver_opts"), {"com.docker.network.bridge.enable_ip_masquerade": "false"})
        for section in ("networks", "volumes", "secrets"):
            self.assertEqual(cloud[section], local[section])


class RehearsalTest(InfrastructureCase):
    """Run the program of the machine, taken from its image, on real containers, with a folder in the place of the store."""

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory(prefix="infra-")
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        self.home, self.state, self.store, self.project = root / "home", root / "state", root / "store", "infra" + secrets.token_hex(6)
        self.image = f"{self.project}-deploy:local"
        self.state.mkdir(mode=0o700)
        (self.state / "labels").write_text("STORE=store\nRETIRE_AT=2099-01-01T00:00:00\n")
        # The store is a folder, with the same answers as aws s3. The images are the ones built here, so loading the file of
        # each one only proves that it is the file of the release: the deploy image goes through a real file below.
        program(root / "bin/aws", "\n".join([
            "#!/bin/bash", '[[ $1 == s3 && ${*: -1} == --only-show-errors ]] || exit 2',
            'place() { if [[ $1 == s3://store/* ]]; then echo "$STORE/${1#s3://store/}"; else echo "$1"; fi; }',
            'case "$2 $3 $4" in',
            '  "cp - "*) mkdir -p "$(dirname "$(place "$4")")" && cat > "$(place "$4")";;',
            '  cp*" -") cat "$(place "$3")";;',
            '  cp*) cp "$(place "$3")" "$(place "$4")";;',
            '  rm*) rm "$(place "$3")";;',
            '  *) exit 2;;',
            "esac", ""]))
        program(root / "bin/docker", f'#!/bin/sh\ncase "$1" in load) exit 0;; esac\nexec {shutil.which("docker")} "$@"\n')
        self.environment = {**{key: value for key, value in os.environ.items() if not key.startswith(("COMPOSE_", "URGENCY_", "BEDS_"))},
                            "PATH": f"{root / 'bin'}:{os.environ['PATH']}", "COMPOSE_PROJECT_NAME": self.project, "STORE": str(self.store)}
        # The machine runs the pinned PostgreSQL under the name that infra/compose.cloud.yaml gives it.
        pinned = self.bundle["plan"]["images"]["postgres"]["base"][0]
        if execute(["docker", "image", "inspect", pinned]).returncode:
            self.docker("pull", "--quiet", pinned, timeout=300)
        self.docker("tag", pinned, "urgency-postgres:local")
        self.addCleanup(self.clean)

    def clean(self):
        label = "label=com.docker.compose.project=" + self.project
        for kind, names in (("container", execute(["docker", "ps", "-aq", "--filter", label]).stdout.split() + [self.project + "-trial"]),
                            ("network", execute(["docker", "network", "ls", "-q", "--filter", label]).stdout.split()),
                            ("volume", [f"{self.project}_{name}" for name in ("pgdata", "previous", "trial")]),
                            ("image", [self.image, "urgency-postgres:local"])):
            for name in names:
                execute(["docker", kind, "rm", *(["-fv"] if kind == "container" else []), name])

    def docker(self, *arguments, timeout=60):
        result = execute(["docker", *arguments], timeout=timeout, env={**os.environ, "BUILDX_NO_DEFAULT_ATTESTATIONS": "1"})
        self.assertEqual(result.returncode, 0, f"docker {arguments[0]}: {(result.stdout + result.stderr)[-1500:]}")
        return result.stdout

    def service(self, name):
        return self.docker("ps", "--quiet", "--filter", "label=com.docker.compose.project=" + self.project,
                           "--filter", "label=com.docker.compose.service=" + name).strip()

    def sql(self, query):
        return self.docker("exec", self.service("db"), "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "urgency", "-c", query).split()

    def publish(self, version):
        """The files of a release in the store, each under its checksum, as publish.py push leaves them."""
        digests = {}
        for name in IMAGES:
            content = f"{name} {version}\n".encode()
            digests[name] = "sha256:" + hashlib.sha256(content).hexdigest()
            (self.store / "files").mkdir(parents=True, exist_ok=True)
            (self.store / "files" / f"{digests[name][7:]}.tar.gz").write_bytes(content)
        return digests

    def order(self, name):
        """An order through the store, answered in the next round of the machine."""
        mark = secrets.token_hex(8)
        (self.store / "orders").mkdir(parents=True, exist_ok=True)
        (self.store / "orders" / name).write_text(mark + "\n")
        self.machine("sync")
        self.assertFalse((self.store / "orders" / name).exists(), "The order is taken once")
        lines = (self.store / "state" / name).read_text().splitlines()
        self.assertEqual((lines[0], lines[-1]), (f"ORDER={mark}", "RESULT=ok"), lines)
        return "\n".join(lines[1:-1])

    def machine(self, action, digests=None):
        if digests:
            (self.state / "wanted").write_text(self.release_text(digests))
        started = time.monotonic()
        result = execute([sys.executable, "-B", str(self.home / "infra/machine.py"), action, str(self.state)], env=self.environment, timeout=400)
        output = result.stdout + result.stderr
        self.assertFalse([path.name for path in (self.state / "keys").glob("*") if path.read_text() in output], "Credential disclosure")
        self.assertEqual(result.returncode, 0, output[-2500:])
        print(f"Machine {action}: {time.monotonic() - started:.0f} s")
        return result.stdout

    def request(self, path, host=PUBLIC_HOST):
        connection = http.client.HTTPConnection("127.0.0.1", 8080, timeout=20)
        with contextlib.closing(connection):
            connection.request("GET", path, headers={"Host": host})
            answer = connection.getresponse()
            return answer.status, answer.read().decode("utf-8", "replace")

    def send(self, method, path, headers=None, visitor="198.51.100.1"):
        """A request to the API as the content network delivers it, with the address of the visitor at the end of the header."""
        connection = http.client.HTTPConnection("127.0.0.1", 8080, timeout=20)
        with contextlib.closing(connection):
            connection.request(method, "/api/v1/" + path, body="{}" if method == "POST" else None, headers={
                "Host": PUBLIC_HOST, "X-Forwarded-For": visitor, "Content-Type": "application/json", **(headers or {})})
            answer = connection.getresponse()
            return answer.status, json.loads(answer.read()), answer.getheader("Set-Cookie")

    def metadata(self, image):
        config = json.loads(self.docker("image", "inspect", image))[0]["Config"]
        history = self.docker("image", "history", "--no-trunc", "--format", "{{.CreatedBy}}", image)
        return {*(config.get("Env") or []), *(f"{key}={value}" for key, value in (config.get("Labels") or {}).items()), *history.splitlines()}

    def test_scn_015_rehearsal_of_the_machine(self):
        # Through the entry point of the product, which takes turns with the suites that build the same tags in the background.
        # It may wait 600 s for its turn and then build for 480 s, so this limit is above both.
        built = execute([sys.executable, "-B", "-c", "import runtime; runtime.build_images()"], timeout=1100, cwd=ROOT,
                        env={**os.environ, "PYTHONPATH": str(ROOT / "scripts")})
        self.assertEqual(built.returncode, 0, "The images could not be built")
        self.docker("build", "--network=none", "--tag", self.image, "--file", str(INFRA / "Dockerfile"), str(ROOT), timeout=120)
        # It never runs: nothing in it is root and there is no process to check.
        config = json.loads(self.docker("image", "inspect", self.image))[0]["Config"]
        self.assertEqual((config.get("User"), config.get("Healthcheck"), config.get("Cmd"), config.get("Entrypoint")), ("65534:65534", {"Test": ["NONE"]}, None, None))
        # The deploy image travels as the machine receives it: a compressed file that Docker loads.
        archive = self.home.parent / "deploy.tar"
        self.docker("save", "--output", str(archive), self.image)
        with archive.open("rb") as source, gzip.open(str(archive) + ".gz", "wb") as target:
            shutil.copyfileobj(source, target)
        self.docker("image", "rm", self.image)
        self.docker("load", "--quiet", "--input", str(archive) + ".gz")
        box = self.docker("create", self.image, "none").strip()
        self.docker("cp", box + ":/urgency", str(self.home))
        self.docker("rm", box)
        carried = {str(path.relative_to(self.home)): path.read_text() for path in self.home.rglob("*") if path.is_file()}
        self.assertEqual(carried, {name: (ROOT / name).read_text() for name in
                                   ("compose.yaml", "infra/compose.cloud.yaml", "infra/machine.py", "scripts/runtime.py")})
        first, other = self.publish("first"), self.publish("other")

        self.machine("sync", first)
        self.assertEqual((self.store / "state/healthy").read_text(), (self.state / "healthy").read_text(), "The store shows the release that answers")
        keys = {path.name: path.read_text() for path in (self.state / "keys").iterdir()}
        self.assertEqual(self.request("/api/v1/health"), (200, '{"status":"ok"}'))
        code, page = self.request("/")
        self.assertEqual(code, 200)
        self.assertIn("<html", page.lower())
        for host in ("localhost:8080", "rebind.example", PUBLIC_HOST + ".rebind.example"):
            with self.subTest("Unpublished host", host=host):
                self.assertEqual(self.request("/", host)[0], 421)
        for path in ("/actuator/health", "/internal/v1/assignments", "/estado"):
            with self.subTest("Private route", path=path):
                self.assertIn(self.request(path)[0], (403, 404))
        with self.subTest("The probe only answers to the machine"):
            self.assertEqual([self.request("/healthz", host)[0] for host in ("127.0.0.1:8080", PUBLIC_HOST)], [200, 404])
        # A session through the published name. Tokens are never printed.
        opening = {"X-CSRF-Token": self.send("GET", "bootstrap")[1]["csrfToken"]}
        self.assertEqual(self.send("POST", "sessions", {**opening, "Origin": "http://127.0.0.1:8080"})[:2], (403, {"code": "origin_rejected"}))
        status, opened, cookie = self.send("POST", "sessions", {**opening, "Origin": "https://" + PUBLIC_HOST})
        self.assertEqual(status, 201)
        self.assertTrue("Secure" in cookie.split("; "), "The cookie of a published session only travels over HTTPS")
        resumed = lambda: self.send("GET", "bootstrap", {"Cookie": cookie.split(";")[0]})[1]
        self.assertTrue(resumed() == opened, "The session must continue")
        with self.subTest("Openings are counted for each visitor"):
            # A visitor can write any address, but the content network adds the real one after it.
            answers = []
            while 429 not in answers and len(answers) <= 30:
                answers.append(self.send("POST", "sessions", visitor=f"203.0.113.{len(answers)}, 198.51.100.7")[0])
            self.assertEqual((answers[:10], answers[-1]), ([403] * 10, 429))
            self.assertEqual(self.send("POST", "sessions", visitor="198.51.100.7, 198.51.100.8")[0], 403)
        with self.subTest("Containers without a way out"):
            self.assertEqual(self.docker("network", "inspect", "--format", '{{index .Options "com.docker.network.bridge.enable_ip_masquerade"}}',
                                         self.project + "_edge").strip(), "false")
        # The evidence for the size of the machine, as the order of the guide shows it.
        print("\n".join("Memory " + line for line in self.order("memory").splitlines()))

        compare = module("machine").contents
        before = compare(self.service("db"))
        self.sql("CREATE TABLE beds.mark (text text); INSERT INTO beds.mark VALUES ('first')")
        after = compare(self.service("db"))
        self.sql("UPDATE beds.mark SET text = 'changed'")
        self.assertEqual(len({str(before), str(after), str(compare(self.service("db")))}), 3, "Each change must be noticed")
        self.sql("UPDATE beds.mark SET text = 'first'")
        self.assertRegex(self.order("verify"), r"^Restored copy correct: [0-9]+ tables with the same contents$")
        self.assertEqual(self.request("/api/v1/health")[0], 200)

        self.machine("sync", other)
        self.assertEqual(self.sql("SELECT text FROM beds.mark"), ["first"], "An update keeps the data")
        self.assertTrue(resumed() == opened, "An update keeps the sessions")
        self.sql("INSERT INTO beds.mark VALUES ('second')")
        self.machine("sync", first)
        self.assertEqual(self.sql("SELECT text FROM beds.mark"), ["first"], "Going back recovers the data from before the update")
        self.machine("reset")
        self.assertEqual(self.sql("SELECT to_regclass('beds.mark') IS NULL"), ["t"], "The daily reset starts from an empty database")
        self.assertEqual(set(resumed()), {"csrfToken"}, "The daily reset ends the sessions")
        self.assertEqual(self.request("/api/v1/health")[0], 200)
        self.assertEqual({path.name: path.read_text() for path in (self.state / "keys").iterdir()}, keys)

        own = {"deploy": "\n".join(sorted(self.metadata(self.image)))}
        for name in SERVICES:
            repository, digest = self.bundle["plan"]["images"][name]["base"][0].split("@")
            base = self.metadata(repository.split(":")[0] + "@" + digest)
            added = self.metadata(f"urgency-{name}:local") - base
            self.assertTrue(base and added, f"No metadata to compare for {name}")
            own[name] = "\n".join(sorted(added))
        self.assertEqual(self.validator.identity_problems(own, []), [])


class Reported(unittest.TextTestResult):
    """Keeps every case with its time. A case that does not pass, or that is skipped, is a failure of the report."""

    def __init__(self, *arguments, **options):
        super().__init__(*arguments, **options)
        self.cases = Cases("infrastructureTest", "qa.tests.infrastructure")

    def problems(self):
        return [*self.failures, *self.errors, *self.skipped, *self.expectedFailures, *((test, "unexpected success") for test in self.unexpectedSuccesses)]

    def startTest(self, test):
        self.began, self.known = time.monotonic(), len(self.problems())
        super().startTest(test)

    def stopTest(self, test):
        super().stopTest(test)
        reason = "did not pass" if len(self.problems()) > self.known else None
        self.cases.record(test.id().removeprefix("__main__."), time.monotonic() - self.began, reason)


def main():
    """Runs the cases and leaves their report, which an earlier run never stands for."""
    REPORT.unlink(missing_ok=True)
    result = unittest.main(testRunner=unittest.TextTestRunner(resultclass=Reported), exit=False).result
    result.cases.write(REPORT)
    return 0 if result.testsRun and not result.problems() else 1


if __name__ == "__main__":
    sys.exit(main())
