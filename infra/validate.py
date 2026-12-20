"""Offline review of the cloud definition. It never calls a provider and needs no credentials.

python3 infra/validate.py                                        check the templates and the plan
python3 infra/validate.py --phase ENT-00 --stack demo --folder FOLDER
                                                                 also check what would be applied against its approval and its images
python3 infra/validate.py --identity [--terms FILE]              search files, history and references for private identity
"""

import argparse
from datetime import date, datetime, timedelta, timezone
import hashlib
import json
import math
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
REGION, PLATFORM = "us-east-1", "linux/amd64"
TEMPLATES = ("foundation", "demo")
IMAGES = ("web", "app", "assignments", "beds", "postgres", "deploy")
UNSCANNED = ("postgres", "deploy")  # PostgreSQL is pinned by digest at its origin, and deploy only carries four files of this repository.
RATES = {"machine", "public-address", "disk-gb", "outbound-gb", "firewall-month", "store-gb", "store-requests-thousand", "network-logs-gb",
         "key-month", "key-requests-10k", "threat-logs-gb", "threat-events-million"}
SCOPE = {"TagKeyValue": ["user:project$urgency-demo"]}  # What a budget of a shared account counts: the label of the demo.
APPROVAL_DAYS = 7  # Confirmed prices and rates get old.
DIGEST = "sha256:[0-9a-f]{64}"
# Each type with its exact properties ("?" marks the optional ones) and the attributes that can be read from it.
# A type that is absent cannot be used: another machine, a balancer, a database and so on.
TYPES = {
    "Budgets::Budget": ("Budget NotificationsWithSubscribers ResourceTags",),
    "CloudFront::Distribution": ("DistributionConfig Tags", "DomainName"),
    "CloudFront::VpcOrigin": ("VpcOriginEndpointConfig Tags", "Id"),
    "EC2::Instance": ("LaunchTemplate ImageId InstanceType CreditSpecification IamInstanceProfile InstanceInitiatedShutdownBehavior "
                      "NetworkInterfaces BlockDeviceMappings PropagateTagsToVolumeOnCreation UserData Tags",
                      "PrivateDnsName", "PublicDnsName", "PublicIp"),
    "EC2::FlowLog": ("ResourceId ResourceType TrafficType LogDestinationType LogDestination MaxAggregationInterval Tags",),
    "EC2::InternetGateway": ("Tags",),
    "EC2::LaunchTemplate": ("LaunchTemplateData", "LatestVersionNumber"),
    "EC2::Route": ("RouteTableId DestinationCidrBlock GatewayId",),
    "EC2::RouteTable": ("VpcId Tags",),
    "EC2::SecurityGroup": ("GroupDescription VpcId SecurityGroupIngress SecurityGroupEgress Tags",),
    "EC2::Subnet": ("VpcId CidrBlock AvailabilityZone MapPublicIpOnLaunch Tags",),
    "EC2::SubnetRouteTableAssociation": ("SubnetId RouteTableId",),
    "EC2::VPC": ("CidrBlock EnableDnsSupport EnableDnsHostnames Tags",),
    "EC2::VPCEndpoint": ("ServiceName VpcEndpointType VpcId RouteTableIds PolicyDocument",),
    "EC2::VPCGatewayAttachment": ("VpcId InternetGatewayId",),
    "IAM::InstanceProfile": ("Roles",),
    "IAM::Role": ("AssumeRolePolicyDocument Policies Tags", "Arn"),
    "KMS::Key": ("Description EnableKeyRotation PendingWindowInDays KeyPolicy Tags", "Arn"),
    "S3::Bucket": ("AccessControl? OwnershipControls BucketEncryption VersioningConfiguration LifecycleConfiguration PublicAccessBlockConfiguration "
                   "LoggingConfiguration? Tags", "Arn", "DomainName"),
    "S3::BucketPolicy": ("Bucket PolicyDocument",),
    "Scheduler::Schedule": ("Name State ScheduleExpression ScheduleExpressionTimezone FlexibleTimeWindow Target",),
    "WAFv2::WebACL": ("Name Scope DefaultAction VisibilityConfig Tags", "Arn"),
}
UNTAGGED = {"EC2::LaunchTemplate", "EC2::Route", "EC2::SubnetRouteTableAssociation", "EC2::VPCEndpoint", "EC2::VPCGatewayAttachment",
            "IAM::InstanceProfile", "S3::BucketPolicy", "Scheduler::Schedule"}
SINGLE = ("CloudFront::Distribution", "EC2::FlowLog", "EC2::Instance", "EC2::SecurityGroup", "EC2::VPCEndpoint", "Scheduler::Schedule")
SECTIONS = {"AWSTemplateFormatVersion", "Description", "Parameters", "Rules", "Conditions", "Resources", "Outputs"}
FIELDS = {"Type", "Properties", "Condition", "DependsOn"}
FUNCTIONS = {"Fn::And", "Fn::Base64", "Fn::Equals", "Fn::GetAtt", "Fn::If", "Fn::ImportValue", "Fn::Join", "Fn::Sub"}


def strict(pairs):
    document = dict(pairs)
    if len(document) != len(pairs):
        raise ValueError("Repeated key in a JSON document")
    return document


def load(root=ROOT):
    folder = root / "infra"
    bundle = {name: json.loads((folder / f"{name}.json").read_text(), object_pairs_hook=strict) for name in (*TEMPLATES, "plan")}
    bundle["sizes"] = {name: (folder / f"{name}.json").stat().st_size for name in TEMPLATES}
    bundle["recipes"] = {name: (root / item["context"] / "Dockerfile").read_text() for name, item in bundle["plan"]["images"].items()
                         if item["context"]}
    bundle["pinned"] = {name: re.findall(r"^    image: (\S+)", (root / name).read_text(), re.M) for name in ("compose.yaml", "infra/compose.cloud.yaml")}
    return bundle


def walk(node):
    yield node
    for child in node.values() if isinstance(node, dict) else node if isinstance(node, list) else ():
        yield from walk(child)


def get(node, *path):
    """Read a path that may be missing in a broken definition."""
    for key in path:
        try:
            node = node[key]
        except (KeyError, IndexError, TypeError):
            return None
    return node


def typed(template, kind):
    return {name: item.get("Properties") or {} for name, item in template["Resources"].items() if item.get("Type") == "AWS::" + kind}


def ref(name):
    return {"Ref": name}


def attribute(name, field):
    return {"Fn::GetAtt": [name, field]}


def when(condition, yes, no):
    return {"Fn::If": [condition, yes, no]}


def references(node):
    """List (name, attribute) for each Ref, GetAtt and Sub below a node."""
    for item in walk(node):
        if not isinstance(item, dict):
            continue
        if "Ref" in item:
            yield item["Ref"], None
        if "Fn::GetAtt" in item:
            yield tuple(item["Fn::GetAtt"])
        if "Fn::Sub" in item:
            text, local = item["Fn::Sub"] if isinstance(item["Fn::Sub"], list) else (item["Fn::Sub"], {})
            for name in re.findall(r"\$\{([^!}]+)\}", text):
                if name not in local:
                    yield (*name.split(".", 1),) if "." in name else (name, None)


def structure_problems(bundle):
    exports = {}
    for name in TEMPLATES:
        template = bundle[name]
        parameters, resources, conditions = template["Parameters"], template["Resources"], template.get("Conditions", {})
        for section in sorted(template.keys() - SECTIONS):
            yield f"{name}: the section {section} is not allowed"
        for repeated in sorted(parameters.keys() & resources.keys()):
            yield f"{name}: {repeated} names a parameter and a resource"
        for key, item in resources.items():
            for field in sorted(item.keys() - FIELDS):
                yield f"{name}: the section {field} of {key} is not allowed"
            kind = item.get("Type", "").removeprefix("AWS::")
            if kind not in TYPES:
                yield f"{name}: resource type {kind} of {key} is not allowed"
                continue
            listed, present = TYPES[kind][0].split(), (item.get("Properties") or {}).keys()
            for field in sorted({field for field in listed if not field.endswith("?")} - present):
                yield f"{name}: {key} has no {field}"
            for field in sorted(present - {field.rstrip("?") for field in listed}):
                yield f"{name}: {key} has an unexpected {field}"
        for kind in SINGLE:
            if name == "demo" and len(typed(template, kind)) != 1:
                yield f"demo: there must be exactly one {kind}"
        for target, field in references(template):
            if field:
                kind = get(resources, target, "Type") or ""
                if field not in TYPES.get(kind.removeprefix("AWS::"), ())[1:]:
                    yield f"{name}: unknown attribute {target}.{field}"
            elif target not in parameters and target not in resources and not target.startswith("AWS::"):
                yield f"{name}: unknown reference {target}"
        for parameter in sorted(parameters.keys() - {target for target, _ in references(template)}):
            yield f"{name}: unused parameter {parameter}"
        for node in walk(template):
            if isinstance(node, str) and "{{resolve:" in node:
                yield f"{name}: a dynamic reference hides its value from this review"
            for function in sorted(key for key in node if key.startswith("Fn::") and key not in FUNCTIONS) if isinstance(node, dict) else ():
                yield f"{name}: the function {function} is not allowed"
            used = node.get("Fn::If", [None])[0] if isinstance(node, dict) else None
            if used is not None and used not in conditions:
                yield f"{name}: unknown condition {used}"
            if isinstance(node, dict) and "Fn::ImportValue" in node and node["Fn::ImportValue"] not in exports:
                yield f"{name}: missing export {node['Fn::ImportValue']}"
        pending = {key: {target for target, _ in references(item) if target in resources} for key, item in resources.items()}
        while ready := [key for key, needed in pending.items() if not needed & pending.keys()]:
            for key in ready:
                del pending[key]
        if pending:
            yield f"{name}: circular references between {', '.join(sorted(pending))}"
        for item in template["Outputs"].values():
            if "Export" in item:
                exports[item["Export"]["Name"]] = name
        if bundle["sizes"][name] > 51200:
            yield f"{name}: the template is too large to be sent without an intermediate bucket"


def label_problems(bundle):
    expected = {"project": "urgency-demo", "retire-at": ref("RetireAt")}
    for name in TEMPLATES:
        for key, item in bundle[name]["Resources"].items():
            kind, properties = item.get("Type", "").removeprefix("AWS::"), item.get("Properties") or {}
            tags = properties.get("ResourceTags" if kind == "Budgets::Budget" else "Tags")
            if isinstance(tags, list):
                tags = {tag["Key"]: tag["Value"] for tag in tags}
            # The machine also carries the name of its store, which it reads from its own labels.
            own = {**expected, "store": {"Fn::ImportValue": "urgency-demo-Store"}} if key == "Machine" else expected
            if tags != (None if kind in UNTAGGED else own):
                yield f"{name}: {key} must carry exactly the reviewed tags"
            labels = [properties.get("Name"), properties.get("RepositoryName"), get(properties, "Budget", "BudgetName"),
                      get(properties, "VpcOriginEndpointConfig", "Name"), get(properties, "DistributionConfig", "Comment"),
                      get(properties, "VisibilityConfig", "MetricName")]
            for label in filter(None, labels):
                if not re.fullmatch(r"/?urgency-[-/a-z]+", label):
                    yield f"{name}: {key} needs a neutral name"


def exposure_problems(bundle):
    demo = bundle["demo"]
    resources, conditions = demo["Resources"], demo["Conditions"]
    if (get(demo, "Parameters", "PublicAccess", "Default") != "disabled" or get(demo, "Parameters", "Power", "Default") != "off"
            or conditions != {"On": equals("Power", "on"), "Open": equals("PublicAccess", "enabled"),
                              "PrivateLeg": {"Fn::And": [equals("Power", "on"), equals("OriginLeg", "private")]}}):
        yield "demo: the machine and its public address must be off until they are requested"
    if "Default" in demo["Parameters"]["OriginLeg"] or demo["Parameters"]["OriginLeg"].get("AllowedValues") != ["http", "private"]:
        yield "demo: how the content network reaches the machine must be decided, not assumed"
    rules = {name: (rule.get("RuleCondition"), [item["Assert"] for item in rule["Assertions"]]) for name, rule in demo.get("Rules", {}).items()}
    if rules != {"OpenNeedsMachine": (equals("PublicAccess", "enabled"), [equals("Power", "on")])}:
        yield "demo: the rule of the public address differs from the reviewed one"
    group = resources["MachineGroup"]["Properties"]
    inbound, outbound = (group.get(name) or [{}] for name in ("SecurityGroupIngress", "SecurityGroupEgress"))
    if [described(rule) for rule in inbound] != [{"IpProtocol": "tcp", "FromPort": 8080, "ToPort": 8080, "SourcePrefixListId": ref("OriginPrefixList")}]:
        yield "demo: only the content network may reach the machine, and only on port 8080"
    # The only way out is the free gateway of the store: no address of the Internet, no other service of the provider.
    if [described(rule) for rule in outbound] != [{"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "DestinationPrefixListId": ref("StorePrefixList")}]:
        yield "demo: the machine may only start HTTPS connections to the store, through its gateway"
    if not all(isinstance(rule.get("Description"), str) and len(rule["Description"]) > 10 for rule in (*inbound, *outbound)):
        yield "demo: each rule of the machine must say why it exists"
    prefixes = demo["Parameters"].get("StorePrefixList") or {}
    if prefixes.get("AllowedPattern") != "^pl-[0-9a-f]+$" or "Default" in prefixes:
        yield "demo: the list of the store must be read in the account, not assumed"
    if get(resources, "StoreGateway", "Properties") != {
            "ServiceName": {"Fn::Sub": "com.amazonaws.${AWS::Region}.s3"}, "VpcEndpointType": "Gateway", "VpcId": ref("Network"),
            "RouteTableIds": [ref("RouteTable")], "PolicyDocument": document(gateway_statements())}:
        yield "demo: the gateway must lead only to the files, the release, the orders and the answers of the demo, and to the packages"
    if get(resources, "NetworkLog", "Properties") != {
            "ResourceId": ref("Network"), "ResourceType": "VPC", "TrafficType": "ALL", "LogDestinationType": "s3",
            "LogDestination": {"Fn::Sub": ["${LogsArn}/network/", {"LogsArn": {"Fn::ImportValue": "urgency-demo-LogsArn"}}]},
            "MaxAggregationInterval": 600, "Tags": get(resources, "NetworkLog", "Properties", "Tags")}:
        yield "demo: every connection of the network must be recorded in the bucket of the logs"
    if get(resources, "Subnet", "Properties", "MapPublicIpOnLaunch") is not False:
        yield "demo: the subnet gives public addresses by itself"
    config = resources["Distribution"]["Properties"]["DistributionConfig"]
    if config.get("Enabled") != when("Open", True, False):
        yield "demo: the public address must be closed until it is requested"
    if config.get("IPV6Enabled") is not False or config.get("ViewerCertificate") != {"CloudFrontDefaultCertificate": True} or "Aliases" in config:
        yield "demo: the public address must be the one of the provider, with its certificate"
    if config.get("WebACLId") != attribute("Firewall", "Arn") or get(resources, "Firewall", "Properties", "Scope") != "CLOUDFRONT":
        yield "demo: the free plan requires the access list of the address"
    # The provider refuses the free plan to an address that records its visits.
    if "Logging" in config:
        yield "demo: the free plan does not admit a log of the visits"
    everything = get(config, "DefaultCacheBehavior") or {}
    files = get(config, "CacheBehaviors") or []
    if {item.get("ViewerProtocolPolicy") for item in (everything, *files)} != {"redirect-to-https"}:
        yield "demo: the visitors must use HTTPS"
    # Identifiers of the managed policies: nothing cached, cached by path, and every header of the visitor towards the machine.
    cached = [(item.get("PathPattern"), item.get("CachePolicyId")) for item in (everything, *files)]
    if cached != [(None, "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"), ("/assets/*", "658327ea-f89d-4fab-a63d-7e88639e58f6")]:
        yield "demo: only the static files can be cached"
    if {item.get("OriginRequestPolicyId") for item in (everything, *files)} != {"216adef6-5c7f-47e4-b989-5492eafa07d3"}:
        yield "demo: web needs the published name and the session of each visitor"
    kept = {item.get("ErrorCode") for item in config.get("CustomErrorResponses") or [] if item.get("ErrorCachingMinTTL") == 0}
    if kept != {400, 403, 404, 405, 414, 416, 500, 501, 502, 503, 504}:
        yield "demo: the error of one visitor would be shown to the others"
    leg = {"HTTPPort": 8080, "HTTPSPort": 443, "OriginProtocolPolicy": "http-only"}
    nothing = ref("AWS::NoValue")
    if config.get("Origins") != [{
            "Id": "machine",
            "DomainName": when("On", when("PrivateLeg", attribute("Machine", "PrivateDnsName"), attribute("Machine", "PublicDnsName")), "www.example.com"),
            "VpcOriginConfig": when("PrivateLeg", {"VpcOriginId": attribute("PrivateOrigin", "Id")}, nothing),
            "CustomOriginConfig": when("PrivateLeg", nothing, leg)}]:
        yield "demo: the content network must reach only the machine, in the decided way"
    private = get(resources, "PrivateOrigin", "Properties", "VpcOriginEndpointConfig") or {}
    if private != {"Name": "urgency-demo", "Arn": machine_arn(), **leg} or get(resources, "PrivateOrigin", "Condition") != "PrivateLeg":
        yield "demo: the private origin must be the machine, and only when it was decided"


def equals(name, value):
    return {"Fn::Equals": [ref(name), value]}


def described(rule):
    return {key: value for key, value in rule.items() if key != "Description"}


def document(statements):
    return {"Version": "2012-10-17", "Statement": statements}


def imported(name, path):
    return {"Fn::Sub": [f"${{{name}}}/{path}", {name: {"Fn::ImportValue": f"urgency-demo-{name}"}}]}


def gateway_statements():
    """What the gateway lets through, for any credentials. The packages of the system live in a bucket of the provider."""
    def allow(action, resource):
        return {"Effect": "Allow", "Principal": "*", "Action": action, "Resource": resource}
    return [allow("s3:GetObject", [*(imported("StoreArn", path) for path in ("files/*", "release/*", "orders/*")),
                                   {"Fn::Sub": "arn:aws:s3:::al2023-repos-${AWS::Region}-de612dc2/*"}]),
            allow("s3:PutObject", [imported("StoreArn", "state/*")]), allow("s3:DeleteObject", [imported("StoreArn", "orders/*")])]


def secure(bucket):
    """Nothing reaches a bucket without encryption in transit."""
    return {"Effect": "Deny", "Principal": "*", "Action": "s3:*", "Resource": [attribute(bucket, "Arn"), {"Fn::Sub": f"${{{bucket}.Arn}}/*"}],
            "Condition": {"Bool": {"aws:SecureTransport": "false"}}}


def storage_problems(bundle):
    """The store of the files and the bucket of the logs, each compared whole."""
    resources = bundle["foundation"]["Resources"]
    private = {"BlockPublicAcls": True, "BlockPublicPolicy": True, "IgnorePublicAcls": True, "RestrictPublicBuckets": True}
    versions = {"Status": "Enabled"}
    tags = get(resources, "Store", "Properties", "Tags")
    key = {"Description": "urgency-demo: files of the demo", "EnableKeyRotation": True, "PendingWindowInDays": 7, "Tags": tags,
           "KeyPolicy": document([{"Effect": "Allow", "Principal": {"AWS": {"Fn::Sub": "arn:${AWS::Partition}:iam::${AWS::AccountId}:root"}},
                                   "Action": "kms:*", "Resource": "*"}])}
    if get(resources, "Key", "Properties") != key:
        yield "foundation: the key of the store must be its own, rotate and go a week after its removal"
    store = {"OwnershipControls": {"Rules": [{"ObjectOwnership": "BucketOwnerEnforced"}]},
             "BucketEncryption": {"ServerSideEncryptionConfiguration": [{"ServerSideEncryptionByDefault": {
                 "SSEAlgorithm": "aws:kms", "KMSMasterKeyID": attribute("Key", "Arn")}, "BucketKeyEnabled": True}]},
             "VersioningConfiguration": versions, "PublicAccessBlockConfiguration": private, "Tags": tags,
             "LifecycleConfiguration": {"Rules": [{"Id": "replaced", "Status": "Enabled", "NoncurrentVersionExpiration": {"NoncurrentDays": 1},
                                                   "AbortIncompleteMultipartUpload": {"DaysAfterInitiation": 1}}]},
             "LoggingConfiguration": {"DestinationBucketName": ref("Logs"), "LogFilePrefix": "store/"}}
    if get(resources, "Store", "Properties") != store:
        yield "foundation: the store must be private, encrypted with its key, versioned and logged"
    # The provider writes the logs of the visits with the access lists of a bucket, and the logs of a bucket only with its own encryption.
    logs = {"AccessControl": "LogDeliveryWrite", "OwnershipControls": {"Rules": [{"ObjectOwnership": "BucketOwnerPreferred"}]},
            "BucketEncryption": {"ServerSideEncryptionConfiguration": [{"ServerSideEncryptionByDefault": {"SSEAlgorithm": "AES256"}}]},
            "VersioningConfiguration": versions, "PublicAccessBlockConfiguration": private, "Tags": tags,
            "LifecycleConfiguration": {"Rules": [
                {"Id": "one-day", "Status": "Enabled", "ExpirationInDays": 1, "NoncurrentVersionExpiration": {"NoncurrentDays": 1},
                 "AbortIncompleteMultipartUpload": {"DaysAfterInitiation": 1}},
                {"Id": "markers", "Status": "Enabled", "ExpiredObjectDeleteMarker": True}]}}
    if get(resources, "Logs", "Properties") != logs:
        yield "foundation: the logs must be private, encrypted and expire at the shortest term with their versions and markers, so that none stays more than four days"
    delivery = {"Service": "delivery.logs.amazonaws.com"}
    source = {"aws:SourceAccount": ref("AWS::AccountId")}
    policies = {
        "LogsPolicy": {"Bucket": ref("Logs"), "PolicyDocument": document([
            {"Effect": "Allow", "Principal": delivery, "Action": "s3:PutObject", "Resource": {"Fn::Sub": "${Logs.Arn}/network/AWSLogs/${AWS::AccountId}/*"},
             "Condition": {"StringEquals": {**source, "s3:x-amz-acl": "bucket-owner-full-control"}}},
            {"Effect": "Allow", "Principal": delivery, "Action": ["s3:GetBucketAcl", "s3:ListBucket"], "Resource": attribute("Logs", "Arn"),
             "Condition": {"StringEquals": source}},
            secure("Logs")])},
        "StorePolicy": {"Bucket": ref("Store"), "PolicyDocument": document([secure("Store")])}}
    found = {key: properties for template in TEMPLATES for key, properties in typed(bundle[template], "S3::BucketPolicy").items()}
    for name in sorted(policies.keys() | found.keys()):
        if found.get(name) != policies.get(name):
            yield f"foundation: the policy {name} differs from the reviewed one"
    buckets = sorted(key for template in TEMPLATES for key in typed(bundle[template], "S3::Bucket"))
    keys = sorted(key for template in TEMPLATES for key in typed(bundle[template], "KMS::Key"))
    if buckets != ["Logs", "Store"] or keys != ["Key"] or any(typed(bundle["demo"], kind) for kind in ("S3::Bucket", "KMS::Key")):
        yield "foundation: only the store, the bucket of the logs and the key of the store"


def machine_arn():
    return {"Fn::Sub": "arn:${AWS::Partition}:ec2:${AWS::Region}:${AWS::AccountId}:instance/${Machine}"}


def machine_problems(bundle):
    demo, plan = bundle["demo"], bundle["plan"]
    resources = demo["Resources"]
    machine = resources["Machine"]["Properties"]
    for name in ("Machine", "Retirement", "RetirementRole"):
        if resources[name].get("Condition") != "On":
            yield f"demo: {name} must exist only while the machine is on"
    if machine.get("InstanceType") != plan["machine"]:
        yield "demo: the machine is not the priced one"
    if machine.get("CreditSpecification") != {"CPUCredits": "standard"}:
        yield "demo: without standard credits a busy processor has no spending limit"
    if machine.get("InstanceInitiatedShutdownBehavior") != "terminate":
        yield "demo: the machine must disappear when it shuts itself down"
    options = get(resources, "MachineDefaults", "Properties", "LaunchTemplateData", "MetadataOptions") or {}
    if {key: value for key, value in options.items() if key != "InstanceMetadataTags"} != {
            "HttpEndpoint": "enabled", "HttpTokens": "required", "HttpPutResponseHopLimit": 1} or machine.get("LaunchTemplate") != {
            "LaunchTemplateId": ref("MachineDefaults"), "Version": attribute("MachineDefaults", "LatestVersionNumber")}:
        yield "demo: the containers could read the credentials of the machine"
    if options.get("InstanceMetadataTags") != "enabled" or len(get(resources, "MachineDefaults", "Properties", "LaunchTemplateData")) != 1:
        yield "demo: the machine reads its date and its store from its own labels"
    if "StoreGateway" not in resources["Machine"].get("DependsOn", []):
        yield "demo: the machine would start before its only way to the store"
    if machine.get("NetworkInterfaces") != [{"DeviceIndex": "0", "SubnetId": ref("Subnet"), "GroupSet": [ref("MachineGroup")],
                                             "AssociatePublicIpAddress": True, "DeleteOnTermination": True}]:
        yield "demo: the machine must use only the reviewed network interface"
    size = next((rate["units"]["ENT-04"]["usual"] for rate in plan["rates"] if rate["item"] == "disk-gb"), None)
    if machine.get("BlockDeviceMappings") != [{"DeviceName": "/dev/xvda", "Ebs": {
            "VolumeType": "gp3", "VolumeSize": size, "Encrypted": True, "DeleteOnTermination": True}}]:
        yield "demo: the disk must be encrypted, priced and deleted with the machine"
    lines = get(machine, "UserData", "Fn::Base64", "Fn::Join", 1)
    if not isinstance(lines, list) or not all(isinstance(line, str) for line in lines) or len("\n".join(lines)) > 16384:
        yield "demo: the start of the machine must be a fixed text: a change of its data stops it"
    target = {"Arn": "arn:aws:scheduler:::aws-sdk:ec2:terminateInstances", "RoleArn": attribute("RetirementRole", "Arn"),
              "Input": {"Fn::Sub": '{"InstanceIds":["${Machine}"]}'}}
    if resources["Retirement"]["Properties"] != {
            "Name": "urgency-demo-retirement", "State": "ENABLED", "ScheduleExpression": {"Fn::Sub": "at(${RetireAt})"},
            "ScheduleExpressionTimezone": "UTC", "FlexibleTimeWindow": {"Mode": "OFF"}, "Target": target}:
        yield "demo: the machine must be deleted on the approved date without anyone"
    if any("Default" in bundle[name]["Parameters"]["RetireAt"] for name in TEMPLATES):
        yield "demo: the retirement needs an explicit date"
    text = "\n".join(lines) if isinstance(lines, list) and all(isinstance(line, str) for line in lines) else ""
    for needed in ("meta-data/tags/instance/$1", "release/wanted", 'sha256sum --check --status <<< "$digest  deploy.tar.gz"', "find started -mmin +60"):
        if needed not in text:
            yield "demo: the machine must read its date and its release from the store, check each file and retire without them"
            break


def permission_problems(bundle):
    """Compare each role whole, so that no other way of writing a permission can pass."""
    def allow(action, resource):
        return {"Effect": "Allow", "Action": action, "Resource": resource}

    def role(service, name, *statements, **guard):
        return {"AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Principal": {"Service": service}, "Action": "sts:AssumeRole", **guard}]},
                "Policies": [{"PolicyName": name, "PolicyDocument": {"Version": "2012-10-17", "Statement": list(statements)}}]}
    expected = {
        # Read the files, the release and the orders; write only the answers; take an order once. Nothing else of the provider.
        "MachineRole": role("ec2.amazonaws.com", "run-demo",
            allow("s3:GetObject", [imported("StoreArn", path) for path in ("files/*", "release/*", "orders/*")]),
            allow("s3:PutObject", imported("StoreArn", "state/*")), allow("s3:DeleteObject", imported("StoreArn", "orders/*")),
            allow(["kms:Decrypt", "kms:GenerateDataKey"], {"Fn::ImportValue": "urgency-demo-KeyArn"})),
        "RetirementRole": role("scheduler.amazonaws.com", "retire-machine", allow("ec2:TerminateInstances", machine_arn()),
            Condition={"StringEquals": {"aws:SourceAccount": ref("AWS::AccountId")}})}
    found = {key: {field: value for field, value in item.items() if field != "Tags"} for name in TEMPLATES
             for key, item in typed(bundle[name], "IAM::Role").items()}
    for name in sorted(expected.keys() | found.keys()):
        if found.get(name) != expected.get(name):
            yield f"demo: the permissions of {name} differ from the reviewed ones"
    if get(bundle["demo"], "Resources", "MachineProfile", "Properties", "Roles") != [ref("MachineRole")]:
        yield "demo: the machine must use only its own role"


def amount_clp(plan, phase, case, hours=None):
    """Cost with tax. The worst case adds the hours of a late retirement."""
    hours = (hours or plan["phases"][phase]["hours"]) + (plan["lateHours"] if case == "worst" else 0)
    factor = {"hour": hours, "month": hours / 730, "total": 1}
    usd = sum(rate["usd"] * rate["units"][phase][case] * factor[rate["basis"]] for rate in plan["rates"])
    return in_clp(plan, usd)


def in_clp(plan, usd):
    return usd * (1 + plan["taxPercent"]["value"] / 100) * plan["clpPerUsd"]["value"]


def without_plan_clp(plan, phase):
    """Worst case for an account that cannot join the free plan, with the traffic that the plan would have covered."""
    return amount_clp(plan, phase, "worst") + in_clp(plan, sum(
        rate["usd"] * rate["units"][phase] for rate in plan["withoutContentPlan"]["rates"]))


def cost_problems(bundle):
    plan, foundation = bundle["plan"], bundle["foundation"]
    if plan["phases"].keys() != {"ENT-00", "ENT-04"} or any(item["stacks"] != list(TEMPLATES) for item in plan["phases"].values()):
        yield "plan: the phases or their stacks differ from the reviewed ones"
    if plan["contentPlan"]["tier"] != "FREE":
        yield "plan: only the free plan of the content network bounds the cost of the visits"
    if plan["lateHours"] < 24:
        yield "plan: the worst case must include a day of late retirement"
    for name in sorted(RATES ^ {rate["item"] for rate in plan["rates"]}):
        yield f"plan: the estimate leaves out or adds {name}"
    for rate in plan["rates"]:
        if any(units["worst"] < units["usual"] for units in rate["units"].values()) or not rate.get("control"):
            yield f"plan: the worst case of {rate['item']} must be bounded by something"
    for phase, item in plan["phases"].items():
        if amount_clp(plan, phase, "worst") > item["limitClp"]:
            yield f"plan: the worst case of {phase} exceeds its limit"
        if not 0 < item["budgetUsd"] * plan["clpPerUsd"]["value"] <= item["limitClp"]:
            yield f"plan: the budget of {phase} exceeds its limit"
    if sum(item["limitClp"] for item in plan["phases"].values()) > plan["limitClp"]:
        yield "plan: the phases exceed the total limit"
    limit = foundation["Parameters"]["MonthlyLimitUsd"]
    if "Default" in limit or limit["MaxValue"] != max(item["budgetUsd"] for item in plan["phases"].values()):
        yield "foundation: the budget must be chosen for the approved phase and never exceed the largest one"
    budgets = list(typed(foundation, "Budgets::Budget").values())
    if [get(item, "Budget", "BudgetLimit") for item in budgets] != [{"Amount": ref("MonthlyLimitUsd"), "Unit": "USD"}]:
        yield "foundation: there must be one budget with the approved limit"
    scope = foundation["Parameters"].get("BudgetScope") or {}
    if scope.get("AllowedValues") != ["account", "project"] or "Default" in scope or foundation.get("Conditions") != {"Tagged": equals("BudgetScope", "project")}:
        yield "foundation: whether the budget counts the whole account or only the demo must be decided, not assumed"
    if [get(item, "Budget", "CostFilters") for item in budgets] != [when("Tagged", SCOPE, ref("AWS::NoValue"))]:
        yield "foundation: in a shared account the budget must count only the resources of the demo"
    alarms = {(get(entry, "Notification", "NotificationType"), get(entry, "Notification", "Threshold")) for item in budgets
              for entry in item.get("NotificationsWithSubscribers") or []
              if entry.get("Subscribers") == [{"SubscriptionType": "EMAIL", "Address": ref("AlertAddress")}]}
    for kind, level in (("ACTUAL", 50), ("ACTUAL", 80), ("ACTUAL", 100), ("FORECASTED", 100)):
        if (kind, level) not in alarms:
            yield f"foundation: missing the {kind.lower()} alarm at {level} %"


def image_problems(bundle):
    plan = bundle["plan"]
    images = plan["images"]
    if tuple(images) != IMAGES:
        yield "plan: unexpected image inventory"
    if any(typed(bundle[name], kind) for name in TEMPLATES for kind in ("ECR::Repository", "SSM::Parameter")):
        yield "foundation: the images travel as files of the store, never through a registry"
    for name, item in images.items():
        if name != "deploy" and not (item["base"] and all(re.fullmatch(rf"(?:[a-z-]+|registry\.access\.redhat\.com/ubi10/nginx-126):[0-9][^@]*@{DIGEST}", base) for base in item["base"])):
            yield f"plan: {name} needs a base image with version and digest"
        if item["digest"] is not None:
            yield f"plan: {name} declares a published digest. Keep it in the release record"
        if not item["context"]:
            continue
        recipe = bundle["recipes"][name]
        if re.findall(r"^FROM (\S+)", recipe, re.M) != item["base"]:
            yield f"plan: the base image of {name} differs from its Dockerfile"
        if re.findall(r"^EXPOSE (\d+)$", recipe, re.M) != ([str(item["port"])] if item["port"] else []):
            yield f"plan: the port of {name} differs from its Dockerfile"
    # The machine cannot reach the origin of PostgreSQL: it loads the pinned image under the name of infra/compose.cloud.yaml.
    postgres = images.get("postgres") or {}
    if (postgres.get("context"), postgres.get("port")) != (None, None) or postgres.get("base", [None])[0] not in bundle["pinned"]["compose.yaml"]:
        yield "plan: postgres must be the image pinned in compose.yaml"
    if "urgency-postgres:local" not in bundle["pinned"]["infra/compose.cloud.yaml"]:
        yield "plan: the machine must run the loaded copy of postgres"
    # An image that never runs: nothing in it needs root, and there is no process to check.
    deploy = bundle["recipes"].get("deploy", "")
    if re.findall(r"^(USER|HEALTHCHECK) (.+)$", deploy, re.M) != [("USER", "65534:65534"), ("HEALTHCHECK", "NONE")] or re.search(r"^(CMD|ENTRYPOINT|RUN) ", deploy, re.M):
        yield "plan: deploy must not run anything, nor as root"
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", plan["compose"]["version"]) or plan["compose"]["source"] != TOOLS + "tag/" + plan["compose"]["version"]:
        yield "plan: the version of Compose must be fixed, with its source"
    if not re.fullmatch(rf"ghcr\.io/aquasecurity/trivy:[0-9.]+@{DIGEST}", plan["scanner"]):
        yield "plan: the scanner of the images must be fixed by version and digest"


def problems(bundle):
    found = []
    for check in (structure_problems, label_problems, exposure_problems, storage_problems, machine_problems, permission_problems, cost_problems,
                  image_problems):
        try:
            found += check(bundle)
        except (AttributeError, IndexError, KeyError, RuntimeError, TypeError, ValueError) as error:
            found.append(f"{check.__name__.removesuffix('_problems')}: malformed definition, the check stopped with {type(error).__name__}")
    return found


def positive(value):
    """A real number above zero. A logical value or a text is not a number, although it may look like one."""
    return type(value) in (int, float) and math.isfinite(value) and value > 0


def moment(value):
    try:
        found = datetime.fromisoformat(value)
    except (TypeError, ValueError):
        return None
    return found if found.tzinfo else None


def approval_problems(plan, phase, approval):
    """The form of an approval and its figures, before it is compared with anything that would be applied."""
    if not isinstance(approval, dict) or approval.get("phase") != phase:
        yield f"{phase} is not authorized"
        return
    prices = approval.get("usd") if isinstance(approval.get("usd"), dict) else {}
    for name in ("limitClp", "budgetUsd"):
        if not positive(approval.get(name)):
            yield f"approval: {name} must be a positive number"
    for name in ("clpPerUsd", "taxPercent"):
        low, high = plan[name]["range"]
        if type(approval.get(name)) not in (int, float) or not low <= approval[name] <= high:
            yield f"approval: {name} must be a number between {low} and {high}"
    for rate in plan["rates"]:
        low, high = rate["usd"] / 2, rate["usd"] * 2
        if not positive(prices.get(rate["item"])) or not low <= prices[rate["item"]] <= high:
            yield f"approval: the confirmed price of {rate['item']} must be a number between {low:g} and {high:g}. Outside it, review the plan"
    for name in sorted(prices.keys() - {rate["item"] for rate in plan["rates"]}):
        yield f"approval: unknown price {name}"
    for name in ("startsAt", "retireAt"):
        if moment(approval.get(name)) is None:
            yield f"approval: {name} must be a date and time with its offset"
    try:
        date.fromisoformat(approval.get("approvedOn"))
    except (TypeError, ValueError):
        yield "approval: approvedOn must be a date"
    if approval.get("originLeg") == "private" and plan["contentPlan"]["tier"] == "FREE":
        yield "approval: the free plan of the content network does not admit a private origin. originLeg must be http"
    elif approval.get("originLeg") not in ("http", "private"):
        yield "approval: originLeg must record how the content network reaches the machine"


def approved_values(phase, approval):
    """The parameters that only repeat what was approved."""
    found = list(approval_problems(load()["plan"], phase, approval))
    if found:
        raise SystemExit("\n".join(found))
    retirement = utc(approval["retireAt"])
    return {"foundation": {"MonthlyLimitUsd": str(approval["budgetUsd"]), "RetireAt": retirement},
            "demo": {"RetireAt": retirement, "OriginLeg": approval["originLeg"]}}


def utc(text):
    return moment(text).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")


def phase_problems(plan, phase, approval, now=None, running=False):
    """Each phase needs its own approval, with the prices confirmed for it. One never opens the other.

    running: the change leaves the machine on. Turned on before its window, it runs from that moment until its
    retirement, so its hours and its cost count from then and never from the approved start."""
    found = list(approval_problems(plan, phase, approval))
    if found:
        return found
    item, now = plan["phases"][phase], now or datetime.now(timezone.utc)
    confirmed = {**plan, "rates": [{**rate, "usd": approval["usd"][rate["item"]]} for rate in plan["rates"]],
                 **{name: {"value": approval[name]} for name in ("clpPerUsd", "taxPercent")}}
    approved, start, end = date.fromisoformat(approval["approvedOn"]), moment(approval["startsAt"]), moment(approval["retireAt"])
    hours = (end - start).total_seconds() / 3600
    if not 0 < hours <= item["hours"]:
        return [f"{phase}: the retirement must follow the approved start within {item['hours']} hours"]
    begin = now if running and now < start else start
    if begin != start:
        hours = (end - begin).total_seconds() / 3600
        if hours > item["hours"]:
            return [f"{phase}: turned on now, the machine would run {math.ceil(hours)} hours until its retirement, more than the {item['hours']} of the phase"]
    if approval["limitClp"] > item["limitClp"]:
        found.append(f"{phase}: the approved limit exceeds the planned one")
    if amount_clp(confirmed, phase, "worst", hours) > approval["limitClp"]:
        found.append(f"{phase}: the approved limit does not cover the worst case")
    for rate in plan["rates"]:
        if rate.get("validUntil") and end.astimezone(timezone.utc).date() > date.fromisoformat(rate["validUntil"]):
            found.append(f"{phase}: the price of {rate['item']} is only known until {rate['validUntil']}")
    first, last = (value.astimezone(timezone.utc) for value in (begin, end))
    months = (last.year - first.year) * 12 + last.month - first.month + 1
    if approval["budgetUsd"] * months * approval["clpPerUsd"] > approval["limitClp"]:
        found.append(f"{phase}: the budget starts again each month and {months} of them exceed the approved limit")
    if not approved <= now.astimezone(start.tzinfo).date() or now > end or not approved <= start.date() <= approved + timedelta(days=APPROVAL_DAYS):
        found.append(f"{phase}: the approval is not valid now: it lasts until the retirement and must start within {APPROVAL_DAYS} days")
    return found


def values_of(listed):
    return {item["ParameterKey"]: item["ParameterValue"] for item in listed}


def parameter_problems(bundle, stack, listed):
    """What the template itself would refuse. The values are never shown."""
    if not isinstance(listed, list) or not all(
            isinstance(item, dict) and item.keys() == {"ParameterKey", "ParameterValue"} and all(isinstance(value, str) for value in item.values())
            for item in listed):
        yield f"{stack}: the parameters must be a list of ParameterKey and ParameterValue texts"
        return
    declared, values = bundle[stack]["Parameters"], values_of(listed)
    if len(values) != len(listed):
        yield f"{stack}: repeated parameter"
    for name in sorted(values.keys() - declared.keys()):
        yield f"{stack}: unknown parameter {name}"
    for name, rules in declared.items():
        if name not in values:
            if "Default" not in rules:
                yield f"{stack}: missing parameter {name}"
            continue
        accepted = re.fullmatch(rules.get("AllowedPattern", ".*"), values[name], re.S) and values[name] in rules.get("AllowedValues", [values[name]])
        if accepted and rules["Type"] == "Number":
            accepted = re.fullmatch("[0-9]+([.][0-9]+)?", values[name]) and rules["MinValue"] <= float(values[name]) <= rules["MaxValue"]
        if not accepted:
            yield f"{stack}: the value of {name} is not accepted by the template"


def change_problems(bundle, phase, stack, documents, now=None):
    """Everything that must be true before a change is applied: its parameters, its approval and its images."""
    plan = bundle["plan"]
    found = list(parameter_problems(bundle, stack, documents.get(stack)))
    values = values_of(documents[stack]) if not found else {}
    running = values.get("Power", "off") == "on"
    if stack == "demo" and not found:
        if values.get("PublicAccess") == "enabled" and not running:
            found.append("demo: the public address cannot be open without a machine")
        elif not running:
            return found  # Removing the machine never needs an approval, even after its date.
    approval = documents.get(phase)
    listed = phase_problems(plan, phase, approval, now, running)
    if listed or found:
        return found + listed
    approved = approved_values(phase, approval)[stack]
    found += [f"{stack}: {name} differs from the approved value" for name in approved if values[name] != approved[name]]
    if running:
        found += window_problems(phase, approval, documents.get("windows"))
    if stack == "demo":
        found += release_problems(documents.get("release"), plan)
    return found


def window(approval):
    return {"startsAt": approval["startsAt"], "retireAt": approval["retireAt"]}


def window_problems(phase, approval, windows):
    """Each phase runs in one window. Its limit holds only once, so the total limit needs that record."""
    if windows is None:
        return []
    if not isinstance(windows, dict) or not all(isinstance(item, dict) and item.keys() == {"startsAt", "retireAt"} for item in windows.values()):
        return ["windows: the record of the windows already used cannot be read"]
    if windows.get(phase, window(approval)) != window(approval):
        return [f"{phase}: the machine was already on in another window of this phase. Another window is a new decision of the owner"]
    return []


def release_problems(release, plan):
    """A release record names the files of the store, their scans, the Compose of the machine and the images to go back to.
    Each digest is the checksum of the compressed file that the machine checks before loading it."""
    def table(value):
        return value if isinstance(value, dict) else {}

    def matches(pattern, value):
        return isinstance(value, str) and re.fullmatch(pattern, value) is not None and value != "sha256:" + "0" * 64
    release = table(release)
    found, images = [], table(release.get("images"))
    digests = [get(images, name, "digest") for name in IMAGES]
    if not matches("[0-9a-f]{40}", release.get("commit")):
        found.append("release: the commit must be complete")
    if set(images) != set(IMAGES):
        found.append("release: the images must be exactly those of the inventory")
    if not all(matches(DIGEST, digest) for digest in digests) or len(set(digests)) != len(IMAGES):
        found.append("release: each image needs its own digest")
    for name in (name for name in IMAGES if name in images):
        image = table(images[name])
        if image.get("platform") != PLATFORM:
            found.append(f"release: {name} needs the platform {PLATFORM}, the one of the machine")
        if name in UNSCANNED:
            continue
        scan = table(image.get("scan"))
        if scan.get("status") != "COMPLETE":
            found.append(f"release: the scan of {name} is not complete")
        for level in ("critical", "high", "medium"):
            count = scan.get(level)
            if type(count) is not int or count < 0:
                found.append(f"release: the scan of {name} has no count of {level} findings")
            elif count and level == "critical":
                found.append(f"release: {name} has critical findings")
            elif count and scan.get(level + "Accepted") is not True:
                found.append(f"release: {name} has {level} findings without a recorded decision")
    compose = table(release.get("compose"))
    if compose.get("version") != plan["compose"]["version"] or not matches("[0-9a-f]{64}", compose.get("sha256")):
        found.append("release: the Compose of the machine needs the planned version and its checksum")
    previous = release.get("previous")
    if not previous:
        return found + ([] if release.get("first") is True else ["release: missing previous images to go back to"])
    stable = table(table(previous).get("images"))
    if (set(stable) != set(IMAGES) or not all(matches(DIGEST, digest) for digest in stable.values())
            or not matches("[0-9a-f]{40}", table(previous).get("commit")) or previous["commit"] == release.get("commit")):
        found.append("release: the previous images are incomplete")
    return found


IDENTITY = {
    "email address": r"(?i)[\w.+-]+@([\w-]+(?:\.[\w-]+)*\.[a-z]{2,})(?![\w-])",
    # Alone, in an address of the registry or after a name, but not as the last group of a UUID.
    "account number": r"(?<![\w.])(?<![0-9a-fA-F]{4}-)(?:\d{12}|\d{4}-\d{4}-\d{4})(?![\w-])",
    "access key": r"\b(?:AKIA|ASIA)[A-Z0-9]{16}\b",
    "legal name": r"\b[A-ZÁÉÍÓÚÑ][\w&]+,? (?:S\.?p\.?A|SPA|S\.A|Ltda|LTDA|Limitada|LIMITADA|EIRL|E\.I\.R\.L|Inc|INC|LLC|GmbH|GMBH|Corp|CORP)"
                  r"(?!\w)",
    "host path": r"(?:/home/|/Users/|[A-Z]:\\Users)\w+",
    "external domain": r"(?i)https?://(?:[^\s/@\"'<>]*@)?([\w-]+(?:\.[\w-]+)+)",
}
# Compared with the whole host, so that a longer name with an allowed beginning is reported.
NEUTRAL = {"email address": {"users.noreply.github.com"},
           # urgency.example, elsewhere.example, other.invalid and evil.example use endings that are reserved for examples.
           # The session and event tests and the public collection need them.
           # 169.254.169.254 is the link-local address where each machine reads its own labels.
           # schema.getpostman.com is the public name of the collection format, and registry.npmjs.org the public registry
           # that the lockfile must name.
           # d33t3a180j6sf9.cloudfront.net is the public address of the demo, with a name that the provider chose.
           "external domain": {"aws.amazon.com", "docs.aws.amazon.com", "127.0.0.1", "169.254.169.254", "urgency.internal", "urgency.example",
                               "elsewhere.example", "other.invalid", "evil.example", "schema.getpostman.com", "registry.npmjs.org",
                               "d33t3a180j6sf9.cloudfront.net"}}
# Compared with its path, because the host alone also serves personal pages.
TOOLS = "https://github.com/docker/compose/releases/"
# Generated by build tools, with many legitimate addresses. The other patterns still apply to them.
THIRD_PARTY = ("gradlew", "gradlew.bat", "web/package-lock.json")
# Earlier versions are never rewritten. This one holds an invented name, the sample of a negative case.
REVIEWED_HISTORY = {"be41d7e14815 qa/tests/infrastructure.py:137: legal name"}


# Reviewed matches are bound to the exact scanned content and rule, including in historical blobs.
# The Inter license credits its authors and the OFL. The WebP contains only a VP8 pixel stream
# whose compressed bytes happen to look like a seven-character email address.
REVIEWED_ASSETS = {
    ("web/public/assets/inter-license.txt", "external domain"): "3b0a5fca3d17942cde889069889dedbbbd075e9b599968c82a95f4d944e9b345",
    ("web/src/assets/triage-desk.webp", "email address"): "34e349ef7db9b6aebb82dbcc9da7c97b1034447af0bb6ad2c286d8afce136527",
}


# Only exact public homepages are used in the footer. Reject alternate hosts, paths and query strings.
TECHNOLOGY_LINKS = (
    "react.dev/", "www.typescriptlang.org/", "kotlinlang.org/", "spring.io/projects/spring-boot/",
    "www.postgresql.org/", "kafka.apache.org/", "www.docker.com/", "aws.amazon.com/",
)


def identity_problems(texts, terms=()):
    """Report where identity appears, never the text itself."""
    patterns = {**IDENTITY, **{f"private term {number}": "(?i)" + re.escape(term) for number, term in enumerate(terms, 1)}}
    found = []
    for name, text in texts.items():
        path = re.sub(r"^[0-9a-f]{12} ", "", name)
        text = text.replace(TOOLS, "")
        for kind, pattern in patterns.items():
            if kind == "external domain" and name.split(" ")[-1] in THIRD_PARTY:
                continue
            checked = REVIEWED_ASSETS.get((path, kind))
            if checked and hashlib.sha256(texts[name].encode()).hexdigest() == checked:
                continue
            # An SVG namespace identifies the format. All linked resources still need review.
            source = text
            if kind == "external domain" and path.endswith(".svg"):
                source = text.replace('xmlns="http://' + 'www.w3.org/2000/svg"', '')
            if kind == "external domain" and path == "web/src/components/CoverFooter.tsx":
                for destination in TECHNOLOGY_LINKS:
                    source = source.replace("'https://" + destination + "'", "")
            for match in re.finditer(pattern, source):
                host = match[1].lower() if kind in NEUTRAL else ""
                if kind in NEUTRAL and (host in NEUTRAL[kind] or kind == "external domain" and host.endswith(".urgency.internal")):
                    continue
                found.append(f"{name}:{text.count(chr(10), 0, match.start()) + 1}: {kind}")
    return found


def published_texts(root=ROOT):
    """Everything that a push of any reference would show: files, earlier versions, paths, names, messages and authors."""
    def git(*arguments, data=None):
        return subprocess.run(["git", "-C", str(root), *arguments], input=data, capture_output=True, check=True).stdout
    tracked = {}
    for entry in filter(None, git("ls-files", "-s", "-z").split(b"\0")):
        fields, name = entry.split(b"\t", 1)
        tracked[name.decode("utf-8", "replace")] = fields.split()[1]
    texts = {name: (root / name).read_text("utf-8", "replace") for name in tracked if (root / name).is_file()}
    objects = dict(line.split(b" ", 1) for line in git("rev-list", "--objects", "--all", "HEAD").splitlines() if b" " in line)
    texts["paths"] = "\n".join(sorted({*tracked, *(name.decode("utf-8", "replace") for name in objects.values())}))
    earlier = [key for key in objects if key not in tracked.values()]
    answer, position = git("cat-file", "--batch", data=b"\n".join(earlier) + b"\n") if earlier else b"", 0
    for key in earlier:
        line = answer.index(b"\n", position)
        kind, size = answer[position:line].split()[1:]
        position = line + 1 + int(size) + 1
        if kind in (b"blob", b"tag"):
            name = f"{key[:12].decode()} {objects[key].decode('utf-8', 'replace')}"
            texts[name] = answer[line + 1:position - 1].decode("utf-8", "replace")
    texts["references"] = git("for-each-ref", "--format=%(refname)").decode("utf-8", "replace")
    for entry in git("log", "-z", "--format=%H%n%an <%ae>%n%cn <%ce>%n%B", "--all", "HEAD").decode("utf-8", "replace").split("\0"):
        texts["commit " + entry[:12]] = entry[41:]
    return texts


def read(path, name):
    try:
        return json.loads(path.read_text("utf-8"), object_pairs_hook=strict)
    except (OSError, RecursionError, ValueError) as error:
        raise SystemExit(f"{name}: the document cannot be read, {type(error).__name__}") from None


def main():
    parser = argparse.ArgumentParser(description="Offline review of the cloud definition")
    parser.add_argument("--phase", choices=("ENT-00", "ENT-04"))
    parser.add_argument("--stack", choices=TEMPLATES)
    parser.add_argument("--folder", type=Path, help="private folder with the approval, the parameters and the release record")
    parser.add_argument("--identity", action="store_true")
    parser.add_argument("--terms", type=Path, help="private list, one term per line, kept outside the repository")
    options = parser.parse_args()
    if len({bool(options.phase), bool(options.stack), bool(options.folder)}) != 1:
        parser.error("--phase, --stack and --folder go together")
    if options.terms and not options.identity:
        parser.error("--terms needs --identity")
    bundle = load()
    plan, found = bundle["plan"], problems(bundle)
    if not found:
        for phase, item in plan["phases"].items():
            print(f"{phase}: {item['hours']} hours, estimate {round(amount_clp(plan, phase, 'usual'))} CLP, "
                  f"worst case {round(amount_clp(plan, phase, 'worst'))} CLP, limit {item['limitClp']} CLP")
        print(f"Without the free plan the address stays closed: the same traffic would reach "
              f"{round(sum(without_plan_clp(plan, phase) for phase in plan['phases']))} of {plan['limitClp']} CLP")
    if options.phase:
        documents = {path.stem: read(path, path.stem) for path in sorted(options.folder.glob("*.json"))}
        found += change_problems(bundle, options.phase, options.stack, documents)
    if options.identity:
        try:
            terms = options.terms.read_text("utf-8").splitlines() if options.terms else []
            listed = identity_problems(published_texts(), [term.strip() for term in terms if term.strip()])
            found += [line for line in listed if line not in REVIEWED_HISTORY]
        except (OSError, ValueError, subprocess.CalledProcessError) as error:
            raise SystemExit(f"identity: the search could not be completed, {type(error).__name__}") from None
    raise SystemExit("\n".join(found) if found else 0)


if __name__ == "__main__":
    main()
