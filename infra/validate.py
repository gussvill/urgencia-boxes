"""Offline review of the cloud definition. It never calls a provider and needs no credentials.

python3 infra/validate.py                          check the templates and the plan
python3 infra/validate.py --phase ENT-00 --approval FILE --parameters FOLDER
                                                   also require the approval of that phase and what it approved
python3 infra/validate.py --release FILE           also require scans and a recorded way back
python3 infra/validate.py --identity [--terms FILE]  search tracked files and history for private identity
"""

import argparse
from datetime import date, datetime, timedelta, timezone
import json
import math
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
TEMPLATES = ("foundation", "network", "services", "probe", "restore")
IMAGES = ("web", "app", "assignments", "beds", "provision")
ROUTES = {"GET /", "GET /assets/{proxy+}", "GET /api/v1/{proxy+}", "POST /api/v1/{proxy+}"}
PUBLIC_PORT = {"Fn::If": ["InternalHttps", 443, 80]}
FLOWS = [("Link", "Balancer", PUBLIC_PORT), ("Balancer", "Web", 8080), ("Web", "App", 8080), ("App", "Assignments", 8082),
         ("Assignments", "App", 8080), ("Assignments", "Beds", 8081), ("App", "Database", 5432),
         ("Assignments", "Database", 5432), ("Beds", "Database", 5432), ("Provision", "Database", 5432),
         ("Task", "Endpoint", 443)]
LOOPBACK_ONLY = [{"IpProtocol": "-1", "CidrIp": "127.0.0.1/32"}]
# Each type with its exact properties ("?" marks the optional ones) and the attributes that can be read from it.
# A type that is absent cannot be used: gateways, public addresses, functions and so on.
TYPES = {
    "ApiGatewayV2::Api": ("Name ProtocolType DisableExecuteApiEndpoint Tags",),
    "ApiGatewayV2::Integration": ("ApiId IntegrationType IntegrationMethod PayloadFormatVersion ConnectionType ConnectionId "
                                  "IntegrationUri RequestParameters TimeoutInMillis TlsConfig",),
    "ApiGatewayV2::Route": ("ApiId RouteKey AuthorizationType Target",),
    "ApiGatewayV2::Stage": ("ApiId StageName AutoDeploy DefaultRouteSettings RouteSettings AccessLogSettings Tags",),
    "ApiGatewayV2::VpcLink": ("Name SubnetIds SecurityGroupIds Tags",),
    "Budgets::Budget": ("Budget NotificationsWithSubscribers ResourceTags",),
    "EC2::RouteTable": ("VpcId Tags",),
    "EC2::SecurityGroup": ("GroupDescription VpcId SecurityGroupEgress Tags", "GroupId"),
    "EC2::SecurityGroupEgress": ("GroupId DestinationSecurityGroupId? DestinationPrefixListId? IpProtocol FromPort ToPort",),
    "EC2::SecurityGroupIngress": ("GroupId SourceSecurityGroupId IpProtocol FromPort ToPort",),
    "EC2::Subnet": ("VpcId CidrBlock AvailabilityZone MapPublicIpOnLaunch Tags",),
    "EC2::SubnetRouteTableAssociation": ("SubnetId RouteTableId",),
    "EC2::VPC": ("CidrBlock EnableDnsSupport EnableDnsHostnames Tags",),
    "EC2::VPCEndpoint": ("VpcId VpcEndpointType ServiceName RouteTableIds? PolicyDocument? PrivateDnsEnabled? SubnetIds? "
                         "SecurityGroupIds?",),
    "ECR::Repository": ("RepositoryName ImageTagMutability ImageScanningConfiguration EncryptionConfiguration EmptyOnDelete Tags",
                        "Arn", "RepositoryUri"),
    "ECS::Cluster": ("ClusterName ClusterSettings? Tags",),
    "ECS::Service": ("Cluster ServiceName TaskDefinition LaunchType DesiredCount EnableExecuteCommand PropagateTags "
                     "DeploymentConfiguration NetworkConfiguration Tags LoadBalancers? HealthCheckGracePeriodSeconds? "
                     "ServiceRegistries?",),
    "ECS::TaskDefinition": ("Family RequiresCompatibilities NetworkMode Cpu Memory RuntimePlatform ExecutionRoleArn Volumes "
                            "ContainerDefinitions Tags",),
    "ElasticLoadBalancingV2::Listener": ("LoadBalancerArn Port Protocol SslPolicy Certificates DefaultActions",),
    "ElasticLoadBalancingV2::LoadBalancer": ("Name Type Scheme Subnets SecurityGroups LoadBalancerAttributes Tags", "DNSName"),
    "ElasticLoadBalancingV2::TargetGroup": ("Name VpcId TargetType Protocol Port HealthCheckPath Matcher TargetGroupAttributes Tags",),
    "IAM::Role": ("AssumeRolePolicyDocument Policies Tags", "Arn"),
    "Logs::LogGroup": ("LogGroupName RetentionInDays Tags", "Arn"),
    "RDS::DBInstance": ("DBSnapshotIdentifier? Engine EngineVersion? DBInstanceClass AllocatedStorage? StorageType StorageEncrypted? "
                        "PubliclyAccessible MultiAZ AvailabilityZone DBName? MasterUsername? ManageMasterUserPassword? CACertificateIdentifier "
                        "BackupRetentionPeriod CopyTagsToSnapshot AutoMinorVersionUpgrade DBSubnetGroupName DBParameterGroupName "
                        "VPCSecurityGroups Tags", "Endpoint.Address", "MasterUserSecret.SecretArn"),
    "RDS::DBParameterGroup": ("Description Family Parameters Tags",),
    "RDS::DBSubnetGroup": ("DBSubnetGroupDescription SubnetIds Tags",),
    "SecretsManager::Secret": ("Description GenerateSecretString Tags",),
    "ServiceDiscovery::PrivateDnsNamespace": ("Name Vpc Tags", "Id"),
    "ServiceDiscovery::Service": ("Name NamespaceId DnsConfig HealthCheckCustomConfig Tags", "Arn"),
}
TRUST = {"Version": "2012-10-17", "Statement": [{
    "Effect": "Allow", "Principal": {"Service": "ecs-tasks.amazonaws.com"}, "Action": "sts:AssumeRole",
    "Condition": {"StringEquals": {"aws:SourceAccount": {"Ref": "AWS::AccountId"}}}}]}
UNTAGGED = {"ApiGatewayV2::Integration", "ApiGatewayV2::Route", "EC2::SecurityGroupEgress", "EC2::SecurityGroupIngress",
            "EC2::SubnetRouteTableAssociation", "EC2::VPCEndpoint", "ElasticLoadBalancingV2::Listener"}
NAMES = {"Name", "BudgetName", "ClusterName", "Family", "LogGroupName", "RepositoryName", "ServiceName"}
SECTIONS = {"AWSTemplateFormatVersion", "Description", "Parameters", "Rules", "Conditions", "Resources", "Outputs"}
FIELDS = {"Type", "Properties", "Condition", "DependsOn", "DeletionPolicy", "UpdateReplacePolicy"}
FUNCTIONS = {"Fn::Equals", "Fn::GetAtt", "Fn::If", "Fn::ImportValue", "Fn::Join", "Fn::Not", "Fn::Sub"}
# Only the databases leave something behind when their stack is deleted.
KEPT = {("services", "Database"), ("restore", "RestoredDatabase")}
ENDPOINTS = [("Gateway", "s3"), *(("Interface", service) for service in ("ecr.api", "ecr.dkr", "logs", "secretsmanager"))]
PLATFORM = {"CpuArchitecture": "X86_64", "OperatingSystemFamily": "LINUX"}
# Repository of each task.
OWNERS = {"Web": "Web", "App": "App", "Assignments": "Assignments", "Beds": "Beds", "Provision": "Postgres", "Probe": "Web",
          "Check": "Postgres"}
AUTHORITY = 'printf %s "$DATABASE_CA" | base64 -d > /tmp/database-ca.pem'
DATABASE_HOST = {"Fn::If": ["RestoredDatabase", {"Ref": "RestoredDatabaseHost"}, {"Fn::GetAtt": ["Database", "Endpoint.Address"]}]}
PUBLIC_NAME = {"Fn::ImportValue": "urgency-demo-PublicHost"}
# Every variable that a task may receive in clear, with the values reviewed for it: a pattern or the exact expressions.
CLEAR = {
    "APP_HOST": "app[.]urgency[.]internal",
    "ASSIGNMENTS_BASE_URL": "http://assignments[.]urgency[.]internal:8082",
    "BEDS_BASE_URL": "http://beds[.]urgency[.]internal:8081",
    "BEDS_SCOPE": "shared",
    "CHECK_MARK": [{"Ref": "Sentinel"}],
    "CHECK_MODE": [{"Fn::If": ["SnapshotGiven", "check", "mark"]}],
    "DATABASE_CA": [{"Ref": "DatabaseCaCertificate"}],
    "MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE": "readinessState,db",
    "MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED": "true",
    "PGDATABASE": "urgency",
    "PGHOST": [DATABASE_HOST, {"Fn::If": ["SnapshotGiven", {"Fn::GetAtt": ["RestoredDatabase", "Endpoint.Address"]},
                                          {"Fn::ImportValue": "urgency-demo-DatabaseHost"}]}],
    "PGSSLMODE": "verify-full",
    "PGSSLROOTCERT": "/tmp/database-ca[.]pem",
    "PGUSER": "urgency_admin",
    "PUBLIC_HOST": [{"Fn::If": ["ObservedHost", {"Ref": "PublicHost"}, PUBLIC_NAME]}],
    "SERVER_PORT": "808[0-2]",
    "SPRING_DATASOURCE_URL": [{"Fn::Sub": [f"jdbc:postgresql://${{DatabaseHost}}:5432/urgency?currentSchema={schema}&sslmode=verify-full"
                                           "&sslrootcert=/tmp/database-ca.pem", {"DatabaseHost": DATABASE_HOST}]}
                              for schema in ("urgency", "assignments", "beds")],
    "SPRING_DATASOURCE_USERNAME": "(urgency|assignments|beds)_app",
    "SPRING_FLYWAY_CREATE_SCHEMAS": "false",
    "SPRING_FLYWAY_DEFAULT_SCHEMA": "urgency|assignments|beds",
    "SPRING_FLYWAY_SCHEMAS": "urgency|assignments|beds",
    "URGENCY_ALLOWED_ORIGINS": [{"Fn::Sub": ["https://${PublicHost}", {"PublicHost": PUBLIC_NAME}]}],
    "URGENCY_BASE_URL": "http://app[.]urgency[.]internal:8080",
    "URGENCY_KAFKA_ENABLED": "false",
}
SPRING_TLS, CLIENT_TLS = {"DATABASE_CA", "SPRING_DATASOURCE_URL"}, {"DATABASE_CA", "PGSSLMODE", "PGSSLROOTCERT"}
VERIFIED = {"App": SPRING_TLS, "Assignments": SPRING_TLS, "Beds": SPRING_TLS, "Provision": CLIENT_TLS, "Check": CLIENT_TLS}
RATES = {"fargate-vcpu", "fargate-gb", "load-balancer", "load-balancer-capacity", "interface-endpoint", "interface-endpoint-gb",
         "database-instance", "database-storage-gb", "secret", "snapshot-gb-month", "restored-database-hour", "one-off-task-hour",
         "private-dns-zone", "certificate-dns-zone", "vpc-link", "api-million-requests", "log-gb", "image-gb", "outbound-gb"}
APPROVAL_DAYS = 7  # Confirmed prices and rates get old.
LOGGED = {"requestId", "routeKey", "status", "responseLatency", "integrationErrorMessage"}
DIGEST = "sha256:[0-9a-f]{64}"
HOST = "^([A-Za-z0-9][A-Za-z0-9.-]*(:[0-9]{1,5})?)?$"


def strict(pairs):
    document = dict(pairs)
    if len(document) != len(pairs):
        raise ValueError("Repeated key in a JSON document")
    return document


def load(root=ROOT):
    folder = root / "infra"
    bundle = {name: json.loads((folder / f"{name}.json").read_text(), object_pairs_hook=strict) for name in (*TEMPLATES, "plan")}
    bundle["sizes"] = {name: (folder / f"{name}.json").stat().st_size for name in TEMPLATES}
    bundle["recipes"] = {name: (root / item["context"] / "Dockerfile").read_text()
                         for name, item in bundle["plan"]["images"].items() if item["context"]}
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


def items(value):
    return value if isinstance(value, list) else [] if value is None else [value]


def typed(template, kind):
    return {name: item.get("Properties") or {} for name, item in template["Resources"].items() if item.get("Type") == "AWS::" + kind}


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
    exports, parents = {}, {}
    for name in TEMPLATES:
        for output in bundle[name].get("Outputs", {}).values():
            if "Export" in output:
                if output["Export"]["Name"] in exports:
                    yield f"{name}: repeated export {output['Export']['Name']}"
                exports[output["Export"]["Name"]] = name
    for name in TEMPLATES:
        template = bundle[name]
        parameters, resources = template["Parameters"], template["Resources"]
        for key, item in resources.items():
            kind = item.get("Type", "").removeprefix("AWS::")
            if kind not in TYPES:
                yield f"{name}: resource type {kind} of {key} is not allowed"
                continue
            listed = TYPES[kind][0].split()
            present = (item.get("Properties") or {}).keys()
            if not {field for field in listed if field[-1] != "?"} <= present <= {field.rstrip("?") for field in listed}:
                yield f"{name}: missing or unexpected properties in {key}"
        used = set()
        for target, attribute in references(template):
            used.add(target)
            if attribute:
                kind = get(resources, target, "Type") or ""
                if attribute not in TYPES.get(kind.removeprefix("AWS::"), ())[1:]:
                    yield f"{name}: unknown attribute {target}.{attribute}"
            elif target not in parameters and target not in resources and not target.startswith("AWS::"):
                yield f"{name}: unknown reference {target}"
        # Rules and conditions refer to parameters in the same way as resources.
        for parameter in parameters.keys() - used - {"MonthlyLimitUsd"}:
            yield f"{name}: unused parameter {parameter}"
        conditions = template.get("Conditions", {})
        for key, item in (*resources.items(), *template.get("Outputs", {}).items()):
            if item.get("Condition", next(iter(conditions), None)) not in (*conditions, None):
                yield f"{name}: unknown condition of {key}"
        for item in walk(template):
            if isinstance(item, dict):
                if "Fn::If" in item and item["Fn::If"][0] not in conditions:
                    yield f"{name}: unknown condition {item['Fn::If'][0]}"
                if "Fn::ImportValue" in item:
                    owner = exports.get(item["Fn::ImportValue"])
                    if owner is None or owner == name:
                        yield f"{name}: missing export {item['Fn::ImportValue']}"
                    else:
                        parents.setdefault(name, set()).add(owner)
        pending = {key: {target for target, _ in references(item) if target in resources} for key, item in resources.items()}
        while ready := [key for key, needed in pending.items() if not needed & pending.keys()]:
            for key in ready:
                del pending[key]
        if pending:
            yield f"{name}: circular references between {', '.join(sorted(pending))}"
    for phase, item in bundle["plan"]["phases"].items():
        for position, name in enumerate(item["stacks"]):
            if not parents.get(name, set()) <= set(item["stacks"][:position]):
                yield f"plan: {phase} creates {name} before the stacks it needs"


def closure_problems(bundle):
    """Reject what could change or add resources out of sight of the other checks."""
    for name in TEMPLATES:
        template = bundle[name]
        for section in sorted(template.keys() - SECTIONS):
            yield f"{name}: the section {section} is not allowed"
        for node in walk(template):
            for function in sorted(key for key in node if key.startswith("Fn::") and key not in FUNCTIONS) if isinstance(node, dict) else ():
                yield f"{name}: the function {function} is not allowed"
            if isinstance(node, str) and "{{resolve:" in node:
                yield f"{name}: a dynamic reference hides its value from this review"
        for key, item in template["Resources"].items():
            for field in sorted(item.keys() - FIELDS):
                yield f"{name}: the section {field} of {key} is not allowed"
            if item.keys() & {"DeletionPolicy", "UpdateReplacePolicy"} and (name, key) not in KEPT:
                yield f"{name}: {key} would be left behind when the stack is deleted"
            for other in items(item.get("DependsOn")):
                if other not in template["Resources"]:
                    yield f"{name}: unknown reference {other}"
        if bundle["sizes"][name] > 51200:
            yield f"{name}: the template is too large to be sent without an intermediate bucket"
    services = sorted((item.get("VpcEndpointType"), json.dumps(item.get("ServiceName"))) for name in TEMPLATES
                      for item in typed(bundle[name], "EC2::VPCEndpoint").values())
    if services != sorted((kind, json.dumps({"Fn::Sub": "com.amazonaws.${AWS::Region}." + service})) for kind, service in ENDPOINTS):
        yield "network: the private endpoints differ from the reviewed list"


def exposure_problems(bundle):
    network = bundle["network"]
    apis = [(name, key, item) for name in TEMPLATES for key, item in typed(bundle[name], "ApiGatewayV2::Api").items()]
    if [(name, key) for name, key, _ in apis] != [("network", "Api")]:
        yield "network: there must be a single public API"
    for _, _, api in apis:
        if api.get("ProtocolType") != "HTTP" or "CorsConfiguration" in api:
            yield "network: cross-origin access or another protocol on the public API"
        if (api.get("DisableExecuteApiEndpoint") != {"Fn::If": ["PublicAccessEnabled", False, True]}
                or get(network, "Parameters", "PublicAccess", "Default") != "disabled"
                or get(network, "Conditions", "PublicAccessEnabled") != {"Fn::Equals": [{"Ref": "PublicAccess"}, "enabled"]}):
            yield "network: public access must be disabled until it is requested"
    routes = typed(network, "ApiGatewayV2::Route").values()
    if {item.get("RouteKey") for item in routes} != ROUTES or len(routes) != len(ROUTES):
        yield "network: unexpected public routes"
    for item in typed(network, "ApiGatewayV2::Integration").values():
        if item.get("ConnectionType") != "VPC_LINK" or item.get("IntegrationUri") != {"Ref": "Listener"}:
            yield "network: the public API must reach only the private listener"
        if item.get("TlsConfig") != {"Fn::If": ["InternalHttps", {"ServerNameToVerify": {"Ref": "InternalServerName"}},
                                                {"Ref": "AWS::NoValue"}]}:
            yield "network: the name in the private certificate is not verified"
    planned = {key: {"ThrottlingRateLimit": item["requestsPerSecond"], "ThrottlingBurstLimit": item["burst"], "DetailedMetricsEnabled": False}
               for key, item in bundle["plan"]["traffic"]["routes"].items()}
    for key, item in typed(network, "ApiGatewayV2::Stage").items():
        # The provider rejects the settings of a route that does not exist yet.
        order = items(get(network, "Resources", key, "DependsOn"))
        if (planned.keys() != ROUTES or item.get("RouteSettings") != planned or set(order) != typed(network, "ApiGatewayV2::Route").keys()
                or item.get("DefaultRouteSettings") != {"ThrottlingRateLimit": 1, "ThrottlingBurstLimit": 1, "DetailedMetricsEnabled": False}):
            yield "network: the throttling of each route differs from the one in the plan"
        text = get(item, "AccessLogSettings", "Format") or ""
        if not text or set(re.findall(r"\$context\.([A-Za-z.]+)", text)) - LOGGED:
            yield "network: the access log carries personal or unexpected fields"
    for name in TEMPLATES:
        for item in typed(bundle[name], "ElasticLoadBalancingV2::LoadBalancer").values():
            if item.get("Scheme") != "internal":
                yield f"{name}: only an internal balancer is allowed"
            if {"Key": "routing.http.preserve_host_header.enabled", "Value": "true"} not in items(item.get("LoadBalancerAttributes")):
                yield f"{name}: the balancer must keep the published name for web"
    if (get(network, "Parameters", "InternalTransport", "Default") != "https"
            or get(network, "Conditions", "InternalHttps") != {"Fn::Equals": [{"Ref": "InternalTransport"}, "https"]}):
        yield "network: internal HTTPS must be the default"
    rules = [rule for rule in network.get("Rules", {}).values()
             if rule.get("RuleCondition") == {"Fn::Equals": [{"Ref": "InternalTransport"}, "https"]}]
    required = {json.dumps(item["Assert"]) for rule in rules for item in rule["Assertions"]}
    for parameter in ("InternalCertificateArn", "InternalServerName"):
        if json.dumps({"Fn::Not": [{"Fn::Equals": [{"Ref": parameter}, ""]}]}) not in required:
            yield f"network: {parameter} is not required together with the private certificate"
    for item in typed(network, "ElasticLoadBalancingV2::Listener").values():
        certificates = {"Fn::If": ["InternalHttps", [{"CertificateArn": {"Ref": "InternalCertificateArn"}}], {"Ref": "AWS::NoValue"}]}
        if (item.get("Port") != PUBLIC_PORT or item.get("Protocol") != {"Fn::If": ["InternalHttps", "HTTPS", "HTTP"]}
                or item.get("Certificates") != certificates
                or not str(get(item, "SslPolicy", "Fn::If", 1)).startswith("ELBSecurityPolicy-TLS13-1-2-")):
            yield "network: the private listener must present its certificate with a current policy"
    layers = {"Version": "2012-10-17", "Statement": [{
        "Effect": "Allow", "Principal": "*", "Action": "s3:GetObject",
        "Resource": {"Fn::Sub": "arn:${AWS::Partition}:s3:::prod-${AWS::Region}-starport-layer-bucket/*"}}]}
    if [item["PolicyDocument"] for item in typed(network, "EC2::VPCEndpoint").values() if "PolicyDocument" in item] != [layers]:
        yield "network: the storage endpoint must only read image layers"
    yield from flow_problems(bundle)
    yield from attachment_problems(bundle)


def flow_problems(bundle):
    expected = {(source, target, json.dumps(port)) for source, target, port in FLOWS}
    found = {"Ingress": [], "Egress": []}
    for name in TEMPLATES:
        template = bundle[name]
        for key, item in typed(template, "EC2::SecurityGroup").items():
            egress = [{field: value for field, value in rule.items() if field != "Description"}
                      for rule in items(item.get("SecurityGroupEgress"))]
            if egress != LOOPBACK_ONLY:
                yield f"{name}: {key} keeps the default egress"
            if "SecurityGroupIngress" in item:
                yield f"{name}: {key} has an open rule outside the reviewed flows"
        for direction, peer in (("Ingress", "SourceSecurityGroupId"), ("Egress", "DestinationSecurityGroupId")):
            for key, item in typed(template, "EC2::SecurityGroup" + direction).items():
                if item.keys() & {"CidrIp", "CidrIpv6", "SourcePrefixListId"}:
                    yield f"{name}: {key} is an open rule"
                if item.get("DestinationPrefixListId") == {"Ref": "StoragePrefixListId"} and item.get("ToPort") == 443:
                    continue
                own, other = (str(get(item, field, "Fn::GetAtt", 0)).removesuffix("Group") for field in ("GroupId", peer))
                ends = (other, own) if direction == "Ingress" else (own, other)
                if item.get("IpProtocol") != "tcp" or item.get("FromPort") != item.get("ToPort"):
                    yield f"{name}: {key} opens more than one port"
                found[direction].append((*ends, json.dumps(item.get("ToPort"))))
        for key, item in typed(template, "EC2::Subnet").items():
            if item.get("MapPublicIpOnLaunch") is not False:
                yield f"{name}: {key} assigns a public address"
    for direction, flows in found.items():
        if len(flows) != len(expected) or set(flows) != expected:
            yield f"network: {direction.lower()} flow differs from the reviewed list: {sorted(set(flows) ^ expected)}"


def attachment_problems(bundle):
    """The reviewed flows only hold if every component carries its own security group."""
    network = bundle["network"]

    def local(group):
        return {"Fn::GetAtt": [group + "Group", "GroupId"]}

    def shared(group):
        return {"Fn::ImportValue": f"urgency-demo-{group}Group"}
    expected = [("network", "LoadBalancer", "SecurityGroups", [local("Balancer")]), ("network", "Link", "SecurityGroupIds", [local("Link")])]
    expected += [("network", key, "SecurityGroupIds", [local("Endpoint")]) for key, item in typed(network, "EC2::VPCEndpoint").items()
                 if item.get("VpcEndpointType") == "Interface"]
    expected += [(name, key, "VPCSecurityGroups", [shared("Database")]) for name in TEMPLATES
                 for key in typed(bundle[name], "RDS::DBInstance")]
    for output, item in network["Outputs"].items():
        if output.endswith("Group") and item["Value"] != {"Fn::GetAtt": [output, "GroupId"]}:
            yield f"network: the output {output} names another security group"
    for name, key, field, value in expected:
        if get(bundle, name, "Resources", key, "Properties", field) != value:
            yield f"{name}: {key} does not use its own security group"
    for name in TEMPLATES:
        for key, item in typed(bundle[name], "ECS::Service").items():
            own = "Web" if name == "probe" else key.removesuffix("Service")
            placement = get(item, "NetworkConfiguration", "AwsvpcConfiguration") or {}
            if placement.get("SecurityGroups") != [shared("Task"), shared(own)]:
                yield f"{name}: {key} does not use its own security group"
            if ("LoadBalancers" in item) != (own == "Web"):
                yield f"{name}: only web can be a target of the balancer, not {key}"


def host_problems(bundle):
    """Web answers only to the published name and to the health check, which uses an address of the private network."""
    services, parameter = bundle["services"], get(bundle["services"], "Parameters", "PublicHost") or {}
    if (parameter.get("Default") != "" or parameter.get("AllowedPattern") != HOST
            or get(services, "Conditions", "ObservedHost") != {"Fn::Not": [{"Fn::Equals": [{"Ref": "PublicHost"}, ""]}]}):
        yield "services: the published name must default to the public address and accept only a host"
    network = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)\.0/24", get(bundle["network"], "Resources", "Vpc", "Properties", "CidrBlock") or "")
    command = get(services, "Resources", "WebTaskDefinition", "Properties", "ContainerDefinitions", 1, "Command", 0, "Fn::Join", 1)
    if not network or "~^" + "[.]".join(network.groups()) + "[.][0-9]+:8080" not in "\n".join(items(command)):
        yield "services: the health check of the balancer comes from another network"


def zone_problems(bundle):
    """The traffic between zones is billed, and the private endpoints are in one zone only."""
    network, zone = bundle["network"], {"Ref": "AvailabilityZoneA"}
    if (get(network, "Outputs", "SubnetA", "Value") != {"Ref": "SubnetA"} or get(network, "Outputs", "ZoneA", "Value") != zone
            or get(network, "Resources", "SubnetA", "Properties", "AvailabilityZone") != zone):
        yield "network: the tasks and the database must share one zone"
    for name in TEMPLATES:
        for key, item in typed(bundle[name], "ECS::Service").items():
            if get(item, "NetworkConfiguration", "AwsvpcConfiguration", "Subnets") != [{"Fn::ImportValue": "urgency-demo-SubnetA"}]:
                yield f"{name}: {key} must stay in one zone"
        for key, item in typed(bundle[name], "RDS::DBInstance").items():
            if item.get("AvailabilityZone") != {"Fn::ImportValue": "urgency-demo-ZoneA"}:
                yield f"{name}: {key} must stay in one zone"


def workload_problems(bundle):
    for name in TEMPLATES:
        template = bundle[name]
        for key, item in typed(template, "ECS::Service").items():
            if get(item, "NetworkConfiguration", "AwsvpcConfiguration", "AssignPublicIp") != "DISABLED":
                yield f"{name}: {key} asks for a public address"
            deployment = item.get("DeploymentConfiguration") or {}
            if (deployment.get("DeploymentCircuitBreaker") != {"Enable": True, "Rollback": True}
                    or deployment.get("MinimumHealthyPercent") != 100):
                yield f"{name}: {key} has no automatic rollback"
            if item.get("EnableExecuteCommand") is not False:
                yield f"{name}: {key} allows a remote shell"
        if name == "services" and (get(template, "Parameters", "DesiredCount", "Default") != 0 or any(
                item.get("DesiredCount") != {"Ref": "DesiredCount"} for item in typed(template, "ECS::Service").values())):
            yield "services: the services must be stopped by default"
        for key, item in typed(template, "ECS::TaskDefinition").items():
            yield from (f"{name}: {key} {text}" for text in task_problems(template, key.removesuffix("TaskDefinition"), item))
        for key, item in typed(template, "Logs::LogGroup").items():
            if not 0 < (item.get("RetentionInDays") or 0) <= 14:
                yield f"{name}: {key} has no short log retention"
        for key, item in typed(template, "IAM::Role").items():
            if item.get("AssumeRolePolicyDocument") != TRUST:
                yield f"{name}: {key} can be assumed by something other than the tasks"
            if not least_privilege(template, key.removesuffix("ExecutionRole"), item.get("Policies")):
                yield f"{name}: {key} breaks least privilege"
        for key, item in typed(template, "SecretsManager::Secret").items():
            if "SecretString" in item or get(item, "GenerateSecretString", "PasswordLength") is None:
                yield f"{name}: {key} must be generated by the provider"
        yield from database_problems(name, template)
        for key, item in typed(template, "ECR::Repository").items():
            if get(item, "ImageScanningConfiguration", "ScanOnPush") is not True:
                yield f"{name}: {key} has no scan on push"
            if item.get("ImageTagMutability") != "IMMUTABLE":
                yield f"{name}: {key} must have immutable tags"


def least_privilege(template, own, policies):
    """Compare the whole policy, so that no other way of writing a permission can pass."""
    statements = [
        {"Effect": "Allow", "Action": "ecr:GetAuthorizationToken", "Resource": "*"},
        {"Effect": "Allow", "Action": ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"],
         "Resource": {"Fn::ImportValue": f"urgency-demo-{OWNERS.get(own)}RepositoryArn"}},
        {"Effect": "Allow", "Action": ["logs:CreateLogStream", "logs:PutLogEvents"], "Resource": {"Fn::GetAtt": [own + "Logs", "Arn"]}}]
    secrets = get(policies, 0, "PolicyDocument", "Statement", 3, "Resource")
    if secrets is not None:
        allowed = [{"Ref": name} for name in typed(template, "SecretsManager::Secret")]
        if own == "Check":
            allowed = [{"Fn::ImportValue": f"urgency-demo-{name}DatabaseSecret"} for name in ("App", "Assignments", "Beds")]
        if own == "Provision":
            allowed.append({"Fn::Sub": "${Database.MasterUserSecret.SecretArn}"})
        if not isinstance(secrets, list) or not secrets or any(secret not in allowed for secret in secrets):
            return False
        statements.append({"Effect": "Allow", "Action": "secretsmanager:GetSecretValue", "Resource": secrets})
    return policies == [{"PolicyName": "start-task", "PolicyDocument": {"Version": "2012-10-17", "Statement": statements}}]


def reviewed(name, value):
    known = CLEAR[name]
    return value in known if isinstance(known, list) else isinstance(value, str) and re.fullmatch(known, value) is not None


def task_problems(template, own, task):
    if "TaskRoleArn" in task:
        yield "grants cloud permissions to the process"
    if task.get("RuntimePlatform") != PLATFORM:
        yield "needs the platform of the published images"
    containers = items(task.get("ContainerDefinitions"))
    digest = get(template, "Parameters", own + "ImageDigest") or {}
    image = {"Fn::Sub": [f"${{Repository}}@${{{own}ImageDigest}}",
                         {"Repository": {"Fn::ImportValue": f"urgency-demo-{OWNERS.get(own)}Repository"}}]}
    main = containers[-1]
    clear = {variable["Name"]: variable["Value"] for variable in items(main.get("Environment"))}
    if not all(name in clear and reviewed(name, clear[name]) for name in VERIFIED.get(own, ())) or \
            own in VERIFIED and get(main, "Command", 0, "Fn::Join", 1, 0) != AUTHORITY:
        yield "does not verify the server in the database TLS"
    for item in containers:
        if item.get("Image") != image or digest.get("AllowedPattern") != f"^{DIGEST}$" or "Default" in digest:
            yield "does not select its image by digest from its own repository"
        prepare = item.get("Name") == "prepare" and item.get("Essential") is False and \
            (item.get("EntryPoint"), item.get("Command")) == (["chmod"], ["1777", "/tmp"])
        if item.get("User") != ("0:0" if prepare else "10001:10001") or item.get("Privileged"):
            yield "must run unprivileged"
        if item.get("ReadonlyRootFilesystem") is not True:
            yield "must have a read-only root"
        if get(item, "LinuxParameters", "Capabilities") != {"Drop": ["ALL"]}:
            yield "must drop all capabilities"
        names = [variable["Name"] for variable in items(item.get("Environment"))]
        if len(names) != len(set(names)):
            yield "repeats a variable"
        for variable in items(item.get("Environment")):
            if variable["Name"] not in CLEAR:
                yield f"passes {variable['Name']} in clear and it may be a credential"
            elif not reviewed(variable["Name"], variable["Value"]):
                yield f"gives {variable['Name']} a value that was not reviewed"
    wanted = {json.dumps(item["ValueFrom"]).replace(":password::", "") for entry in containers for item in items(entry.get("Secrets"))}
    owner = get(task, "ExecutionRoleArn", "Fn::GetAtt", 0)
    granted = {json.dumps(resource) for policy in items(get(template, "Resources", owner, "Properties", "Policies"))
               for statement in policy["PolicyDocument"]["Statement"] if statement.get("Action") == "secretsmanager:GetSecretValue"
               for resource in items(statement["Resource"])}
    if wanted != granted:
        yield "has a secret access that differs from the secrets it uses"


def database_problems(name, template):
    for key, database in typed(template, "RDS::DBInstance").items():
        restored = "DBSnapshotIdentifier" in database
        if restored != (name == "restore"):
            yield f"{name}: only the restore drill starts from a snapshot, not {key}"
        if database.get("PubliclyAccessible") is not False:
            yield f"{name}: {key} must be a private database"
        if (database.get("DBInstanceClass"), database.get("MultiAZ")) != ("db.t4g.micro", False):
            yield f"{name}: {key} is not the priced instance"
        if not restored and database.get("StorageEncrypted") is not True:
            yield f"{name}: {key} must be encrypted"
        if "MasterUserPassword" in database or not restored and database.get("ManageMasterUserPassword") is not True:
            yield f"{name}: the password of {key} must be generated by the provider"
        if not 1 <= (database.get("BackupRetentionPeriod") or 0) <= 35:
            yield f"{name}: {key} has no backups"
        if database.get("DBParameterGroupName") not in ({"Ref": "DatabaseParameters"},
                                                        {"Fn::ImportValue": "urgency-demo-DatabaseParameters"}):
            yield f"{name}: {key} does not require database TLS"
        if {template["Resources"][key].get(policy) for policy in ("DeletionPolicy", "UpdateReplacePolicy")} != {"Snapshot"}:
            yield f"{name}: {key} must leave a final snapshot"
        if restored and template["Resources"][key].get("Condition") != "SnapshotGiven":
            yield f"{name}: {key} must wait for a snapshot"
    for key, item in typed(template, "RDS::DBParameterGroup").items():
        if get(item, "Parameters", "rds.force_ssl") != "1":
            yield f"{name}: {key} does not require database TLS"


def label_problems(bundle):
    expected = {"project": "urgency-demo", "retire-by": {"Ref": "RetireBy"}}
    for name in TEMPLATES:
        for key, item in bundle[name]["Resources"].items():
            kind, properties = item.get("Type", "").removeprefix("AWS::"), item.get("Properties") or {}
            tags = properties.get("ResourceTags" if kind == "Budgets::Budget" else "Tags")
            if isinstance(tags, list):
                tags = {tag["Key"]: tag["Value"] for tag in tags}
            if tags != (None if kind in UNTAGGED else expected):
                yield f"{name}: {key} must carry exactly the reviewed tags"
            names = {**properties, **(get(properties, "Budget") or {})}
            for field in NAMES & names.keys() - ({"Family"} if kind == "RDS::DBParameterGroup" else set()):
                if isinstance(names[field], str) and not re.fullmatch(r"/?(urgency[-./a-z]*|app|assignments|beds)", names[field]):
                    yield f"{name}: {key} needs a neutral name"


def usage(bundle, phase):
    """Count in the templates what is billed by the hour or by the month."""
    found = dict.fromkeys(("fargate-vcpu", "fargate-gb", "load-balancer", "interface-endpoint", "database-instance",
                           "database-storage-gb", "secret", "snapshot-gb-month"), 0)
    for name in bundle["plan"]["phases"][phase]["stacks"]:
        template = bundle[name]
        for service in typed(template, "ECS::Service").values():
            task = get(template, "Resources", get(service, "TaskDefinition", "Ref"), "Properties") or {}
            found["fargate-vcpu"] += int(task.get("Cpu", 0)) / 1024
            found["fargate-gb"] += int(task.get("Memory", 0)) / 1024
        found["load-balancer"] += len(typed(template, "ElasticLoadBalancingV2::LoadBalancer"))
        found["interface-endpoint"] += sum(len(items(item.get("SubnetIds"))) for item in typed(template, "EC2::VPCEndpoint").values()
                                           if item.get("VpcEndpointType") == "Interface")
        found["secret"] += len(typed(template, "SecretsManager::Secret"))
        for database in typed(template, "RDS::DBInstance").values():
            found["database-instance"] += 1
            found["database-storage-gb"] += int(database.get("AllocatedStorage", 0))
            found["secret"] += database.get("ManageMasterUserPassword") is True
            # The copy before an update, the final one and that of the restored instance are billed until they are deleted.
            found["snapshot-gb-month"] += 3 * int(database.get("AllocatedStorage", 0)) * bundle["plan"]["snapshotDays"] / 30
    return found


def traffic_units(plan, phase):
    """What is billed when every public route is called at its limit during the whole phase."""
    hours, calls, metered, sent, received = plan["phases"][phase]["hours"], 0, 0, 0, 0
    for route in plan["traffic"]["routes"].values():
        number = route["requestsPerSecond"] * hours * 3600 + route["burst"]
        calls += number
        metered += number * max(1, *(math.ceil(route[field] / 512) for field in ("requestKb", "responseKb")))
        sent += number * route["responseKb"] / 1e6
        received += number * route["requestKb"] / 1e6
    usual = {rate["item"]: rate["units"][phase] for rate in plan["rates"]}["log-gb"]
    return {"api-million-requests": metered / 1e6, "outbound-gb": sent, "log-gb": usual + calls * plan["traffic"]["logKb"] / 1e6,
            "load-balancer-capacity": max(1, (sent + received) / hours)}


def estimate_clp(plan, phase, units=None):
    hours = plan["phases"][phase]["hours"]
    factor = {"hour": hours, "month": hours / 730, "total": 1}
    usd = sum(rate["usd"] * (units or {}).get(rate["item"], rate["units"][phase]) * factor[rate["basis"]] for rate in plan["rates"])
    return usd * (1 + plan["taxPercent"]["value"] / 100) * plan["clpPerUsd"]["value"]


def worst_clp(plan, phase):
    return estimate_clp(plan, phase, traffic_units(plan, phase))


def cost_problems(bundle):
    plan, foundation = bundle["plan"], bundle["foundation"]
    rates = {rate["item"]: rate for rate in plan["rates"]}
    for name in sorted(RATES ^ rates.keys()):
        yield f"plan: the estimate leaves out or adds {name}"
    if not plan["phases"]:
        yield "plan: there are no phases"
    for phase, item in plan["phases"].items():
        for name, amount in usage(bundle, phase).items():
            if get(rates, name, "units", phase) != amount:
                yield f"plan: {phase} usage of {name} is {amount} in the templates"
        if not 0 < estimate_clp(plan, phase) <= item["limitClp"]:
            yield f"plan: the estimate of {phase} exceeds its limit"
        if RATES <= rates.keys() and worst_clp(plan, phase) > item["limitClp"]:
            yield f"plan: the worst case of {phase} exceeds its limit"
        if not 0 < item["budgetUsd"] * plan["clpPerUsd"]["value"] <= item["limitClp"]:
            yield f"plan: the budget of {phase} exceeds its limit"
    if sum(item["limitClp"] for item in plan["phases"].values()) > plan["limitClp"]:
        yield "plan: the phases exceed the total limit"
    limit = foundation["Parameters"]["MonthlyLimitUsd"]
    if "Default" in limit or limit["MaxValue"] != max(item["budgetUsd"] for item in plan["phases"].values()):
        yield "foundation: the budget must be chosen for the approved phase and never exceed the largest one"
    budgets = list(typed(foundation, "Budgets::Budget").values())
    if [get(item, "Budget", "BudgetLimit") for item in budgets] != [{"Amount": {"Ref": "MonthlyLimitUsd"}, "Unit": "USD"}]:
        yield "foundation: there must be one budget with the approved limit"
    alarms = {(get(entry, "Notification", "NotificationType"), get(entry, "Notification", "Threshold"))
              for item in budgets for entry in items(item.get("NotificationsWithSubscribers")) if entry.get("Subscribers")}
    if not {("ACTUAL", 50), ("ACTUAL", 80), ("ACTUAL", 100), ("FORECASTED", 100)} <= alarms:
        yield "foundation: missing budget alarm"


def image_problems(bundle):
    images = bundle["plan"]["images"]
    if tuple(images) != IMAGES:
        yield "plan: unexpected image inventory"
    repositories = {item.get("RepositoryName") for item in typed(bundle["foundation"], "ECR::Repository").values()}
    if {item["repository"] for item in images.values()} != repositories:
        yield "plan: the inventory and the repositories differ"
    for name, item in images.items():
        if not item["base"] or not all(re.fullmatch(rf"[a-z-]+:[0-9][^@]*@{DIGEST}", base) for base in item["base"]):
            yield f"plan: {name} needs a base image with version and digest"
        if item["digest"] is not None:
            yield f"plan: {name} declares a published digest. Keep it in the release record"
        if item["context"]:
            recipe = bundle["recipes"][name]
            if re.findall(r"^FROM (\S+)", recipe, re.M) != item["base"]:
                yield f"plan: the base image of {name} differs from its Dockerfile"
            if f"EXPOSE {item['port']}\n" not in recipe:
                yield f"plan: the port of {name} differs from its Dockerfile"
            task = get(bundle["services"], "Resources", name.capitalize() + "TaskDefinition", "Properties", "ContainerDefinitions", 1) or {}
            lines = items(get(task, "Command", 0, "Fn::Join", 1))
            start = re.findall(r"^ENTRYPOINT (.*)$", recipe, re.M)
            if name == "web":
                same = start == ['["nginx", "-g", "daemon off;"]'] and lines[-1:] == ['exec nginx -c /tmp/nginx.conf -g "daemon off;"']
            else:
                words = json.loads(start[0]) if len(start) == 1 and re.fullmatch(r'\["java", .*\]', start[0]) else None
                same = words is not None and lines == [AUTHORITY, "exec " + " ".join(words)]
            if not same or task.get("EntryPoint") != ["sh", "-ec"]:
                yield f"services: {name} does not start with the command of its image"


def problems(bundle):
    checks = (structure_problems, closure_problems, exposure_problems, host_problems, zone_problems, workload_problems, label_problems, cost_problems, image_problems)
    found = []
    for check in checks:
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


def approval_problems(plan, approval):
    """The form of an approval, before its figures are compared with anything."""
    prices = approval.get("usd") if isinstance(approval.get("usd"), dict) else {}
    for name in ("limitClp", "budgetUsd", "clpPerUsd"):
        if not positive(approval.get(name)):
            yield f"approval: {name} must be a positive number"
    if not positive(approval.get("taxPercent")) and (type(approval.get("taxPercent")) is not int or approval["taxPercent"] != 0):
        yield "approval: taxPercent must be zero or a positive number"
    for rate in plan["rates"]:
        price = prices.get(rate["item"])
        if not positive(price) and not (rate.get("mayBeZero") and type(price) in (int, float) and price == 0):
            yield f"approval: the confirmed price of {rate['item']} must be a positive number"
    for name in ("startsAt", "retireAt"):
        if moment(approval.get(name)) is None:
            yield f"approval: {name} must be a date and time with its offset"
    try:
        date.fromisoformat(approval.get("approvedOn"))
    except (TypeError, ValueError):
        yield "approval: approvedOn must be a date"
    if approval.get("internalName") not in ("owned", "registered", "http"):
        yield "approval: internalName must record the decision about the private certificate: owned, registered or http"
    if approval.get("internalName") == "registered" and not positive(approval.get("registrationClp")):
        yield "approval: registrationClp must record the amount approved to register the name, outside the limit of the phase"


def phase_problems(bundle, phase, approval, parameters=None, now=None):
    """Each phase needs its own approval, with the prices confirmed for it. One never opens the other."""
    plan, now = bundle["plan"], now or datetime.now(timezone.utc)
    item = plan["phases"][phase]
    if not isinstance(approval, dict) or approval.get("phase") != phase:
        return [f"{phase} is not authorized"]
    found = list(approval_problems(plan, approval))
    if found:
        return found
    confirmed = {**plan, "rates": [{**rate, "usd": approval["usd"][rate["item"]]} for rate in plan["rates"]],
                 **{name: {"value": approval[name]} for name in ("clpPerUsd", "taxPercent")}}
    if not worst_clp(confirmed, phase) <= approval["limitClp"] <= item["limitClp"]:
        found.append(f"{phase}: the approved limit does not cover the worst case or exceeds the planned limit")
    if approval["budgetUsd"] * approval["clpPerUsd"] > approval["limitClp"]:
        found.append(f"{phase}: the budget exceeds the approved limit at the confirmed rate")
    approved, start, end = date.fromisoformat(approval["approvedOn"]), moment(approval["startsAt"]), moment(approval["retireAt"])
    if not approved <= now.astimezone(start.tzinfo).date() or now > end or not approved <= start.date() <= approved + timedelta(days=APPROVAL_DAYS):
        found.append(f"{phase}: the approval is not valid now: it lasts until the retirement and must start within {APPROVAL_DAYS} days")
    if not start < end or (end - start).total_seconds() > item["hours"] * 3600:
        found.append(f"{phase}: the retirement must follow the approved start within {item['hours']} hours")
    if parameters is None:
        return [*found, f"{phase}: the parameters to apply are missing"]
    return found + [line for stack in item["stacks"] for line in parameter_problems(bundle, stack, approval, parameters.get(stack))]


def parameter_problems(bundle, stack, approval, listed):
    """What is applied must be what was approved. The values are never shown."""
    if not isinstance(listed, list) or not all(
            isinstance(item, dict) and item.keys() == {"ParameterKey", "ParameterValue"} and all(isinstance(value, str) for value in item.values())
            for item in listed):
        yield f"{stack}: the parameters must be a list of ParameterKey and ParameterValue texts"
        return
    declared, values = bundle[stack]["Parameters"], {item["ParameterKey"]: item["ParameterValue"] for item in listed}
    if len(values) != len(listed):
        yield f"{stack}: repeated parameter"
    for name in sorted(values.keys() - declared.keys()):
        yield f"{stack}: unknown parameter {name}"
    for name, rules in declared.items():
        if name not in values:
            if "Default" not in rules:
                yield f"{stack}: missing parameter {name}"
        elif (not re.fullmatch(rules.get("AllowedPattern", ".*"), values[name], re.S)
                or values[name] not in map(str, rules.get("AllowedValues", [values[name]]))):
            yield f"{stack}: the value of {name} is not accepted by the template"
    if values.get("RetireBy") != moment(approval["retireAt"]).date().isoformat():
        yield f"{stack}: RetireBy differs from the approved retirement"
    if stack == "foundation" and values.get("MonthlyLimitUsd") != str(approval["budgetUsd"]):
        yield "foundation: MonthlyLimitUsd differs from the approved budget"
    if stack == "network" and (values.get("InternalTransport") == "http") != (approval["internalName"] == "http"):
        yield "network: InternalTransport differs from the approved decision"


def release_problems(release):
    """A release record names what is published, its scans and the revision to go back to."""
    def table(value):
        return value if isinstance(value, dict) else {}

    def matches(pattern, value):
        return isinstance(value, str) and re.fullmatch(pattern, value) is not None
    release = table(release)
    found, images = [], table(release.get("images"))
    digests = [get(images, name, "digest") for name in IMAGES]
    if not matches("[0-9a-f]{40}", release.get("commit")):
        found.append("release: the commit must be complete")
    if set(images) != set(IMAGES):
        found.append("release: the images must be exactly those of the inventory")
    if not all(matches(DIGEST, digest) for digest in digests) or len(set(digests)) != len(IMAGES):
        found.append("release: each image needs its own digest")
    for name, image in images.items():
        image = table(image)
        scan = table(image.get("scan"))
        if image.get("platform") != "linux/amd64":
            found.append(f"release: {name} needs the platform linux/amd64, the one of the tasks")
        if scan.get("status") != "COMPLETE":
            found.append(f"release: the scan of {name} is not complete")
        for level in ("critical", "high", "medium"):
            count = scan.get(level)
            if type(count) is not int or count < 0:
                found.append(f"release: the scan of {name} has no count of {level} findings")
            elif count and (level == "critical" or scan.get(level + "Accepted") is not True):
                found.append(f"release: {name} has {level} findings" + ("" if level == "critical" else " without a recorded decision"))
    previous = release.get("previous")
    if not previous:
        return found + ([] if release.get("first") is True else ["release: missing previous revision to go back to"])
    previous = table(previous)
    stable = table(previous.get("images"))
    if (set(stable) != set(IMAGES) or not all(matches(DIGEST, digest) for digest in stable.values())
            or not matches("[0-9a-f]{40}", previous.get("commit")) or previous["commit"] == release.get("commit")):
        found.append("release: the previous revision is incomplete")
    if not matches("[A-Za-z][A-Za-z0-9-]+", previous.get("snapshot")):
        found.append("release: missing database snapshot taken before the update")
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
           "external domain": {"aws.amazon.com", "docs.aws.amazon.com", "127.0.0.1", "urgency.internal"}}
# Generated by build tools, with many legitimate addresses. The other patterns still apply to them.
THIRD_PARTY = ("gradlew", "gradlew.bat", "web/package-lock.json")
# Earlier versions are never rewritten. This one holds an invented name, the sample of a negative case.
REVIEWED_HISTORY = {"be41d7e14815 qa/tests/infrastructure.py:137: legal name"}


def identity_problems(texts, terms=()):
    """Report where identity appears, never the text itself."""
    patterns = {**IDENTITY, **{f"private term {number}": "(?i)" + re.escape(term) for number, term in enumerate(terms, 1)}}
    found = []
    for name, text in texts.items():
        for kind, pattern in patterns.items():
            if kind == "external domain" and name.split(" ")[-1] in THIRD_PARTY:
                continue
            for match in re.finditer(pattern, text):
                host = match[1].lower() if kind in NEUTRAL else ""
                if kind in NEUTRAL and (host in NEUTRAL[kind] or kind == "external domain" and host.endswith(".urgency.internal")):
                    continue
                found.append(f"{name}:{text.count(chr(10), 0, match.start()) + 1}: {kind}")
    return found


def published_texts(root=ROOT):
    """Everything that a push would show: files, their earlier versions, paths, messages and authors."""
    def git(*arguments, data=None):
        return subprocess.run(["git", "-C", str(root), *arguments], input=data, capture_output=True, check=True).stdout
    tracked = {}
    for entry in filter(None, git("ls-files", "-s", "-z").split(b"\0")):
        fields, name = entry.split(b"\t", 1)
        tracked[name.decode("utf-8", "replace")] = fields.split()[1]
    texts = {name: (root / name).read_text("utf-8", "replace") for name in tracked if (root / name).is_file()}
    objects = dict(line.split(b" ", 1) for line in git("rev-list", "--objects", "HEAD").splitlines() if b" " in line)
    texts["paths"] = "\n".join(sorted({*tracked, *(name.decode("utf-8", "replace") for name in objects.values())}))
    earlier = [key for key in objects if key not in tracked.values()]
    answer, position = git("cat-file", "--batch", data=b"\n".join(earlier) + b"\n") if earlier else b"", 0
    for key in earlier:
        line = answer.index(b"\n", position)
        kind, size = answer[position:line].split()[1:]
        position = line + 1 + int(size) + 1
        if kind == b"blob":
            name = f"{key[:12].decode()} {objects[key].decode('utf-8', 'replace')}"
            texts[name] = answer[line + 1:position - 1].decode("utf-8", "replace")
    for entry in git("log", "-z", "--format=%H%n%an <%ae>%n%cn <%ce>%n%B").decode("utf-8", "replace").split("\0"):
        texts["commit " + entry[:12]] = entry[41:]
    return texts


def read(path, name):
    try:
        return json.loads(path.read_text("utf-8"), object_pairs_hook=strict)
    except (OSError, ValueError) as error:
        raise SystemExit(f"{name}: the document cannot be read, {type(error).__name__}") from None


def main():
    parser = argparse.ArgumentParser(description="Offline review of the cloud definition")
    parser.add_argument("--phase", choices=("ENT-00", "ENT-04"))
    parser.add_argument("--approval", type=Path, help="approval of that phase, kept outside the repository")
    parser.add_argument("--parameters", type=Path, help="folder with the parameters to apply, one file per stack")
    parser.add_argument("--release", type=Path)
    parser.add_argument("--identity", action="store_true")
    parser.add_argument("--terms", type=Path, help="private list, one term per line, kept outside the repository")
    options = parser.parse_args()
    if (options.approval or options.parameters) and not options.phase:
        parser.error("--approval and --parameters need --phase")
    if options.terms and not options.identity:
        parser.error("--terms needs --identity")
    bundle = load()
    found = problems(bundle)
    if not found:
        for phase, item in bundle["plan"]["phases"].items():
            print(f"{phase}: estimate {round(estimate_clp(bundle['plan'], phase))} CLP, worst case "
                  f"{round(worst_clp(bundle['plan'], phase))} CLP, limit {item['limitClp']} CLP, MonthlyLimitUsd {item['budgetUsd']}")
    if options.phase:
        stacks = bundle["plan"]["phases"][options.phase]["stacks"]
        parameters = options.parameters and {stack: read(options.parameters / f"{stack}.json", f"parameters of {stack}") for stack in stacks}
        found += phase_problems(bundle, options.phase, options.approval and read(options.approval, "approval"), parameters)
    if options.release:
        found += release_problems(read(options.release, "release"))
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
