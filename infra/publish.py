"""Orders of docs/aws.md that use more than one document. They contact the provider: run them only with an authorization.

python3 infra/publish.py eligible                        stop if the account cannot join the free flat-rate plan
python3 infra/publish.py phase PHASE FOLDER              copy what was approved to the parameters
python3 infra/publish.py set FOLDER STACK Name=Value...  write other parameters
python3 infra/publish.py push FOLDER                     build, check, upload and record the images of this commit
python3 infra/publish.py back FOLDER                     choose again the images that were published before
python3 infra/publish.py change PHASE FOLDER STACK       review, show the changes and apply them after a confirmation
python3 infra/publish.py plan                            put the public address under that plan, or keep it there
python3 infra/publish.py leave                           cancel that plan and show when it ends
python3 infra/publish.py output STACK NAME               print an output of a stack
python3 infra/publish.py remove STACK                    delete a stack
"""

import json
import os
from pathlib import Path
import subprocess
import sys

sys.dont_write_bytecode = True  # The tree must stay clean.
import validate

ROOT = validate.ROOT


def run(*command, data=None, env=None, quiet=True):
    result = subprocess.run(command, cwd=ROOT, input=data, stdout=subprocess.PIPE if quiet else None, text=True, env=env, check=False)
    if result.returncode:
        raise SystemExit(f"{' '.join(command[:3])} failed")
    return (result.stdout or "").strip()


def aws(*arguments, **options):
    answer = run("aws", "--region", validate.REGION, "--output", "json", *arguments, **options)
    return json.loads(answer) if answer else None


def stack(name):
    return "urgency-demo-" + name


def exists(name):
    """A stack whose first change was refused only has its name."""
    listed = aws("cloudformation", "describe-stacks", "--query", "Stacks[].[StackName, StackStatus]") or []
    return dict(listed).get(stack(name), "REVIEW_IN_PROGRESS") != "REVIEW_IN_PROGRESS"


def output(name, key):
    answer = aws("cloudformation", "describe-stacks", "--stack-name", stack(name), "--query", "Stacks[0].Outputs")
    values = {item["OutputKey"]: item["OutputValue"] for item in answer or []}
    if key not in values:
        raise SystemExit(f"{name}: there is no output {key}")
    return values[key]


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


def push(folder):
    if run("git", "status", "--porcelain"):
        raise SystemExit("The tree has changes. The images must come from one commit")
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
        raise SystemExit(f"This account is in the plan {kind} of the provider and cannot join the free plan of the content network. Do not go on")
    print("The account can ask for the free plan. Only the order plan shows that it is granted")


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
    if found:
        print(f"The plan is still {found.get('status')} until {(found.get('scheduledChange') or {}).get('effectiveDate', 'a date that is not known yet')}")
    else:
        print("There is no plan")


def change(phase, folder, name):
    documents = {path.stem: validate.read(path, path.stem) for path in sorted(folder.glob("*.json"))}
    found = validate.problems(validate.load()) + validate.change_problems(validate.load(), phase, name, documents)
    if found:
        raise SystemExit("\n".join(found))
    if validate.values_of(documents[name]).get("PublicAccess") == "enabled":
        covered = subscription() or {}
        if (covered.get("planTier"), covered.get("status")) != ("FREE", "ACTIVE") or covered.get("scheduledChange"):
            raise SystemExit("The public address stays closed: the free plan is not active, and without it the traffic has no limit")
    kind = "update" if exists(name) else "create"
    revision = f"{phase.lower()}-{os.urandom(4).hex()}"
    target = ("--stack-name", stack(name), "--change-set-name", revision)
    aws("cloudformation", "create-change-set", *target, "--change-set-type", kind.upper(), "--template-body", f"file://infra/{name}.json",
        "--parameters", f"file://{folder.resolve()}/{name}.json", *(["--capabilities", "CAPABILITY_IAM"] if name == "demo" else []))
    aws("cloudformation", "wait", "change-set-create-complete", *target)
    for item in aws("cloudformation", "describe-change-set", *target, "--query", "Changes[].ResourceChange"):
        print(item["Action"], item["LogicalResourceId"], item.get("Replacement", ""))
    if input("Escribir aplicar para continuar: ") != "aplicar":
        raise SystemExit("Nothing was applied")
    aws("cloudformation", "execute-change-set", *target)
    aws("cloudformation", "wait", f"stack-{kind}-complete", "--stack-name", stack(name))


def remove(name):
    aws("cloudformation", "delete-stack", "--stack-name", stack(name))
    aws("cloudformation", "wait", "stack-delete-complete", "--stack-name", stack(name))


def main(arguments):
    match arguments:
        case ["phase", ("ENT-00" | "ENT-04") as phase, folder]:
            adopt(phase, Path(folder))
        case ["set", folder, ("foundation" | "demo") as name, *pairs] if pairs and all("=" in pair for pair in pairs):
            assign(Path(folder), name, dict(pair.split("=", 1) for pair in pairs))
        case ["push", folder]:
            push(Path(folder))
        case ["change", ("ENT-00" | "ENT-04") as phase, folder, ("foundation" | "demo") as name]:
            change(phase, Path(folder), name)
        case ["back", folder]:
            back(Path(folder))
        case ["eligible"]:
            eligible()
        case ["plan"]:
            plan()
        case ["leave"]:
            leave()
        case ["output", ("foundation" | "demo") as name, key]:
            print(output(name, key))
        case ["remove", ("foundation" | "demo") as name]:
            remove(name)
        case _:
            raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
