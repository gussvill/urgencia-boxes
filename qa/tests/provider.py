#!/usr/bin/env python3
"""A simulated provider, to follow docs/aws.md without an account.

The tests copy this file as aws, docker, curl and gradlew. What each one did stays in the folder of SIMULATED, one line
per event. It is as strict as the real ones where the order matters: a missing export, a file that was never uploaded,
a bucket that is not empty or a query that nobody reviewed is an error.
"""

from datetime import datetime, timezone
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

PUBLIC_HOST = "d111111abcdef8.cloudfront.net"
COMPOSE = "https://github.com/docker/compose/releases/download/"
TOOL = b"simulated compose"
FILES = ("WEB", "APP", "ASSIGNMENTS", "BEDS", "POSTGRES", "DEPLOY")


def evaluate(node, values, conditions):
    """Resolve the functions that the templates use. An unknown name is an error."""
    if isinstance(node, list):
        return [evaluate(item, values, conditions) for item in node]
    if not isinstance(node, dict):
        return node
    if len(node) == 1:
        (name, value), = node.items()
        if name in ("Ref", "Fn::ImportValue"):
            return values[value]
        if name == "Fn::GetAtt":
            return values[".".join(value)]
        if name == "Fn::Join":
            return value[0].join(evaluate(value[1], values, conditions))
        if name == "Fn::Base64":
            return evaluate(value, values, conditions)
        if name == "Fn::Equals":
            return len(set(evaluate(value, values, conditions))) == 1
        if name == "Fn::And":
            return all(evaluate(value, values, conditions))
        if name == "Fn::If":
            return evaluate(value[1 if evaluate(conditions[value[0]], values, conditions) else 2], values, conditions)
        if name == "Fn::Sub":
            text, extra = value if isinstance(value, list) else (value, {})
            known = {**values, **evaluate(extra, values, conditions)}
            return re.sub(r"\$\{([^}]+)\}", lambda match: str(known[match[1]]), text)
    return {key: evaluate(item, values, conditions) for key, item in node.items()}


def names(template, parameters, exports):
    """Names for what the provider would create: predictable and clearly invented."""
    created = {}
    for key in template["Resources"]:
        created.update({key: "simulated-" + key, **{f"{key}.{field}": f"simulated-{key}-{field}" for field in
                        ("Arn", "DomainName", "Id", "LatestVersionNumber", "PrivateDnsName", "PublicDnsName", "PublicIp")}})
    return {**created, "Distribution.DomainName": PUBLIC_HOST, "AWS::AccountId": "account", "AWS::NoValue": None, "AWS::Partition": "aws",
            "AWS::Region": "us-east-1", "AWS::URLSuffix": "amazonaws.com", **exports, **parameters}


class Simulation:
    def __init__(self, program):
        self.program, self.folder = program, Path(os.environ["SIMULATED"])
        self.path = self.folder / "state.json"
        self.state = json.loads(self.path.read_text()) if self.path.exists() else {
            "stacks": {}, "changes": {}, "objects": {}, "keys": {}, "plan": None, "label": None, "clock": 0, "limits": {}, "openings": [],
            "sessions": {}}

    def run(self, arguments):
        getattr(self, self.program)(arguments)
        self.path.write_text(json.dumps(self.state))

    def fail(self, text):
        raise SystemExit(f"simulated {self.program}: {text}")

    def event(self, text):
        with (self.folder / "events").open("a") as stream:
            stream.write(text + "\n")

    # The build of the project.
    def gradlew(self, arguments):
        if arguments != ["assemble", "webCheck"]:
            self.fail("unexpected tasks")
        for name in ("app/build/libs/app.jar", "assignments/build/libs/assignments.jar", "beds/build/libs/beds.jar",
                     "web/dist/index.html", "web/dist/assets/index.js"):
            Path(name).parent.mkdir(parents=True, exist_ok=True)
            Path(name).write_text("simulated")

    # Images.
    def docker(self, arguments):
        with (self.folder / "docker").open("a") as stream:
            stream.write(" ".join(arguments) + "\n")
        match arguments:
            case ["image", "inspect", "--format", _, image]:
                name = image.split(":")[0].removeprefix("urgency-").upper()
                print(os.environ.get("SIMULATED_" + name, "linux/amd64"))
            case ["save", "--output", path, image]:
                # Each image carries the commit that it was built from, so that the events can name it.
                commit = subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
                Path(path).write_text(f"{image} {commit}\n")
            case ["run", "--rm", "--volume", work, "--volume", "urgency-demo-scanner:/root/.cache/trivy", image, "image", "--quiet", "--scanners", "vuln",
                  "--format", "json", "--input", target]:
                if not re.fullmatch(r"ghcr\.io/aquasecurity/trivy:[0-9.]+@sha256:[0-9a-f]{64}", image) or not work.endswith(":/work:ro"):
                    self.fail("another scanner was requested")
                found = os.environ.get("SIMULATED_FINDINGS", "LOW,LOW").split(",")
                if not (Path(work.removesuffix(":/work:ro")) / target.removeprefix("/work/")).is_file():
                    self.fail("there is no such archive")
                print(json.dumps({"Results": [{"Target": target, "Vulnerabilities": [{"Severity": level} for level in found]}]}))
            case ["pull", "--quiet", "--platform=linux/amd64", image]:
                if not re.fullmatch(r"postgres:[0-9]+@sha256:[0-9a-f]{64}", image):
                    self.fail("only the pinned PostgreSQL is pulled")
            case ["build" | "tag", *_] | ["image", "tag" | "rm", *_]:
                pass
            case _:
                self.fail("unexpected order")

    # Visits and downloads.
    def curl(self, arguments):
        options, headers, pending = {}, [], list(arguments)
        while pending:
            item = pending.pop(0)
            if item in ("-X", "-b", "-c", "-d", "-o", "-w", "--max-time", "--output"):
                options[item] = pending.pop(0)
            elif item == "-H":
                headers.append(pending.pop(0))
            elif item.startswith("http"):
                options["url"] = item
            elif item not in ("-sS", "-fsSL"):
                self.fail(f"unexpected option {item}")
        url = options["url"]
        if re.fullmatch(re.escape(COMPOSE) + r"v[0-9.]+/docker-compose-linux-x86_64\.sha256", url):
            print(hashlib.sha256(TOOL).hexdigest() + " *docker-compose-linux-x86_64")
            return
        if re.fullmatch(re.escape(COMPOSE) + r"v[0-9.]+/docker-compose-linux-x86_64", url) and "--output" in options:
            Path(options["--output"]).write_bytes(os.environ.get("SIMULATED_COMPOSE", "").encode() or TOOL)
            return
        if not url.startswith(f"https://{PUBLIC_HOST}/"):
            self.event("direct " + url)
            raise SystemExit(28)
        if self.state["stacks"].get("demo", {}).get("parameters", {}).get("PublicAccess") != "enabled":
            self.fail("the address is closed")
        if (options.get("-o"), options.get("-w")) != ("-", "\n%{http_code}") or options.get("-b") != options.get("-c"):
            self.fail("the answer or the session would be lost")
        method, path = options.get("-X", "GET"), url.removeprefix("https://" + PUBLIC_HOST)
        code, body = self.answer(method, path, dict(header.split(": ", 1) for header in headers), options)
        self.event(f"visit {method} {path} {code}")
        sys.stdout.write(f"{body}\n{code}")

    def answer(self, method, path, headers, options):
        """What Nginx and Urgencia answer to one visitor, whose sessions live in the database."""
        jar = Path(options["-b"]) if "-b" in options else None
        cookie = jar.read_text().split()[-1] if jar and jar.exists() else None
        if (method, path) == ("POST", "/api/v1/sessions"):
            if headers.get("Content-Type") != "application/json" or options.get("-d") != "{}":
                return 422, '{"code":"invalid_body"}'
            # Nginx gives each address ten openings at once and then one every three seconds, in its own arithmetic: 20r/m
            # is 333 thousandths a second and burst=9 is 9000. A refused opening does not count. The content network adds
            # the real address after any that the visitor writes. SIMULATED_PACE is the milliseconds between two openings.
            now = self.state["clock"] = self.state["clock"] + int(os.environ.get("SIMULATED_PACE", "0"))
            limit = os.environ.get("SIMULATED_LIMIT")
            if limit != "none":
                address = headers["X-Forwarded-For"] if limit == "first" and "X-Forwarded-For" in headers else "here"
                last, excess = self.state["limits"].get(address, (now, -1000))
                excess = max(excess - 333 * (now - last) // 1000 + 1000, 0)
                if excess > 9000:
                    return 429, '{"code":"session_quota"}'
                self.state["limits"][address] = [now, excess]
            token = headers.get("X-CSRF-Token")
            if token not in self.state["openings"] or headers.get("Origin") != "https://" + PUBLIC_HOST:
                return 403, '{"code":"csrf_rejected"}'
            self.state["openings"].remove(token)
            identifier = f"session-{len(self.state['sessions']) + 1}"
            self.state["sessions"][identifier] = {"csrfToken": "csrf-" + identifier, "runId": "run-" + identifier, "revision": 1}
            Path(options["-c"]).write_text(f"# Netscape HTTP Cookie File\n#HttpOnly_{PUBLIC_HOST}\tFALSE\t/\tTRUE\t0\tsession\t{identifier}\n")
            return 201, json.dumps(self.state["sessions"][identifier])
        if (method, path) == ("GET", "/api/v1/bootstrap"):
            if cookie in self.state["sessions"]:
                return 200, json.dumps(self.state["sessions"][cookie])
            self.state["openings"].append(f"opening-{len(self.state['openings'])}-{len(self.state['sessions'])}")
            return 200, json.dumps({"csrfToken": self.state["openings"][-1]})
        if (method, path) == ("GET", "/api/v1/health"):
            return 200, '{"status":"ok"}'
        if (method, path) == ("GET", "/"):
            return 200, "<!doctype html>"
        return 404, '{"code":"not_found"}'

    # The provider.
    def aws(self, arguments):
        words, options, pending = [], {}, list(arguments)
        while pending:
            item = pending.pop(0)
            if not item.startswith("--"):
                words.append(item)
            elif item in ("--region", "--output", "--query"):
                options[item[2:]] = pending.pop(0)
            else:
                values = options.setdefault(item[2:], [])
                while pending and not pending[0].startswith("--"):
                    values.append(pending.pop(0))
        if options.pop("region", os.environ.get("AWS_DEFAULT_REGION")) != "us-east-1":
            self.fail("there is no region")
        if words[0] == "s3":
            return self.s3([item for item in arguments if item not in ("--region", "us-east-1", "--output", "json")])
        output = options.pop("output", "json")
        options = {key: value if isinstance(value, str) else value[0] if len(value) == 1 else value for key, value in options.items()}
        operation = getattr(self, "_".join(words).replace("-", "_"), None)
        if operation is None:
            self.fail(f"unexpected order {' '.join(words)}")
        answer = operation(options)
        if answer is not None:
            print(answer if output == "text" else json.dumps(answer))

    def order(self):
        """Each order of publish.py is one process, and the calls of a block of the guide another one."""
        parent = str(os.getppid())
        try:  # A later process may get the same number, never the same start.
            parent += " " + Path(f"/proc/{parent}/stat").read_text().rsplit(")", 1)[1].split()[19]
        except OSError:
            pass
        if self.state.get("parent") != parent:
            self.state["parent"], self.state["order"] = parent, self.state.get("order", 0) + 1
        return self.state["order"]

    def record(self):
        """Each request to the store leaves a record in the bucket of the logs. It arrives hours later, after the order that made it."""
        self.state.setdefault("logs", []).append({"at": datetime.now(timezone.utc).isoformat(timespec="seconds"), "order": self.order()})

    def delivered(self):
        """The records that arrived. Only the person waiting days, as the guide says, lets the provider delete them."""
        current = self.order()
        return [item for item in self.state.get("logs", []) if item["order"] < current]

    def s3(self, arguments):
        """The store of the demo: files, the release, the orders and the answers of the machine."""
        if arguments[-1] != "--only-show-errors":
            self.fail("the store would print each transfer")
        action, *paths = arguments[1:-1]
        bucket = self.state["stacks"].get("foundation", {}).get("outputs", {}).get("Store")
        keys = [path.removeprefix(f"s3://{bucket}/") for path in paths if path.startswith("s3://")]
        if not bucket or len(keys) != 1 or any(path.startswith("s3://") and not path.startswith(f"s3://{bucket}/") for path in paths):
            self.fail("there is no such bucket")
        self.record()
        key, = keys
        match action, paths:
            case "cp", ["-", _]:
                self.put(key, sys.stdin.read())
            case "cp", [source, _] if not source.startswith("s3://"):
                self.upload(key, Path(source).read_bytes())
            case "cp", [_, "-"]:
                text = self.read(key)
                if text is None:
                    raise SystemExit(f"fatal error: An error occurred (404) when calling the HeadObject operation: Key \"{key}\" does not exist")
                sys.stdout.write(text)
            case "rm", [_]:
                self.state["objects"].pop(key, None)
                self.event("release removed" if key == "release/wanted" else f"removed {key}")
            case _:
                self.fail("unexpected transfer")

    def upload(self, key, content):
        """A file of the store: an image built from a commit, or Compose."""
        if not re.fullmatch(r"files/([0-9a-f]{64}\.tar\.gz|compose-[0-9a-f]{64})", key) or "sha256:" + hashlib.sha256(content).hexdigest() != (
                "sha256:" + key.removeprefix("files/").removesuffix(".tar.gz").removeprefix("compose-")):
            self.fail("a file must be named after its checksum")
        self.state["objects"][key] = True
        if key.startswith("files/compose-"):
            self.event("upload compose")
        else:
            image, commit = gzip.decompress(content).decode().split()
            self.state.setdefault("built", {})["sha256:" + hashlib.sha256(content).hexdigest()] = commit[:7]
            self.event(f"upload {image.removesuffix(':local')} {commit[:7]}")

    def put(self, key, text):
        if key == "release/wanted":
            # The machine would not start without every file of its release.
            values = dict(line.split("=", 1) for line in text.splitlines())
            names = [f"files/{values[name].removeprefix('sha256:')}.tar.gz" for name in FILES] + [f"files/compose-{values['COMPOSE_SHA256']}"]
            if values.keys() != {"HOST", *FILES, "COMPOSE_SHA256"} or values["HOST"] != PUBLIC_HOST or not all(name in self.state["objects"] for name in names):
                self.fail("the machine would not find its release")
            self.event(f"release {self.state['built'][values['APP']]}")
        elif key.startswith("orders/"):
            self.event("order " + key.removeprefix("orders/"))
        elif not key.startswith("commits/"):
            self.fail("only the person writes there")
        self.state["objects"][key] = text

    def read(self, key):
        """The machine answers at once: the order that waits, or the release that it runs. None if there is nothing."""
        if key == "state/healthy":
            self.event("state healthy")
            running = self.state["stacks"].get("demo", {}).get("parameters", {}).get("Power") == "on"
            return self.state["objects"].get("release/wanted") if running else None
        if key.startswith("state/"):
            name = key.removeprefix("state/")
            order = self.state["objects"].pop("orders/" + name, None)
            text = {"verify": "Restored copy correct: 9 tables with the same contents", "memory": "urgency-demo-app-1 310MiB / 768MiB",
                    "restart": "Urgencia restarted"}[name]
            return order and f"ORDER={order.strip()}\n{text}\nRESULT={os.environ.get('SIMULATED_ORDER', 'ok')}\n"
        return self.state["objects"].get(key)

    def query(self, options, expected, answer):
        if options.get("query") != expected:
            self.fail(f"unexpected query {options.get('query')}")
        return answer

    def stack(self, options):
        name = options["stack-name"].removeprefix("urgency-demo-")
        if name not in self.state["stacks"]:
            self.fail(f"there is no stack {name}")
        return name

    def cloudformation_describe_stacks(self, options):
        if "stack-name" in options:
            outputs = self.state["stacks"][self.stack(options)]["outputs"]
            return self.query(options, "Stacks[0].Outputs", [{"OutputKey": key, "OutputValue": value} for key, value in outputs.items()])
        listed = {"urgency-demo-" + name: "CREATE_COMPLETE" for name in self.state["stacks"]}
        # A first creation that failed and was undone keeps its name.
        if os.environ.get("SIMULATED_ROLLBACK"):
            listed[os.environ["SIMULATED_ROLLBACK"]] = "ROLLBACK_COMPLETE"
        return self.query(options, "Stacks[].[StackName, StackStatus]", [list(item) for item in listed.items()])

    def cloudformation_create_change_set(self, options):
        name = options["stack-name"].removeprefix("urgency-demo-")
        kind = options["change-set-type"]
        if (kind == "UPDATE") != (name in self.state["stacks"]):
            self.fail(f"{kind} does not match the state of {name}")
        template = json.loads(Path(options["template-body"].removeprefix("file://")).read_text())
        given = {item["ParameterKey"]: item["ParameterValue"] for item in json.loads(Path(options["parameters"].removeprefix("file://")).read_text())}
        declared = template["Parameters"]
        parameters = {key: given.get(key, rules.get("Default")) for key, rules in declared.items()}
        if given.keys() - declared.keys() or None in parameters.values():
            self.fail("the parameters differ from the template")
        if ("AWS::IAM::Role" in {item["Type"] for item in template["Resources"].values()}) != (options.get("capabilities") == "CAPABILITY_IAM"):
            self.fail("the capabilities differ from the template")
        exports = {key: value for item in self.state["stacks"].values() for key, value in item["exports"].items()}
        values, conditions = names(template, parameters, exports), template.get("Conditions", {})
        wanted = {key: item for section in ("Resources", "Outputs") for key, item in template[section].items()
                  if "Condition" not in item or evaluate(conditions[item["Condition"]], values, conditions)}
        resolved = {key: evaluate(item.get("Properties") or item.get("Value"), values, conditions) for key, item in wanted.items()}
        self.state["changes"][options["change-set-name"]] = {
            "stack": name, "kind": kind, "parameters": parameters, "resources": [key for key in template["Resources"] if key in wanted],
            "keys": [key for key, item in template["Resources"].items() if item["Type"] == "AWS::KMS::Key"],
            "outputs": {key: resolved[key] for key in template["Outputs"] if key in wanted},
            "exports": {item["Export"]["Name"]: resolved[key] for key, item in template["Outputs"].items() if "Export" in item}}

    def cloudformation_describe_change_set(self, options):
        change = self.state["changes"][options["change-set-name"]]
        return self.query(options, "Changes[].ResourceChange", [{"Action": "Add", "LogicalResourceId": key} for key in change["resources"]])

    def cloudformation_execute_change_set(self, options):
        change = self.state["changes"].pop(options["change-set-name"])
        name, parameters = change["stack"], change["parameters"]
        # A change of the stack takes minutes, and the limit gives every opening back.
        self.state["stacks"][name], self.state["limits"] = change, {}
        self.state["keys"].update({"simulated-" + key: "Enabled" for key in change["keys"]})
        detail = [parameters["MonthlyLimitUsd"], parameters["BudgetScope"]] if name == "foundation" else [parameters["Power"], parameters["PublicAccess"]]
        self.event(" ".join([name, change["kind"], *detail]))

    def cloudformation_wait_change_set_create_complete(self, options):
        if options["change-set-name"] not in self.state["changes"]:
            self.fail("there is no such change")

    def cloudformation_wait_stack_create_complete(self, options):
        if self.state["stacks"][self.stack(options)]["kind"] != "CREATE":
            self.fail("the stack was not being created")

    def cloudformation_wait_stack_update_complete(self, options):
        if self.state["stacks"][self.stack(options)]["kind"] != "UPDATE":
            self.fail("the stack was not being updated")

    def cloudformation_delete_stack(self, options):
        name = self.stack(options)
        if name == "foundation" and "demo" in self.state["stacks"]:
            self.fail("its exports are in use")
        if name == "demo" and self.state["plan"] and "scheduledChange" not in self.state["plan"]:
            self.fail("the plan of the distribution must be cancelled first")
        if name == "foundation" and [key for key in self.state["objects"] if not key.startswith("state/")]:
            self.fail("the store is not empty")
        if name == "foundation" and self.delivered():
            self.fail("the bucket of the logs is not empty")
        # The key waits a week, without use, before the provider deletes it.
        for key in self.state["stacks"][name]["keys"]:
            self.state["keys"]["simulated-" + key] = "PendingDeletion"
        del self.state["stacks"][name]
        self.event(f"{name} DELETE")

    def cloudformation_wait_stack_delete_complete(self, options):
        if options["stack-name"].removeprefix("urgency-demo-") in self.state["stacks"]:
            self.fail("the stack still exists")

    def ssm_get_parameter(self, options):
        if not options["name"].startswith("/aws/service/ami-amazon-linux-latest/al2023-ami-"):
            self.fail("there is no such parameter")
        return self.query(options, "Parameter.Value", "ami-0123abcd")

    def s3api_list_object_versions(self, options):
        if options.get("query") == "[Versions, DeleteMarkers][].LastModified":
            # The oldest record may be on any page, so every page is read.
            if options["bucket"] != "simulated-Logs" or "max-items" in options:
                self.fail("the logs are read whole")
            return [item["at"] for item in self.delivered()]
        if options["max-items"] != "1000":
            self.fail("the store is read in pages")
        if options["bucket"] == "simulated-Logs":
            listed = [{"Key": f"store/{number}", "VersionId": "1"} for number, _ in enumerate(self.delivered())]
        elif options["bucket"] == "simulated-Store":
            self.record()
            listed = [{"Key": key, "VersionId": "1"} for key in self.state["objects"] if not key.startswith("state/")]
        else:
            self.fail("there is no such bucket")
        return self.query(options, "[Versions, DeleteMarkers][].{Key: Key, VersionId: VersionId}", listed)

    def s3api_delete_objects(self, options):
        if options["bucket"] != "simulated-Store" or "demo" in self.state["stacks"]:
            self.fail("the machine still reads the store")
        self.record()
        for item in json.loads(options["delete"])["Objects"]:
            del self.state["objects"][item["Key"]]
        self.event("store emptied")

    def kms_describe_key(self, options):
        key = options["key-id"].rpartition("/")[2]
        return self.query(options, "KeyMetadata.[KeyState, DeletionDate]",
                          [self.state["keys"][key], "2027-01-08T12:00:00+00:00" if self.state["keys"][key] == "PendingDeletion" else None])

    def sts_get_caller_identity(self, options):
        if not os.environ.get("AWS_PROFILE"):
            self.fail("there are no credentials")
        return self.query(options, "Account", os.environ.get("SIMULATED_IDENTITY", "4" * 12))

    # Services of the account that would charge for the resources of the demo. As reviewed: only the base detection is on.
    def extra(self, name):
        return name in os.environ.get("SIMULATED_SERVICES", "").split(",")

    def guardduty_list_detectors(self, options):
        self.event("services")
        return self.query(options, "DetectorIds", ["simulated-detector"])

    def guardduty_get_detector(self, options):
        if options["detector-id"] != "simulated-detector":
            self.fail("there is no such detector")
        features = {"CLOUD_TRAIL": True, "DNS_LOGS": True, "FLOW_LOGS": True, "LAMBDA_NETWORK_LOGS": True, "S3_DATA_EVENTS": self.extra("store"),
                    "EBS_MALWARE_PROTECTION": self.extra("disks"), "RUNTIME_MONITORING": self.extra("processes")}
        return {"Status": "ENABLED", "Features": [{"Name": name, "Status": "ENABLED" if on else "DISABLED"} for name, on in features.items()]}

    def inspector2_batch_get_account_status(self, options):
        return self.query(options, "accounts[0].resourceState",
                          {kind: {"status": "ENABLED" if self.extra("inspector-" + kind) else "DISABLED"} for kind in ("ec2", "ecr", "lambda")})

    def configservice_describe_configuration_recorder_status(self, options):
        return self.query(options, "ConfigurationRecordersStatus[?recording]", [{"name": "default", "recording": True}] if self.extra("config") else [])

    def securityhub_describe_hub(self, options):
        if not self.extra("securityhub"):
            raise SystemExit("An error occurred (InvalidAccessException) when calling the DescribeHub operation: "
                             "Account account is not subscribed to AWS Security Hub")
        return {"HubArn": "simulated-hub"}

    def backup_list_backup_plans(self, options):
        return self.query(options, "length(BackupPlansList)", 1 if self.extra("backup") else 0)

    # The label of the demo as a cost label, for a budget of a shared account.
    def ce_list_cost_allocation_tags(self, options):
        if (options["tag-keys"], options["type"]) != ("project", "UserDefined"):
            self.fail("another label was requested")
        return self.query(options, "CostAllocationTags[0].Status", self.state["label"])

    def ce_update_cost_allocation_tags_status(self, options):
        if options["cost-allocation-tags-status"] != "TagKey=project,Status=Active":
            self.fail("another label was requested")
        if "foundation" not in self.state["stacks"]:
            self.fail("the label project has not been seen on any resource yet")
        self.state["label"] = "Active"
        self.event("label Active")

    # What is left. A shared account can hold resources of others with the same label.
    def resourcegroupstaggingapi_get_resources(self, options):
        if options["tag-filters"] != "Key=project,Values=urgency-demo":
            self.fail("another label was requested")
        self.event("leftovers")
        label = {"Key": "project", "Value": "urgency-demo"}
        built = {"foundation": "arn:aws:s3:::simulated-Store", "demo": "arn:aws:ec2:us-east-1:account:vpc/simulated-Network"}
        found = [["arn:aws:s3:::someone-else", [label]]]
        found += [[built[name], [label, {"Key": "aws:cloudformation:stack-name", "Value": "urgency-demo-" + name}]] for name in self.state["stacks"]]
        found += [[f"arn:aws:kms:us-east-1:account:key/{key}", [label, {"Key": "aws:cloudformation:stack-name", "Value": "urgency-demo-foundation"}]]
                  for key in self.state["keys"]]
        return self.query(options, "ResourceTagMappingList[].[ResourceARN, Tags]", found)

    def retirement(self):
        """Which ways retired the machine: both, itself, schedule or none."""
        return os.environ.get("SIMULATED_RETIREMENT", "both")

    def cloudtrail_lookup_events(self, options):
        if (options["lookup-attributes"] != "AttributeKey=EventName,AttributeValue=TerminateInstances"
                or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", options["start-time"])):
            self.fail("another search was requested")
        self.event("trail")

        def call(role, machine, **extra):
            return json.dumps({"eventName": "TerminateInstances", "userIdentity": {"sessionContext": {"sessionIssuer": {"userName": role}}},
                               "requestParameters": {"instancesSet": {"items": [{"instanceId": machine}]}}, **extra})
        events = [call("someone-else", "simulated-Other")]
        if self.retirement() != "none":
            refused = {"errorCode": "Client.UnauthorizedOperation"} if self.retirement() == "itself" else {}
            events.append(call("urgency-demo-demo-RetirementRole-SIMULATED", "simulated-Machine", **refused))
        return self.query(options, "Events[].CloudTrailEvent", events)

    def ec2_describe_managed_prefix_lists(self, options):
        lists = {"com.amazonaws.global.cloudfront.origin-facing": "pl-0123abcd", "com.amazonaws.us-east-1.s3": "pl-0456cdef"}
        name = options["filters"].removeprefix("Name=prefix-list-name,Values=")
        if name not in lists:
            self.fail("another list was requested")
        return self.query(options, "PrefixLists[0].PrefixListId", lists[name])

    def ec2_describe_instance_type_offerings(self, options):
        if options["filters"] != "Name=instance-type,Values=t3a.medium" or options["location-type"] != "availability-zone":
            self.fail("another machine was requested")
        return self.query(options, "InstanceTypeOfferings[0].Location", "us-east-1a")

    def ec2_describe_instances(self, options):
        """The machine of the stack, after its date: the guide asks only then."""
        own = ["Name=tag:project,Values=urgency-demo", "Name=tag:aws:cloudformation:stack-name,Values=urgency-demo-demo"]
        self.event("machines")
        demo = self.state["stacks"].get("demo")
        reason = {"both": "Client.InstanceInitiatedShutdown", "itself": "Client.InstanceInitiatedShutdown",
                  "schedule": "Client.UserInitiatedShutdown", "none": None}[self.retirement()]
        machines = [["simulated-Machine", "terminated" if reason else "running", reason]] if demo and demo["parameters"]["Power"] == "on" else []
        if options["filters"] == [*own, "Name=instance-state-name,Values=pending,running,stopping,stopped"]:
            return self.query(options, "Reservations[].Instances[].InstanceId", [item[0] for item in machines if item[1] != "terminated"])
        if options["filters"] != own:
            self.fail("another machine was requested")
        return self.query(options, "Reservations[].Instances[].[InstanceId, State.Name, StateReason.Code]", machines)

    def freetier_get_account_plan_state(self, options):
        kind = os.environ.get("SIMULATED_ACCOUNT", "PAID")
        self.event("account " + kind)
        return {"accountPlanType": kind, "accountPlanStatus": "ACTIVE"}

    def pricing_plan_manager_list_subscriptions(self, options):
        return {"subscriptionSummaries": [self.state["plan"]] if self.state["plan"] else []}

    def pricing_plan_manager_create_subscription(self, options):
        outputs = self.state["stacks"]["demo"]["outputs"]
        if options["resource-arns"] != [outputs["DistributionArn"], outputs["FirewallArn"]]:
            self.fail("the plan needs the distribution and its access list")
        self.state["plan"] = {"arn": "simulated-plan", "eTag": "1", "planTier": options["plan-tier"], "resourceArns": options["resource-arns"],
                              "status": os.environ.get("SIMULATED_PLAN", "ACTIVE")}
        self.event("plan " + options["plan-tier"])

    def pricing_plan_manager_cancel_subscription(self, options):
        if (options["arn"], options["if-match"]) != ("simulated-plan", "1"):
            self.fail("another plan was requested")
        # The documents of the provider describe both: the plan ends at once or with the billing period.
        if os.environ.get("SIMULATED_CANCELLATION") == "later":
            self.state["plan"]["scheduledChange"] = {"changeType": "CANCELLATION", "effectiveDate": "2027-01-01T00:00:00Z"}
        else:
            self.state["plan"] = None
        self.event("plan cancelled")

    def pricing_plan_manager_cancel_subscription_change(self, options):
        if (options["arn"], options["if-match"]) != ("simulated-plan", "1") or "scheduledChange" not in self.state["plan"]:
            self.fail("there is nothing to revert")
        del self.state["plan"]["scheduledChange"]
        self.event("plan kept")


if __name__ == "__main__":
    Simulation(Path(sys.argv[0]).name).run(sys.argv[1:])
