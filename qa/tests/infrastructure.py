"""SCN-015: one closed and reversible machine in the cloud, checked without network, account or credentials."""

import ast
import contextlib
import copy
from datetime import datetime, timedelta, timezone
import hashlib
import http.client
import importlib.util
import io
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
INFRA = ROOT / "infra"
TEMPLATES = ("foundation", "demo")
SERVICES = {"web": 8080, "app": 8080, "assignments": 8082, "beds": 8081}
BACKENDS = ("app", "assignments", "beds")
IMAGES = (*SERVICES, "deploy")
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

    def release_text(self, digests=None, hours=1, checksum=""):
        """The parameter that the machine reads, written as the stack would."""
        retirement = (datetime.now(timezone.utc) + timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M:%S")
        parameters = {"RetireAt": retirement, "ComposeVersion": "v2.40.3", "ComposeSha256": hashlib.sha256(checksum.encode()).hexdigest(),
                      **{name.capitalize() + "Digest": digest for name, digest in (digests or DIGESTS).items()}}
        values = provider.names(self.bundle["demo"], parameters, {"urgency-demo-Registry": provider.REGISTRY})
        return provider.evaluate(self.resource("Release")["Value"], values, self.bundle["demo"]["Conditions"]) + "\n"


class DefinitionTest(InfrastructureCase):
    def test_scn_015_one_closed_and_reversible_machine(self):
        self.assertEqual(self.validator.problems(self.bundle), [])
        demo = self.bundle["demo"]
        types = [item["Type"] for name in TEMPLATES for item in self.bundle[name]["Resources"].values()]
        # One machine, off and closed by default, and nothing that is billed by the hour apart from it.
        self.assertEqual(types.count("AWS::EC2::Instance"), 1)
        self.assertEqual((demo["Parameters"]["Power"]["Default"], demo["Parameters"]["PublicAccess"]["Default"]), ("off", "disabled"))
        for kind in ("NatGateway", "EIP", "LoadBalancing", "RDS", "ECS", "Lambda", "VPCEndpoint", "SecretsManager"):
            self.assertFalse([item for item in types if kind in item], f"{kind} is not part of the single machine")
        # The only way in is the port of web, and only from the content network.
        rules = self.resource("MachineGroup")["SecurityGroupIngress"]
        self.assertEqual([(rule["FromPort"], rule["ToPort"], rule["SourcePrefixListId"]) for rule in rules], [(8080, 8080, {"Ref": "OriginPrefixList"})])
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
            ("demo", resource("MachineGroup", "SecurityGroupEgress|0|IpProtocol"), "-1", "demo: the machine may only start HTTPS connections"),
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
            ("demo", config("Logging"), {"Bucket": "x"}, "demo: the visits must not be logged with their addresses"),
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
            ("demo", resource("Release", "Value|Fn::Sub|0"), "HOST=x", "demo: the machine must receive its release from the parameters of the stack"),
            ("demo", "Parameters|AppDigest|AllowedPattern", ".*", "demo: app must be chosen by digest"),
            ("demo", "Parameters|DeployDigest|Default", DIGESTS["deploy"], "demo: deploy must be chosen by digest"),
            # Permissions: each role whole, however the change is written.
            ("demo", statement("2|Resource"), "*", machine),
            ("demo", statement("2|Action"), ["ecr:*"], machine),
            ("demo", statement("0"), {"Effect": "Allow", "NotAction": "iam:*", "Resource": "*"}, machine),
            ("demo", statement("3|Action|0"), "ssm:GetParameters", machine),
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
            ("demo", resource("Release", "Name"), "{{resolve:ssm:name}}", "demo: a dynamic reference hides its value from this review"),
            ("demo", resource("Machine", "ImageId"), {"Ref": "Missing"}, "demo: unknown reference Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::GetAtt": ["Network", "Missing"]}, "demo: unknown attribute Network.Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::If": ["Missing", 1, 2]}, "demo: unknown condition Missing"),
            ("demo", resource("Machine", "ImageId"), {"Fn::ImportValue": "urgency-demo-Missing"}, "demo: missing export urgency-demo-Missing"),
            ("demo", resource("Gateway", "Tags"), [{"Key": "x", "Value": {"Ref": "Release"}}], "demo: Gateway must carry exactly the reviewed tags"),
            ("demo", resource("MachineGroup", "GroupDescription"), {"Ref": "Release"},
             "demo: circular references between Distribution, Machine, MachineGroup, PrivateOrigin, Release, Retirement, RetirementRole"),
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
            ("plan", "rates|3|units|ENT-04|worst", 1, "plan: the worst case of image-gb must be bounded by something"),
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
            # Images: pinned, scanned and with tags that cannot move.
            ("foundation", resource("AppRepository", "ImageScanningConfiguration|ScanOnPush"), False, "foundation: AppRepository has no scan on push"),
            ("foundation", resource("AppRepository", "ImageTagMutability"), "MUTABLE", "foundation: AppRepository must have immutable tags"),
            ("foundation", "Resources|BedsRepository", REMOVED, "plan: the inventory and the repositories differ"),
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
        self.assertEqual(assumed, {"threat-logs-gb", "threat-events-million"})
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
                           "AvailabilityZone": "us-east-1a", "MachineImage": "ami-0123abcd", "ComposeVersion": "v2.40.3", "ComposeSha256": "a" * 64,
                           **{name.capitalize() + "Digest": digest for name, digest in DIGESTS.items()}}}
        for name, value in changes.items():
            stack, key = name.split("_")
            values[stack][key] = value
        return {approval.get("phase"): approval, "release": self.release(),
                **{stack: [{"ParameterKey": key, "ParameterValue": value} for key, value in listed.items() if value is not None]
                   for stack, listed in values.items()}}

    def release(self):
        scan = {"status": "COMPLETE", "critical": 0, "high": 0, "medium": 0}
        return {"commit": "b" * 40, "previous": None, "first": True,
                "images": {name: {"digest": digest, "platform": "linux/amd64", "scan": dict(scan) if name != "deploy" else None}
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
                 (("demo_AppDigest", "latest"), refused("AppDigest")), (("demo_Power", "yes"), refused("Power")),
                 (("demo_OriginPrefixList", "None"), refused("OriginPrefixList")), (("demo_ComposeSha256", ""), refused("ComposeSha256")),
                 (("demo_AvailabilityZone", "sa-east-1a"), refused("AvailabilityZone")), (("demo_MachineImage", "latest"), refused("MachineImage")),
                 (("demo_AppDigest", "sha256:" + "0" * 64), "demo: AppDigest does not name a published image"),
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
        other = self.documents(self.approval(), demo_BedsDigest="sha256:" + "f" * 64)
        self.assertEqual(self.change(other), ["demo: BedsDigest is not the recorded image of beds"])
        previous = {"commit": "c" * 40, "images": {name: f"sha256:{number:064x}" for number, name in enumerate(IMAGES, 101)}}
        release = {**self.release(), "previous": previous, "first": False}
        self.assertEqual(self.validator.release_problems(release), [])
        digest, incomplete = "release: each image needs its own digest", "release: the previous images are incomplete"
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
                 ("images|app|scan|medium", 3, "release: app has medium findings without a recorded decision")]
        # A count is a whole number: neither a logical value nor a missing one.
        cases += [(f"images|app|scan|{level}", value, f"release: the scan of app has no count of {level} findings")
                  for level in ("critical", "high", "medium") for value in (False, None, "0", 0.0, -1, REMOVED)]
        for path, value, expected in cases:
            with self.subTest(path=path, value=value):
                changed = copy.deepcopy(release)
                edit(changed, path, value)
                self.assertIn(expected, self.validator.release_problems(changed))
        for level in ("high", "medium"):
            with self.subTest("Recorded decision", level=level):
                changed = copy.deepcopy(release)
                changed["images"]["app"]["scan"].update({level: 2, level + "Accepted": True})
                self.assertEqual(self.validator.release_problems(changed), [])
                changed["images"]["app"]["scan"][level + "Accepted"] = "yes"
                self.assertEqual(self.validator.release_problems(changed), [f"release: app has {level} findings without a recorded decision"])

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
                "aws": 'case "$1" in ssm) [[ ! -e $BOX/unreachable ]] && cat "$BOX/parameter" 2> /dev/null;; ecr) echo password;; esac',
                "curl": 'while [[ $1 != -o ]]; do shift; done; cp "$BOX/plugin" "$2"',
                "docker": 'case "$1" in create) echo box;; cp) mkdir -p "$3/infra";; login) [[ $(cat) == password ]];; esac',
                "dnf": "", "systemctl": "", "shutdown": "", "sleep": "", "python3": ""}.items():
            program(self.root / "bin" / name, log + answer + "\n")
        (self.root / "plugin").write_text("plugin")
        self.plugin = self.root / "usr/local/lib/docker/cli-plugins/docker-compose"
        result = self.run_script(str(self.root / "boot.sh"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.start = self.calls()

    def run_script(self, *arguments):
        return execute(["bash", *arguments], env={"PATH": f"{self.root / 'bin'}:{os.environ['PATH']}", "BOX": str(self.root),
                                                  "CALLS": str(self.root / "calls")})

    def calls(self):
        path = self.root / "calls"
        lines = path.read_text().splitlines() if path.exists() else []
        path.write_text("")
        return lines

    def release(self, **changes):
        (self.root / "parameter").write_text(self.release_text(**{"checksum": "plugin", **changes}))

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
        self.assertEqual([line.split()[0] for line in calls], ["aws"])
        self.release()
        home = f"{self.root}/opt/urgency-demo/{DIGESTS['deploy'].removeprefix('sha256:')}"
        hand = f"python3 -B {home}/infra/machine.py {{}} {self.root}/var/lib/urgency-demo"
        result, calls = self.sync()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("https://github.com/docker/compose/releases/download/v2.40.3/docker-compose-linux-x86_64", calls[1])
        image = f"{provider.REGISTRY}/urgency-deploy@{DIGESTS['deploy']}"
        self.assertIn("docker login --username AWS --password-stdin " + provider.REGISTRY, calls)
        self.assertIn(f"docker pull --quiet {image}", calls)
        self.assertIn(f"docker create {image} none", calls)
        self.assertEqual(calls[-1], hand.format("sync"))
        self.assertTrue(os.access(self.plugin, os.X_OK))
        # Nothing is downloaded twice, and the daily task uses the same files.
        result, calls = self.sync("reset")
        self.assertEqual((result.returncode, calls[-1]), (0, hand.format("reset")))
        self.assertFalse([line for line in calls if line.startswith(("curl", "docker pull", "docker create"))])

    def test_another_compose_is_not_installed(self):
        self.release(checksum="another plugin")
        result, calls = self.sync()
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.plugin.exists())
        self.assertFalse([line for line in calls if line.startswith(("docker", "python3"))])

    def test_the_machine_retires_itself(self):
        self.release(hours=-1)
        for unreachable in (False, True):
            with self.subTest(unreachable=unreachable):
                if unreachable:
                    (self.root / "unreachable").touch()
                result, calls = self.sync()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual([line for line in calls if not line.startswith("aws")], ["shutdown -h now"])

    def test_the_machine_retires_before_the_schedule(self):
        # A quarter of an hour earlier, so that each way of retiring leaves its own trace.
        for minutes, retired in ((10, True), (20, False)):
            with self.subTest(minutes=minutes):
                self.release(hours=minutes / 60)
                result, calls = self.sync()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual("shutdown -h now" in calls, retired)

    def test_the_machine_retires_without_its_release(self):
        # Without its release the machine does not know its date: an hour after its start it retires.
        result, calls = self.sync()
        self.assertEqual((result.returncode, result.stdout, [line for line in calls if line.startswith("shutdown")]),
                         (0, "There is no release yet\n", []))
        earlier = time.time() - 70 * 60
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
    """The volumes and containers of a machine. Each version of the demo leaves its mark in the data."""

    def __init__(self, machine, folder):
        self.machine, self.folder, self.volumes, self.running, self.broken, self.actions = machine, folder, {}, None, set(), []

    def docker(self, *arguments, check=True):
        if arguments[:3] == ("volume", "rm", "--force"):
            assert self.running is None or arguments[3] != self.machine.DATA, "The volume is in use"
            self.volumes.pop(arguments[3], None)
        return ""

    def duplicate(self, source, target):
        assert self.running is None, "The database must be stopped"
        self.volumes[target] = self.volumes[source]
        self.actions.append("copy" if target == self.machine.COPY else "restore")

    def runtime(self, action, release):
        self.running = release if action == "up" else None
        if self.running and release["APP"] not in self.volumes.get(self.machine.DATA, ()):
            self.volumes[self.machine.DATA] = (*self.volumes.get(self.machine.DATA, ()), release["APP"])
        self.actions.append(action)
        return True

    def healthy(self):
        return self.running is not None and self.running["APP"] not in self.broken

    def write(self, text):
        self.volumes[self.machine.DATA] += (text,)

    def data(self):
        return " ".join(self.volumes.get(self.machine.DATA, ()))

    def round(self, version=None, action="sync", host=PUBLIC_HOST):
        """Run one task and return what it did. A version that does not become healthy ends with a message."""
        if version:
            (self.folder / "wanted").write_text("".join(f"{key}={value}\n" for key, value in {
                "HOST": host, "REGISTRY": "registry", "RETIRE_AT": "later", **{name: version for name in self.machine.IMAGES}}.items()))
        self.actions, machine, failed = [], self.machine.Machine(self.folder), ""
        with mock.patch.multiple(self.machine, docker=self.docker, duplicate=self.duplicate, healthy=self.healthy), \
                mock.patch.object(machine, "runtime", self.runtime):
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
        for copied, expected in ((["beds.x 1"], ""), (["beds.x 2"], "The restored copy differs from the database"),
                                 ([], "The restored copy differs from the database")):
            with self.subTest(copied=copied), mock.patch.object(self.world.machine, "contents", side_effect=[["beds.x 1"], copied]), \
                    contextlib.redirect_stdout(io.StringIO()):
                self.world.round("A")
                self.assertEqual(self.world.round(action="verify")[1], expected)
                self.assertTrue(self.world.healthy(), "The demo must be running again")

    def test_the_files_of_the_machine_run_on_its_python(self):
        # Amazon Linux 2023 brings Python 3.9.
        for name in ("infra/machine.py", "scripts/runtime.py"):
            with self.subTest(name):
                ast.parse((ROOT / name).read_text(), feature_version=(3, 9))


class GuideTest(InfrastructureCase):
    """Follow docs/aws.md from beginning to end, as written, against the simulated provider."""

    ACCOUNT = "4" * 12  # Built here, so that no text of the repository holds an account number.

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
            result = self.block(text, answers.get(section.split(":")[0], ""), SIMULATED_CANCELLATION=cancellation)
            self.assertEqual(result.returncode, 0, "\n".join([section, *self.done()[-3:], result.stderr[-1500:]]))
            printed.append(result.stdout)
        self.assertNotEqual(first, second)
        uploads = lambda commit: [f"upload urgency-{name} {commit}" for name in IMAGES]
        visits = lambda *items: [f"visit {item}" for item in items]
        verify, opening = "session sudo /usr/local/sbin/urgency-sync verify", "POST /api/v1/sessions"
        checked = [*visits("GET / 200", "GET /api/v1/health 200", opening + " 403", "GET /actuator/health 404"), "direct http://simulated-Machine-PublicIp:8080/"]
        released = ["session sudo cat /var/lib/urgency-demo/healthy", "visit GET /api/v1/health 200"]
        self.assertEqual(self.done(), [
            # ENT-00: an account that can join the plan and where nothing else charges per resource, alarms and repositories, the
            # label of a shared account, images, machine, plan and restore check. Only then the address opens.
            "account PAID", "services", f"foundation CREATE 5 {scope}", *(["label Active"] if scope == "project" else []), *uploads(first),
            f"demo CREATE on disabled {first}", "plan FREE", verify, f"demo UPDATE on enabled {first}", *checked,
            # Thirty openings from here reach the limit, and one from the machine, another network, does not.
            *visits(*[opening + " 403"] * 9, *[opening + " 429"] * 21), f"session visit {opening} 403",
            "session sudo docker stats --no-stream --format '{{.Name}} {{.MemUsage}}'",
            # After the date both ways of retiring are seen, and the address closes the same day.
            "machines", "trail", f"demo UPDATE off disabled {first}",
            # The cancellation is tried with the address closed and the plan has to come back.
            "plan cancelled", recovered,
            # ENT-04: the services again, its own budget, the images that were already uploaded and the address closed until checked.
            "services", f"foundation UPDATE 20 {scope}", f"demo UPDATE on disabled {first}", verify, f"demo UPDATE on enabled {first}", *checked,
            # Two browsers, a restart of Urgencia and the internal routes.
            *visits("GET /api/v1/bootstrap 200", opening + " 201") * 2, "session sudo docker restart urgency-demo-app-1",
            *visits("GET /api/v1/health 200", "GET /api/v1/bootstrap 200", "GET /healthz 404", "GET /actuator/health 404", "GET /internal/v1/assignments 404"),
            # Update and way back, each one seen on the machine.
            *uploads(second), f"demo UPDATE on enabled {second}", *released, f"demo UPDATE on enabled {first}", *released,
            # Removal. The alarms are the last to go, and nothing of the demo is left.
            f"demo UPDATE off disabled {first}", "machines", "plan cancelled", "demo DELETE", "foundation DELETE", "leftovers"])
        self.assertIn("With the same label but not created by these stacks, so left alone: 1", printed[-1].splitlines())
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
        result = self.publish("services", SIMULATED_SERVICES="processes,disks,inspector-ecr,config,securityhub,backup")
        self.assertEqual((result.returncode, result.stderr), (1, "Stop: GuardDuty EBS_MALWARE_PROTECTION scans its disk; GuardDuty RUNTIME_MONITORING watches "
                                                                 "the processes of the machine; Inspector scans ECR; Config records each resource; Security Hub "
                                                                 "checks each resource; Backup has plans that may copy the disk. The estimate leaves it out: "
                                                                 "exclude the demo from it, or add its price to infra/plan.json and approve again\n"))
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
        ready("push", private)
        ready("set", private, "demo", "ComposeVersion=v2.40.3", "ComposeSha256=" + "c" * 64, "MachineImage=ami-0123abcd",
              "OriginPrefixList=pl-0123abcd", "AvailabilityZone=us-east-1a", "Power=on")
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
        self.assertEqual(self.done()[-4:], ["plan FREE", "plan cancelled", "plan FREE", "plan cancelled"])

    def test_checks_report_what_differs(self):
        """The orders that look at the published demo fail when it does not answer as the guide expects."""
        (self.private / "cuenta.txt").write_text(self.ACCOUNT + "\n")
        (self.private / "demo.json").write_text(json.dumps([{"ParameterKey": "RetireAt", "ParameterValue": "2026-12-25T19:00:00"}]))
        outputs = {"PublicUrl": "https://" + PUBLIC_HOST, "MachineId": "simulated-Machine", "MachineAddress": "simulated-Machine-PublicIp"}
        stacks = {"demo": {"parameters": {"Power": "on", "PublicAccess": "enabled", "AppDigest": DIGESTS["app"]}, "outputs": outputs},
                  "foundation": {"parameters": {}, "outputs": {}}}
        (self.events.parent / "state.json").write_text(json.dumps({"stacks": stacks, "changes": {}, "images": {}, "login": False, "plan": None,
                                                                   "label": None, "posts": 0, "openings": [], "sessions": {}}))

        def check(*arguments, **changes):
            result = self.publish(*arguments, **changes)
            return result.returncode, result.stderr.strip()
        limit, private = "The limit of openings does not count each network on its own", str(self.private)
        self.assertEqual(check("check", "open"), (0, ""))
        self.assertEqual(check("check", "private"), (0, ""))
        # Without a limit, and with one that the machine shares with this network.
        self.assertEqual(check("check", "limit", SIMULATED_LIMIT="none"), (1, limit))
        self.assertEqual(check("check", "limit", SIMULATED_LIMIT="shared"), (1, limit))
        self.assertEqual(check("check", "limit"), (0, ""))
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
        self.assertEqual(result.stdout.splitlines(), ["Left by the demo: ecr repository/simulated-demo", "Left by the demo: ecr repository/simulated-foundation",
                                                      "Stack still there: urgency-demo-demo", "Stack still there: urgency-demo-foundation",
                                                      "With the same label but not created by these stacks, so left alone: 1"])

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
    CHANGES = {"db": COMMON | {"mem_limit", "cpus", "pids_limit", "security_opt"}, "app": COMMON | {"environment"}, "assignments": COMMON,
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
    """Run the program of the machine, taken from its image, on real containers."""

    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory(prefix="infra-")
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        self.home, self.state, self.project = root / "home", root / "state", "infra" + secrets.token_hex(6)
        self.image = f"{self.project}-deploy:local"
        self.state.mkdir(mode=0o700)
        # The registry is the only part that is replaced: the images of each release are the ones built here.
        program(root / "bin/docker", f'#!/bin/sh\ncase "$1" in pull|tag) exit 0;; esac\nexec {shutil.which("docker")} "$@"\n')
        self.environment = {**{key: value for key, value in os.environ.items() if not key.startswith(("COMPOSE_", "URGENCY_", "BEDS_"))},
                            "PATH": f"{root / 'bin'}:{os.environ['PATH']}", "COMPOSE_PROJECT_NAME": self.project}
        self.addCleanup(self.clean)

    def clean(self):
        label = "label=com.docker.compose.project=" + self.project
        for kind, names in (("container", execute(["docker", "ps", "-aq", "--filter", label]).stdout.split() + [self.project + "-trial"]),
                            ("network", execute(["docker", "network", "ls", "-q", "--filter", label]).stdout.split()),
                            ("volume", [f"{self.project}_{name}" for name in ("pgdata", "previous", "trial")]), ("image", [self.image])):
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
        built = execute(["bash", str(ROOT / "scripts/build-images.sh")], timeout=300)
        self.assertEqual(built.returncode, 0, "The images could not be built")
        self.docker("build", "--network=none", "--tag", self.image, "--file", str(INFRA / "Dockerfile"), str(ROOT), timeout=120)
        box = self.docker("create", self.image, "none").strip()
        self.docker("cp", box + ":/urgency", str(self.home))
        self.docker("rm", box)
        carried = {str(path.relative_to(self.home)): path.read_text() for path in self.home.rglob("*") if path.is_file()}
        self.assertEqual(carried, {name: (ROOT / name).read_text() for name in
                                   ("compose.yaml", "infra/compose.cloud.yaml", "infra/machine.py", "scripts/runtime.py")})
        other = {name: f"sha256:{number:064x}" for number, name in enumerate(IMAGES, 11)}

        self.machine("sync", DIGESTS)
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
        # The evidence for the size of the machine.
        print(self.docker("stats", "--no-stream", "--format", "Memory {{.Name}}: {{.MemUsage}}", *[self.service(name) for name in ("db", *SERVICES)]))

        compare = module("machine").contents
        before = compare(self.service("db"))
        self.sql("CREATE TABLE beds.mark (text text); INSERT INTO beds.mark VALUES ('first')")
        after = compare(self.service("db"))
        self.sql("UPDATE beds.mark SET text = 'changed'")
        self.assertEqual(len({str(before), str(after), str(compare(self.service("db")))}), 3, "Each change must be noticed")
        self.sql("UPDATE beds.mark SET text = 'first'")
        self.assertRegex(self.machine("verify"), r"Restored copy correct: [0-9]+ tables with the same contents")
        self.assertEqual(self.request("/api/v1/health")[0], 200)

        self.machine("sync", other)
        self.assertEqual(self.sql("SELECT text FROM beds.mark"), ["first"], "An update keeps the data")
        self.assertTrue(resumed() == opened, "An update keeps the sessions")
        self.sql("INSERT INTO beds.mark VALUES ('second')")
        self.machine("sync", DIGESTS)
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


if __name__ == "__main__":
    unittest.main()
