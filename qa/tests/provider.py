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
            "stacks": {}, "changes": {}, "images": {}, "login": False, "plan": None}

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
        url, = [item for item in arguments if item.startswith("http")]
        parameters = self.state["stacks"].get("demo", {}).get("parameters", {})
        if re.fullmatch(re.escape(COMPOSE) + r"v[0-9.]+/docker-compose-linux-x86_64\.sha256", url):
            print("c" * 64 + " *docker-compose-linux-x86_64")
        elif url.startswith(f"https://{PUBLIC_HOST}/"):
            if parameters["PublicAccess"] != "enabled":
                self.fail("the address is closed")
            self.event("visit " + url.removeprefix("https://" + PUBLIC_HOST))
            print("200")
        else:
            self.event("direct " + url)
            raise SystemExit(28)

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
        return self.query(options, "Stacks[].[StackName, StackStatus]",
                          [["urgency-demo-" + name, "CREATE_COMPLETE"] for name in self.state["stacks"]])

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
        self.state["stacks"][name] = change
        for repository in change["repositories"]:
            self.state["images"].setdefault(repository, {})
        detail = [parameters["MonthlyLimitUsd"]] if name == "foundation" else [parameters["Power"], parameters["PublicAccess"], self.commit(parameters)]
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
        command, = json.loads(options["parameters"].removeprefix("command="))
        if options["target"] != self.state["stacks"]["demo"]["outputs"]["MachineId"]:
            self.fail("there is no such machine")
        self.event("session " + command)

    def ec2_describe_managed_prefix_lists(self, options):
        if options["filters"] != "Name=prefix-list-name,Values=com.amazonaws.global.cloudfront.origin-facing":
            self.fail("another list was requested")
        return self.query(options, "PrefixLists[0].PrefixListId", "pl-0123abcd")

    def ec2_describe_instance_type_offerings(self, options):
        if options["filters"] != "Name=instance-type,Values=t3a.medium" or options["location-type"] != "availability-zone":
            self.fail("another machine was requested")
        return self.query(options, "InstanceTypeOfferings[0].Location", "us-east-1a")

    def ec2_describe_instances(self, options):
        self.event("machines")
        return self.query(options, "Reservations[].Instances[].InstanceId", "")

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
