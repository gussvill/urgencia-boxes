#!/usr/bin/env python3
"""A simulated provider, to follow docs/aws.md without an account.

The tests copy this file as aws, docker, curl and gradlew. What each one did stays in the folder of SIMULATED, one line
per event. It is as strict as the real ones where the order matters: a missing export, an image that was never uploaded,
a tag that already exists or a query that nobody reviewed is an error.
"""

import hashlib
import json
import os
from pathlib import Path
import re
import sys

PUBLIC_HOST = "d111111abcdef8.cloudfront.net"
REGISTRY = "account.dkr.ecr.us-east-1.amazonaws.com"
COMPOSE = "https://github.com/docker/compose/releases/download/"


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
                        ("Arn", "Id", "LatestVersionNumber", "PrivateDnsName", "PublicDnsName", "PublicIp")}})
    return {**created, "Distribution.DomainName": PUBLIC_HOST, "AWS::AccountId": "account", "AWS::NoValue": None, "AWS::Partition": "aws",
            "AWS::Region": "us-east-1", "AWS::URLSuffix": "amazonaws.com", **exports, **parameters}


class Simulation:
    def __init__(self, program):
        self.program, self.folder = program, Path(os.environ["SIMULATED"])
        self.path = self.folder / "state.json"
        self.state = json.loads(self.path.read_text()) if self.path.exists() else {
            "stacks": {}, "changes": {}, "images": {}, "login": False, "plan": None, "label": None, "posts": 0, "openings": [], "sessions": {}}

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
            case ["login", "--username", "AWS", "--password-stdin", registry]:
                if sys.stdin.read() != "simulated" or registry != REGISTRY:
                    self.fail("the registry refused the password")
                self.state["login"] = True
            case ["push", "--quiet", target]:
                name, tag = target.removeprefix(REGISTRY + "/").split(":")
                if not self.state["login"] or name not in self.state["images"]:
                    self.fail("there is no such repository")
                if tag in self.state["images"][name]:
                    self.fail("the tag cannot be replaced")
                self.state["images"][name][tag] = "sha256:" + hashlib.sha256(target.encode()).hexdigest()
                self.event(f"upload {name} {tag[:7]}")
            case ["build" | "tag", *_] | ["image", "inspect" | "tag" | "rm", *_]:
                pass
            case _:
                self.fail("unexpected order")

    # Visits and downloads.
    def curl(self, arguments):
        options, headers, pending = {}, [], list(arguments)
        while pending:
            item = pending.pop(0)
            if item in ("-X", "-b", "-c", "-d", "-o", "-w", "--max-time"):
                options[item] = pending.pop(0)
            elif item == "-H":
                headers.append(pending.pop(0))
            elif item.startswith("http"):
                options["url"] = item
            elif item not in ("-sS", "-fsSL"):
                self.fail(f"unexpected option {item}")
        url = options["url"]
        if re.fullmatch(re.escape(COMPOSE) + r"v[0-9.]+/docker-compose-linux-x86_64\.sha256", url):
            print("c" * 64 + " *docker-compose-linux-x86_64")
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
            # Ten openings at once for each address. A change of the stack takes minutes, and the limit gives them back.
            self.state["posts"] += 1
            if self.state["posts"] > 10 and os.environ.get("SIMULATED_LIMIT") != "none":
                return 429, '{"code":"session_quota"}'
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
        output = options.pop("output", "json")
        options = {key: value if isinstance(value, str) else value[0] if len(value) == 1 else value for key, value in options.items()}
        operation = getattr(self, "_".join(words).replace("-", "_"), None)
        if operation is None:
            self.fail(f"unexpected order {' '.join(words)}")
        answer = operation(options)
        if answer is not None:
            print(answer if output == "text" or words[-1] == "get-login-password" else json.dumps(answer))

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
            "repositories": [resolved[key]["RepositoryName"] for key, item in template["Resources"].items() if item["Type"] == "AWS::ECR::Repository"],
            "outputs": {key: resolved[key] for key in template["Outputs"] if key in wanted},
            "exports": {item["Export"]["Name"]: resolved[key] for key, item in template["Outputs"].items() if "Export" in item}}

    def cloudformation_describe_change_set(self, options):
        change = self.state["changes"][options["change-set-name"]]
        return self.query(options, "Changes[].ResourceChange", [{"Action": "Add", "LogicalResourceId": key} for key in change["resources"]])

    def cloudformation_execute_change_set(self, options):
        change = self.state["changes"].pop(options["change-set-name"])
        name, parameters = change["stack"], change["parameters"]
        self.state["stacks"][name], self.state["posts"] = change, 0
        for repository in change["repositories"]:
            self.state["images"].setdefault(repository, {})
        detail = ([parameters["MonthlyLimitUsd"], parameters["BudgetScope"]] if name == "foundation"
                  else [parameters["Power"], parameters["PublicAccess"], self.commit(parameters)])
        self.event(" ".join([name, change["kind"], *detail]))

    def commit(self, parameters):
        """The commit of the images that a machine would start. All of them must have been uploaded."""
        found = {tag for name in ("web", "app", "assignments", "beds", "deploy") for tag, digest in self.state["images"]["urgency-" + name].items()
                 if digest == parameters[name.capitalize() + "Digest"]}
        if len(found) != 1:
            self.fail("the machine would not find its images")
        return found.pop()[:7]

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
        del self.state["stacks"][name]
        self.event(f"{name} DELETE")

    def cloudformation_wait_stack_delete_complete(self, options):
        if options["stack-name"].removeprefix("urgency-demo-") in self.state["stacks"]:
            self.fail("the stack still exists")

    def ecr_get_login_password(self, options):
        return "simulated"

    def ecr_list_images(self, options):
        return self.query(options, "imageIds[].imageTag", list(self.state["images"][options["repository-name"]]))

    def ecr_describe_images(self, options):
        tag = options["image-ids"].removeprefix("imageTag=")
        return self.query(options, "imageDetails[0].imageDigest", self.state["images"][options["repository-name"]][tag])

    def ecr_wait_image_scan_complete(self, options):
        self.ecr_describe_image_scan_findings(options)

    def ecr_describe_image_scan_findings(self, options):
        if options["image-id"].removeprefix("imageTag=") not in self.state["images"][options["repository-name"]]:
            self.fail("there is no such image")
        return {"imageScanStatus": {"status": "COMPLETE"}, "imageScanFindings": {"findingSeverityCounts": {"LOW": 4}}}

    def ssm_get_parameter(self, options):
        if not options["name"].startswith("/aws/service/ami-amazon-linux-latest/al2023-ami-"):
            self.fail("there is no such parameter")
        return self.query(options, "Parameter.Value", "ami-0123abcd")

    def ssm_start_session(self, options):
        if options["document-name"] != "AWS-StartInteractiveCommand":
            self.fail("another document was requested")
        command, = json.loads(options["parameters"])["command"]
        demo = self.state["stacks"]["demo"]
        if options["target"] != demo["outputs"]["MachineId"]:
            self.fail("there is no such machine")
        if command.startswith("curl "):
            # The machine goes out through its own address: another network for the limit of openings.
            if f"https://{PUBLIC_HOST}/api/v1/sessions" not in command.split():
                self.fail("the machine visited another address")
            code = 429 if os.environ.get("SIMULATED_LIMIT") == "shared" else 403
            self.event(f"session visit POST /api/v1/sessions {code}")
            print(f"Starting session\ncode={code}\nExiting session")
            return
        self.event("session " + command)
        if command == "sudo cat /var/lib/urgency-demo/healthy":
            print(f"HOST={PUBLIC_HOST}\nAPP={demo['parameters']['AppDigest']}")
        elif command.startswith("sudo docker stats "):
            print("urgency-demo-app-1 310MiB / 768MiB")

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
        features = {"CLOUD_TRAIL": True, "DNS_LOGS": True, "FLOW_LOGS": True, "LAMBDA_NETWORK_LOGS": True, "S3_DATA_EVENTS": False,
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
        found = [["arn:aws:s3:::someone-else", [label]]]
        found += [[f"arn:aws:ecr:us-east-1:account:repository/simulated-{name}",
                   [label, {"Key": "aws:cloudformation:stack-name", "Value": "urgency-demo-" + name}]] for name in self.state["stacks"]]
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
        if options["filters"] != "Name=prefix-list-name,Values=com.amazonaws.global.cloudfront.origin-facing":
            self.fail("another list was requested")
        return self.query(options, "PrefixLists[0].PrefixListId", "pl-0123abcd")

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
