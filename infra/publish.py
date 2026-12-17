"""Orders of docs/aws.md that use more than one document. They contact the provider: run them only with an authorization.

Before anything else, each order checks that the credentials belong to the account written in $PRIVADO/cuenta.txt.
FOLDER is that private folder: absolute, outside the repository and only for its owner.

python3 infra/publish.py account                         check the account of the credentials
python3 infra/publish.py eligible                        stop if the account cannot join the free flat-rate plan
python3 infra/publish.py services                        stop if a service of the account charges the demo outside the estimate
python3 infra/publish.py label                           stop if the label project does not count yet as a cost label
python3 infra/publish.py phase PHASE FOLDER              copy what was approved to the parameters
python3 infra/publish.py set FOLDER STACK Name=Value...  write other parameters
python3 infra/publish.py push FOLDER                     build, check, upload and record the images of this commit
python3 infra/publish.py back FOLDER                     choose again the images that were published before
python3 infra/publish.py change PHASE FOLDER STACK       review, show the changes and apply them after a confirmation
python3 infra/publish.py plan                            put the public address under that plan, or keep it there
python3 infra/publish.py leave                           cancel that plan and show when it ends
python3 infra/publish.py inside verify|memory|restart    run a fixed command on the machine through Session Manager
python3 infra/publish.py check open|limit|private        visit the public address and compare with what the guide expects
python3 infra/publish.py check sessions|resumed|release FOLDER
python3 infra/publish.py machines                        stop if a machine of the demo is still there
python3 infra/publish.py retired FOLDER                  show which of the two ways retired the machine
python3 infra/publish.py leftovers                       list what the stacks of the demo left behind
python3 infra/publish.py output STACK NAME               print an output of a stack
python3 infra/publish.py remove STACK                    delete a stack
"""

from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import time

sys.dont_write_bytecode = True  # The tree must stay clean.
import validate

ROOT = validate.ROOT
CHECKED = {}
# Only what these stacks created: the label alone could also be on resources of others in a shared account.
OWN = ("Name=tag:project,Values=urgency-demo", "Name=tag:aws:cloudformation:stack-name,Values=urgency-demo-demo")
INSIDE = {"verify": "sudo /usr/local/sbin/urgency-sync verify",
          "memory": "sudo docker stats --no-stream --format '{{.Name}} {{.MemUsage}}'",
          "restart": "sudo docker restart urgency-demo-app-1",
          "release": "sudo cat /var/lib/urgency-demo/healthy",
          "visit": "curl -sS -o /dev/null -w 'code=%{http_code}' -X POST -H 'Content-Type: application/json' -d '{}' {url}/api/v1/sessions"}
# Features of threat detection that charge for each machine or disk, which the estimate leaves out.
CHARGED = {"RUNTIME_MONITORING": "watches the processes of the machine", "EBS_MALWARE_PROTECTION": "scans its disk"}
PRIVATE_ROUTES = ("/healthz", "/actuator/health", "/internal/v1/assignments")


def run(*command, data=None, env=None, quiet=True):
    result = subprocess.run(command, cwd=ROOT, input=data, stdout=subprocess.PIPE if quiet else None, text=True, env=env, check=False)
    if result.returncode:
        raise SystemExit(f"{' '.join(command[:3])} failed")
    return (result.stdout or "").strip()


def private(text):
    """The private folder: it exists, only its owner can open it and nothing of it can be committed."""
    folder = Path(text or ".")
    if not text or not folder.is_absolute() or not folder.is_dir():
        raise SystemExit("The private folder must be an existing absolute path. See Autorizaciones in docs/aws.md")
    folder = folder.resolve()
    if folder == ROOT or ROOT in folder.parents:
        raise SystemExit("The private folder cannot be inside the repository")
    if stat.S_IMODE(folder.stat().st_mode) != 0o700:
        raise SystemExit("Only its owner may open the private folder: chmod 0700")
    return folder


def account():
    """The number of the authorized account is private. It is compared, never shown."""
    if "account" not in CHECKED:
        expected = private(os.environ.get("PRIVADO")) / "cuenta.txt"
        if not expected.is_file():
            raise SystemExit("Write the number of the authorized account in $PRIVADO/cuenta.txt. See Autorizaciones in docs/aws.md")
        found = run("aws", "--region", validate.REGION, "--output", "text", "sts", "get-caller-identity", "--query", "Account")
        if found != expected.read_text("utf-8").strip():
            raise SystemExit("These credentials belong to another account. Nothing was done")
        CHECKED["account"] = True


def aws(*arguments, **options):
    account()
    answer = run("aws", "--region", validate.REGION, "--output", "json", *arguments, **options)
    return json.loads(answer) if answer else None


def stack(name):
    return "urgency-demo-" + name


def exists(name):
    """A stack whose first change was refused only has its name. One whose creation was undone must be removed first."""
    listed = aws("cloudformation", "describe-stacks", "--query", "Stacks[].[StackName, StackStatus]") or []
    status = dict(listed).get(stack(name), "REVIEW_IN_PROGRESS")
    if status == "ROLLBACK_COMPLETE":
        raise SystemExit(f"{name}: its creation failed and was undone. Remove it with publish.py remove {name} and apply again")
    return status != "REVIEW_IN_PROGRESS"


def output(name, key):
    if (name, key) not in CHECKED:
        answer = aws("cloudformation", "describe-stacks", "--stack-name", stack(name), "--query", "Stacks[0].Outputs")
        values = {item["OutputKey"]: item["OutputValue"] for item in answer or []}
        if key not in values:
            raise SystemExit(f"{name}: there is no output {key}")
        CHECKED[name, key] = values[key]
    return CHECKED[name, key]


def write(path, document):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    path.write_text(json.dumps(document, indent=2) + "\n")
    path.chmod(0o600)


def assign(folder, name, values):
    path = folder / f"{name}.json"
    known = {item["ParameterKey"]: item["ParameterValue"] for item in (validate.read(path, name) if path.exists() else [])}
    write(path, [{"ParameterKey": key, "ParameterValue": value} for key, value in {**known, **values}.items()])


def adopt(phase, folder):
    approval = validate.read(folder / f"{phase}.json", "approval")
    for name, values in validate.approved_values(phase, approval).items():
        assign(folder, name, values)


def identity(folder):
    """The same search as validate.py --identity, so that nothing is uploaded without it."""
    terms = folder / "terminos.txt"
    listed = validate.identity_problems(validate.published_texts(), [term.strip() for term in terms.read_text("utf-8").splitlines()
                                                                      if term.strip()] if terms.is_file() else [])
    listed = [line for line in listed if line not in validate.REVIEWED_HISTORY]
    if listed:
        raise SystemExit("\n".join(["Nothing was uploaded. Identity found, as validate.py --identity shows:", *listed]))


def push(folder):
    if run("git", "status", "--porcelain"):
        raise SystemExit("The tree has changes. The images must come from one commit")
    identity(folder)
    commit, registry = run("git", "rev-parse", "HEAD"), output("foundation", "Registry")
    path = folder / "release.json"
    known = validate.read(path, "release") if path.exists() else None
    run("./gradlew", "assemble", "webCheck", quiet=False)
    run("bash", "scripts/build-images.sh", quiet=False, env={**os.environ, "URGENCY_IMAGE_PLATFORM": validate.PLATFORM})
    run("docker", "build", "--platform=" + validate.PLATFORM, "--network=none", "--tag", "urgency-deploy:local",
        "--file", "infra/Dockerfile", ".", env={**os.environ, "BUILDX_NO_DEFAULT_ATTESTATIONS": "1"})
    platforms = {name: run("docker", "image", "inspect", "--format", "{{.Os}}/{{.Architecture}}", f"urgency-{name}:local")
                 for name in validate.IMAGES}
    for name, platform in platforms.items():
        if platform != validate.PLATFORM:
            raise SystemExit(f"urgency-{name} is for {platform} and the machine needs {validate.PLATFORM}. Nothing was uploaded")
    password = run("aws", "--region", validate.REGION, "ecr", "get-login-password")
    run("docker", "login", "--username", "AWS", "--password-stdin", registry, data=password)
    images = {}
    for name, platform in platforms.items():
        repository = "urgency-" + name
        uploaded = aws("ecr", "list-images", "--repository-name", repository, "--query", "imageIds[].imageTag") or []
        # A tag never changes. The first build of a commit is the one that stays: another content needs another commit.
        if commit in uploaded:
            print(f"{repository}: this commit was already uploaded, its image is kept")
        else:
            run("docker", "tag", repository + ":local", f"{registry}/{repository}:{commit}")
            run("docker", "push", "--quiet", f"{registry}/{repository}:{commit}")
        digest = aws("ecr", "describe-images", "--repository-name", repository, "--image-ids", "imageTag=" + commit,
                     "--query", "imageDetails[0].imageDigest")
        images[name] = {"digest": digest, "platform": platform, "scan": scan(repository, commit) if name != "deploy" else None}
    previous = None
    if known and known["commit"] != commit:
        write(folder / f"release-{known['commit']}.json", known)
    if known:
        previous = known["previous"] if known["commit"] == commit else {
            "commit": known["commit"], "images": {name: image["digest"] for name, image in known["images"].items()}}
    choose(folder, {"commit": commit, "images": images, "previous": previous, "first": previous is None})


def choose(folder, release):
    write(folder / "release.json", release)
    assign(folder, "demo", {name.capitalize() + "Digest": image["digest"] for name, image in release["images"].items()})
    print(f"Images of {release['commit']} chosen in release.json and demo.json")


def back(folder):
    previous = validate.read(folder / "release.json", "release")["previous"]
    if not previous:
        raise SystemExit("There are no previous images to go back to")
    choose(folder, validate.read(folder / f"release-{previous['commit']}.json", "previous release"))


def scan(repository, commit):
    target = ("--repository-name", repository, "--image-id", "imageTag=" + commit)
    aws("ecr", "wait", "image-scan-complete", *target)
    answer = aws("ecr", "describe-image-scan-findings", *target)
    counts = answer["imageScanFindings"].get("findingSeverityCounts", {})
    return {"status": answer["imageScanStatus"]["status"], **{level: counts.get(level.upper(), 0) for level in ("critical", "high", "medium")}}


def subscription():
    """The free plan that covers the public address, if there is one."""
    address = output("demo", "DistributionArn")
    listed = aws("pricing-plan-manager", "list-subscriptions")["subscriptionSummaries"]
    return next((item for item in listed if address in item["resourceArns"]), None)


def eligible():
    """The flat-rate plans refuse an account that uses the free tier of the provider. Without a plan nothing limits the visits."""
    kind = aws("freetier", "get-account-plan-state").get("accountPlanType")
    if kind != "PAID":
        raise SystemExit(f"This account is in the plan {kind} of the provider and cannot join the free plan of the content network. "
                         "Do not go on: see Cuenta en el plan gratuito de AWS in docs/aws.md")
    print("The account can ask for the free plan. Only the order plan shows that it is granted")


def services():
    """Read only. What else of the account would charge for each new resource of the demo."""
    found = []
    for detector in aws("guardduty", "list-detectors", "--query", "DetectorIds") or []:
        answer = aws("guardduty", "get-detector", "--detector-id", detector) or {}
        if answer.get("Status") == "ENABLED":
            print("GuardDuty is on: its logs and events are in the estimate")
            found += [f"GuardDuty {item['Name']} {CHARGED[item['Name']]}" for item in answer.get("Features") or []
                      if item.get("Name") in CHARGED and item.get("Status") == "ENABLED"]
    state = aws("inspector2", "batch-get-account-status", "--query", "accounts[0].resourceState") or {}
    found += [f"Inspector scans {kind.upper()}" for kind in ("ec2", "ecr") if (state.get(kind) or {}).get("status") == "ENABLED"]
    if aws("configservice", "describe-configuration-recorder-status", "--query", "ConfigurationRecordersStatus[?recording]"):
        found.append("Config records each resource")
    hub = subprocess.run(["aws", "--region", validate.REGION, "--output", "json", "securityhub", "describe-hub"], cwd=ROOT,
                         capture_output=True, text=True, check=False)
    if hub.returncode == 0:
        found.append("Security Hub checks each resource")
    elif "not subscribed" not in hub.stderr:
        raise SystemExit("securityhub describe-hub failed")
    if aws("backup", "list-backup-plans", "--query", "length(BackupPlansList)"):
        found.append("Backup has plans that may copy the disk")
    if found:
        raise SystemExit("Stop: " + "; ".join(found) + ". The estimate leaves it out: exclude the demo from it, "
                         "or add its price to infra/plan.json and approve again")
    print("Nothing else of the account charges for the resources of the demo")


def label(documents=None):
    """A budget filtered by the label counts nothing until the label is an active cost label."""
    if documents is not None:
        try:
            if validate.values_of(documents["foundation"]).get("BudgetScope") != "project":
                return
        except (KeyError, TypeError):
            raise SystemExit("foundation: its parameters are missing in the private folder") from None
    status = aws("ce", "list-cost-allocation-tags", "--tag-keys", "project", "--type", "UserDefined", "--query", "CostAllocationTags[0].Status")
    if status != "Active":
        raise SystemExit("The budget counts the label project, which is not an active cost label yet. See La cuenta in docs/aws.md")
    print("The label project counts as a cost label")


def plan():
    found = subscription()
    if found is None:
        aws("pricing-plan-manager", "create-subscription", "--plan-family", "CloudFront", "--plan-tier", "FREE", "--resource-arns",
            output("demo", "DistributionArn"), output("demo", "FirewallArn"), "--client-token", "urgency-demo-" + os.urandom(8).hex())
    elif found.get("scheduledChange"):
        aws("pricing-plan-manager", "cancel-subscription-change", "--arn", found["arn"], "--if-match", found["eTag"])
    found = subscription() or {}
    print(f"Plan {found.get('planTier')}: {found.get('status')}")


def leave():
    """The documents of the provider disagree about when a free plan ends, so this shows what happened."""
    found = subscription()
    if found and not found.get("scheduledChange"):
        aws("pricing-plan-manager", "cancel-subscription", "--arn", found["arn"], "--if-match", found["eTag"])
        found = subscription()
    if found and not found.get("status"):
        raise SystemExit("The provider did not give the status of the plan. Look at it in the console before going on")
    if found:
        print(f"The plan is still {found.get('status')} until {(found.get('scheduledChange') or {}).get('effectiveDate', 'a date that is not known yet')}")
    else:
        print("There is no plan")


def change(phase, folder, name):
    documents = {path.stem: validate.read(path, path.stem) for path in sorted(folder.glob("*.json"))}
    found = validate.problems(validate.load()) + validate.change_problems(validate.load(), phase, name, documents)
    if found:
        raise SystemExit("\n".join(found))
    values = validate.values_of(documents[name])
    running = values.get("Power") == "on"
    if running:
        label(documents)
    if values.get("PublicAccess") == "enabled":
        covered = subscription() or {}
        if (covered.get("planTier"), covered.get("status")) != ("FREE", "ACTIVE") or covered.get("scheduledChange"):
            raise SystemExit("The public address stays closed: the free plan is not active, and without it the traffic has no limit")
    kind = "update" if exists(name) else "create"
    revision = f"{phase.lower()}-{os.urandom(4).hex()}"
    target = ("--stack-name", stack(name), "--change-set-name", revision)
    aws("cloudformation", "create-change-set", *target, "--change-set-type", kind.upper(), "--template-body", f"file://infra/{name}.json",
        "--parameters", f"file://{folder}/{name}.json", *(["--capabilities", "CAPABILITY_IAM"] if name == "demo" else []))
    aws("cloudformation", "wait", "change-set-create-complete", *target)
    for item in aws("cloudformation", "describe-change-set", *target, "--query", "Changes[].ResourceChange"):
        print(item["Action"], item["LogicalResourceId"], item.get("Replacement", ""))
    if input("Escribir aplicar para continuar: ") != "aplicar":
        raise SystemExit("Nothing was applied")
    if running and phase not in (documents.get("windows") or {}):
        # Recorded before it runs: a second window of the same phase is refused even if this change fails.
        write(folder / "windows.json", {**(documents.get("windows") or {}), phase: validate.window(documents[phase])})
    aws("cloudformation", "execute-change-set", *target)
    aws("cloudformation", "wait", f"stack-{kind}-complete", "--stack-name", stack(name))


def remove(name):
    aws("cloudformation", "delete-stack", "--stack-name", stack(name))
    aws("cloudformation", "wait", "stack-delete-complete", "--stack-name", stack(name))


def inside(name, quiet=False):
    """A fixed command on the machine, through the same console that the person uses. Nothing else can be sent."""
    command = INSIDE[name].replace("{url}", output("demo", "PublicUrl"))
    return run("aws", "--region", validate.REGION, "ssm", "start-session", "--target", output("demo", "MachineId"),
               "--document-name", "AWS-StartInteractiveCommand", "--parameters", json.dumps({"command": [command]}), quiet=quiet)


def visit(path, method="GET", jar=None, headers=(), url=None):
    """One request through the public address, or to another one. Without an answer the code is None."""
    command = ["curl", "-sS", "--max-time", "20", "-o", "-", "-w", "\n%{http_code}", "-X", method, *(["-b", str(jar), "-c", str(jar)] if jar else [])]
    for header in (*headers, *(("Content-Type: application/json",) if method == "POST" else ())):
        command += ["-H", header]
    command += ["-d", "{}"] if method == "POST" else []
    result = subprocess.run([*command, url or output("demo", "PublicUrl") + path], cwd=ROOT, capture_output=True, text=True, check=False)
    if result.returncode:
        return None, ""
    body, _, code = result.stdout.rpartition("\n")
    return int(code), body


def refusal(answer):
    """A rejection written by Urgencia, in JSON, and not a page of the content network."""
    try:
        return answer[0] == 403 and "code" in json.loads(answer[1])
    except (ValueError, TypeError):
        return False


def answering():
    """Urgencia answers again a few seconds after a restart or an update."""
    for _ in range(12):
        if visit("/api/v1/health")[0] == 200:
            return True
        time.sleep(10)
    return False


def report(results, failure):
    for name, good in results:
        print(f"{'ok   ' if good else 'WRONG'} {name}")
    if not all(good for _, good in results):
        raise SystemExit(failure)


def opened(folder, number):
    jar = folder / f"session-{number}.txt"
    jar.unlink(missing_ok=True)
    code, body = visit("/api/v1/bootstrap", jar=jar)
    token = json.loads(body).get("csrfToken") if code == 200 else None
    code, body = visit("/api/v1/sessions", "POST", jar, (f"X-CSRF-Token: {token}", "Origin: " + output("demo", "PublicUrl")))
    if code != 201:
        raise SystemExit(f"A browser could not open its session: {code}")
    jar.chmod(0o600)
    write(folder / f"session-{number}.json", json.loads(body))
    return json.loads(body)


def check(name, folder=None):
    if name == "open":
        address = output("demo", "MachineAddress")
        report([("Page of Urgencia: 200", visit("/")[0] == 200), ("Health: 200", visit("/api/v1/health")[0] == 200),
                 ("POST without a session: a refusal of Urgencia in JSON", refusal(visit("/api/v1/sessions", "POST"))),
                 ("Internal route: 404", visit("/actuator/health")[0] == 404),
                 ("The machine without the content network: no connection", visit("", url=f"http://{address}:8080/")[0] is None)],
               "The public address does not answer as expected")
    elif name == "limit":
        codes = [visit("/api/v1/sessions", "POST")[0] for _ in range(30)]
        print("From here: " + ", ".join(f"{codes.count(code)} x {code}" for code in sorted(set(codes), key=str)))
        other = re.findall(r"code=([0-9]{3})", inside("visit", quiet=True))
        print("From the machine, another network: " + (other[-1] if other else "no answer"))
        report([("This network reaches the limit: 429", 429 in codes), ("Another network is not limited", bool(other) and other[-1] != "429")],
               "The limit of openings does not count each network on its own")
    elif name == "private":
        report([(f"{path}: 403 or 404", visit(path)[0] in (403, 404)) for path in PRIVATE_ROUTES], "An internal route answers from outside")
    elif name == "sessions":
        first, second = opened(folder, 1), opened(folder, 2)
        report([("Two browsers, two sessions", first != second)], "Two browsers share a session")
    elif name == "resumed":
        code, body = visit("/api/v1/bootstrap", jar=folder / "session-1.txt") if answering() else (None, "")
        same = code == 200 and json.loads(body) == validate.read(folder / "session-1.json", "session")
        report([("The first session goes on", same)], "The session was lost")
    elif name == "release":
        release = validate.read(folder / "release.json", "release")
        for _ in range(20):
            if f"APP={release['images']['app']['digest']}" in inside("release", quiet=True) and visit("/api/v1/health")[0] == 200:
                print(f"The machine answers with the images of {release['commit'][:7]}")
                return
            time.sleep(30)
        raise SystemExit("After ten minutes the machine does not answer with the chosen images")


def machines():
    listed = aws("ec2", "describe-instances", "--filters", *OWN, "Name=instance-state-name,Values=pending,running,stopping,stopped",
                 "--query", "Reservations[].Instances[].InstanceId") or []
    if listed:
        raise SystemExit(f"A machine of the demo is still there: {len(listed)}")
    print("No machine of the demo is left")


def retired(folder):
    """The machine retires a quarter of an hour before the schedule, so each way leaves its own trace."""
    retirement = datetime.fromisoformat(validate.values_of(validate.read(folder / "demo.json", "demo"))["RetireAt"]).replace(tzinfo=timezone.utc)
    listed = aws("ec2", "describe-instances", "--filters", *OWN, "--query", "Reservations[].Instances[].[InstanceId, State.Name, StateReason.Code]") or []
    events = aws("cloudtrail", "lookup-events", "--lookup-attributes", "AttributeKey=EventName,AttributeValue=TerminateInstances",
                 "--start-time", (retirement - timedelta(hours=1)).strftime("%Y-%m-%dT%H:%M:%SZ"), "--query", "Events[].CloudTrailEvent") or []
    machines = {item[0] for item in listed}

    def scheduled(text):
        event = json.loads(text)
        role = (((event.get("userIdentity") or {}).get("sessionContext") or {}).get("sessionIssuer") or {}).get("userName") or ""
        targets = {item.get("instanceId") for item in ((event.get("requestParameters") or {}).get("instancesSet") or {}).get("items") or []}
        return "RetirementRole" in role and not event.get("errorCode") and bool(targets & machines)
    report([("No machine of the demo is running", all(item[1] == "terminated" for item in listed)),
            ("The machine retired itself", any(item[2] == "Client.InstanceInitiatedShutdown" for item in listed)),
            ("The schedule terminated it with its own permissions", any(scheduled(text) for text in events))],
           "One of the two ways did not act. The other one is then the only one: see G4 in docs/security/OPS-002-controls.md")


def leftovers():
    """By the label and by the stack that created each resource: a resource of others with the same label is never counted."""
    names = {stack(name) for name in validate.TEMPLATES}
    mappings = aws("resourcegroupstaggingapi", "get-resources", "--tag-filters", "Key=project,Values=urgency-demo",
                   "--query", "ResourceTagMappingList[].[ResourceARN, Tags]") or []
    own = [arn for arn, tags in mappings if any(tag.get("Key") == "aws:cloudformation:stack-name" and tag.get("Value") in names for tag in tags)]
    stacks = [name for name, _ in aws("cloudformation", "describe-stacks", "--query", "Stacks[].[StackName, StackStatus]") or [] if name in names]
    for arn in own:
        service, _, _, resource = arn.split(":", 5)[2:]
        print(f"Left by the demo: {service} {resource}")
    for name in stacks:
        print(f"Stack still there: {name}")
    if len(mappings) > len(own):
        print(f"With the same label but not created by these stacks, so left alone: {len(mappings) - len(own)}")
    if own or stacks:
        raise SystemExit("The demo left something behind")
    print("The demo left nothing behind")


def main(arguments):
    match arguments:
        case ["account"]:
            account()
            print("The credentials belong to the authorized account")
        case ["phase", ("ENT-00" | "ENT-04") as phase, folder]:
            adopt(phase, private(folder))
        case ["set", folder, ("foundation" | "demo") as name, *pairs] if pairs and all("=" in pair for pair in pairs):
            assign(private(folder), name, dict(pair.split("=", 1) for pair in pairs))
        case ["push", folder]:
            push(private(folder))
        case ["change", ("ENT-00" | "ENT-04") as phase, folder, ("foundation" | "demo") as name]:
            change(phase, private(folder), name)
        case ["back", folder]:
            back(private(folder))
        case ["eligible"]:
            eligible()
        case ["services"]:
            services()
        case ["label"]:
            label()
        case ["plan"]:
            plan()
        case ["leave"]:
            leave()
        case ["inside", ("verify" | "memory" | "restart") as name]:
            inside(name)
        case ["check", ("open" | "limit" | "private") as name]:
            check(name)
        case ["check", ("sessions" | "resumed" | "release") as name, folder]:
            check(name, private(folder))
        case ["machines"]:
            machines()
        case ["retired", folder]:
            retired(private(folder))
        case ["leftovers"]:
            leftovers()
        case ["output", ("foundation" | "demo") as name, key]:
            print(output(name, key))
        case ["remove", ("foundation" | "demo") as name]:
            remove(name)
        case _:
            raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
