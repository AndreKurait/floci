"""Tests for regen_iam_authorized_actions.

Run with: pytest tools/aws -q  (or: make iam-authorized-actions-test)
"""
from __future__ import annotations

import ast
import copy
import inspect
import json
import shlex
import subprocess
import sys

import pytest

import regen_iam_authorized_actions as r


def service(namespace: str, operations: dict[str, list[str]], actions: list[str] | None = None) -> dict:
    """A reference document shaped like AWS's. Each operation maps to the actions authorizing it,
    written `service:Name`; `actions` are the IAM actions the namespace publishes."""
    return {
        "Name": namespace,
        "Actions": [{"Name": name} for name in (actions or [])],
        "Operations": [
            {"Name": name,
             "AuthorizedActions": [{"Service": a.split(":")[0], "Name": a.split(":")[1]} for a in authorized]}
            for name, authorized in operations.items()
        ],
    }


# The Billing Console's namespace, as the Service Reference names it, whose actions an operation lists beside its own.
BILLING_CONSOLE = {"Name": "aws-portal", "ServiceName": "Billing Console",
                   "Actions": [{"Name": "ModifyBilling"}, {"Name": "ViewBilling"}], "Version": "v1.4"}


# Lambda's two invocation actions with the keys the reference lists for them, which a function URL's invocation reads.
# The execute-api reference's actions, which an API invocation's action must be among, and the resources it is on,
# whose formats place a WebSocket route's partition, Region and account.
EXECUTE_API_GENERAL = "arn:${Partition}:execute-api:${Region}:${Account}:${ApiId}/${Stage}/${Method}/${ApiSpecificResourcePath}"
EXECUTE_API = {"Name": "execute-api", "Operations": [], "Actions": [
    {"Name": "InvalidateCache", "Resources": [{"Name": "execute-api-general"}]},
    {"Name": "Invoke", "Resources": [{"Name": "execute-api-domain"}, {"Name": "execute-api-general"}]},
    {"Name": "ManageConnections", "Resources": [{"Name": "execute-api-general"}]}], "Resources": [
    {"Name": "execute-api-domain",
     "ARNFormats": ["arn:${Partition}:execute-api:${Region}:${Account}:/domainnames/${DomainName}+${DomainIdentifier}"]},
    {"Name": "execute-api-general", "ARNFormats": [EXECUTE_API_GENERAL]}]}
WEB_SOCKET_ROUTE = "arn:${Partition}:execute-api:${Region}:${Account}:${ApiId}/${StageName}/${RouteKey}"
# The action controlling the @connections API, on the ARN format of REST APIs the reference puts it on.
CONNECTIONS = {"action": "execute-api:ManageConnections", "resource": EXECUTE_API_GENERAL}
LAMBDA_INVOKE = {"Name": "lambda", "Operations": [], "Actions": [
    {"Name": "InvokeFunction", "ActionConditionKeys": ["lambda:EventSourceToken", "lambda:InvokedViaFunctionUrl"]},
    {"Name": "InvokeFunctionUrl", "ActionConditionKeys": ["aws:ResourceTag/${TagKey}", "lambda:EventSourceToken",
                                                          "lambda:FunctionArn", "lambda:FunctionUrlAuthType"]}]}


def connect(namespace: str, formats: dict[str, str]) -> dict:
    """A namespace's Connect action, on the resource types `formats` gives the ARN formats of, as the reference lists
    the action an IAM authentication token needs."""
    return {"Name": namespace, "Operations": [],
            "Actions": [{"Name": "Connect", "Resources": [{"Name": name} for name in formats]}],
            "Resources": [{"Name": name, "ARNFormats": [arn_format]} for name, arn_format in formats.items()]}


# ElastiCache's and MemoryDB's Connect, which an IAM authentication token's connection is checked for.
# CodeArtifact's action for a package manager's reads, on the repository, and the repository's ARN format, beside the
# token operation the vendored guides say needs an action of STS.
CODEARTIFACT_READ = {"Name": "codeartifact", "Operations": [{"Name": "GetAuthorizationToken"}], "Actions": [
    {"Name": "GetAuthorizationToken", "Resources": [{"Name": "domain"}]},
    {"Name": "PublishPackageVersion", "Resources": [{"Name": "package"}]},
    {"Name": "PutPackageMetadata", "Resources": [{"Name": "package"}]},
    {"Name": "ReadFromRepository", "Resources": [{"Name": "repository"}]}], "Resources": [
    {"Name": "package", "ARNFormats": ["arn:${Partition}:codeartifact:${Region}:${Account}:package/${DomainName}/"
                                       "${RepositoryName}/${PackageFormat}/${PackageNamespace}/${PackageName}"]},
    {"Name": "repository",
     "ARNFormats": ["arn:${Partition}:codeartifact:${Region}:${Account}:repository/${DomainName}/${RepositoryName}"]}]}
# STS's action GetAuthorizationToken needs beside its own, with its condition keys, and the one SES's receipt rules
# have a role's trust policy allow it.
STS_BEARER = {"Name": "sts", "Operations": [], "Actions": [
    {"Name": "AssumeRole", "Resources": [{"Name": "role"}]},
    {"Name": "GetServiceBearerToken", "ActionConditionKeys": ["sts:AWSServiceName", "sts:DurationSeconds"]}],
    "Resources": [{"Name": "role", "ARNFormats": ["arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"]}]}
EC_CONNECT = connect("elasticache", {
    "replicationgroup": "arn:${Partition}:elasticache:${Region}:${Account}:replicationgroup:${ReplicationGroupId}",
    "serverlesscache": "arn:${Partition}:elasticache:${Region}:${Account}:serverlesscache:${ServerlessCacheName}",
    "user": "arn:${Partition}:elasticache:${Region}:${Account}:user:${UserId}"})
MDB_CONNECT = connect("memorydb", {"cluster": "arn:${Partition}:memorydb:${Region}:${Account}:cluster/${ClusterName}",
                                   "user": "arn:${Partition}:memorydb:${Region}:${Account}:user/${UserName}"})
# RDS's connect action, on its database users, spelled as the reference spells it.
RDS_CONNECT = {"Name": "rds-db", "Operations": [],
               "Actions": [{"Name": "connect", "Resources": [{"Name": "db-user"}]}],
               "Resources": [{"Name": "db-user", "ARNFormats": ["arn:${Partition}:rds-db:${Region}:${Account}:dbuser:"
                                                               "${DbiResourceId}/${DbUserName}"]}]}
# Aurora DSQL's two connect actions, one for its admin role and one for every other, on its clusters.
DSQL_CONNECT = {"Name": "dsql", "Operations": [],
                "Actions": [{"Name": name, "Resources": [{"Name": "Cluster"}]}
                            for name in ("DbConnect", "DbConnectAdmin", "GetCluster")],
                "Resources": [{"Name": "Cluster", "ARNFormats": ["arn:${Partition}:dsql:${Region}:${Account}:cluster/"
                                                                "${Identifier}"]},
                              {"Name": "Stream", "ARNFormats": ["arn:${Partition}:dsql:${Region}:${Account}:cluster/"
                                                               "${ClusterId}/stream/${StreamId}"]}]}


def bearer(namespace: str) -> dict:
    """A namespace's CallWithBearerToken, with no resource type and its BearerTokenType condition key, as the
    reference lists the action controlling the use of an API key."""
    return {"Name": namespace, "Operations": [],
            "Actions": [{"Name": "CallWithBearerToken", "ActionConditionKeys": [f"{namespace}:BearerTokenType"]}]}


# Amazon Bedrock's and Bedrock Mantle's CallWithBearerToken, which a call made with an API key is checked for.
BEDROCK_BEARER = bearer("bedrock")
MANTLE_BEARER = bearer("bedrock-mantle")
# CloudWatch Logs' CallWithBearerToken, which the reference lists no condition key for, the operation the vended log
# guides name, and what the EventBridge guide's resource policy for a log group and the DynamoDB guide's import grant.
LOGS_BEARER = {"Name": "logs", "Operations": [
    {"Name": "PutDeliverySource", "AuthorizedActions": [{"Service": "logs", "Name": "PutDeliverySource"}],
     "SDK": [{"Name": "logs"}]}], "Actions": [
    {"Name": "CallWithBearerToken"}, {"Name": "integrateWithS3Table"},
    {"Name": "PutDeliverySource", "Resources": [{"Name": "delivery-source"}]},
    *({"Name": name, "Resources": [{"Name": "log-group"}]}
      for name in ("CreateLogGroup", "CreateLogStream", "DescribeLogGroups", "DescribeLogStreams",
                   "PutRetentionPolicy")),
    {"Name": "PutLogEvents", "Resources": [{"Name": "log-stream"}]}],
               "Resources": [
    {"Name": "log-group", "ARNFormats": ["arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}"]},
    {"Name": "log-stream", "ARNFormats": [
        "arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}:log-stream:${LogStreamName}"]}]}


def own_operation(name: str, action: str, client: str | None = None) -> dict:
    return {"Name": name, "AuthorizedActions": [{"Service": "bedrock", "Name": action}],
            **({"SDK": [{"Name": client}]} if client else {})}


# Amazon Bedrock as the reference lists it for the vendored reranking, scope and prompt permissions: the operations
# they give companions, each listed for its client, and the actions they and the companions are.
STORAGE = [f"{verb}{scope}DataRetentionStorage" for scope in ("Organization", "Project")
           for verb in ("Delete", "Get", "Put")]
TRUSTED_ACCESS = ["StartTrustedAccessProgramOrganizationApplication", "GetTrustedAccessProgramOrganizationEnrollment",
                  "PutTrustedAccessProgramOrganizationEnrollment"]
# The runtime operations rendering a prompt, each with the model invocation actions the reference authorizes it as.
INVOKING = {"Converse": ["InvokeModel"], "ConverseStream": ["InvokeModelWithResponseStream"],
            "InvokeModel": ["InvokeModel"],
            "InvokeModelWithResponseStream": ["InvokeModel", "InvokeModelWithResponseStream"]}
RENDERING = sorted(INVOKING)
PROMPT_TYPES = ["prompt", "prompt-version"]
BEDROCK_ANCHOR = {**BEDROCK_BEARER, "Operations": [
    own_operation("Rerank", "Rerank", "bedrock-agent-runtime"),
    own_operation("RetrieveAndGenerate", "RetrieveAndGenerate", "bedrock-agent-runtime"),
    own_operation("RetrieveAndGenerateStream", "RetrieveAndGenerate", "bedrock-agent-runtime"),
    *(own_operation(name, name) for name in TRUSTED_ACCESS),
    *(own_operation(name, name, "bedrock") for name in STORAGE),
    own_operation("ApplyGuardrail", "ApplyGuardrail", "bedrock-runtime"),
    *({"Name": name, "AuthorizedActions": [{"Service": "bedrock", "Name": action} for action in actions],
       "SDK": [{"Name": "bedrock-runtime"}]} for name, actions in INVOKING.items())], "Actions": [
    *BEDROCK_BEARER["Actions"], {"Name": "Rerank"}, {"Name": "RetrieveAndGenerate"},
    {"Name": "InvokeModel", "Resources": [{"Name": "foundation-model"}, {"Name": "inference-profile"}]},
    *({"Name": name} for name in TRUSTED_ACCESS),
    *({"Name": name, **({"Resources": [{"Name": "project"}]} if "Project" in name else {})} for name in STORAGE),
    {"Name": "UpdateProject", "Resources": [{"Name": "project"}]},
    {"Name": "GetProject", "Resources": [{"Name": "project"}]},
    {"Name": "InvokeModelWithResponseStream", "Resources": [{"Name": "foundation-model"}]},
    {"Name": "RenderPrompt", "Resources": [{"Name": kind} for kind in PROMPT_TYPES]},
    {"Name": "ApplyGuardrail", "Resources": [{"Name": "guardrail"}, {"Name": "guardrail-profile"}]},
    {"Name": "GetGuardrail", "Resources": [{"Name": "guardrail"}]},
    # The rest of what the AWS Amplify user guide says a Bedrock integration grants an app.
    {"Name": "GetInferenceProfile", "Resources": [{"Name": "inference-profile"}]},
    *({"Name": name} for name in ("ListFoundationModels", "GetFoundationModel", "GetFoundationModelAvailability",
                                  "ListInferenceProfiles"))]}
ORGANIZATIONS_ANCHOR = {"Name": "organizations", "Operations": [], "Actions": [{"Name": "DescribeOrganization"}]}


def with_resource(document: dict, action: str, kind: str, arn_format: str) -> dict:
    """`document` with `action` acting on the resource type `kind`, whose ARNs `arn_format` gives."""
    for each in document["Actions"]:
        if each["Name"] == action:
            each["Resources"] = [{"Name": kind}]
    document.setdefault("Resources", []).append({"Name": kind, "ARNFormats": [arn_format]})
    return document


def acting_on(document: dict, actions: list[str], kind: str) -> dict:
    """`document` with each of `actions` acting on the resource type `kind`, which it already lists."""
    for each in document["Actions"]:
        if each["Name"] in actions:
            each["Resources"] = [{"Name": kind}]
    return document


# The reads of a queue an SQS event source mapping's execution role needs, as the reference lists them on a queue.
QUEUE_READS = ["ReceiveMessage", "DeleteMessage", "GetQueueAttributes"]
# The reads of a DynamoDB stream a pipe's execution role needs, as the reference lists them on a stream.
STREAM_READS = ["DescribeStream", "GetRecords", "GetShardIterator"]


# The Data API's statement operation, on the cluster a request names, and the read of the secret it names, which the
# Aurora user guide's minimum Data API policy grants.
RDS_DATA = {"Name": "rds-data", "Operations": [
    {"Name": "ExecuteStatement", "AuthorizedActions": [{"Service": "rds-data", "Name": "ExecuteStatement"}],
     "SDK": [{"Name": "rds-data"}]}],
            "Actions": [{"Name": "ExecuteStatement", "Resources": [{"Name": "cluster"}]}],
            "Resources": [{"Name": "cluster", "ARNFormats": [
                "arn:${Partition}:rds:${Region}:${Account}:cluster:${DbClusterInstanceName}"]}]}
SECRET_FORMAT = "arn:${Partition}:secretsmanager:${Region}:${Account}:secret:${SecretId}"
SECRETS_OPERATIONS = {"Name": "secretsmanager", "Operations": [
    {"Name": "GetSecretValue", "AuthorizedActions": [{"Service": "secretsmanager", "Name": "GetSecretValue"}],
     "SDK": [{"Name": "secretsmanager"}]}], "Actions": [
    {"Name": "GetSecretValue", "Resources": [{"Name": "Secret"}]},
    {"Name": "DescribeSecret", "Resources": [{"Name": "Secret"}]}],
                      "Resources": [{"Name": "Secret", "ARNFormats": [SECRET_FORMAT]}]}
# What the Redshift database developer guide gives a role reading a federated database's secret.
SECRETS_OPERATIONS["Actions"] += [
    {"Name": name, "Resources": [{"Name": "Secret"}]}
    for name in ("GetRandomPassword", "GetResourcePolicy", "ListSecretVersionIds", "ListSecrets")]


ANCHOR_SERVICES = [
    acting_on(with_resource(service("sqs", {"SendMessageBatch": ["sqs:SendMessage"],
                                            "DeleteMessageBatch": ["sqs:DeleteMessage"],
                                            "ChangeMessageVisibilityBatch": ["sqs:ChangeMessageVisibility"]},
                                    ["SendMessage", "DeleteMessage", "ChangeMessageVisibility", "ReceiveMessage",
                                     "GetQueueAttributes"]),
                            "SendMessage", "queue", "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"),
              QUEUE_READS, "queue"),
    with_resource(service("sns", {"PublishBatch": ["sns:Publish"]}, ["Publish", "GetTopicAttributes"]),
                  "Publish", "topic", "arn:${Partition}:sns:${Region}:${Account}:${TopicName}"),
    acting_on(service("dynamodb", {"TransactGetItems": ["dynamodb:GetItem"]}, ["GetItem", "ListStreams", *STREAM_READS]),
              STREAM_READS, "stream"),
    service("budgets", {"CreateBudget": ["aws-portal:ModifyBilling", "budgets:ModifyBudget", "budgets:TagResource"],
                        "DescribeBudgets": ["aws-portal:ViewBilling", "budgets:ViewBudget"]},
            ["ModifyBudget", "TagResource", "ViewBudget"]),
    BILLING_CONSOLE,
    with_resource({**copy.deepcopy(LAMBDA_INVOKE), "Operations": [
        {"Name": "Invoke", "AuthorizedActions": [{"Service": "lambda", "Name": "InvokeFunction"}]}]},
        "InvokeFunction", "function", "arn:${Partition}:lambda:${Region}:${Account}:function:${FunctionName}"),
    EXECUTE_API,
    EC_CONNECT,
    MDB_CONNECT,
    RDS_CONNECT,
    DSQL_CONNECT,
    BEDROCK_ANCHOR,
    MANTLE_BEARER,
    LOGS_BEARER,
    CODEARTIFACT_READ,
    STS_BEARER,
    ORGANIZATIONS_ANCHOR,
    RDS_DATA,
    SECRETS_OPERATIONS,
]


# --------------------------------------------------------------------------- #
# authorized_actions_from: which operations are vendored
# --------------------------------------------------------------------------- #
def test_an_operation_authorized_by_one_differently_named_action_is_kept():
    found = r.authorized_actions_from([service("sqs", {"SendMessageBatch": ["sqs:SendMessage"]},
                                               ["SendMessage"])])
    assert found == {"sqs": {"SendMessageBatch": "sqs:SendMessage"}}


def test_an_operation_authorized_as_its_own_name_is_not_vendored():
    assert r.authorized_actions_from([service("sqs", {"SendMessage": ["sqs:SendMessage"]},
                                              ["SendMessage"])]) == {}


def test_several_actions_are_left_to_the_operations_own_name():
    # CreateAutoScalingGroup also lists the tag and PassRole permissions, which AWS checks only
    # when tags or a role are passed; requiring them all would deny calls AWS allows.
    found = r.authorized_actions_from([service("autoscaling", {"CreateAutoScalingGroup": [
        "autoscaling:CreateAutoScalingGroup", "autoscaling:CreateOrUpdateTags", "iam:PassRole"]})])
    assert found == {}


def test_an_operation_with_no_action_is_missing_data_not_a_free_call():
    assert r.authorized_actions_from([service("elasticbeanstalk", {"AbortEnvironmentUpdate": []})]) == {}


def test_an_action_of_another_name_in_another_namespace_is_not_vendored():
    # A lone iam:PassRole is the side permission, the operation's own action missing from the data.
    assert r.authorized_actions_from([service("transcribe", {"UpdateLanguageModel": ["iam:PassRole"]})]) == {}


def test_the_operations_own_name_in_another_namespace_is_the_operation_authorized_there():
    found = r.authorized_actions_from([
        service("iotjobsdata", {"StartCommandExecution": ["iot:StartCommandExecution"]}, ["DescribeJobExecution"]),
        service("opensearch", {"AddTags": ["es:AddTags"]}),
    ])
    assert found == {"iotjobsdata": {"StartCommandExecution": "iot:StartCommandExecution"},
                     "opensearch": {"AddTags": "es:AddTags"}}


def test_the_operations_own_name_in_another_namespace_is_left_alone_where_its_namespace_has_that_action():
    assert r.authorized_actions_from([service("svc", {"GetThing": ["other:GetThing"]}, ["GetThing"])]) == {}


def test_an_operation_whose_own_name_is_also_an_action_is_left_alone():
    found = r.authorized_actions_from([service(
        "glue", {"CreatePartitionIndex": ["glue:UpdateTable"]}, ["CreatePartitionIndex", "UpdateTable"])])
    assert found == {}


def test_a_name_differing_only_in_case_is_the_same_action():
    found = r.authorized_actions_from([service(
        "memorydb", {"DeleteACL": ["memorydb:DeleteAcl"]}, ["DeleteAcl"])])
    assert found == {}


def test_a_tagging_action_alone_is_a_side_permission():
    found = r.authorized_actions_from([service(
        "ec2", {"CreateCapacityReservationDateChangeQuote": ["ec2:CreateTags"]}, ["CreateTags"])])
    assert found == {}


def test_a_billing_console_permission_does_not_count():
    # The aws-portal actions gate the Billing console; the Budgets API is authorized by budgets alone.
    found = r.authorized_actions_from([service(
        "budgets", {"CreateNotification": ["aws-portal:ModifyBilling", "budgets:ModifyBudget"],
                    "DescribeBudgets": ["aws-portal:ViewBilling", "budgets:ViewBudget"]},
        ["ModifyBudget", "ViewBudget"]), BILLING_CONSOLE])
    assert found == {"budgets": {"CreateNotification": "budgets:ModifyBudget",
                                 "DescribeBudgets": "budgets:ViewBudget"}}


def test_a_console_permission_alone_is_no_action():
    assert r.authorized_actions_from([service("budgets", {"DescribeBudget": ["aws-portal:ViewBilling"]}),
                                      BILLING_CONSOLE]) == {}


def test_the_console_namespaces_are_those_the_reference_names_a_console():
    named = [BILLING_CONSOLE, {"Name": "support-console", "ServiceName": "Support Console"},
             {"Name": "consoleapp", "ServiceName": "Console Mobile App"},
             {"Name": "apiportal", "ServiceName": "API Portal"}, {"Name": "budgets"}]
    assert r.console_namespaces(named) == {"aws-portal", "support-console"}


def test_a_tagging_action_beside_one_other_is_the_tag_on_create_permission():
    found = r.authorized_actions_from([service(
        "budgets", {"CreateBudget": ["aws-portal:ModifyBilling", "budgets:ModifyBudget", "budgets:TagResource"]},
        ["ModifyBudget", "TagResource"]), BILLING_CONSOLE])
    assert found == {"budgets": {"CreateBudget": "budgets:ModifyBudget"}}


def test_a_tagging_action_beside_several_leaves_them_several():
    found = r.authorized_actions_from([service(
        "budgets", {"CreateBudget": ["budgets:ModifyBudget", "budgets:ViewBudget", "budgets:TagResource"]})])
    assert found == {}


def test_an_operation_named_for_no_action_is_the_one_of_its_actions_its_name_starts_with():
    # CloudFront's CreateDistributionWithTags is no IAM action: AWS checks cloudfront:CreateDistribution, and the
    # others it lists only for what the request adds (a connection group, a VPC origin, its tags).
    found = r.authorized_actions_from([service("cloudfront", {"CreateDistributionWithTags": [
        "cloudfront:CreateConnectionGroup", "cloudfront:CreateDistribution", "cloudfront:GetVpcOrigin",
        "cloudfront:TagResource"]}, ["CreateConnectionGroup", "CreateDistribution", "GetVpcOrigin", "TagResource"])])
    assert found == {"cloudfront": {"CreateDistributionWithTags": "cloudfront:CreateDistribution"}}


def bulk_put_items(*actions: str, **types: list[str]) -> list[dict]:
    """DynamoDB as the reference lists StartBulkPutItems, authorized as `actions`, each on its resource types."""
    of = {"BulkPutItems": ["table"], "StartBulkOperation": ["bulk-operation"], **types}
    return [{**service("dynamodb", {"StartBulkPutItems": [f"dynamodb:{action}" for action in actions]}),
             "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in kinds]}
                         for name, kinds in of.items()]}]


def test_an_operation_named_for_no_action_is_the_one_of_its_actions_its_name_ends_with():
    documents = bulk_put_items("BulkPutItems", "StartBulkOperation")
    assert r.authorized_actions_from(documents) == {"dynamodb": {"StartBulkPutItems": "dynamodb:BulkPutItems"}}
    assert r.authorized_actions_from([service("svc", {"Rebuild": ["svc:build", "svc:Other"]},
                                              ["build", "Other"])]) == {}


def test_starting_bulk_put_items_needs_what_the_guide_says_beside_the_action_it_is_checked_as():
    documents = bulk_put_items("BulkPutItems", "StartBulkOperation")
    source = r.load_required_permissions(r.DYNAMODB_REQUIRED_PERMISSIONS)
    renamed = r.authorized_actions_from(documents)
    needed = [{"action": "dynamodb:StartBulkOperation", "always": True, "types": ["bulk-operation"],
               "callerPolicyWhenChained": False}]
    assert r.bulk_companions(documents, source, renamed) == {"dynamodb": {"StartBulkPutItems": needed}}
    assert r._companion_source_holds("dynamodb", needed[0])
    assert not r._companion_source_holds("dynamodb", {**needed[0], "types": []})
    assert r.bulk_companions([service("dynamodb", {})], source, {}) == {}
    assert r.bulk_companions(documents, None, renamed) == {}


@pytest.mark.parametrize("documents, message", [
    (bulk_put_items("BulkPutItems", "StartBulkOperation", "PutItem", PutItem=["table"]), "but the reference lists"),
    (bulk_put_items("BulkPutItems", "StartBulkOperation", StartBulkOperation=["table"]), "not on every resource")])
def test_bulk_permissions_the_reference_does_not_bear_out_are_refused(documents, message):
    source = r.load_required_permissions(r.DYNAMODB_REQUIRED_PERMISSIONS)
    with pytest.raises(ValueError, match=message):
        r.bulk_companions(documents, source, {"dynamodb": {"StartBulkPutItems": "dynamodb:BulkPutItems"}})


def test_an_operation_the_reference_authorizes_as_others_and_nothing_maps_is_listed():
    documents = [BILLING_CONSOLE, service("svc", {
        "Mapped": ["svc:One"], "ByMethod": ["svc:POST"], "ByModel": ["svc:One"], "Versioned": ["svc:One", "svc:Two"],
        "Own": ["svc:One"], "Unlisted": [], "Elsewhere": ["other:Elsewhere", "other:Two"],
        "Tagged": ["svc:TagResource"], "Passed": ["iam:PassRole"], "Console": ["aws-portal:ViewBilling"],
        "New": ["svc:Two", "iam:PassRole"]}, ["One", "Two", "POST", "own", "TagResource"])]
    sections = {"authorizedActions": {"svc": {"Mapped": "svc:One"}}, "authorizedByMethod": {"svc": ["ByMethod"]},
                "authorizedByModel": {"svc": {"client": {"ByModel": "svc:One"}}},
                "versioned": {"svc": {"Versioned": {}}}, "perEntry": {}}
    assert r.unmapped_operations(documents, sections) == {"svc": {"New": ["iam:PassRole", "svc:Two"]}}



def test_an_action_matching_a_name_only_in_case_is_not_its_prefix():
    # API Gateway names its actions for HTTP verbs: PutIntegration lists apigateway:PUT beside others, which is no
    # prefix of its name.
    found = r.authorized_actions_from([service("apigateway", {"PutIntegration": [
        "apigateway:PUT", "apigateway:POST"]}, ["PUT", "POST"])])
    assert found == {}


def test_a_plural_of_an_action_is_not_named_for_it():
    # S3's DeleteObjects deletes several objects, each checked as s3:DeleteObject where it is deleted.
    found = r.authorized_actions_from([service("s3", {"DeleteObjects": [
        "s3:DeleteObject", "s3:DeleteObjectVersion"]}, ["DeleteObject", "DeleteObjectVersion"])])
    assert found == {}


def test_namespaces_and_operations_are_sorted():
    found = r.authorized_actions_from([
        service("sqs", {"SendMessageBatch": ["sqs:SendMessage"],
                        "DeleteMessageBatch": ["sqs:DeleteMessage"]}),
        service("dms", {"DescribeDataProviders": ["dms:ListDataProviders"]}),
    ])
    assert list(found) == ["dms", "sqs"]
    assert list(found["sqs"]) == ["DeleteMessageBatch", "SendMessageBatch"]


@pytest.mark.parametrize("namespace", [None, "", "Not A Namespace", 7])
def test_an_unusable_namespace_is_rejected(namespace):
    with pytest.raises(ValueError):
        r.authorized_actions_from([{"Name": namespace, "Operations": []}])


def test_an_operation_without_a_name_is_rejected():
    with pytest.raises(ValueError):
        r.authorized_actions_from([{"Name": "sqs", "Operations": [{"AuthorizedActions": []}]}])


@pytest.mark.parametrize("authorized", [
    [{"Service": "sqs", "Name": 7}],
    [{"Service": "sqs"}],
    [{"Service": None, "Name": "SendMessage"}],
    [None],
    ["sqs:SendMessage"],
    "sqs:SendMessage",
])
def test_an_authorized_action_record_of_the_wrong_shape_is_a_malformed_response(authorized):
    # Skipping it would vendor a map that silently lacks the operation.
    with pytest.raises(ValueError):
        r.authorized_actions_from([{"Name": "sqs", "Operations": [
            {"Name": "SendMessageBatch", "AuthorizedActions": authorized}]}])


def test_an_action_name_iam_would_not_accept_is_left_out_not_rejected():
    # AWS publishes this one for vpc-lattice; a well-formed record naming it keeps the operation's own name.
    found = r.authorized_actions_from([service(
        "vpc-lattice", {"AssociateServiceNetwork": ["vpc-lattice:AssociateViaAWSService-EventsAndStates"]})])
    assert found == {}


def with_sdk_clients(document: dict, *clients: str) -> dict:
    for operation in document["Operations"]:
        operation["SDK"] = [{"Name": client, "Method": "m", "Package": "Boto3"} for client in clients]
    return document


def test_an_operation_listed_for_several_sdk_clients_keeps_its_own_name():
    # S3 Control's GetPublicAccessBlock is the account's, which the one action given for both misses.
    shared = with_sdk_clients(service("s3", {"GetPublicAccessBlock": ["s3:GetBucketPublicAccessBlock"]}),
                              "s3", "s3control")
    assert r.authorized_actions_from([shared]) == {}

    single = with_sdk_clients(service("sqs", {"SendMessageBatch": ["sqs:SendMessage"]}), "sqs")
    assert r.authorized_actions_from([single]) == {"sqs": {"SendMessageBatch": "sqs:SendMessage"}}


def test_a_name_listed_twice_with_different_answers_keeps_its_own_name():
    found = r.authorized_actions_from([
        service("s3", {"GetPublicAccessBlock": ["s3:GetBucketPublicAccessBlock"]}),
        service("s3", {"GetPublicAccessBlock": ["s3:GetAccountPublicAccessBlock"]}),
    ])
    assert found == {}

    found = r.authorized_actions_from([
        service("s3", {"GetPublicAccessBlock": ["s3:GetBucketPublicAccessBlock"]}),
        service("s3", {"GetPublicAccessBlock": ["s3:GetBucketPublicAccessBlock", "iam:PassRole"]}),
    ])
    assert found == {}


def test_a_name_listed_twice_with_the_same_answer_is_kept():
    found = r.authorized_actions_from([
        service("sqs", {"SendMessageBatch": ["sqs:SendMessage"]}),
        service("sqs", {"SendMessageBatch": ["sqs:SendMessage"]}),
    ])
    assert found == {"sqs": {"SendMessageBatch": "sqs:SendMessage"}}


def test_a_malformed_sdk_list_is_a_malformed_response():
    document = service("sqs", {"SendMessageBatch": ["sqs:SendMessage"]})
    document["Operations"][0]["SDK"] = [None]
    with pytest.raises(ValueError):
        r.authorized_actions_from([document])


# --------------------------------------------------------------------------- #
# validate: the offline --check gate
# --------------------------------------------------------------------------- #
def anchored(extra: dict[str, dict[str, str]] | None = None) -> dict:
    document = r.build(ANCHOR_SERVICES, "a test", [])
    for namespace, operations in (extra or {}).items():
        document["authorizedActions"].setdefault(namespace, {}).update(operations)
    document["authorizedActions"] = {
        namespace: dict(sorted(operations.items()))
        for namespace, operations in sorted(document["authorizedActions"].items())}
    return document


def test_a_freshly_built_document_validates():
    assert r.validate(anchored(), []) == []


def test_an_action_in_another_namespace_is_rejected():
    problems = r.validate(anchored({"sqs": {"PurgeQueueBatch": "sns:Publish"}}), [])
    assert any("not an action of sqs" in problem for problem in problems)


def test_an_operation_mapped_to_its_own_name_under_another_namespace_validates():
    assert r.validate(anchored({"iotjobsdata": {"StartCommandExecution": "iot:StartCommandExecution"}}), []) == []


def test_an_operation_mapped_to_its_own_name_is_rejected():
    problems = r.validate(anchored({"sqs": {"Purgequeue": "sqs:PurgeQueue"}}), [])
    assert any("its own name" in problem for problem in problems)


def test_a_missing_anchor_is_rejected():
    document = anchored()
    del document["authorizedActions"]["sns"]
    assert any("sns:PublishBatch" in problem for problem in r.validate(document, []))


def test_an_anchor_mapped_elsewhere_is_rejected():
    document = anchored()
    document["authorizedActions"]["sqs"]["SendMessageBatch"] = "sqs:ReceiveMessage"
    assert any("sqs:SendMessageBatch" in problem for problem in r.validate(document, []))


def test_an_unsorted_namespace_map_is_rejected():
    document = anchored()
    document["authorizedActions"] = dict(reversed(list(document["authorizedActions"].items())))
    assert "authorizedActions is not sorted by namespace" in r.validate(document, [])


def test_an_empty_map_is_rejected():
    assert r.validate({"authorizedActions": {}}, []) == ["authorizedActions is missing or empty"]


# --------------------------------------------------------------------------- #
# verify_against: the online --verify gate
# --------------------------------------------------------------------------- #
def test_an_identical_map_verifies_clean():
    vendored = {"sqs": {"SendMessageBatch": "sqs:SendMessage"}}
    assert r.verify_against(vendored, vendored) == ([], [])


def test_a_claim_aws_does_not_make_fails():
    untrue, _ = r.verify_against({"sqs": {"SendMessageBatch": "sqs:SendMessageBatch"}},
                                 {"sqs": {"SendMessageBatch": "sqs:SendMessage"}})
    assert untrue == ["AWS does not authorize sqs:SendMessageBatch as sqs:SendMessageBatch "
                      "but as sqs:SendMessage"]


def test_an_entry_aws_no_longer_publishes_fails():
    untrue, _ = r.verify_against({"sqs": {"SendMessageBatch": "sqs:SendMessage"}}, {})
    assert untrue == ["AWS does not authorize sqs:SendMessageBatch as sqs:SendMessage"]


def test_an_entry_aws_has_added_is_reported_without_failing():
    untrue, added = r.verify_against({}, {"sns": {"PublishBatch": "sns:Publish"}})
    assert untrue == []
    assert added == ["sns:PublishBatch -> sns:Publish"]


# --------------------------------------------------------------------------- #
# main: the file round trip
# --------------------------------------------------------------------------- #
def test_generating_from_saved_files_writes_a_file_check_accepts(tmp_path):
    sources = tmp_path / "reference"
    sources.mkdir()
    for document in ANCHOR_SERVICES:
        (sources / f"{document['Name']}.json").write_text(json.dumps(document), encoding="utf-8")
    output = tmp_path / "iam-authorized-actions.json"
    routes = no_routes(tmp_path)
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", routes]) == 0
    assert r.main(["--check", "--output", str(output), "--routes", routes]) == 0
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 0


def test_the_online_verification_imports_each_fetcher_before_it_compares_its_source():
    # The other verifications here read saved documents, so none of them gets to the pages the fetchers read.
    main = ast.parse(inspect.getsource(r.main))
    imported = {alias.name: node.lineno for node in ast.walk(main) if isinstance(node, ast.Import)
                for alias in node.names}
    late = {node.id for node in ast.walk(main) if isinstance(node, ast.Name) and node.id.startswith("fetch_")
            and node.lineno < imported.get(node.id, sys.maxsize)}
    assert late <= set(vars(r)), "used before main imports it"


def test_verification_fails_where_the_reference_no_longer_lists_the_operation_a_post_is_served_as(tmp_path, monkeypatch,
                                                                                                capsys):
    sources = saved_sources(tmp_path, ANCHOR_SERVICES)
    output = tmp_path / "iam-authorized-actions.json"
    routes = no_routes(tmp_path)
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", routes]) == 0

    def unlisted(documents, source):
        raise ValueError("the Service Reference's s3 document does not list PutObject")

    monkeypatch.setattr(r, "post_object_fields", unlisted)
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 1
    assert "does not list PutObject" in capsys.readouterr().err

def test_verification_reads_the_companions_from_the_sources_generation_reads(tmp_path):
    # An API Gateway update patching its policy needs UpdateRestApiPolicy, from the vendored API Gateway sources and
    # botocore's own model; the file generated with it must verify against the same reference.
    rest_api = {"Name": "apigateway",
                "Actions": [{"Name": "PATCH", "Resources": [{"Name": "RestApi"}]},
                            {"Name": "UpdateRestApiPolicy", "Resources": [{"Name": "RestApi"}]}],
                "Operations": [{"Name": "UpdateRestApi",
                                "AuthorizedActions": [{"Service": "apigateway", "Name": "PATCH"},
                                                      {"Service": "apigateway", "Name": "UpdateRestApiPolicy"}],
                                "SDK": [{"Name": "apigateway", "Method": "update_rest_api", "Package": "Boto3"}]}]}
    sources = saved_sources(tmp_path, ANCHOR_SERVICES + [rest_api])
    output = tmp_path / "iam-authorized-actions.json"
    routes = no_routes(tmp_path)
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", routes]) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["companions"]["apigateway"]["UpdateRestApi"] == [
        {"action": "apigateway:UpdateRestApiPolicy", "member": "patchOperations[path=/policy].op",
         "callerPolicyWhenChained": False}]
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 0


def no_routes(tmp_path) -> str:
    """A routes file reading no scope's routes."""
    routes = tmp_path / "rest-routes.json"
    routes.write_text(json.dumps({"models": {}}), encoding="utf-8")
    return str(routes)


def saved_sources(tmp_path, documents: list[dict]):
    sources = tmp_path / "reference"
    sources.mkdir()
    for index, document in enumerate(documents):
        (sources / f"{index}-{document['Name']}.json").write_text(json.dumps(document), encoding="utf-8")
    return sources


MALFORMED = {"Name": "sqs", "Operations": [
    {"Name": "ChangeMessageVisibilityBatch", "AuthorizedActions": [{"Service": "sqs", "Name": 7}]}]}


def test_a_malformed_record_makes_generation_write_nothing(tmp_path):
    sources = saved_sources(tmp_path, ANCHOR_SERVICES + [MALFORMED])
    output = tmp_path / "iam-authorized-actions.json"
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", no_routes(tmp_path)]) == 2
    assert not output.exists()


def test_make_reports_invalid_source_without_claiming_an_outage_or_drift(tmp_path):
    sources = saved_sources(tmp_path, [MALFORMED])
    python = tmp_path / "python"
    python.write_text(f'#!/bin/sh\nexec {shlex.quote(sys.executable)} "$@" --source-dir {shlex.quote(str(sources))}\n')
    python.chmod(0o700)
    result = subprocess.run(
        ["make", "--no-print-directory", "iam-authorized-actions-verify", f"PYTHON={python}"],
        cwd=r.REPO_ROOT, text=True, capture_output=True,
    )
    assert result.returncode != 0
    assert "sqs:ChangeMessageVisibilityBatch: 'AuthorizedActions' is not a list" in result.stderr
    output = result.stdout + result.stderr
    assert "could not reach" not in output
    assert "iam-authorized-actions-sync" not in output


def test_verify_reports_a_malformed_record_as_an_unreadable_reference(tmp_path):
    # Status 2 tells CI the reference could not be read, rather than that the vendored map is wrong.
    output = tmp_path / "iam-authorized-actions.json"
    assert r.main(["--source-dir", str(saved_sources(tmp_path, ANCHOR_SERVICES)), "--output", str(output),
                   "--routes", no_routes(tmp_path)]) == 0
    malformed = tmp_path / "malformed"
    malformed.mkdir()
    (malformed / "sqs.json").write_text(json.dumps({"Name": "sqs", "Operations": [
        {"Name": "SendMessageBatch", "AuthorizedActions": [None]}]}), encoding="utf-8")
    assert r.main(["--verify", "--source-dir", str(malformed), "--output", str(output)]) == 2


# --------------------------------------------------------------------------- #
# actionsWithoutResourceTypes: the actions a route no rule maps may be checked as
# --------------------------------------------------------------------------- #
def typed(namespace: str, actions: dict[str, list[str]]) -> dict:
    """A reference document whose actions act on the resource types given."""
    return {"Name": namespace, "Operations": [],
            "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in kinds]}
                        for name, kinds in actions.items()]}


ROUTES = {"models": {"svc": {"credentialScope": "svc"}, "svc-v2": {"credentialScope": "svc"},
                     "other": {"credentialScope": "other"}}}


def test_the_routed_scopes_are_every_models():
    assert r.routed_namespaces(ROUTES) == ["other", "svc"]


def test_each_routed_scope_lists_its_actions_of_no_resource_type():
    documents = [typed("svc", {"ListThings": [], "GetThing": ["thing"], "CreateThing": ["thing", "tag"]}),
                 typed("other", {"GetOther": ["other"]}), typed("unrouted", {"ListUnrouted": []})]
    assert r.actions_without_resource_types(documents, ["other", "svc"]) == {"other": [], "svc": ["ListThings"]}
    built = r.build(ANCHOR_SERVICES + documents, "a test", ["other", "svc"])
    assert built["actionsWithoutResourceTypes"] == {"other": [], "svc": ["ListThings"]}
    assert r.validate(built, ["other", "svc"]) == []


def test_a_routed_scope_the_reference_does_not_have_is_an_error():
    with pytest.raises(ValueError, match="no namespace svc"):
        r.actions_without_resource_types([typed("other", {})], ["other", "svc"])


def test_the_listed_scopes_must_be_the_routed_ones_each_sorted():
    document = r.build(ANCHOR_SERVICES + [typed("svc", {"ListThings": [], "ListMore": []})], "a test", ["svc"])
    assert r.validate(document, ["svc"]) == []
    assert any("not the scopes rest-routes.json reads" in problem for problem in r.validate(document, ["other", "svc"]))
    document["actionsWithoutResourceTypes"]["svc"].reverse()
    assert "actionsWithoutResourceTypes.svc is not sorted, or repeats an action" in r.validate(document, ["svc"])
    del document["actionsWithoutResourceTypes"]
    assert "actionsWithoutResourceTypes is missing" in r.validate(document, ["svc"])


def test_verify_fails_on_a_listed_action_aws_gives_a_resource_type_and_reports_one_it_added():
    untrue, added = r.verify_unscoped_against({"svc": ["GetThing", "ListThings"]},
                                              {"svc": ["ListThings", "ListMore"]})
    assert untrue == ["AWS gives svc:GetThing a resource type, or no longer has it"]
    assert added == ["svc:ListMore"]
    assert r.verify_unscoped_against({"svc": ["ListThings"]}, {"svc": ["ListThings"]}) == ([], [])


def test_the_round_trip_lists_the_routed_scopes_actions(tmp_path):
    documents = ANCHOR_SERVICES + [typed("svc", {"ListThings": [], "GetThing": ["thing"]}), typed("other", {})]
    sources = saved_sources(tmp_path, documents)
    routes = tmp_path / "rest-routes.json"
    routes.write_text(json.dumps(ROUTES), encoding="utf-8")
    output = tmp_path / "iam-authorized-actions.json"
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", str(routes)]) == 0
    assert json.loads(output.read_text())["actionsWithoutResourceTypes"] == {"other": [], "svc": ["ListThings"]}
    assert r.main(["--check", "--output", str(output), "--routes", str(routes)]) == 0
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output)]) == 0
    (tmp_path / "later").mkdir()
    given = saved_sources(tmp_path / "later", ANCHOR_SERVICES + [typed("svc", {"ListThings": ["thing"]}),
                                                                 typed("other", {})])
    assert r.main(["--verify", "--source-dir", str(given), "--output", str(output)]) == 1


# --------------------------------------------------------------------------- #
# authorizedByMethod: the operations checked as the action their route's method names
# --------------------------------------------------------------------------- #
def by_method_service(operations: dict[str, list[str]], sdks: dict[str, list[str]] | None = None) -> dict:
    """An API Gateway-like reference document: its methods are actions, beside actions of their own names."""
    document = service("api", operations, ["GET", "POST", "PUT", "PATCH", "DELETE", "UpdatePolicy", "CreatePortal"])
    for operation in document["Operations"]:
        operation["SDK"] = [{"Name": name} for name in (sdks or {}).get(operation["Name"], ["api"])]
    return document


METHOD_ROUTES = {"models": {
    "api": {"credentialScope": "api", "operations": {
        "TagResource": {"method": "PUT", "requestUri": "/tags/{arn+}",
                        "alternatives": [{"method": "POST", "requestUri": "/tags", "located": {"arn": "body"}}]},
        "GetStage": {"method": "GET", "requestUri": "/apis/{id}/stages/{name}"},
        "CreateApi": {"method": "POST", "requestUri": "/apis"},
        "CreatePortal": {"method": "POST", "requestUri": "/portals"}}},
    "api-v2": {"credentialScope": "api", "operations": {
        "TagResource": {"method": "POST", "requestUri": "/v2/tags/{arn+}"},
        "GetStage": {"method": "GET", "requestUri": "/v2/apis/{id}/stages/{name}"}}}}}


def test_the_route_methods_are_each_routed_operations_alternatives_included():
    assert r.route_methods(METHOD_ROUTES) == {"api": {
        "CreateApi": ["POST"], "CreatePortal": ["POST"], "GetStage": ["GET"], "TagResource": ["POST", "PUT"]}}


def test_an_operation_listing_the_action_of_each_of_its_routes_methods_is_authorized_by_method():
    # TagResource is a PUT in one model and a POST in the other, and lists both beside the resource's PATCH;
    # GetStage, listed for two SDK clients, is no single action, but each client's route is a GET.
    documents = [by_method_service({"TagResource": ["api:PATCH", "api:POST", "api:PUT"],
                                    "GetStage": ["api:GET"],
                                    "CreateApi": ["api:POST", "api:UpdatePolicy", "iam:PassRole"]},
                                   {"GetStage": ["api", "apiv2"]})]
    methods = r.route_methods(METHOD_ROUTES)
    assert r.authorized_by_method(documents, methods, r.authorized_actions_from(documents)) == {
        "api": ["CreateApi", "GetStage", "TagResource"]}


def test_an_operation_missing_the_action_of_one_of_its_routes_methods_keeps_its_own_name():
    documents = [by_method_service({"TagResource": ["api:PATCH", "api:PUT"], "GetStage": ["api:GET"]},
                                   {"GetStage": ["api", "apiv2"]})]
    assert r.authorized_by_method(documents, r.route_methods(METHOD_ROUTES), {}) == {"api": ["GetStage"]}


def test_an_operation_with_an_action_of_its_own_name_keeps_it():
    documents = [by_method_service({"CreatePortal": ["api:CreatePortal", "api:POST"]})]
    assert r.authorized_by_method(documents, r.route_methods(METHOD_ROUTES), {}) == {}


def test_an_operation_the_one_action_shape_names_is_not_also_authorized_by_method():
    documents = [by_method_service({"CreateApi": ["api:POST"]})]
    renamed = r.authorized_actions_from(documents)
    assert renamed == {"api": {"CreateApi": "api:POST"}}
    assert r.authorized_by_method(documents, r.route_methods(METHOD_ROUTES), renamed) == {}


def test_an_operation_listed_twice_must_list_its_methods_both_times():
    documents = [by_method_service({"CreateApi": ["api:POST", "iam:PassRole"]})]
    documents[0]["Operations"].append({"Name": "CreateApi", "AuthorizedActions": [{"Service": "api", "Name": "PUT"}]})
    assert r.authorized_by_method(documents, r.route_methods(METHOD_ROUTES), {}) == {}


def test_a_scope_authorized_by_method_the_reference_does_not_have_is_an_error():
    with pytest.raises(ValueError, match="no namespace api"):
        r.authorized_by_method([typed("other", {})], r.route_methods(METHOD_ROUTES), {})


def test_the_operations_authorized_by_method_must_be_routed_sorted_and_named_once():
    documents = ANCHOR_SERVICES + [by_method_service({"TagResource": ["api:POST", "api:PUT"]}), typed("other", {})]
    methods = r.route_methods(METHOD_ROUTES)
    document = r.build(documents, "a test", ["api"], methods)
    assert document["authorizedByMethod"] == {"api": ["TagResource"]}
    assert r.validate(document, ["api"], methods) == []
    assert "authorizedByMethod lists api, a scope rest-routes.json reads no routes for" in r.validate(document, [])
    document["authorizedByMethod"]["api"] = ["TagResource", "Missing"]
    problems = r.validate(document, ["api"], methods)
    assert "authorizedByMethod.api is not sorted, or repeats an operation" in problems
    assert "authorizedByMethod lists api:Missing, which no route of api serves" in problems
    document["authorizedByMethod"]["api"] = ["TagResource"]
    document["authorizedActions"]["api"] = {"TagResource": "api:PUT"}
    document["authorizedActions"] = dict(sorted(document["authorizedActions"].items()))
    assert "api:TagResource is authorized by method and as api:PUT" in r.validate(document, ["api"], methods)
    document["authorizedByMethod"] = {"api": []}
    assert "authorizedByMethod.api is not a list of operation names" in r.validate(document, ["api"], methods)
    del document["authorizedByMethod"]
    assert "authorizedByMethod is missing" in r.validate(document, ["api"], methods)


def test_verify_fails_on_an_operation_aws_no_longer_authorizes_by_method_and_reports_one_it_added():
    untrue, added = r.verify_by_method_against({"api": ["CreateApi", "TagResource"]}, {"api": ["GetStage", "TagResource"]})
    assert untrue == ["AWS no longer authorizes api:CreateApi by the methods of its routes"]
    assert added == ["api:GetStage by method"]
    assert r.verify_by_method_against({"api": ["TagResource"]}, {"api": ["TagResource"]}) == ([], [])


def test_the_round_trip_lists_the_operations_authorized_by_method(tmp_path):
    reference = by_method_service({"TagResource": ["api:PATCH", "api:POST", "api:PUT"], "GetStage": ["api:GET"]},
                                  {"GetStage": ["api", "apiv2"]})
    sources = saved_sources(tmp_path, ANCHOR_SERVICES + [reference])
    routes = tmp_path / "rest-routes.json"
    routes.write_text(json.dumps(METHOD_ROUTES), encoding="utf-8")
    output = tmp_path / "iam-authorized-actions.json"
    assert r.main(["--source-dir", str(sources), "--output", str(output), "--routes", str(routes)]) == 0
    assert json.loads(output.read_text())["authorizedByMethod"] == {"api": ["GetStage", "TagResource"]}
    assert r.main(["--check", "--output", str(output), "--routes", str(routes)]) == 0
    assert r.main(["--verify", "--source-dir", str(sources), "--output", str(output), "--routes", str(routes)]) == 0
    (tmp_path / "later").mkdir()
    later = by_method_service({"TagResource": ["api:PATCH", "api:PUT"], "GetStage": ["api:GET"]},
                              {"GetStage": ["api", "apiv2"]})
    given = saved_sources(tmp_path / "later", ANCHOR_SERVICES + [later])
    assert r.main(["--verify", "--source-dir", str(given), "--output", str(output), "--routes", str(routes)]) == 1


# --------------------------------------------------------------------------- #
# The S3 user guide's required actions, the namesake client and spellings
# --------------------------------------------------------------------------- #
S3_MODELS = {
    "s3": {"credentialScope": "s3", "operations": {
        "GetPublicAccessBlock": {"method": "GET", "requestUri": "/{Bucket}?publicAccessBlock"},
        "PutPublicAccessBlock": {"method": "PUT", "requestUri": "/{Bucket}?publicAccessBlock"}}},
    "s3control": {"credentialScope": "s3", "operations": {
        "GetPublicAccessBlock": {"method": "GET", "requestUri": "/v20180820/configuration/publicAccessBlock"},
        "PutPublicAccessBlock": {"method": "PUT", "requestUri": "/v20180820/configuration/publicAccessBlock"},
        "GetAccessPointPolicy": {"method": "GET", "requestUri": "/v20180820/accesspoint/{name}/policy"}}},
}
VERSION_SENTENCES = {
    "s3:GetObject": "Required if you want to get an object without specifying versionId in the request.",
    "s3:GetObjectVersion": "Required if you want to get a specific version of an object by specifying versionId "
                           "in the request.",
}
S3_PAGE = {
    "ListObjectsV2": {"section": "Bucket operations and permissions", "required": ["s3:ListBucket"]},
    "CopyObject": {"section": "Object operations and permissions", "required": ["s3:PutObject"],
                   "either": {"actions": ["s3:GetObject", "s3:GetObjectVersion"], "sentences": VERSION_SENTENCES}},
    "GetObject": {"section": "Object operations and permissions",
                  "either": {"actions": ["s3:GetObject", "s3:GetObjectVersion"], "sentences": VERSION_SENTENCES}},
    "GetPublicAccessBlock (Bucket-level)": {"section": "Bucket operations and permissions",
                                            "required": ["s3:GetBucketPublicAccessBlock"]},
    "PutPublicAccessBlock (Account-level)": {"section": "Account operations and permissions",
                                             "required": ["s3:PutAccountPublicAccessBlock"]},
    # The page's own error: S3 Control's account-level GetPublicAccessBlock, headed as another operation.
    "GetAccessPointPolicy (Account-level)": {"section": "Account operations and permissions",
                                             "required": ["s3:GetAccountPublicAccessBlock"]},
    # A row several operations share is not one operation's.
    "CreateStorageLensGroup, TagResource": {"section": "Account operations and permissions",
                                            "required": ["s3:CreateStorageLensGroup", "s3:TagResource"]},
}
# The query parameters botocore gives each operation's request (`s3_query_parameters`).
S3_QUERY = {"GetObject": ["partNumber", "versionId"], "HeadObject": ["partNumber", "versionId"], "CopyObject": [],
            "DeleteObjects": [],
            **{operation: ["versionId"] for operation in (
                "GetObjectAnnotation", "PutObjectAnnotation", "DeleteObjectAnnotation", "ListObjectAnnotations")}}


def test_the_s3_user_guide_gives_an_operation_its_one_required_action():
    actions, _, _ = r.s3_required(S3_PAGE, S3_MODELS, S3_QUERY)
    assert actions == {"CopyObject": "s3:PutObject", "ListObjectsV2": "s3:ListBucket"}


def test_an_operation_both_models_have_takes_the_pages_action_for_one_models_requests():
    _, by_model, _ = r.s3_required(S3_PAGE, S3_MODELS, S3_QUERY)
    # The Account-level row is S3 Control's, any other S3's. GetAccessPointPolicy is S3 Control's alone, so its level
    # tells nothing apart; the measured entry gives the account-level GetPublicAccessBlock the page mislabels.
    assert by_model == {"s3": {
        "s3": {"GetPublicAccessBlock": "s3:GetBucketPublicAccessBlock"},
        "s3control": {"GetPublicAccessBlock": "s3:GetAccountPublicAccessBlock",
                      "PutPublicAccessBlock": "s3:PutAccountPublicAccessBlock"}}}


def test_an_either_row_is_a_choice_by_the_parameter_its_sentences_name_unless_the_operation_requires_its_own():
    _, _, versioned = r.s3_required(S3_PAGE, S3_MODELS, S3_QUERY)
    assert versioned["s3"]["GetObject"] == {"parameter": "versionId", "without": "s3:GetObject",
                                            "with": "s3:GetObjectVersion"}
    # CopyObject's own action is s3:PutObject; its Either is about the source it copies.
    assert "CopyObject" not in versioned["s3"]
    assert versioned["s3"]["GetObjectAnnotation"]["with"] == "s3:GetObjectVersionAnnotation"
    # The page has no row for HeadObject, whose own reference page asks for the same two permissions.
    assert versioned["s3"]["HeadObject"] == versioned["s3"]["GetObject"]


def test_a_version_choice_is_read_only_where_botocore_gives_its_parameter_in_the_query():
    deletes = {"section": "Object operations and permissions",
               "either": {"actions": ["s3:DeleteObject", "s3:DeleteObjectVersion"], "sentences": {
                   "s3:DeleteObject": "Required if you want to remove an object without specifying versionId in the "
                                      "request.",
                   "s3:DeleteObjectVersion": "Required if you want to remove a specific version of an object by "
                                             "specifying versionId in the request."}}}
    # DeleteObjects names each version in its body, so a request's query never says which it deletes.
    _, _, versioned = r.s3_required({**S3_PAGE, "DeleteObjects": deletes}, S3_MODELS, S3_QUERY)
    assert "DeleteObjects" not in versioned["s3"]
    assert "GetObject" in versioned["s3"]


def test_every_version_choice_is_listed_wherever_the_request_names_the_version():
    deletes = {"section": "Object operations and permissions",
               "either": {"actions": ["s3:DeleteObject", "s3:DeleteObjectVersion"], "sentences": {
                   "s3:DeleteObject": "Required if you want to remove an object without specifying versionId in the "
                                      "request.",
                   "s3:DeleteObjectVersion": "Required if you want to remove a specific version of an object by "
                                             "specifying versionId in the request."}}}
    choices = r.s3_version_choices({**S3_PAGE, "DeleteObjects": deletes})
    # DeleteObjects names its versions in its body, so it has no query choice, but its choice is still the page's.
    assert choices["DeleteObjects"] == {"parameter": "versionId", "without": "s3:DeleteObject",
                                        "with": "s3:DeleteObjectVersion"}
    assert choices["GetObject"]["with"] == "s3:GetObjectVersion"
    # CopyObject requires an action of its own, so its Either row is about its source, not its version.
    assert "CopyObject" not in choices


def test_a_measured_version_choice_by_a_parameter_botocore_gives_no_query_is_refused():
    with pytest.raises(ValueError):
        r.s3_required(S3_PAGE, S3_MODELS, {**S3_QUERY, "GetObjectAnnotation": []})


def test_an_account_level_row_whose_s3_control_route_names_a_resource_is_refused():
    named = {**S3_MODELS, "s3control": {"credentialScope": "s3", "operations": {
        **S3_MODELS["s3control"]["operations"],
        "PutPublicAccessBlock": {"method": "PUT", "requestUri": "/v20180820/bucket/{name}/publicAccessBlock"}}}}
    with pytest.raises(ValueError):
        r.s3_required(S3_PAGE, named, S3_QUERY)


def test_the_query_parameters_are_read_from_botocores_s3_model(tmp_path):
    directory = tmp_path / "s3" / "2006-03-01"
    directory.mkdir(parents=True)
    (directory / "service-2.json").write_text(json.dumps({
        "operations": {"GetObject": {"input": {"shape": "GetObjectRequest"}},
                       "DeleteObjects": {"input": {"shape": "DeleteObjectsRequest"}}},
        "shapes": {"GetObjectRequest": {"members": {
                       "Bucket": {"location": "uri", "locationName": "Bucket"},
                       "VersionId": {"location": "querystring", "locationName": "versionId"}}},
                   "DeleteObjectsRequest": {"members": {"Delete": {"locationName": "Delete"}}}}}), encoding="utf-8")
    assert r.s3_query_parameters(tmp_path) == {"GetObject": ["versionId"], "DeleteObjects": []}


def test_the_vendored_sections_are_assembled_in_one_place():
    s3 = with_sdk_clients(service("s3", {"GetObject": ["s3:GetObject", "s3:GetObjectVersion"]},
                                  ["GetObject", "GetObjectVersion"]), "s3", "s3control")
    memorydb = service("memorydb", {"CreateACL": ["memorydb:CreateAcl"]}, ["CreateAcl"])
    sections = r.vendored_sections([s3, memorydb], S3_PAGE, S3_MODELS, S3_QUERY, {})
    assert set(sections) == {"authorizedByModel", "versioned", "spellings"}
    assert sections["versioned"]["s3"]["GetObject"]["with"] == "s3:GetObjectVersion"
    assert sections["authorizedByModel"]["s3"]["s3control"]["PutPublicAccessBlock"] == "s3:PutAccountPublicAccessBlock"
    assert sections["spellings"] == {"memorydb": {"CreateACL": "memorydb:CreateAcl"}}
    # A rename already gives the spelling, so the section does not repeat it.
    assert r.vendored_sections([memorydb], S3_PAGE, S3_MODELS, S3_QUERY,
                               {"memorydb": {"CreateACL": "memorydb:CreateAcl"}})["spellings"] == {"memorydb": {}}


def test_a_measured_entry_with_no_link_or_one_the_page_gives_is_refused(monkeypatch):
    with pytest.raises(ValueError):
        r.s3_required({**S3_PAGE, "GetPublicAccessBlock (Account-level)": {
            "section": "Account operations and permissions", "required": ["s3:GetAccountPublicAccessBlock"]}},
            S3_MODELS, S3_QUERY)
    monkeypatch.setattr(r, "MEASURED_BY_MODEL", {("s3", "s3control", "GetPublicAccessBlock"): (
        "s3:GetAccountPublicAccessBlock", "the actions table says so")})
    with pytest.raises(ValueError):
        r.s3_required(S3_PAGE, S3_MODELS, S3_QUERY)


def test_the_page_answers_an_s3_operation_the_reference_does_not_and_a_disagreement_fails():
    s3 = service("s3", {"ListObjectsV2": ["s3:ListBucket", "s3:GetObjectAcl"], "CopyObject": ["s3:PutObject"]},
                 ["ListBucket", "GetObjectAcl", "PutObject"])
    assert r.authorized_actions([s3], S3_PAGE, S3_MODELS, S3_QUERY) == {
        "s3": {"CopyObject": "s3:PutObject", "ListObjectsV2": "s3:ListBucket"}}
    disagreeing = service("s3", {"ListObjectsV2": ["s3:GetObjectAcl"]}, ["ListBucket", "GetObjectAcl"])
    # An operation both models have is answered for S3's requests alone, not in the map every model's request reads.
    shared = service("s3", {"GetPublicAccessBlock": ["s3:GetBucketPublicAccessBlock"]}, ["GetBucketPublicAccessBlock"])
    assert r.authorized_actions([with_sdk_clients(shared, "s3", "s3control")], S3_PAGE, S3_MODELS, S3_QUERY) == {}
    with pytest.raises(ValueError):
        r.authorized_actions([disagreeing], S3_PAGE, S3_MODELS, S3_QUERY)
    # References without S3's read nothing of the page. (Bedrock's inference operations, which the reference lists
    # with bedrock:ApplyGuardrail beside their action, are answered by their API reference pages either way.)
    assert r.authorized_actions(ANCHOR_SERVICES, S3_PAGE, S3_MODELS, S3_QUERY) == r.authorized_actions(ANCHOR_SERVICES)


def test_the_namesake_client_takes_the_one_answer_of_an_operation_several_clients_list():
    lifecycle = with_sdk_clients(service("s3", {"GetBucketLifecycleConfiguration": [
        "s3:GetLifecycleConfiguration", "s3express:GetLifecycleConfiguration"]}, ["GetLifecycleConfiguration"]),
        "s3", "s3control")
    assert r.namesake_by_model([lifecycle], {"s3", "s3control"}) == {
        "s3": {"s3": {"GetBucketLifecycleConfiguration": "s3:GetLifecycleConfiguration"}}}
    # A client whose routes are not vendored cannot be told from its request's route.
    assert r.namesake_by_model([lifecycle], {"s3"}) == {}


def test_an_action_spelled_otherwise_than_its_operation_keeps_the_references_spelling():
    memorydb = service("memorydb", {"CreateACL": ["memorydb:CreateAcl"], "CreateCluster": ["memorydb:CreateCluster"]},
                       ["CreateAcl", "CreateCluster"])
    assert r.spellings([memorydb]) == {"memorydb": {"CreateACL": "memorydb:CreateAcl"}}


def test_the_new_sections_are_built_only_for_references_with_s3_and_validated():
    document = r.build(ANCHOR_SERVICES, "a test", [], page=S3_PAGE, models=S3_MODELS)
    assert document["authorizedByModel"] == {} and document["versioned"] == {}
    assert r.validate(document, []) == []
    broken = dict(document, authorizedByModel={"s3": {"s3control": {"GetPublicAccessBlock": "sqs:SendMessage"}}},
                  versioned={"s3": {"GetObject": {"parameter": "versionId", "without": "s3:GetObject"}}},
                  spellings={"memorydb": {"CreateACL": "memorydb:CreateCluster"}})
    problems = r.validate(broken, [])
    assert any("authorizedByModel" in problem for problem in problems)
    assert any("versioned" in problem for problem in problems)
    assert any("spellings" in problem for problem in problems)


# --------------------------------------------------------------------------- #
# companions: an action an operation needs only when it sets a value
# --------------------------------------------------------------------------- #
SOURCE_IDENTITY = {
    "keys": [{"operation": "AssumeRole", "member": "SourceIdentity", "key": "sts:SourceIdentity"}],
    "permission": {"action": "sts:SetSourceIdentity", "chaining": "When you assume a role with another role, ..."},
    "sessionKey": {"key": "aws:SourceIdentity"},
}
STS = service("sts", {"AssumeRole": ["sts:AssumeRole", "sts:SetContext", "sts:SetSourceIdentity", "sts:TagSession"],
                      "AssumeRoleWithSAML": []},
              ["AssumeRole", "SetSourceIdentity", "TagSession"])
STS_REQUESTS = {"sts": {"AssumeRole": {"RoleArn", "RoleSessionName", "SourceIdentity"}}}


def test_the_action_the_page_names_and_the_reference_lists_is_the_operations_companion():
    assert r.companions([STS], SOURCE_IDENTITY, STS_REQUESTS) == {"sts": {"AssumeRole": [
        {"action": "sts:SetSourceIdentity", "member": "SourceIdentity", "carried": "aws:SourceIdentity",
         "callerPolicyWhenChained": True}]}}
    # One STS document, with the anchors' action of STS beside AssumeRole's, which acts on a role.
    actions = [{**action, "Resources": [{"Name": "role"}]} if action["Name"] == "AssumeRole" else action
               for action in STS["Actions"]]
    sts = {**STS, "Actions": actions + STS_BEARER["Actions"], "Resources": STS_BEARER["Resources"]}
    document = r.build([sts, *(service for service in ANCHOR_SERVICES if service["Name"] != "sts")], "a test", [],
                       source_identity=SOURCE_IDENTITY, requests=STS_REQUESTS)
    assert document["companions"]["sts"]["AssumeRole"][0]["action"] == "sts:SetSourceIdentity"
    assert r.validate(document, []) == []


def test_no_page_or_an_action_the_reference_does_not_list_gives_no_companion():
    assert r.companions([STS], None) == {}
    unlisted = service("sts", {"AssumeRole": ["sts:AssumeRole", "sts:TagSession"]}, ["AssumeRole"])
    assert r.companions([unlisted], SOURCE_IDENTITY, STS_REQUESTS) == {}


def test_a_member_botocore_does_not_give_the_operation_is_refused():
    with pytest.raises(ValueError, match="no request member SourceIdentity"):
        r.companions([STS], SOURCE_IDENTITY, {"sts": {"AssumeRole": {"RoleArn"}}})


@pytest.mark.parametrize("companion", [
    {"action": "iam:PassRole", "member": "SourceIdentity", "carried": "aws:SourceIdentity",
     "callerPolicyWhenChained": True},
    {"action": "sts:SetSourceIdentity", "member": "Source.Identity", "carried": "aws:SourceIdentity",
     "callerPolicyWhenChained": True},
    {"action": "sts:SetSourceIdentity", "member": "SourceIdentity", "carried": "sts:SourceIdentity",
     "callerPolicyWhenChained": True},
    {"action": "sts:SetSourceIdentity", "member": "SourceIdentity", "carried": "aws:SourceIdentity",
     "callerPolicyWhenChained": "yes"},
    {"action": "sts:SetSourceIdentity", "member": "SourceIdentity", "carried": "aws:SourceIdentity"},
])
def test_a_malformed_companion_is_rejected(companion):
    document = anchored()
    document["companions"] = {"sts": {"AssumeRole": [companion]}}
    assert any("companions sts:AssumeRole" in problem for problem in r.validate(document, []))


REQUIRED = {"required": [
    {"operation": "BatchGetSecretValue", "permissions": [
        {"action": "secretsmanager:BatchGetSecretValue"},
        {"action": "secretsmanager:GetSecretValue", "each": "secret"},
        {"action": "secretsmanager:ListSecrets", "when": "filters"}]},
    {"operation": "CreateSecret", "permissions": [
        {"action": "secretsmanager:CreateSecret"},
        {"action": "secretsmanager:TagResource", "when": "tags"},
        {"action": "secretsmanager:ReplicateSecretToRegions", "when": "add replica Regions"},
        {"action": "secretsmanager:PutResourcePolicy", "when": "create a cross-account replica secret"}]}]}
SECRETS = service("secretsmanager", {
    "BatchGetSecretValue": ["secretsmanager:BatchGetSecretValue", "secretsmanager:GetSecretValue",
                            "secretsmanager:ListSecrets"],
    "CreateSecret": ["secretsmanager:CreateSecret", "secretsmanager:PutResourcePolicy",
                     "secretsmanager:ReplicateSecretToRegions", "secretsmanager:TagResource"]},
    ["BatchGetSecretValue", "CreateSecret", "GetSecretValue", "ListSecrets", "PutResourcePolicy",
     "ReplicateSecretToRegions"])
SECRETS["Actions"].append({"Name": "TagResource", "Annotations": {"Properties": {"IsTaggingOnly": True}}})
SECRET_REQUESTS = {"secretsmanager": {"BatchGetSecretValue": {"Filters", "SecretIdList"},
                                      "CreateSecret": {"AddReplicaRegions", "CrossAccountPrimaryARN", "Name", "Tags"}}}


def test_a_required_permission_needed_when_the_request_does_something_is_a_companion_of_the_member_named():
    # The words name the member as the generators' names go: filters is Filters, add replica Regions
    # AddReplicaRegions. Tagging is the tag-on-create table's, and words naming no member give none.
    assert r.companions([SECRETS], None, SECRET_REQUESTS, required=REQUIRED) == {"secretsmanager": {
        "BatchGetSecretValue": [{"action": "secretsmanager:ListSecrets", "member": "Filters",
                                 "callerPolicyWhenChained": False}],
        "CreateSecret": [{"action": "secretsmanager:ReplicateSecretToRegions", "member": "AddReplicaRegions",
                          "callerPolicyWhenChained": False}]}}
    document = r.build([SECRETS, *ANCHOR_SERVICES], "a test", [], requests=SECRET_REQUESTS)
    document["companions"] = r.companions([SECRETS], None, SECRET_REQUESTS, required=REQUIRED)
    assert r.validate(document, []) == []


def test_a_dynamodb_create_table_with_a_resource_policy_needs_put_resource_policy():
    dynamodb = acting_on(service("dynamodb", {
        "TransactGetItems": ["dynamodb:GetItem"],
        "CreateTable": ["dynamodb:CreateTable", "dynamodb:PutResourcePolicy"]},
        ["GetItem", "CreateTable", "PutResourcePolicy", "ListStreams", *STREAM_READS]), STREAM_READS, "stream")
    others = [each for each in ANCHOR_SERVICES if each["Name"] != "dynamodb"]
    requests = {"dynamodb": {"CreateTable": {"TableName", "ResourcePolicy"}}}
    document = r.build([dynamodb, *others], "a test", [], requests=requests)
    assert document["companions"]["dynamodb"]["CreateTable"] == [
        {"action": "dynamodb:PutResourcePolicy", "member": "ResourcePolicy", "callerPolicyWhenChained": False}]
    assert r.validate(document, []) == []


def test_s3tables_create_permissions_follow_the_vendored_request_members():
    s3tables = service("s3tables", {
        "CreateTable": ["s3tables:CreateTable", "s3tables:PutTableEncryption", "s3tables:PutTableStorageClass"],
        "CreateTableBucket": ["s3tables:CreateTableBucket", "s3tables:PutTableBucketEncryption",
                              "s3tables:PutTableBucketStorageClass"],
    }, ["CreateTable", "CreateTableBucket", "PutTableData", "PutTableEncryption", "PutTableStorageClass",
        "PutTableBucketEncryption", "PutTableBucketStorageClass",
        # What the Redshift database developer guide gives a role reading S3 tables.
        "DeleteTable", "GetNamespace", "GetTable", "GetTableBucket", "GetTableData", "GetTableMetadataLocation",
        "ListNamespaces", "ListTableBuckets", "ListTables", "UpdateTableMetadataLocation", "TagResource"])
    for action in s3tables["Actions"]:
        if action["Name"] in {"PutTableData", "PutTableEncryption", "PutTableStorageClass"}:
            action["Resources"] = [{"Name": "Table"}]
    s3tables["Actions"][-1]["Annotations"] = {"Properties": {"IsTaggingOnly": True}}
    requests = {"s3tables": {
        "CreateTable": {"metadata", "encryptionConfiguration", "storageClassConfiguration", "tags"},
        "CreateTableBucket": {"encryptionConfiguration", "storageClassConfiguration", "tags"},
    }}
    document = r.build([s3tables, *ANCHOR_SERVICES], "a test", [], requests=requests)
    table, bucket = (document["companions"]["s3tables"][operation]
                     for operation in ("CreateTable", "CreateTableBucket"))
    assert [entry.get("types") for entry in table] == [["Table"], None, None]
    assert all("types" not in entry for entry in bucket)
    assert [(entry["action"], entry["member"]) for entry in table] == [
        ("s3tables:PutTableData", "metadata"),
        ("s3tables:PutTableEncryption", "encryptionConfiguration"),
        ("s3tables:PutTableStorageClass", "storageClassConfiguration"),
    ]
    assert [(entry["action"], entry["member"]) for entry in bucket] == [
        ("s3tables:PutTableBucketEncryption", "encryptionConfiguration"),
        ("s3tables:PutTableBucketStorageClass", "storageClassConfiguration"),
    ]
    assert r.validate(document, []) == []


# botocore's model of Step Functions' client, whose name is not the namespace's: CreateStateMachine's `publish` is a
# boolean, its `versionDescription` a string.
STEPFUNCTIONS_MODEL = {"operations": {"CreateStateMachine": {"input": {"shape": "CreateStateMachineInput"}}},
                       "shapes": {"CreateStateMachineInput": {"type": "structure", "members": {
                           "name": {"shape": "Name"}, "publish": {"shape": "Publish"},
                           "versionDescription": {"shape": "VersionDescription"}}},
                           "Name": {"type": "string"}, "Publish": {"type": "boolean"},
                           "VersionDescription": {"type": "string"}}}


def stepfunctions_reference() -> dict:
    """Step Functions' reference document, its operation listed for the SDK client botocore names `stepfunctions`."""
    states = service("states", {"CreateStateMachine": ["states:CreateStateMachine",
                                                       "states:PublishStateMachineVersion"]},
                     ["CreateStateMachine", "PublishStateMachineVersion", "DescribeStateMachine"])
    states["Operations"][0]["SDK"] = [{"Name": "stepfunctions"}]
    return states


def test_a_boolean_member_a_clause_names_asks_for_its_action_by_being_true():
    # "If you use the publish parameter of the CreateStateMachine ... API actions to publish a new state machine
    # version, you also need the ALLOW permission on the PublishStateMachineVersion API action": the request's members
    # are those of botocore's client the reference lists the operation for, `publish` a boolean there.
    source = {"required": [{"operation": "CreateStateMachine", "permissions": [
        {"action": "states:PublishStateMachineVersion", "member": "publish"},
        {"action": "states:DescribeStateMachine", "member": "versionDescription"}]}]}
    found = r._required_permission_companions([stepfunctions_reference()], source,
                                              models={"stepfunctions": STEPFUNCTIONS_MODEL})
    assert found == {"states": {"CreateStateMachine": [
        {"action": "states:PublishStateMachineVersion", "member": "publish", "values": ["true"],
         "callerPolicyWhenChained": False},
        # A member that is no boolean is needed by being sent, as before.
        {"action": "states:DescribeStateMachine", "member": "versionDescription", "callerPolicyWhenChained": False}]}}
    # A clause giving the values keeps them.
    source["required"][0]["permissions"][0]["values"] = ["false"]
    found = r._required_permission_companions([stepfunctions_reference()], source,
                                              models={"stepfunctions": STEPFUNCTIONS_MODEL})
    assert found["states"]["CreateStateMachine"][0]["values"] == ["false"]


def test_a_member_no_sdk_client_of_the_operation_models_gives_no_companion():
    source = {"required": [{"operation": "CreateStateMachine", "permissions": [
        {"action": "states:PublishStateMachineVersion", "member": "publish"}]}]}
    assert r._required_permission_companions([stepfunctions_reference()], source, models={"stepfunctions": {
        "operations": {}, "shapes": {}}}) == {}


def test_the_vendored_table_needs_publishing_a_version_where_a_create_or_an_update_publishes_one():
    companions = json.loads(r.OUTPUT.read_text())["companions"]["states"]
    for operation in ("CreateStateMachine", "UpdateStateMachine"):
        assert companions[operation] == [{"action": "states:PublishStateMachineVersion", "member": "publish",
                                          "values": ["true"], "callerPolicyWhenChained": False}]


@pytest.mark.parametrize("types", ["Table", [], ["Table", "Table"], ["Table", 1], [""]])
def test_required_companion_refuses_malformed_resource_types(types):
    document = anchored()
    document["companions"] = {"s3tables": {"CreateTable": [
        {"action": "s3tables:PutTableData", "member": "metadata", "types": types,
         "callerPolicyWhenChained": False}]}}
    assert any("companions s3tables:CreateTable" in problem for problem in r.validate(document, []))


def secrets_typed() -> dict:
    """SECRETS with GetSecretValue acting on the `Secret` type, as the Service Reference gives it."""
    typed = json.loads(json.dumps(SECRETS))
    for action in typed["Actions"]:
        if action["Name"] == "GetSecretValue":
            action["Resources"] = [{"Name": "Secret"}]
    return typed


def test_a_required_permission_needed_for_each_thing_is_an_action_on_each_entry_of_the_type_its_words_name():
    # "you must have secretsmanager:GetSecretValue for each secret": the secret is the action's `Secret` type.
    assert r.per_entry_actions([secrets_typed()], REQUIRED) == {"secretsmanager": {
        "BatchGetSecretValue": [{"action": "secretsmanager:GetSecretValue", "type": "Secret"}]}}
    document = r.build([SECRETS, *ANCHOR_SERVICES], "a test", [], requests=SECRET_REQUESTS)
    document["perEntry"] = r.per_entry_actions([secrets_typed()], REQUIRED)
    assert r.validate(document, []) == []
    document["perEntry"] = {"secretsmanager": {"BatchGetSecretValue": [{"action": "kms:Decrypt", "type": "Key"}]}}
    assert any("perEntry secretsmanager:BatchGetSecretValue" in problem for problem in r.validate(document, []))


def test_an_each_clause_naming_no_type_of_its_action_or_an_action_not_authorizing_the_operation_gives_none():
    # Without the type, the words name nothing; without the reference listing it, the action is not the operation's.
    assert r.per_entry_actions([SECRETS], REQUIRED) == {}
    unlisted = json.loads(json.dumps(secrets_typed()))
    for operation in unlisted["Operations"]:
        if operation["Name"] == "BatchGetSecretValue":
            operation["AuthorizedActions"] = [{"Service": "secretsmanager", "Name": "BatchGetSecretValue"}]
    assert r.per_entry_actions([unlisted], REQUIRED) == {}


def tagging_service(namespace: str, operations: dict[str, list[str]]) -> dict:
    """The tagging API's reference document, each operation listed for its one SDK client."""
    document = service(namespace, operations, [name for name in operations])
    for operation in document["Operations"]:
        operation["SDK"] = [{"Name": "resourcegroupstaggingapi", "Package": "Boto3"}]
    return document


def tagging_model(resources: str = "ResourceARNList", tags: str = "Tags", keys: str = "TagKeys") -> dict:
    """botocore's model of the tagging API's two writes, with the names given for their members."""
    return {"metadata": {"protocol": "json", "protocols": ["json"]},
            "operations": {name: {"input": {"shape": f"{name}Input"}, "output": {"shape": "WriteOutput"}}
                           for name in ("TagResources", "UntagResources")},
            "shapes": {
                "TagResourcesInput": {"type": "structure", "members": {
                    resources: {"shape": "Arns"}, tags: {"shape": "TagMap"}}},
                "UntagResourcesInput": {"type": "structure", "members": {
                    resources: {"shape": "Arns"}, keys: {"shape": "Keys"}}},
                "WriteOutput": {"type": "structure", "members": {"FailedResourcesMap": {"shape": "Failed"}}},
                "Failed": {"type": "map", "key": {"shape": "ResourceARN"}, "value": {"shape": "String"}},
                "Arns": {"type": "list", "member": {"shape": "ResourceARN"}},
                "TagMap": {"type": "map", "key": {"shape": "TagKey"}, "value": {"shape": "String"}},
                "Keys": {"type": "list", "member": {"shape": "TagKey"}},
                "ResourceARN": {"type": "string"}, "TagKey": {"type": "string"}, "String": {"type": "string"}}}


TAGGING_API = tagging_service("tag", {"TagResources": ["tag:TagResources"], "UntagResources": ["tag:UntagResources"],
                                      "GetResources": ["tag:GetResources"]})
TAGGING_MODELS = {"resourcegroupstaggingapi": tagging_model()}
TAGGING_ROWS = {"TagResources": [{"byResourceType": "tag", "resources": "ResourceARNList", "tags": "Tags"}],
                "UntagResources": [{"byResourceType": "untag", "resources": "ResourceARNList", "tagKeys": "TagKeys"}]}
TAGGING_API_PERMISSIONS = {"operations": [
    {"operation": "TagResources", "action": "tag:TagResources",
     "sentence": "In addition to the tag:TagResources permission required by this operation, you must also have the "
                 "tagging permission defined by the service that created the resource."},
    {"operation": "UntagResources", "action": "tag:UntagResources",
     "sentence": "In addition to the tag:UntagResources permission required by this operation, you must also have the "
                 "remove tags permission defined by the service that created the resource."}]}


def test_each_tagging_api_write_needs_on_each_entry_the_owning_service_s_action_chosen_by_its_resource_type():
    # "you must also have the tagging permission defined by the service that created the resource"
    assert r.tagging_api_per_entry([TAGGING_API], TAGGING_API_PERMISSIONS, TAGGING_MODELS) == {"tag": TAGGING_ROWS}
    assert r.tagging_api_per_entry([TAGGING_API], None) == {}
    assert r.tagging_api_per_entry([SECRETS], TAGGING_API_PERMISSIONS, TAGGING_MODELS) == {}


def test_a_tagging_api_write_s_side_is_the_one_of_the_tags_or_tag_keys_its_request_carries():
    # No name of an operation gives it: with the requests of the two in the model exchanged, so are their sides.
    model = tagging_model()
    model["operations"] = {"TagResources": model["operations"]["UntagResources"],
                           "UntagResources": model["operations"]["TagResources"]}
    assert r.tagging_api_per_entry([TAGGING_API], TAGGING_API_PERMISSIONS, {"resourcegroupstaggingapi": model}) == {
        "tag": {"TagResources": TAGGING_ROWS["UntagResources"], "UntagResources": TAGGING_ROWS["TagResources"]}}


def test_a_tagging_api_write_has_a_row_where_the_reference_links_it_to_the_action_its_page_gives():
    # `AuthorizedActions` links the two, whatever the action is called.
    renamed = copy.deepcopy(TAGGING_API_PERMISSIONS)
    renamed["operations"][0]["action"] = "tag:WriteTags"
    reference = tagging_service("tag", {"TagResources": ["tag:WriteTags"], "UntagResources": ["tag:UntagResources"]})
    assert r.tagging_api_per_entry([reference], renamed, TAGGING_MODELS) == {"tag": TAGGING_ROWS}
    # A page whose operation the reference does not list, or authorizes by another action, stops the sync: leaving its
    # row out would check less.
    unlisted = tagging_service("tag", {"UntagResources": ["tag:UntagResources"]})
    for documents, permissions, action in (([TAGGING_API], renamed, "tag:WriteTags"),
                                           ([reference], TAGGING_API_PERMISSIONS, "tag:TagResources"),
                                           ([unlisted], TAGGING_API_PERMISSIONS, "tag:TagResources")):
        with pytest.raises(ValueError, match=f"does not authorize TagResources by {action}, which its page gives"):
            r.tagging_api_per_entry(documents, permissions, TAGGING_MODELS)


def test_a_tagging_api_write_s_row_has_the_namespace_of_the_action_its_page_names():
    renamed = json.loads(json.dumps(TAGGING_API_PERMISSIONS).replace("tag:", "tagging:"))
    reference = tagging_service("tagging", {"TagResources": ["tagging:TagResources"],
                                            "UntagResources": ["tagging:UntagResources"]})
    assert r.tagging_api_per_entry([reference], renamed, TAGGING_MODELS) == {"tagging": TAGGING_ROWS}
    assert r.tagging_api_per_entry([TAGGING_API], renamed, TAGGING_MODELS) == {}


def test_a_tagging_api_write_s_members_are_the_ones_botocores_model_gives_it():
    models = {"resourcegroupstaggingapi": tagging_model("Arns", "NewTags", "KeysToRemove")}
    assert r.tagging_api_per_entry([TAGGING_API], TAGGING_API_PERMISSIONS, models) == {"tag": {
        "TagResources": [{"byResourceType": "tag", "resources": "Arns", "tags": "NewTags"}],
        "UntagResources": [{"byResourceType": "untag", "resources": "Arns", "tagKeys": "KeysToRemove"}]}}
    # Neither is guessed: a list the failed resources are not keyed as, or no tags, stops the sync.
    for shape, changed in (("Failed", {"type": "map", "key": {"shape": "TagKey"}, "value": {"shape": "String"}}),
                           ("TagMap", {"type": "string"})):
        model = tagging_model()
        model["shapes"][shape] = changed
        with pytest.raises(ValueError, match="gives TagResources no one list of resources"):
            r.tagging_api_per_entry([TAGGING_API], TAGGING_API_PERMISSIONS, {"resourcegroupstaggingapi": model})
    unlisted = copy.deepcopy(TAGGING_API)
    unlisted["Operations"][0]["SDK"] = []
    with pytest.raises(ValueError, match="not for one"):
        r.tagging_api_per_entry([unlisted], TAGGING_API_PERMISSIONS, TAGGING_MODELS)


def test_a_per_entry_row_chosen_by_resource_type_validates_only_with_a_side_and_the_members_it_is_read_with():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    baseline = r.validate(vendored, [])
    assert not any(problem.startswith("perEntry tag:") for problem in baseline)
    row = TAGGING_ROWS["TagResources"][0]
    for malformed in ({**row, "byResourceType": "both"}, {**row, "action": "tag:TagResources"},
                      {"byResourceType": "tag"}, {**row, "tagKeys": "TagKeys"}, {**row, "resources": "Resource ARNs"},
                      {**row, "byResourceType": "untag"},
                      {"byResourceType": "tag", "resources": "ResourceARNList"}):
        edited = copy.deepcopy(vendored)
        edited["perEntry"]["tag"]["TagResources"] = [malformed]
        assert any("perEntry tag:TagResources chooses its action by resource type" in problem
                   for problem in r.validate(edited, []) if problem not in baseline)


def test_the_vendored_table_gives_each_tagging_api_write_its_per_entry_row():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["perEntry"]["tag"] == TAGGING_ROWS


RETURNED = {"returnedOnlyIf": [{"operation": "GetFunction", "element": "Tags", "action": "lambda:ListTags",
                                "sentence": "Lambda returns tag data only if you have explicit allow permissions for "
                                            "lambda:ListTags."}]}
LAMBDA = service("lambda", {"GetFunction": ["lambda:GetFunction", "lambda:ListTags"]}, ["GetFunction", "ListTags"])
LAMBDA_RESPONSES = {"lambda": {"GetFunction": {"Code", "Concurrency", "Configuration", "Tags", "TagsError"}}}


def test_a_response_element_returned_only_with_a_permission_gates_the_member_of_its_name():
    assert r.returned_only_if([LAMBDA], RETURNED, LAMBDA_RESPONSES) == {"lambda": {
        "GetFunction": [{"member": "Tags", "action": "lambda:ListTags"}]}}
    document = r.build([SECRETS, *ANCHOR_SERVICES], "a test", [], requests=SECRET_REQUESTS)
    document["returnedOnlyIf"] = r.returned_only_if([LAMBDA], RETURNED, LAMBDA_RESPONSES)
    assert r.validate(document, []) == []
    document["returnedOnlyIf"] = {"lambda": {"GetFunction": [{"member": "Tags", "action": "s3:ListTags"}]}}
    assert any("returnedOnlyIf lambda:GetFunction" in problem for problem in r.validate(document, []))


def test_an_element_botocore_does_not_return_or_an_action_not_authorizing_the_operation_gates_nothing():
    assert r.returned_only_if([LAMBDA], RETURNED, {"lambda": {"GetFunction": {"Configuration"}}}) == {}
    unlisted = service("lambda", {"GetFunction": ["lambda:GetFunction"]}, ["GetFunction", "ListTags"])
    assert r.returned_only_if([unlisted], RETURNED, LAMBDA_RESPONSES) == {}


def test_an_action_the_reference_does_not_list_the_operation_as_authorized_by_is_no_companion():
    unlisted = service("secretsmanager", {"BatchGetSecretValue": ["secretsmanager:BatchGetSecretValue"]},
                       ["BatchGetSecretValue", "ListSecrets"])
    assert r.companions([unlisted], None, SECRET_REQUESTS, required=REQUIRED) == {}


def test_a_member_companion_carrying_no_key_is_valid_and_a_provider_one_is_not():
    document = anchored()
    document["companions"] = {"secretsmanager": {"BatchGetSecretValue": [
        {"action": "secretsmanager:ListSecrets", "member": "Filters", "callerPolicyWhenChained": False}]}}
    assert not any("companions" in problem for problem in r.validate(document, []))
    document["companions"] = {"sts": {"AssumeRoleWithSAML": [
        {"action": "sts:SetSourceIdentity", "attribute": "https://aws.amazon.com/SAML/Attributes/SourceIdentity",
         "key": "sts:SourceIdentity", "callerPolicyWhenChained": False}]}}
    assert any("companions sts:AssumeRoleWithSAML" in problem for problem in r.validate(document, []))


ENDPOINTS = {
    "permissions": [
        {"path": "/api/v1/query", "methods": ["GET", "POST"],
         "actions": ["cloudwatch:GetMetricData", "cloudwatch:ListMetrics"]},
        {"path": "/api/v1/query_range", "methods": ["GET", "POST"],
         "actions": ["cloudwatch:GetMetricData", "cloudwatch:ListMetrics"]},
        {"path": "/api/v1/series", "methods": ["GET", "POST"], "actions": ["cloudwatch:ListMetrics"]},
        {"path": "/api/v1/labels", "methods": ["GET", "POST"], "actions": ["cloudwatch:ListMetrics"]},
        {"path": "/api/v1/label/{label_name}/values", "methods": ["GET"], "actions": ["cloudwatch:ListMetrics"]}],
    "operations": [
        {"operation": "QueryMetrics", "page": "q", "uris": ["/api/v1/query", "/api/v1/query_range"]},
        {"operation": "GetSeries", "page": "s", "uris": ["/api/v1/series"]},
        {"operation": "GetLabels", "page": "l", "uris": ["/api/v1/labels", "/api/v1/label/{label_name}/values"]}]}
CLOUDWATCH = service("cloudwatch", {"PutMetricData": ["cloudwatch:PutMetricData"]},
                     ["GetMetricData", "ListMetrics", "PutMetricData"])


def endpoints(**changes) -> dict:
    changed = json.loads(json.dumps(ENDPOINTS))
    changed.update(changes)
    return changed


def test_an_endpoint_operation_is_authorized_as_the_first_action_its_paths_require_and_needs_the_rest_always():
    authorized, always = r.endpoint_operations([CLOUDWATCH], ENDPOINTS)
    assert authorized == {"cloudwatch": {"QueryMetrics": "cloudwatch:GetMetricData",
                                         "GetSeries": "cloudwatch:ListMetrics",
                                         "GetLabels": "cloudwatch:ListMetrics"}}
    assert always == {"cloudwatch": {"QueryMetrics": [
        {"action": "cloudwatch:ListMetrics", "always": True, "callerPolicyWhenChained": False}]}}
    assert r.companions([CLOUDWATCH], None, endpoints=ENDPOINTS) == always


BEDROCK = service("bedrock", {
    "Converse": ["bedrock:ApplyGuardrail", "bedrock:CallWithBearerToken", "bedrock:InvokeModel", "bedrock:InvokeTool"],
    "ConverseStream": ["bedrock:ApplyGuardrail", "bedrock:CallWithBearerToken",
                       "bedrock:InvokeModelWithResponseStream", "bedrock:InvokeTool"],
    "InvokeModel": ["bedrock:ApplyGuardrail", "bedrock:InvokeModel"],
    "StartAsyncInvoke": ["bedrock:CallWithBearerToken", "bedrock:InvokeModel", "bedrock:TagResource"],
}, ["ApplyGuardrail", "CallWithBearerToken", "InvokeModel", "InvokeModelWithResponseStream", "InvokeTool",
    "TagResource"])
BEDROCK_REQUIRED = {"required": [
    {"operation": "Converse", "sentence": "This operation requires permission for the bedrock:InvokeModel action on "
                                          "both the inference target and the project.",
     "action": "bedrock:InvokeModel"},
    {"operation": "ConverseStream", "sentence": "This operation requires permission for the "
                                                "bedrock:InvokeModelWithResponseStream action on both the inference "
                                                "target and the project.",
     "action": "bedrock:InvokeModelWithResponseStream"},
    {"operation": "StartAsyncInvoke", "sentence": "This operation requires permission for the bedrock:InvokeModel "
                                                  "action.",
     "action": "bedrock:InvokeModel"},
]}


def test_an_operation_several_actions_authorize_is_the_one_its_api_reference_page_requires():
    # The reference lists Converse with four actions and publishes no bedrock:Converse, so it alone would leave the
    # operation checked as an action no policy can grant.
    assert r.authorized_actions_from([BEDROCK]) == {}
    assert r.authorized_actions([BEDROCK], required=BEDROCK_REQUIRED) == {"bedrock": {
        "Converse": "bedrock:InvokeModel", "ConverseStream": "bedrock:InvokeModelWithResponseStream",
        "StartAsyncInvoke": "bedrock:InvokeModel"}}
    document = anchored(r.authorized_actions([BEDROCK], required=BEDROCK_REQUIRED))
    assert r.validate(document, []) == []


def test_a_required_action_of_an_operation_or_namespace_the_reference_does_not_list_is_left_alone():
    assert r.required_actions([], BEDROCK_REQUIRED) == {}
    assert r.required_actions([BEDROCK], None) == {}
    only_invoke = service("bedrock", {"InvokeModel": ["bedrock:InvokeModel"]}, ["InvokeModel"])
    assert r.required_actions([only_invoke], BEDROCK_REQUIRED) == {}


@pytest.mark.parametrize("reference", [
    # The page's action is not among those the reference lists for the operation.
    service("bedrock", {"Converse": ["bedrock:ApplyGuardrail", "bedrock:InvokeTool"]},
            ["ApplyGuardrail", "InvokeModel", "InvokeTool"]),
    # The reference has since published an action of the operation's own name.
    service("bedrock", {"Converse": ["bedrock:Converse", "bedrock:InvokeModel"]}, ["Converse", "InvokeModel"]),
])
def test_a_required_action_the_reference_no_longer_agrees_with_fails_the_generation(reference):
    with pytest.raises(ValueError, match="the API reference requires bedrock:InvokeModel"):
        r.required_actions([reference], {"required": BEDROCK_REQUIRED["required"][:1]})


AVP = service("verifiedpermissions", {"BatchIsAuthorized": [], "IsAuthorized": []}, ["IsAuthorized"])
AVP_REQUIRED = {"required": [
    {"operation": "BatchIsAuthorized", "sentences": [
        "The BatchIsAuthorized operation doesn't have its own IAM permission.",
        "To authorize this operation for AWS principals, include the permission verifiedpermissions:IsAuthorized in "
        "their IAM policies."],
     "action": "verifiedpermissions:IsAuthorized"},
]}


def test_an_operation_the_reference_lists_no_action_for_is_the_one_its_api_reference_page_includes():
    # The reference lists BatchIsAuthorized with no authorized action and publishes no action of its name.
    assert r.authorized_actions_from([AVP]) == {}
    assert r.authorized_actions([AVP], required=AVP_REQUIRED) == {
        "verifiedpermissions": {"BatchIsAuthorized": "verifiedpermissions:IsAuthorized"}}


@pytest.mark.parametrize("reference", [
    # The page's action is not one the namespace publishes.
    service("verifiedpermissions", {"BatchIsAuthorized": []}, ["GetPolicy"]),
    # The reference has since published an action of the operation's own name.
    service("verifiedpermissions", {"BatchIsAuthorized": []}, ["BatchIsAuthorized", "IsAuthorized"]),
    # The reference now lists what authorizes it, and the page's action is not among them.
    service("verifiedpermissions", {"BatchIsAuthorized": ["verifiedpermissions:GetPolicy"]},
            ["GetPolicy", "IsAuthorized"]),
])
def test_a_required_action_of_an_operation_listed_with_none_fails_where_the_reference_disagrees(reference):
    with pytest.raises(ValueError, match="the API reference requires verifiedpermissions:IsAuthorized"):
        r.required_actions([reference], AVP_REQUIRED)


def test_every_vendored_api_reference_s_required_actions_are_loaded():
    loaded = r.load_required_actions()
    assert {entry["operation"] for entry in loaded["required"]} >= {
        "Converse", "BatchIsAuthorized", "BatchIsAuthorizedWithToken", "BatchGetPolicy"}
    assert r.load_required_actions(()) is None


def test_a_required_action_disagreeing_with_the_reference_s_one_answer_fails_the_generation():
    # The reference's own rule gives an operation named after one of its actions that action; a page requiring
    # another leaves which one AWS checks unknown.
    prefixed = service("bedrock", {"InvokeModelConverse": [
        "bedrock:ApplyGuardrail", "bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"]},
        ["ApplyGuardrail", "InvokeModel", "InvokeModelWithResponseStream"])
    assert r.authorized_actions_from([prefixed]) == {"bedrock": {"InvokeModelConverse": "bedrock:InvokeModel"}}
    with pytest.raises(ValueError, match="the reference gives bedrock:InvokeModel, the API reference "
                                         "bedrock:InvokeModelWithResponseStream"):
        r.authorized_actions([prefixed], required={"required": [
            {"operation": "InvokeModelConverse", "sentence": "s", "action": "bedrock:InvokeModelWithResponseStream"}]})


def test_endpoint_operations_join_the_file_sorted_and_validate():
    renamed = r.with_endpoint_operations({"cloudwatch": {"GetLookupData": "cloudwatch:GetLookup"},
                                          "sqs": {"SendMessageBatch": "sqs:SendMessage"}}, [CLOUDWATCH], ENDPOINTS)
    assert list(renamed["cloudwatch"]) == ["GetLabels", "GetLookupData", "GetSeries", "QueryMetrics"]
    document = anchored({"cloudwatch": r.endpoint_operations([CLOUDWATCH], ENDPOINTS)[0]["cloudwatch"]})
    document["companions"] = r.companions([CLOUDWATCH], None, endpoints=ENDPOINTS)
    assert r.validate(document, []) == []


def test_an_endpoint_operation_the_reference_already_gives_is_left_to_it():
    listed = service("cloudwatch", {"GetSeries": ["cloudwatch:GetSeries"]},
                     ["GetMetricData", "GetLabels", "ListMetrics"])
    authorized, _ = r.endpoint_operations([listed], ENDPOINTS)
    # GetSeries is an operation of the reference, and GetLabels the name of one of its actions.
    assert authorized == {"cloudwatch": {"QueryMetrics": "cloudwatch:GetMetricData"}}
    # A namespace the documents do not carry gives nothing.
    assert r.endpoint_operations([], ENDPOINTS) == ({}, {})
    assert r.endpoint_operations([CLOUDWATCH], None) == ({}, {})


@pytest.mark.parametrize(("changes", "message"), [
    ({"operations": [{"operation": "GetSeries", "page": "s", "uris": ["/api/v1/series2"]}]},
     "gives no actions for"),
    ({"operations": [{"operation": "QueryMetrics", "page": "q", "uris": ["/api/v1/query", "/api/v1/series"]}]},
     "requires different actions on the paths of QueryMetrics"),
    ({"permissions": [{"path": "/api/v1/series", "methods": ["GET"],
                       "actions": ["cloudwatch:ListMetrics", "logs:StartQuery"]}],
      "operations": [{"operation": "GetSeries", "page": "s", "uris": ["/api/v1/series"]}]},
     "not actions of one namespace"),
    ({"permissions": [{"path": "/api/v1/series", "methods": ["GET"], "actions": ["cloudwatch:ListSeries"]}],
      "operations": [{"operation": "GetSeries", "page": "s", "uris": ["/api/v1/series"]}]},
     "which the reference does not list"),
])
def test_endpoint_permissions_that_no_longer_say_one_thing_fail_the_generation(changes, message):
    with pytest.raises(ValueError, match=message):
        r.endpoint_operations([CLOUDWATCH], endpoints(**changes))


@pytest.mark.parametrize("companion", [
    {"action": "cloudwatch:ListMetrics", "always": False, "callerPolicyWhenChained": False},
    {"action": "cloudwatch:ListMetrics", "always": True, "member": "Query", "callerPolicyWhenChained": False},
    {"action": "cloudwatch:ListMetrics", "always": True, "carried": "aws:SourceIdentity",
     "callerPolicyWhenChained": False},
    {"action": "logs:StartQuery", "always": True, "callerPolicyWhenChained": False},
])
def test_a_malformed_always_companion_is_rejected(companion):
    document = anchored()
    document["companions"] = {"cloudwatch": {"QueryMetrics": [companion]}}
    assert any("companions cloudwatch:QueryMetrics" in problem for problem in r.validate(document, []))


# Data Exports' CreateExport and its table, as the reference gives them, and what the user guide says an export of two
# of the tables needs beside it.
DATA_EXPORTS_UPDATE = {"Name": "UpdateExport", "AuthorizedActions": [
    {"Service": "bcm-data-exports", "Name": "UpdateExport"}]}
DATA_EXPORTS = {"Name": "bcm-data-exports", "Actions": [{"Name": "CreateExport", "Resources": [{"Name": "table"}]},
                                                        {"Name": "UpdateExport", "Resources": [{"Name": "table"}]}],
                "Operations": [{"Name": "CreateExport", "AuthorizedActions": [
                    {"Service": "bcm-data-exports", "Name": "CreateExport"},
                    {"Service": "cur", "Name": "PutReportDefinition"}]}, DATA_EXPORTS_UPDATE],
                "Resources": [{"Name": "table", "ARNFormats": [
                    "arn:${Partition}:bcm-data-exports:${Region}:${Account}:table/${Identifier}"]}]}
DATA_EXPORTS_GUIDE = {
    "_source": {"page": "https://docs.aws.amazon.com/cur/latest/userguide/bcm-data-exports-access.html"},
    "required": [{"action": "bcm-data-exports:CreateExport", "needs": ["cur:PutReportDefinition"],
                  "tables": ["COST_AND_USAGE_REPORT", "COST_AND_USAGE_DASHBOARD"]}],
    "blocked": {"namespace": "cur", "from": ["creating", "updating"]},
    "granted": [{"action": "cur:PutReportDefinition", "on": ["*"]}]}


def test_an_export_of_some_tables_needs_the_action_the_guide_gives_them_on_any_resource():
    found = r.companions([DATA_EXPORTS], None, exports=DATA_EXPORTS_GUIDE)
    needed = [{"action": "cur:PutReportDefinition",
               "actingOn": ["table/COST_AND_USAGE_DASHBOARD", "table/COST_AND_USAGE_REPORT"], "anyResource": True,
               "keys": {}, "callerPolicyWhenChained": False}]
    # The guide's table names CreateExport alone; its sentence blocks a user without the action from updating too.
    assert found == {"bcm-data-exports": {"CreateExport": needed, "UpdateExport": needed}}
    assert r.companions([DATA_EXPORTS], None, exports={
        **DATA_EXPORTS_GUIDE, "blocked": {"namespace": "cur", "from": ["creating"]}}) == {
            "bcm-data-exports": {"CreateExport": needed}}
    assert r.companions([DATA_EXPORTS], None, exports={
        **DATA_EXPORTS_GUIDE, "blocked": {"namespace": "s3", "from": ["creating", "updating"]}}) == {
            "bcm-data-exports": {"CreateExport": needed}}
    document = anchored()
    document["companions"] = found
    assert r.validate(document, []) == []
    # A namespace the reference gives no document for, or no source, gives nothing.
    assert r.data_exports_companions([STS_BEARER], DATA_EXPORTS_GUIDE) == {}
    assert r.data_exports_companions([DATA_EXPORTS], None) == {}


@pytest.mark.parametrize("document, guide, message", [
    ({**DATA_EXPORTS, "Operations": []}, DATA_EXPORTS_GUIDE, "does not list it as an operation's own action"),
    ({**DATA_EXPORTS, "Resources": []}, DATA_EXPORTS_GUIDE, "gives a table no one ARN"),
    ({**DATA_EXPORTS, "Operations": [{"Name": "CreateExport", "AuthorizedActions": [
        {"Service": "bcm-data-exports", "Name": "CreateExport"}]}, DATA_EXPORTS_UPDATE]}, DATA_EXPORTS_GUIDE,
     "does not list among"),
    ({**DATA_EXPORTS, "Operations": DATA_EXPORTS["Operations"][:1]}, DATA_EXPORTS_GUIDE, "which are not operations"),
    (DATA_EXPORTS, {**DATA_EXPORTS_GUIDE, "blocked": {"namespace": "cur", "from": ["creating", "reading"]}},
     "which are not operations"),
    (DATA_EXPORTS, {**DATA_EXPORTS_GUIDE, "blocked": {"namespace": "cur", "from": ["updating"]}},
     "which are not operations"),
    (DATA_EXPORTS, {**DATA_EXPORTS_GUIDE, "granted": []}, "not on \\* alone"),
    (DATA_EXPORTS, {**DATA_EXPORTS_GUIDE, "granted": [
        {"action": "cur:PutReportDefinition", "on": ["arn:aws:cur:*:*:definition/*"]}]}, "not on \\* alone"),
])
def test_a_guide_and_a_reference_that_no_longer_say_one_thing_of_an_export_fail_the_generation(document, guide,
                                                                                                message):
    with pytest.raises(ValueError, match=message):
        r.data_exports_companions([document], guide)


@pytest.mark.parametrize("change", [
    {"actingOn": []}, {"actingOn": ["table/B", "table/A"]}, {"actingOn": ["table/*"]}, {"actingOn": "table/A"},
    {"anyResource": False}, {"always": True}, {"carried": "aws:SourceIdentity"}, {"member": "Export"},
])
def test_a_malformed_companion_of_requests_acting_on_some_resources_is_rejected(change):
    document = anchored()
    document["companions"] = {"bcm-data-exports": {"CreateExport": [
        {"action": "cur:PutReportDefinition", "actingOn": ["table/A"], "anyResource": True, "keys": {},
         "callerPolicyWhenChained": False, **change}]}}
    assert any("companions bcm-data-exports:CreateExport" in problem for problem in r.validate(document, []))


# CodeArtifact's GetAuthorizationToken, listed with no authorized actions, and STS's bearer token action, with the keys
# the reference lists for it and no resource type.
CODEARTIFACT_TOKEN = {"Name": "codeartifact", "Operations": [{"Name": "GetAuthorizationToken"}],
                      "Actions": [{"Name": "GetAuthorizationToken", "Resources": [{"Name": "domain"}]}]}
# GetAuthorizationToken's request members, as the request carries them.
TOKEN_PLACEMENTS = {"codeartifact": {"GetAuthorizationToken": {
    "domain": "?domain", "domainOwner": "?domain-owner", "durationSeconds": "?duration"}}}
TOKENS_PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/tokens-authentication.html"


def together(sentences: list[tuple[str, list[str]]] | None = None, examples: list[dict] | None = None) -> dict:
    """The vendored permissions required together: each sentence's operation and actions, and the example statements."""
    if sentences is None:
        sentences = [("GetAuthorizationToken", ["sts:GetServiceBearerToken", "codeartifact:GetAuthorizationToken"])]
    if examples is None:
        examples = [{"page": TOKENS_PAGE, "action": "sts:GetServiceBearerToken",
                     "condition": {"StringEquals": {"sts:AWSServiceName": "codeartifact.amazonaws.com"}}},
                    {"page": TOKENS_PAGE, "action": "sts:GetServiceBearerToken",
                     "condition": {"NumericLessThanEquals": {"sts:DurationSeconds": 3600},
                                   "StringEquals": {"sts:AWSServiceName": "codeartifact.amazonaws.com"}}}]
    return {"requiredTogether": [{"page": TOKENS_PAGE, "sentence": "s", "operation": operation, "actions": actions}
                                 for operation, actions in sentences],
            "examples": examples}


def test_an_action_another_namespace_s_operation_needs_is_checked_on_any_resource_with_the_keys_its_request_carries():
    assert r.required_together([CODEARTIFACT_TOKEN, STS_BEARER], together(), TOKEN_PLACEMENTS) == {
        "codeartifact": {"GetAuthorizationToken": [
            {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
             "keys": {"sts:AWSServiceName": {"value": "codeartifact.amazonaws.com"},
                      "sts:DurationSeconds": {"member": "?duration"}},
             "callerPolicyWhenChained": False}]}}
    # The generated companions carry it beside the others, and the document validates.
    assert r.companions([CODEARTIFACT_TOKEN, STS_BEARER], None, together=together(), placements=TOKEN_PLACEMENTS) \
        == r.required_together([CODEARTIFACT_TOKEN, STS_BEARER], together(), TOKEN_PLACEMENTS)
    document = anchored()
    document["companions"] = r.required_together([CODEARTIFACT_TOKEN, STS_BEARER], together(), TOKEN_PLACEMENTS)
    assert r.validate(document, []) == []


def test_a_key_no_member_names_and_the_examples_give_no_one_value_is_carried_by_no_request():
    examples = [{"page": TOKENS_PAGE, "action": "sts:GetServiceBearerToken",
                 "condition": {"StringEquals": {"sts:AWSServiceName": name}}}
                for name in ("codeartifact.amazonaws.com", "ecr-public.amazonaws.com")]
    found = r.required_together([CODEARTIFACT_TOKEN, STS_BEARER], together(examples=examples),
                                {"codeartifact": {"GetAuthorizationToken": {}}})
    assert found["codeartifact"]["GetAuthorizationToken"][0]["keys"] == {}
    # A namespace the reference gives no document for, or no source, gives nothing.
    assert r.required_together([STS_BEARER], together(), TOKEN_PLACEMENTS) == {}
    assert r.required_together([CODEARTIFACT_TOKEN, STS_BEARER], None, TOKEN_PLACEMENTS) == {}


@pytest.mark.parametrize("sentences, documents, message", [
    ([("GetAuthorizationToken", ["sts:GetServiceBearerToken", "codeartifact:GetToken"])],
     [CODEARTIFACT_TOKEN, STS_BEARER], "not one action of its name"),
    ([("GetAuthorizationToken", ["sts:GetServiceBearerToken", "codeartifact:GetAuthorizationToken"]),
      ("GetAuthorizationToken", ["sts:GetCallerIdentity", "codeartifact:GetAuthorizationToken"])],
     [CODEARTIFACT_TOKEN, STS_BEARER], "beside its own action"),
    (None, [{**CODEARTIFACT_TOKEN, "Operations": []}, STS_BEARER], "lists no codeartifact operation"),
    (None, [{**CODEARTIFACT_TOKEN, "Actions": []}, STS_BEARER], "lists no codeartifact operation"),
    (None, [{**CODEARTIFACT_TOKEN, "Operations": [{"Name": "GetAuthorizationToken", "AuthorizedActions": [
        {"Service": "codeartifact", "Name": "ReadFromRepository"}]}]}, STS_BEARER], "lists no codeartifact operation"),
    (None, [CODEARTIFACT_TOKEN], "no document for its namespace"),
    (None, [CODEARTIFACT_TOKEN, {**STS_BEARER, "Actions": []}], "which the reference does not list"),
    (None, [CODEARTIFACT_TOKEN, {**STS_BEARER, "Actions": [{"Name": "GetServiceBearerToken",
                                                             "Resources": [{"Name": "role"}]}]}],
     "gives a resource type"),
])
def test_permissions_required_together_that_no_longer_say_one_thing_fail_the_generation(sentences, documents,
                                                                                         message):
    with pytest.raises(ValueError, match=message):
        r.required_together(documents, together(sentences), TOKEN_PLACEMENTS)


@pytest.mark.parametrize("companion", [
    {"action": "sts:GetServiceBearerToken", "always": True, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": False, "keys": {},
     "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True, "keys": [],
     "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"sts:DurationSeconds": {"member": "?duration", "value": "3600"}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"sts:DurationSeconds": {"member": ""}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"sts:DurationSeconds": {"member": "  "}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"sts:AWSServiceName": {"value": " "}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"DurationSeconds": {"member": "?duration"}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {":DurationSeconds": {"member": "?duration"}}, "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "always": True, "anyResource": True,
     "keys": {"sts:": {"member": "?duration"}}, "callerPolicyWhenChained": False},
    {"action": "GetServiceBearerToken", "always": True, "anyResource": True, "keys": {},
     "callerPolicyWhenChained": False},
    {"action": "sts:GetServiceBearerToken", "member": "durationSeconds", "anyResource": True, "keys": {},
     "callerPolicyWhenChained": False},
])
def test_a_malformed_companion_checked_on_any_resource_is_rejected(companion):
    document = anchored()
    document["companions"] = {"codeartifact": {"GetAuthorizationToken": [companion]}}
    assert any("companions codeartifact:GetAuthorizationToken" in problem for problem in r.validate(document, []))


FEDERATED_PAGE = {**SOURCE_IDENTITY,
                  "federated": [{"operation": "AssumeRoleWithSAML", "key": "sts:SourceIdentity",
                                 "attribute": "https://aws.amazon.com/SAML/Attributes/SourceIdentity"},
                                {"operation": "AssumeRoleWithWebIdentity", "key": "sts:SourceIdentity",
                                 "claim": "https://aws.amazon.com/source_identity"}],
                  "permission": {**SOURCE_IDENTITY["permission"],
                                 "identityProvider": "Trust policies for all roles connected to an identity provider"}}


def federated_sts(saml_keys: list[str]) -> dict:
    document = service("sts", {"AssumeRole": ["sts:AssumeRole", "sts:SetSourceIdentity"],
                               "AssumeRoleWithSAML": [], "AssumeRoleWithWebIdentity": []},
                       ["AssumeRole", "SetSourceIdentity"])
    document["Actions"] += [{"Name": "AssumeRoleWithSAML", "ActionConditionKeys": saml_keys},
                            {"Name": "AssumeRoleWithWebIdentity", "ActionConditionKeys": ["sts:SourceIdentity"]}]
    return document


def test_a_federated_operation_needs_the_action_of_its_assertions_or_tokens_value():
    found = r.companions([federated_sts(["sts:SourceIdentity"])], FEDERATED_PAGE, STS_REQUESTS)["sts"]
    assert found["AssumeRoleWithSAML"] == [{
        "action": "sts:SetSourceIdentity", "attribute": "https://aws.amazon.com/SAML/Attributes/SourceIdentity",
        "key": "sts:SourceIdentity", "carried": "aws:SourceIdentity", "callerPolicyWhenChained": False}]
    assert found["AssumeRoleWithWebIdentity"][0]["claim"] == "https://aws.amazon.com/source_identity"
    document = anchored()
    document["companions"] = {"sts": found}
    assert r.validate(document, []) == []


def test_a_federated_operation_whose_action_takes_no_such_key_gives_no_companion():
    found = r.companions([federated_sts(["sts:RoleSessionName"])], FEDERATED_PAGE, STS_REQUESTS)["sts"]
    assert "AssumeRoleWithSAML" not in found
    assert "AssumeRoleWithWebIdentity" in found
    no_idp_sentence = {**FEDERATED_PAGE, "permission": SOURCE_IDENTITY["permission"]}
    assert set(r.companions([federated_sts(["sts:SourceIdentity"])], no_idp_sentence, STS_REQUESTS)["sts"]) \
        == {"AssumeRole"}


@pytest.mark.parametrize("companion", [
    {"action": "sts:SetSourceIdentity", "attribute": "SourceIdentity", "key": "sts:SourceIdentity",
     "carried": "aws:SourceIdentity", "callerPolicyWhenChained": False},
    {"action": "sts:SetSourceIdentity", "claim": "https://aws.amazon.com/source_identity",
     "carried": "aws:SourceIdentity", "callerPolicyWhenChained": False},
    {"action": "sts:SetSourceIdentity", "claim": "https://aws.amazon.com/source_identity", "key": "iam:Other",
     "carried": "aws:SourceIdentity", "callerPolicyWhenChained": False},
    {"action": "sts:SetSourceIdentity", "member": "SourceIdentity", "claim": "https://aws.amazon.com/source_identity",
     "key": "sts:SourceIdentity", "carried": "aws:SourceIdentity", "callerPolicyWhenChained": False},
])
def test_a_malformed_federated_companion_is_rejected(companion):
    document = anchored()
    document["companions"] = {"sts": {"AssumeRoleWithSAML": [companion]}}
    assert any("companions sts:AssumeRoleWithSAML" in problem for problem in r.validate(document, []))


SESSION_TAGS_PAGE = {
    "federated": [{"operation": "AssumeRoleWithSAML",
                   "attribute": "https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}"},
                  {"operation": "AssumeRoleWithWebIdentity", "claim": "https://aws.amazon.com/tags"}],
    "permission": {"action": "sts:TagSession", "identityProvider": "When using session tags, trust policies ..."},
    "requestKey": {"key": "aws:RequestTag"},
    "sessionKey": {"key": "aws:PrincipalTag"},
}


def tagged_sts(saml_keys: list[str], actions: list[str] | None = None) -> dict:
    document = service("sts", {"AssumeRole": ["sts:AssumeRole"], "AssumeRoleWithSAML": [],
                               "AssumeRoleWithWebIdentity": []},
                       actions if actions is not None else ["AssumeRole", "TagSession"])
    document["Actions"] += [{"Name": "AssumeRoleWithSAML", "ActionConditionKeys": saml_keys},
                            {"Name": "AssumeRoleWithWebIdentity",
                             "ActionConditionKeys": ["aws:RequestTag/${TagKey}", "aws:TagKeys"]}]
    return document


def test_a_federated_operation_passing_tags_needs_the_tagging_action_with_the_references_key():
    found = r.companions([tagged_sts(["aws:RequestTag/${TagKey}", "aws:TagKeys"])], None, None,
                         SESSION_TAGS_PAGE)["sts"]
    assert found["AssumeRoleWithSAML"] == [{
        "action": "sts:TagSession", "attribute": "https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}",
        "key": "aws:RequestTag/${TagKey}", "carried": "aws:PrincipalTag/${TagKey}", "callerPolicyWhenChained": False}]
    assert found["AssumeRoleWithWebIdentity"][0]["claim"] == "https://aws.amazon.com/tags"
    document = anchored()
    document["companions"] = {"sts": found}
    assert r.validate(document, []) == []


def test_no_tagging_companion_where_the_reference_gives_no_such_key_or_no_tagging_action():
    found = r.companions([tagged_sts(["sts:RoleSessionName"])], None, None, SESSION_TAGS_PAGE)["sts"]
    assert "AssumeRoleWithSAML" not in found and "AssumeRoleWithWebIdentity" in found
    assert r.companions([tagged_sts(["aws:RequestTag/${TagKey}"], ["AssumeRole"])], None, None,
                        SESSION_TAGS_PAGE) == {}


def test_both_pages_give_a_federated_operation_its_companions_source_identity_first():
    document = federated_sts(["sts:SourceIdentity", "aws:RequestTag/${TagKey}"])
    document["Actions"].append({"Name": "TagSession"})
    found = r.companions([document], FEDERATED_PAGE, STS_REQUESTS, SESSION_TAGS_PAGE)["sts"]
    assert [companion["action"] for companion in found["AssumeRoleWithSAML"]] == [
        "sts:SetSourceIdentity", "sts:TagSession"]


# --------------------------------------------------------------------------- #
# webIdentityClaims: a web identity token's claims as the keys of a trust policy
# --------------------------------------------------------------------------- #
CLAIM_KEYS = {
    "default": {"sentence": "Use this mapping if your IdP is not listed in the tab options.", "keys": [
        {"key": "amr", "claim": "amr", "inSession": True},
        {"key": "aud", "claim": "azp", "inSession": True, "otherwise": "aud",
         "otherwiseSentence": "If no value is set for azp, the aud condition key maps to the aud claim."},
        {"key": "oaud", "claim": "aud", "inSession": False}]},
    "audience": {"claim": "aud", "preferred": "azp", "sentence": "If your OIDC identity provider is setting both aud "
                 "and azp claims in the token, AWS STS will use the value in the azp claim as the aud claim."},
}


def test_a_web_identity_token_s_claims_are_the_keys_the_guide_maps_them_to():
    assert r.web_identity_claims(CLAIM_KEYS) == {
        "default": [{"key": "amr", "claim": "amr"}, {"key": "aud", "claim": "azp", "otherwise": "aud"},
                    {"key": "oaud", "claim": "aud"}],
        "audience": ["azp", "aud"], "session": ["amr", "aud"]}
    assert r.web_identity_claims(None) == {}


@pytest.mark.parametrize("broken", [
    {"default": [], "audience": ["azp", "aud"], "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "sub"}], "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "sub"}], "audience": ["aud", "aud"], "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "sub", "inSession": True}], "audience": ["azp", "aud"],
     "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "sub", "session": False},
                 {"key": "aud", "claim": "azp", "otherwise": "aud"}], "audience": ["azp", "aud"],
     "session": ["sub"]},
    {"default": [{"key": "sub"}], "audience": ["azp", "aud"], "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "Sub"}], "audience": ["azp", "aud"], "session": ["sub"]},
    {"default": [{"key": "sub", "claim": "sub"}, {"key": "sub", "claim": "aud"}], "audience": ["azp", "aud"],
     "session": ["sub"]},
    # A key that is no name is refused, not hashed.
    {"default": [{"key": [], "claim": "sub"}, {"key": "aud", "claim": "azp", "otherwise": "aud"}],
     "audience": ["azp", "aud"], "session": ["aud"]},
    # Exactly one key reads the audience claims, in their order.
    {"default": [{"key": "aud", "claim": "aud"}], "audience": ["azp", "aud"], "session": ["aud"]},
    {"default": [{"key": "aud", "claim": "aud", "otherwise": "azp"}], "audience": ["azp", "aud"], "session": ["aud"]},
    {"default": [{"key": "aud", "claim": "azp", "otherwise": "aud"}, {"key": "oaud", "claim": "azp", "otherwise": "aud"}],
     "audience": ["azp", "aud"], "session": ["aud"]},
    # A session keeps some of the keys, in their order.
    *({"default": [{"key": "sub", "claim": "sub"}, {"key": "aud", "claim": "azp", "otherwise": "aud"}],
       "audience": ["azp", "aud"], **kept} for kept in ({}, {"session": []}, {"session": ["email"]},
                                                       {"session": ["aud", "sub"]})),
])
def test_the_built_document_carries_the_vendored_mapping_and_a_malformed_one_is_refused(broken):
    document = r.build(ANCHOR_SERVICES, "a test", [])
    assert document["webIdentityClaims"] == r.web_identity_claims(r.load_web_identity_claims())
    assert r.validate(document, []) == []
    assert ("webIdentityClaims is not each key with the claim it is read from, the claims a token's audience is read "
            "from, which one key reads, and the keys a session keeps") in r.validate(
                dict(document, webIdentityClaims=broken), [])


# --------------------------------------------------------------------------- #
# samlClaims: a SAML assertion as the keys of a trust policy
# --------------------------------------------------------------------------- #
SAML_KEYS = {
    "keys": [{"key": "sub", "list": False, "attribute": False}, {"key": "aud", "list": False, "attribute": False},
             {"key": "cn", "list": True, "attribute": True}, {"key": "uid", "list": False, "attribute": True},
             {"key": "edupersonprincipalname", "list": False, "attribute": True}],
    "session": {"keys": ["sub"]},
    "attributes": {"rows": [{"attribute": "urn:oid:2.5.4.3", "key": "cn", "list": True},
                            {"attribute": "urn:oid:1.3.6.1.4.1.5923.1.1.1.6", "key": "edupersonprincipalname",
                             "list": False}]},
    "identifiers": [{"identifier": "2.5.4.3", "key": "cn"}, {"identifier": "0.9.2342.19200300.100.1.1", "key": "uid"}],
    "values": {"subjectType": {"prefix": "urn:oasis:names:tc:SAML:2.0:nameid-format"}},
}
SAML_SECTION = {"attributes": {"urn:oid:1.3.6.1.4.1.5923.1.1.1.6": "edupersonprincipalname", "urn:oid:2.5.4.3": "cn"},
                "identifiers": {"0.9.2342.19200300.100.1.1": ["uid"], "1.3.6.1.4.1.5923.1.1.1.6":
                                ["edupersonprincipalname"], "2.5.4.3": ["cn"]},
                "claims": ["aud", "sub"], "unmapped": ["uid"], "single": ["edupersonprincipalname"],
                "session": ["sub"], "subjectTypePrefix": "urn:oasis:names:tc:SAML:2.0:nameid-format"}


def test_an_assertion_s_attributes_are_the_keys_the_guide_maps_them_to():
    assert r.saml_claims(SAML_KEYS) == SAML_SECTION


@pytest.mark.parametrize("broken", [
    None, {}, {"attributes": {}}, {"attributes": {"urn:oid:2.5.4.3": ""}}, {"attributes": {" ": "cn"}},
    {"claims": []}, {"claims": ["sub", "aud"]}, {"session": []}, {"identifiers": {"urn:oid:2.5.4.3": ["cn"]}},
    {"identifiers": {"2.5.4.3": []}},
    # A key is held one way, in any case, and a session keeps none an attribute gives.
    {"claims": ["CN", "aud", "sub"]}, {"unmapped": ["cn"]}, {"single": ["sub"]}, {"session": ["cn"]},
    {"subjectTypePrefix": ""}, {"subjectTypePrefix": "urn:x:"},
])
def test_the_built_document_carries_the_saml_keys_and_malformed_ones_are_refused(broken):
    document = r.build(ANCHOR_SERVICES, "a test", [])
    assert document["samlClaims"] == r.saml_claims(r.load_saml_claims())
    assert r.validate(document, []) == []
    problem = ("samlClaims is not the key each attribute of an assertion is read as, the keys holding its other parts, "
               "those no attribute is named for, the ones of its other parts a session keeps, and the prefix a subject "
               "type is written without")
    assert problem not in r.validate(dict(document, samlClaims=SAML_SECTION), [])
    section = {**SAML_SECTION, **broken} if broken else broken
    assert problem in r.validate(dict(document, samlClaims=section), [])


# --------------------------------------------------------------------------- #
# sharedOidcProviders: the condition keys a role trusting a shared provider has to evaluate
# --------------------------------------------------------------------------- #
@pytest.mark.parametrize("broken", [{}, {"b.example": ["b.example:sub"], "a.example": ["a.example:sub"]},
                                    {"a.example": []}, {"a.example": ["sub"]}, {"a.example": "a.example:sub"}])
def test_each_shared_issuer_carries_the_keys_required_of_it_and_a_malformed_one_is_refused(broken):
    source = {"providers": [{"required": {"b.example": ["b.example:sub", "b.example:ref"]}},
                            {"required": {"a.example": ["sts:RoleSessionName"]}}]}
    assert list(r.shared_oidc_providers(source).items()) == [
        ("a.example", ["sts:RoleSessionName"]), ("b.example", ["b.example:sub", "b.example:ref"])]
    document = r.build(ANCHOR_SERVICES, "a test", [])
    assert document["sharedOidcProviders"] == r.shared_oidc_providers(r.load_shared_oidc_providers())
    assert ("sharedOidcProviders is not each issuer, sorted, with the condition keys required of it"
            in r.validate(dict(document, sharedOidcProviders=broken), []))


# --------------------------------------------------------------------------- #
# guestSessionPolicy: the session policies an identity pool limits its guests with
# --------------------------------------------------------------------------- #
GUEST_POLICY_SOURCE = {
    "inlinePolicy": {"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": ["s3:*", "sdb:*"], "Resource": ["*"]}]},
    "exceptInOtherRegions": ["sdb:*", "sumerian:View*"], "managedPolicy": "GuestPolicy"}


@pytest.mark.parametrize("broken", [
    None, {}, {"defaultRegions": GUEST_POLICY_SOURCE["inlinePolicy"], "managedPolicy": "GuestPolicy"},
    {"defaultRegions": {"Statement": []}, "otherRegions": GUEST_POLICY_SOURCE["inlinePolicy"],
     "managedPolicy": "GuestPolicy"}])
def test_a_guests_policy_leaves_out_what_other_regions_do_and_a_malformed_one_is_refused(broken):
    section = r.guest_session_policy(GUEST_POLICY_SOURCE)
    assert section["defaultRegions"] == GUEST_POLICY_SOURCE["inlinePolicy"]
    assert section["otherRegions"]["Statement"] == [{"Effect": "Allow", "Action": ["s3:*"], "Resource": ["*"]}]
    assert section["managedPolicy"] == "GuestPolicy"
    document = r.build(ANCHOR_SERVICES, "a test", [])
    assert document["guestSessionPolicy"] == r.guest_session_policy(r.load_guest_session_policy())
    assert document["guestSessionPolicy"]["managedPolicy"] in r.load_managed_policy_documents()
    assert ("guestSessionPolicy is not the policy of each kind of Region, allowing actions, with the name of the "
            "managed one beside it") in r.validate(dict(document, guestSessionPolicy=broken), [])


# --------------------------------------------------------------------------- #
# webIdentitySession: the claims a web identity token names, limits and authorizes its session with
# --------------------------------------------------------------------------- #
SESSION_CLAIMS = {
    "sessionName": {"member": "RoleSessionName", "claim": "https://aws.amazon.com/role_session_name",
                    "refused": "ValidationError", "invalid": "InvalidIdentityToken", "sentences": ["a sentence"]},
    "sessionDuration": {"member": "DurationSeconds", "claim": "https://aws.amazon.com/session_duration", "least": 900,
                        "most": 43200, "invalid": "InvalidIdentityToken", "sentences": ["a sentence"]},
    "sessionRole": {"member": "RoleArn", "claim": "https://aws.amazon.com/roles", "invalid": "InvalidIdentityToken",
                    "key": "sts:RoleAuthorizedByIdp", "authorized": "true", "unclaimed": "false", "delimiter": ";",
                    "sentences": ["a sentence"], "guideSentences": ["a sentence"]},
}


def test_a_web_identity_session_is_named_limited_and_authorized_by_the_claims_the_api_reference_gives():
    assert r.web_identity_session(SESSION_CLAIMS) == {
        "name": {"claim": "https://aws.amazon.com/role_session_name", "member": "RoleSessionName",
                 "refused": "ValidationError", "invalid": "InvalidIdentityToken"},
        "duration": {"claim": "https://aws.amazon.com/session_duration", "member": "DurationSeconds", "least": 900,
                     "most": 43200, "invalid": "InvalidIdentityToken"},
        "role": {"claim": "https://aws.amazon.com/roles", "member": "RoleArn", "invalid": "InvalidIdentityToken",
                 "key": "sts:RoleAuthorizedByIdp", "authorized": "true", "unclaimed": "false", "delimiter": ";"}}


def test_the_vendored_session_claims_are_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_web_identity_session(tmp_path / "missing.json")


NAMED = r.web_identity_session(SESSION_CLAIMS)


@pytest.mark.parametrize("broken", [
    {"name": NAMED["name"]},
    dict(NAMED, extra={}),
    dict(NAMED, name=dict(NAMED["name"], claim="role_session_name")),
    dict(NAMED, name=dict(NAMED["name"], refused="")),
    dict(NAMED, name={key: value for key, value in NAMED["name"].items() if key != "invalid"}),
    dict(NAMED, duration=dict(NAMED["duration"], least=43200)),
    dict(NAMED, duration=dict(NAMED["duration"], least=0)),
    dict(NAMED, duration=dict(NAMED["duration"], most="43200")),
    dict(NAMED, duration=dict(NAMED["duration"], least=True)),
    dict(NAMED, duration=dict(NAMED["duration"], claim="https://example.com/session_duration")),
    {key: value for key, value in NAMED.items() if key != "role"},
    dict(NAMED, role=dict(NAMED["role"], key="RoleAuthorizedByIdp")),
    dict(NAMED, role=dict(NAMED["role"], unclaimed="true")),
    dict(NAMED, role=dict(NAMED["role"], authorized="yes")),
    dict(NAMED, role=dict(NAMED["role"], delimiter=";;")),
    dict(NAMED, role=dict(NAMED["role"], delimiter="a")),
    dict(NAMED, role={key: value for key, value in NAMED["role"].items() if key != "delimiter"}),
    [],
    {},
    None,
])
def test_the_built_document_carries_the_vendored_session_claims_and_malformed_ones_are_refused(broken):
    document = r.build(ANCHOR_SERVICES, "a test", [])
    assert document["webIdentitySession"] == r.web_identity_session(r.load_web_identity_session())
    assert document["webIdentitySession"]["name"]["claim"] == "https://aws.amazon.com/role_session_name"
    assert r.validate(document, []) == []
    broken_document = dict(document, webIdentitySession=broken)
    if broken is None:
        del broken_document["webIdentitySession"]
    assert ("webIdentitySession is not the claims naming, limiting and authorizing a session, each with its member and "
            "error codes, the seconds the limiting one takes and the key the authorizing one sets") \
        in r.validate(broken_document, [])


# --------------------------------------------------------------------------- #
# scope_namespaces: the namespace of a name a client signs or is routed under
# --------------------------------------------------------------------------- #
def listed(namespace: str, clients: dict[str, list[str]], actions: list[str] | None = None) -> dict:
    """A reference document listing each client's operations, none authorized by an action of another name."""
    return {
        "Name": namespace,
        "Actions": [{"Name": name} for name in (actions or [])],
        "Operations": [{"Name": operation, "AuthorizedActions": [], "SDK": [{"Name": client, "Package": "Boto3"}]}
                       for client, operations in clients.items() for operation in operations],
    }


def test_a_signing_name_and_endpoint_prefix_that_are_no_namespace_take_the_clients():
    documents = [listed("iot", {"iot-data": ["Publish"], "iot": ["DescribeThing"]})]
    metadata = {"iot-data": {"signingName": "iotdata", "endpointPrefix": "data-ats.iot"},
                "iot": {"endpointPrefix": "iot"}}
    assert r.scope_namespaces(documents, metadata) == {"data-ats.iot": "iot", "iot-data": "iot", "iotdata": "iot"}


def test_the_endpoint_prefix_signs_a_client_whose_model_gives_no_signing_name():
    documents = [listed("cloudwatch", {"cloudwatch": ["PutMetricData"]})]
    assert r.scope_namespaces(documents, {"cloudwatch": {"endpointPrefix": "monitoring"}}) == {"monitoring": "cloudwatch"}


def test_a_name_that_is_a_namespace_is_never_moved():
    # EventBridge V2 signs events, a namespace; its endpoint prefix eventsv2 is none.
    documents = [listed("events", {"eventbridgev2": ["CreateSubscriber"]}), listed("eventbridgev2", {})]
    metadata = {"eventbridgev2": {"signingName": "events", "endpointPrefix": "eventsv2"}}
    assert r.scope_namespaces(documents, metadata) == {"eventsv2": "events"}


def test_a_name_the_reference_gives_no_one_namespace_is_left_out():
    documents = [listed("one", {"split": ["GetOne"], "first": ["GetFirst"]}),
                 listed("two", {"split": ["GetTwo"], "second": ["GetSecond"]})]
    metadata = {"split": {"endpointPrefix": "split"}, "first": {"endpointPrefix": "shared"},
                "second": {"endpointPrefix": "shared"}}
    assert r.scope_namespaces(documents, metadata) == {"first": "one", "second": "two"}


def test_a_client_botocore_does_not_model_goes_by_its_own_name():
    assert r.scope_namespaces([listed("iotjobsdata", {"iot-jobs-data": ["DescribeJobExecution"]})], {}) \
        == {"iot-jobs-data": "iotjobsdata"}


def test_the_routed_namespaces_read_a_scope_that_is_no_namespace_under_its_namespace():
    routes = {"models": {"iot": {"credentialScope": "iot", "operations": {"DescribeThing": {"method": "GET"}}},
                         "iot-data": {"credentialScope": "iotdata", "operations": {"Publish": {"method": "POST"}}}}}
    scopes = {"iotdata": "iot"}
    assert r.routed_namespaces(routes, scopes) == ["iot"]
    assert r.route_methods(routes, scopes) == {"iot": {"DescribeThing": ["GET"], "Publish": ["POST"]}}


@pytest.mark.parametrize("scopes", [
    {"b": "iot", "a": "iot"},
    {"iot": "iot"},
    {"iotdata": "Not A Namespace"},
    {"bad name!": "iot"},
    ["iotdata"],
])
def test_a_malformed_scope_table_is_rejected(scopes):
    document = anchored()
    document["scopeNamespaces"] = scopes
    assert any("scopeNamespaces" in problem for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# function_url_invocation: what a Lambda function URL invocation is checked for
# --------------------------------------------------------------------------- #
def url_statement(action: str, operator: str, key: str, value: str) -> dict:
    return {"Effect": "Allow", "Principal": "*", "Action": action, "Resource": "arn:aws:lambda:us-east-1:1:function:f",
            "Condition": {operator: {key: value}}}


def url_auth_type(auth_type: str, actions: list[str] | None = None, statements: list[dict] | None = None) -> dict:
    return {"authType": auth_type,
            "required": {"paragraph": f"If you choose the {auth_type} auth type, ...",
                         "actions": actions or ["lambda:InvokeFunctionUrl", "lambda:InvokeFunction"]},
            "example": statements if statements is not None else [
                url_statement("lambda:InvokeFunctionUrl", "StringEquals", "lambda:FunctionUrlAuthType", auth_type),
                url_statement("lambda:InvokeFunction", "Bool", "lambda:InvokedViaFunctionUrl", "true")]}


# The governance section's key describing what a URL has, with the member the actions configuring a URL set.
URL_KEYS = [{"key": "lambda:FunctionUrlAuthType", "operations": ["CreateFunctionUrlConfig", "UpdateFunctionUrlConfig"],
             "member": "AuthType", "row": "...", "says": ["..."]}]
URL_PERMISSIONS = {"authTypes": [url_auth_type("AWS_IAM"), url_auth_type("NONE")], "keys": URL_KEYS}
URL_MEMBERS = {"FunctionUrl": "FunctionUrl", "FunctionArn": "FunctionArn", "AuthType": "FunctionUrlAuthType",
               "InvokeMode": "InvokeMode"}


def test_a_function_url_invocation_needs_the_actions_the_guide_names_with_the_keys_it_carries():
    assert r.function_url_invocation([LAMBDA_INVOKE], URL_PERMISSIONS, URL_MEMBERS) == {"actions": [
        {"action": "lambda:InvokeFunctionUrl", "keys": {
            # Each example gives its own auth type: the stored URL's member the page says the key describes.
            "lambda:FunctionArn": {"member": "FunctionArn"},
            "lambda:FunctionUrlAuthType": {"member": "AuthType"}}},
        # Every example gives one value; no member of the URL is named as lambda:EventSourceToken.
        {"action": "lambda:InvokeFunction", "keys": {"lambda:InvokedViaFunctionUrl": {"value": "true"}}}]}


def test_no_guide_or_no_lambda_reference_gives_no_function_url_invocation():
    assert r.function_url_invocation([LAMBDA_INVOKE], None, URL_MEMBERS) == {}
    assert r.function_url_invocation([CLOUDWATCH], URL_PERMISSIONS, URL_MEMBERS) == {}
    # The page's actions name the namespace: actions of two are not one function URL's.
    other = {**URL_PERMISSIONS, "authTypes": [{**url_auth_type("AWS_IAM"),
                                               "required": {"actions": ["lambda:InvokeFunctionUrl", "s3:GetObject"]}}]}
    with pytest.raises(ValueError, match="names actions of \\['lambda', 's3'\\], not of one namespace"):
        r.function_url_invocation([LAMBDA_INVOKE], other, URL_MEMBERS)


def test_the_stored_function_url_is_what_every_operation_setting_it_answers_with(monkeypatch):
    # "lambda:CreateFunctionUrlConfig – Create a function URL and set its AuthType", and the update likewise: the
    # members both answer with, of the same shape, are the stored URL's.
    model = {"operations": {"CreateFunctionUrlConfig": {"output": {"shape": "CreateOut"}},
                            "UpdateFunctionUrlConfig": {"output": {"shape": "UpdateOut"}}},
             "shapes": {"CreateOut": {"members": {"FunctionArn": {"shape": "FunctionArn"},
                                                  "AuthType": {"shape": "FunctionUrlAuthType"},
                                                  "CreationTime": {"shape": "Timestamp"}}},
                        "UpdateOut": {"members": {"FunctionArn": {"shape": "FunctionArn"},
                                                  "AuthType": {"shape": "FunctionUrlAuthType"},
                                                  "CreationTime": {"shape": "String"},
                                                  "LastModifiedTime": {"shape": "Timestamp"}}}}}
    monkeypatch.setattr(r, "resolve_botocore_data", lambda _: ("data", None))
    monkeypatch.setattr(r, "latest_model_dir", lambda data, namespace: (data, namespace))
    monkeypatch.setattr(r, "load_model", lambda found: model if found == ("data", "lambda") else {})
    assert r.function_url_members("lambda", URL_PERMISSIONS) == {"FunctionArn": "FunctionArn",
                                                                 "AuthType": "FunctionUrlAuthType"}
    # An operation botocore does not model answers with nothing the others are known to share.
    unknown = {**URL_PERMISSIONS, "keys": [{**URL_KEYS[0], "operations": ["CreateFunctionUrlConfig", "PutUrl"]}]}
    assert r.function_url_members("lambda", unknown) == {}


@pytest.mark.parametrize(("auth_types", "message"), [
    ([url_auth_type("AWS_IAM"), url_auth_type("NONE", ["lambda:InvokeFunctionUrl"])],
     "names .* for NONE but"),
    ([url_auth_type("AWS_IAM", statements=[url_statement("lambda:InvokeFunctionUrl", "StringEquals",
                                                         "lambda:FunctionUrlAuthType", "AWS_IAM")]),
      url_auth_type("NONE")], "AWS_IAM example grants .* but its paragraph names"),
    # A paragraph read as naming fewer actions than its example grants: the table would drop a check.
    ([url_auth_type("AWS_IAM", ["lambda:InvokeFunctionUrl"]), url_auth_type("NONE", ["lambda:InvokeFunctionUrl"])],
     "AWS_IAM example grants .* but its paragraph names"),
    ([url_auth_type("AWS_IAM", ["lambda:InvokeFunctionUrl", "lambda:InvokeUrl"],
                    [url_statement("lambda:InvokeFunctionUrl", "StringEquals", "lambda:FunctionUrlAuthType",
                                   "AWS_IAM"), url_statement("lambda:InvokeUrl", "Bool", "lambda:Url", "true")]),
      url_auth_type("NONE", ["lambda:InvokeFunctionUrl", "lambda:InvokeUrl"],
                    [url_statement("lambda:InvokeFunctionUrl", "StringEquals", "lambda:FunctionUrlAuthType", "NONE"),
                     url_statement("lambda:InvokeUrl", "Bool", "lambda:Url", "true")])],
     "which the reference does not list"),
    ([url_auth_type("AWS_IAM", statements=[
        url_statement("lambda:InvokeFunctionUrl", "StringEquals", "lambda:Principal", "AWS_IAM"),
        url_statement("lambda:InvokeFunction", "Bool", "lambda:InvokedViaFunctionUrl", "true")]),
      url_auth_type("NONE")], "which the reference does not list for it"),
    ([url_auth_type("AWS_IAM", statements=[
        url_statement("lambda:InvokeFunctionUrl", "StringEquals", "lambda:FunctionUrlAuthType", "AWS_IAM"),
        url_statement("lambda:InvokeFunction", "Bool", "lambda:InvokedViaFunctionUrl", "false")]),
      url_auth_type("NONE")], "neither each auth type's own nor one value for all"),
])
def test_function_url_permissions_that_no_longer_say_one_thing_fail_the_generation(auth_types, message):
    with pytest.raises(ValueError, match=message):
        r.function_url_invocation([LAMBDA_INVOKE], {"authTypes": auth_types, "keys": URL_KEYS}, URL_MEMBERS)


@pytest.mark.parametrize("described", [[], [{**URL_KEYS[0], "member": "Type"}]])
def test_an_auth_type_key_the_page_gives_no_member_of_the_stored_url_fails_the_generation(described):
    with pytest.raises(ValueError, match="lambda:FunctionUrlAuthType for lambda:InvokeFunctionUrl .* neither"):
        r.function_url_invocation([LAMBDA_INVOKE], {**URL_PERMISSIONS, "keys": described}, URL_MEMBERS)


@pytest.mark.parametrize("invocation", [
    None,
    {"actions": []},
    {"actions": [{"action": "iam:PassRole", "keys": {}}]},
    {"actions": [{"action": "lambda:InvokeFunction", "keys": {"lambda:InvokedViaFunctionUrl": {}}}]},
    {"actions": [{"action": "lambda:InvokeFunction",
                  "keys": {"lambda:InvokedViaFunctionUrl": {"member": "A", "value": "true"}}}]},
    {"actions": [{"action": "lambda:InvokeFunctionUrl", "keys": {"lambda:FunctionUrlAuthType": {"member": "AuthType"},
                                                                  "lambda:FunctionArn": {"member": "FunctionArn"}}}]},
    {"actions": [{"action": "lambda:InvokeFunction", "keys": {}}, {"action": "lambda:InvokeFunction", "keys": {}}]},
])
def test_a_malformed_function_url_invocation_is_rejected(invocation):
    document = anchored()
    document["functionUrlInvocation"] = invocation
    assert any(problem.startswith("functionUrlInvocation") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# execute_api_invocation: what calling an API Gateway API under IAM authorization is checked for
# --------------------------------------------------------------------------- #
def execute_api_permissions(verb: str = "invoke", actions: list[str] | None = None,
                            uses: dict[str, str] | None = None, namespace: str = "execute-api",
                            like: str = "REST APIs", existing: list[str] | None = None,
                            websocket_namespace: str = "execute-api",
                            route_format: str = "arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/"
                                                "{route-key}",
                            connections_format: str = "arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/"
                                                      "POST/@connections",
                            authorizer_verb: str = "invoke", examples: dict[str, list[str]] | None = None,
                            authorizer_like: str = "REST APIs", exceptions: list[str] | None = None) -> dict:
    listed = {"*": "which represents all of the following actions.",
              "Invoke": "used to invoke an API upon a client request.",
              "InvalidateCache": "used to invalidate API cache upon a client request."} if uses is None else uses
    return {"rest": {"paragraph": f"... permit a specified API caller to {verb} the API method ...", "verb": verb,
                     "authorizationType": "AWS_IAM", "actionsParagraph": "These actions include ...",
                     "actions": ["execute-api:Invoke", "execute-api:InvalidateCache"] if actions is None else actions},
            "actionFormat": {"actions": [{"action": action, "use": use} for action, use in listed.items()]},
            "http": {"sentence": f"... only if the client has {namespace} permission for the route.",
                     "namespace": namespace, "resourcePolicies": "Resource policies aren't currently supported ..."},
            "webSocket": {"paragraph": f"IAM authorization in WebSocket APIs is similar to that for {like}, ...",
                          "like": like,
                          "actions": {"item": "The execute-api action supports ManageConnections ...",
                                      "namespace": websocket_namespace, "added": "ManageConnections",
                                      "existing": ["Invoke", "InvalidateCache"] if existing is None else existing},
                          "routeFormat": {"item": "WebSocket routes use a different ARN format:",
                                          "format": route_format},
                          "connectionsFormat": {"item": "The @connections API uses the same ARN format as REST APIs:",
                                                "format": connections_format},
                          "signing": "When you use IAM authorization, you must sign requests with ..."},
            "lambdaAuthorizers": {
                "rest": {"sentence": f"... the API Gateway execution service to {authorizer_verb} (Action) ...",
                         "verb": authorizer_verb,
                         "exampleActions": (examples or {}).get("rest", ["execute-api:Invoke"])},
                "http": {"sentence": "If you choose the 1.0 format version, ...", "formatVersion": "1.0",
                         "exampleActions": (examples or {}).get("http", ["execute-api:Invoke"])},
                "webSocket": {"paragraph": f"... is similar to that for {authorizer_like}, ...", "like": authorizer_like,
                              "exceptions": ["You can only use a Lambda authorizer function for the $connect route.",
                                             'In the case of $connect, methodArn ends with "$connect": '
                                             "arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/$connect"]
                              if exceptions is None else exceptions,
                              "exampleActions": (examples or {}).get("webSocket", ["execute-api:Invoke"])}}}


def test_calling_an_api_needs_the_action_the_guide_says_is_used_to_invoke_it_on_a_websocket_route_as_the_guide_writes():
    assert r.execute_api_invocation([EXECUTE_API], execute_api_permissions()) == {
        "action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "connections": CONNECTIONS,
        "authorizerPolicy": "execute-api:Invoke"}


def test_a_lambda_authorizers_policy_is_checked_for_the_action_its_statement_stands_for():
    # The verb the REST authorizer page gives a returned statement's Action names the action through the format.
    uses = {"Invoke": "used to invoke an API upon a client request.",
            "InvalidateCache": "used to invalidate API cache upon a client request."}
    assert r.execute_api_invocation([EXECUTE_API], execute_api_permissions(
        uses=uses, authorizer_verb="invalidate",
        examples={kind: ["execute-api:InvalidateCache"] for kind in ("rest", "http", "webSocket")}))[
        "authorizerPolicy"] == "execute-api:InvalidateCache"


def test_the_connections_api_is_checked_for_the_action_the_websocket_page_adds_on_the_format_of_rest_apis():
    # The reference puts ManageConnections on the REST format Invoke is on too; the page's format fits it.
    assert r.execute_api_invocation([EXECUTE_API], execute_api_permissions())["connections"] == CONNECTIONS


def test_a_websocket_routes_placeholders_are_named_from_their_words_in_their_order():
    assert r.execute_api_invocation([EXECUTE_API], execute_api_permissions(
        route_format="arn:aws:execute-api:{region}:{account-id}:{api-id}/{route-key}/{stage-name}"))[
        "webSocketRoute"] == "arn:${Partition}:execute-api:${Region}:${Account}:${ApiId}/${RouteKey}/${StageName}"


@pytest.mark.parametrize(("document", "message"), [
    # The reference does not list the action the WebSocket page adds.
    ({**EXECUTE_API, "Actions": EXECUTE_API["Actions"][:2]},
     "says execute-api:ManageConnections controls access to the @connections API, which the reference does not list"),
    # The reference puts it on a format no resource of Invoke's has, or on two.
    ({**EXECUTE_API, "Actions": EXECUTE_API["Actions"][:2] + [
        {"Name": "ManageConnections", "Resources": [{"Name": "connection"}]}],
      "Resources": EXECUTE_API["Resources"] + [
          {"Name": "connection", "ARNFormats": ["arn:${Partition}:execute-api:${Region}:${Account}:${ConnectionId}"]}]},
     "not one of execute-api:Invoke's"),
    ({**EXECUTE_API, "Actions": EXECUTE_API["Actions"][:2] + [
        {"Name": "ManageConnections", "Resources": [{"Name": "execute-api-domain"}, {"Name": "execute-api-general"}]}]},
     "not one of execute-api:Invoke's"),
])
def test_a_reference_that_no_longer_says_one_thing_of_the_connections_api_fails_the_generation(document, message):
    with pytest.raises(ValueError, match=message):
        r.execute_api_invocation([document], execute_api_permissions())


def test_no_guide_or_no_execute_api_reference_gives_no_api_invocation():
    assert r.execute_api_invocation([EXECUTE_API], None) == {}
    assert r.execute_api_invocation([CLOUDWATCH], execute_api_permissions()) == {}


@pytest.mark.parametrize(("permissions", "message"), [
    # The permissions model's verb names no action the format lists, or two.
    (execute_api_permissions(verb="call"), "names 0 actions used to call an API, not one"),
    (execute_api_permissions(uses={"Invoke": "used to invoke an API.", "Call": "used to invoke an API."}),
     "names 2 actions used to invoke an API, not one"),
    # The model's policies hold no such action, or the HTTP page names another namespace.
    (execute_api_permissions(actions=["execute-api:InvalidateCache"]), "names .*, not execute-api:Invoke"),
    (execute_api_permissions(namespace="apigateway"), "names .*, not apigateway:Invoke"),
    # An action the reference does not list.
    (execute_api_permissions(uses={"Call": "used to invoke an API upon a client request."},
                             actions=["execute-api:Call"]), "name execute-api:Call, which the reference does not"),
    # The WebSocket page likens its authorization to another API's, or lists other actions or another namespace.
    (execute_api_permissions(like="HTTP APIs"), "is like that of HTTP APIs"),
    (execute_api_permissions(existing=["InvalidateCache"]), r"existing actions \['InvalidateCache'\]"),
    (execute_api_permissions(websocket_namespace="apigateway"), "of apigateway, not execute-api:Invoke's"),
    # A route format of another namespace, or with no Region or account in their places, or no placeholder.
    (execute_api_permissions(route_format="arn:aws:apigateway:{region}:{account-id}:{api-id}/{route-key}"),
     "not one of execute-api with a Region and an account in their places"),
    (execute_api_permissions(route_format="arn:aws:execute-api:us-east-1:{account-id}:{api-id}/{route-key}"),
     "not one of execute-api with a Region and an account in their places"),
    (execute_api_permissions(route_format="arn:aws:execute-api:{region}:{account-id}"),
     "not one of execute-api with a Region and an account in their places"),
    # A resource that is not its placeholders alone, each once: fixed words would name no route.
    (execute_api_permissions(route_format="arn:aws:execute-api:{region}:{account-id}:{api id}/{route-key}"),
     "whose resource is not its placeholders alone, each once"),
    (execute_api_permissions(route_format="arn:aws:execute-api:{region}:{account-id}:not-a-route"),
     "whose resource is not its placeholders alone, each once"),
    (execute_api_permissions(route_format="arn:aws:execute-api:{region}:{account-id}:{api-id}/routes/{route-key}"),
     "whose resource is not its placeholders alone, each once"),
    (execute_api_permissions(route_format="arn:aws:execute-api:{region}:{account-id}:{api-id}/{api-id}"),
     "whose resource is not its placeholders alone, each once"),
    # The action the WebSocket page adds is not in the reference, or on no format of Invoke's, or the page's format
    # of the @connections API does not fit the reference's.
    (execute_api_permissions(connections_format="arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/"
                                                "POST/@connections/{connection-id}"),
     "does not fit the reference's .* segment for segment"),
    (execute_api_permissions(connections_format="arn:aws:apigateway:{region}:{account-id}:{api-id}/{stage-name}/"
                                                "POST/@connections"),
     "not both of execute-api with a partition, Region and account in their places"),
    (execute_api_permissions(connections_format="arn:aws:execute-api:{region}:{account-id}:{api-id}/{stage-name}/"
                                                "POST/@connections?"),
     "does not fit the reference's .* segment for segment"),
    # The authorizer page's verb names no action the format lists, or one the reference does not.
    (execute_api_permissions(authorizer_verb="allow"), "names 0 actions used to allow an API, which a Lambda"),
    (execute_api_permissions(uses={"Invoke": "used to invoke an API upon a client request.",
                                   "Call": "used to call an API."}, authorizer_verb="call"),
     "check a Lambda authorizer's policy for execute-api:Call, which the reference does not list"),
    # An example returning another action, on any of the three pages.
    (execute_api_permissions(examples={"http": ["execute-api:Invoke", "execute-api:InvalidateCache"]}),
     r"examples return \['execute-api:InvalidateCache', 'execute-api:Invoke'\], not execute-api:Invoke alone"),
    (execute_api_permissions(examples={"webSocket": ["execute-api:ManageConnections"]}),
     "examples return .*ManageConnections"),
    # The WebSocket authorizer page likens its authorizers to another API's, or an exception names an action.
    (execute_api_permissions(authorizer_like="HTTP APIs"), "likens its authorizers to those of HTTP APIs"),
    (execute_api_permissions(exceptions=["The returned statement's Action is execute-api:Connect."]),
     "likens its authorizers to those of REST APIs, with the exceptions"),
    # An exception naming one of the reference's actions without the word.
    (execute_api_permissions(exceptions=["The returned policy must allow execute-api:ManageConnections."]),
     "likens its authorizers to those of REST APIs, with the exceptions"),
    (execute_api_permissions(exceptions=["Returned policies are checked for InvalidateCache."]),
     "likens its authorizers to those of REST APIs, with the exceptions"),
])
def test_execute_api_permissions_that_no_longer_say_one_thing_fail_the_generation(permissions, message):
    with pytest.raises(ValueError, match=message):
        r.execute_api_invocation([EXECUTE_API], permissions)


@pytest.mark.parametrize("invocation", [
    None,
    # The server refuses a table without the action, so a missing guide or reference is no table.
    {},
    {"action": "Invoke"},
    {"action": "execute-api:Invoke", "keys": {}},
    {"actions": ["execute-api:Invoke"]},
    # Floci refuses an action without the ARN format of the WebSocket route it is checked on, or without the action a
    # Lambda authorizer's policy is checked for, in its namespace.
    {"action": "execute-api:Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "connections": CONNECTIONS,
     "authorizerPolicy": "Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "connections": CONNECTIONS,
     "authorizerPolicy": "apigateway:Invoke"},
    # The @connections API's action and format: missing, of another namespace, or not one action and one format.
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "authorizerPolicy": "execute-api:Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "authorizerPolicy": "execute-api:Invoke",
     "connections": {"action": "apigateway:ManageConnections", "resource": EXECUTE_API_GENERAL}},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "authorizerPolicy": "execute-api:Invoke",
     "connections": {"action": "execute-api:ManageConnections",
                     "resource": EXECUTE_API_GENERAL.replace("execute-api", "apigateway")}},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "authorizerPolicy": "execute-api:Invoke",
     "connections": {"action": "execute-api:ManageConnections"}},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE, "authorizerPolicy": "execute-api:Invoke",
     "connections": ["execute-api:ManageConnections", EXECUTE_API_GENERAL]},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE.replace("execute-api", "apigateway"),
     "connections": CONNECTIONS, "authorizerPolicy": "execute-api:Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE.replace("${Partition}", "aws"),
     "connections": CONNECTIONS, "authorizerPolicy": "execute-api:Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE.replace("${RouteKey}", "{route-key}"),
     "connections": CONNECTIONS, "authorizerPolicy": "execute-api:Invoke"},
    {"action": "execute-api:Invoke", "webSocketRoute": WEB_SOCKET_ROUTE + " ",
     "connections": CONNECTIONS, "authorizerPolicy": "execute-api:Invoke"},
])
def test_a_malformed_api_invocation_is_rejected(invocation):
    document = anchored()
    document["executeApiInvocation"] = invocation
    assert any(problem.startswith("executeApiInvocation") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# event_source_mapping_role_actions: what an event source mapping's execution role needs on the source it reads
# --------------------------------------------------------------------------- #
SQS_ANCHOR = ANCHOR_SERVICES[0]
LOGS = with_resource(service("logs", {}, ["CreateLogGroup", "PutLogEvents"]), "CreateLogGroup", "log-group",
                     "arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}")


def sqs_mapping_permissions(policy: str = "AWSLambdaSQSQueueExecutionRole", resource: str = "queue") -> dict:
    return {"executionRoles": [mapping_role(policy, resource)]}


def mapping_role(policy: str, resource: str) -> dict:
    return {"sentence": f"The {policy} AWS managed policy includes the permissions that Lambda needs to read from your "
                        f"{resource}.", "policy": policy, "service": "Amazon SQS", "resource": resource}


def execution_policy(*actions: str, policy: str = "AWSLambdaSQSQueueExecutionRole") -> dict:
    return {policy: {"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": list(actions), "Resource": "*"}]}}


def test_a_mapping_role_needs_the_named_policys_actions_on_the_queue_in_its_order():
    policies = execution_policy("sqs:GetQueueAttributes", "logs:CreateLogGroup", "sqs:ReceiveMessage",
                                "sqs:DeleteMessage", "logs:PutLogEvents")
    assert r.event_source_mapping_role_actions([SQS_ANCHOR, LOGS], sqs_mapping_permissions(), policies) == {
        "sqs": {"queue": ["sqs:GetQueueAttributes", "sqs:ReceiveMessage", "sqs:DeleteMessage"]}}


def test_a_stream_mapping_role_needs_the_policys_actions_each_on_the_type_it_acts_on():
    kinesis = acting_on(acting_on(service("kinesis", {}, ["DescribeStreamSummary", "GetRecords", "ListStreams",
                                                          "SubscribeToShard"]),
                                  ["DescribeStreamSummary", "GetRecords"], "stream"), ["SubscribeToShard"], "consumer")
    dynamodb = acting_on(service("dynamodb", {}, ["GetRecords"]), ["GetRecords"], "stream")
    source = {"executionRoles": [mapping_role("AWSLambdaKinesisExecutionRole", "stream"),
                                 mapping_role("AWSLambdaDynamoDBExecutionRole", "stream")]}
    policies = {**execution_policy("kinesis:DescribeStreamSummary", "kinesis:GetRecords", "kinesis:ListStreams",
                                   "kinesis:SubscribeToShard", "logs:PutLogEvents",
                                   policy="AWSLambdaKinesisExecutionRole"),
                **execution_policy("dynamodb:GetRecords", policy="AWSLambdaDynamoDBExecutionRole")}
    assert r.event_source_mapping_role_actions([kinesis, dynamodb, LOGS], source, policies) == {
        "dynamodb": {"stream": ["dynamodb:GetRecords"]},
        "kinesis": {"consumer": ["kinesis:SubscribeToShard"], "stream": ["kinesis:GetRecords"]}}
    # A policy that no longer allows what was measured as not needed is read again by hand.
    with pytest.raises(ValueError, match="no longer allows \\['kinesis:DescribeStreamSummary'\\]"):
        r.event_source_mapping_role_actions([kinesis, LOGS], {"executionRoles": source["executionRoles"][:1]},
                                            execution_policy("kinesis:GetRecords",
                                                             policy="AWSLambdaKinesisExecutionRole"))
    # A source whose service the reference documents do not hold is left out, as every other section does.
    assert r.event_source_mapping_role_actions([dynamodb, LOGS], source, policies) == {
        "dynamodb": {"stream": ["dynamodb:GetRecords"]}}


def test_two_policies_for_one_source_fail_the_generation():
    source = {"executionRoles": [mapping_role("AWSLambdaSQSQueueExecutionRole", "queue")] * 2}
    with pytest.raises(ValueError, match="two policies for event sources of sqs"):
        r.event_source_mapping_role_actions([SQS_ANCHOR], source, execution_policy("sqs:ReceiveMessage"))


def test_an_action_on_several_resource_types_fails_the_generation():
    queue = copy.deepcopy(SQS_ANCHOR)
    next(action for action in queue["Actions"] if action["Name"] == "ReceiveMessage")["Resources"].append(
        {"Name": "other"})
    with pytest.raises(ValueError, match="sqs:ReceiveMessage, which the Service Reference gives the resource types"):
        r.event_source_mapping_role_actions([queue], sqs_mapping_permissions(), execution_policy("sqs:ReceiveMessage"))


def test_a_statement_given_as_one_action_counts_and_a_denying_one_does_not():
    policies = {"AWSLambdaSQSQueueExecutionRole": {"Statement": [
        {"Effect": "Allow", "Action": "sqs:ReceiveMessage", "Resource": "*"},
        {"Effect": "Deny", "Action": ["sqs:DeleteMessage"], "Resource": "*"}]}}
    assert r.event_source_mapping_role_actions([SQS_ANCHOR], sqs_mapping_permissions(), policies) == {
        "sqs": {"queue": ["sqs:ReceiveMessage"]}}


def test_no_guide_gives_no_mapping_role_actions():
    assert r.event_source_mapping_role_actions([SQS_ANCHOR], None, execution_policy("sqs:ReceiveMessage")) == {}


@pytest.mark.parametrize(("permissions", "policies", "message"), [
    # The page names a policy the catalog does not hold.
    (sqs_mapping_permissions(policy="AWSLambdaSQSExecutionRole"), execution_policy("sqs:ReceiveMessage"),
     "names AWSLambdaSQSExecutionRole for an event source mapping, which the managed policy catalog does not hold"),
    # A wildcard names no one action to check.
    (sqs_mapping_permissions(), execution_policy("sqs:*"), "allows \\['sqs:\\*'\\], which name no one action"),
    # The policy allows nothing on the resource the sentence reads, or the sentence names a resource no action is on.
    (sqs_mapping_permissions(), execution_policy("logs:CreateLogGroup"), "on a queue of \\[\\], not of one"),
    (sqs_mapping_permissions(resource="stream"), execution_policy("sqs:ReceiveMessage"), "on a stream of \\[\\]"),
])
def test_mapping_role_sources_that_no_longer_say_one_thing_fail_the_generation(permissions, policies, message):
    with pytest.raises(ValueError, match=message):
        r.event_source_mapping_role_actions([SQS_ANCHOR, LOGS], permissions, policies)


def test_actions_on_the_resource_of_several_namespaces_fail_the_generation():
    elsewhere = acting_on(service("sns", {}, ["ReceiveMessage"]), ["ReceiveMessage"], "queue")
    with pytest.raises(ValueError, match="of \\['sns', 'sqs'\\], not of one namespace"):
        r.event_source_mapping_role_actions([SQS_ANCHOR, elsewhere], sqs_mapping_permissions(),
                                            execution_policy("sqs:ReceiveMessage", "sns:ReceiveMessage"))


def test_the_vendored_sources_give_what_was_measured():
    assert r.event_source_mapping_role_actions(ANCHOR_SERVICES, r.load_sqs_mapping_permissions(),
                                               r.load_managed_policy_documents()) == {
        "sqs": {"queue": ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueAttributes"]},
        "dynamodb": {"stream": ["dynamodb:DescribeStream", "dynamodb:GetRecords", "dynamodb:GetShardIterator"]}}


@pytest.mark.parametrize("roles", [
    None,
    # The server refuses a table without the actions, so a missing guide is no table.
    {},
    {"sqs": {}},
    {"sqs": ["sqs:ReceiveMessage"]},
    {"sqs": {"queue": []}},
    {"sqs": {"queue": "sqs:ReceiveMessage"}},
    {"sqs": {"queue": ["ReceiveMessage"]}},
    {"sqs": {"queue": ["sns:Publish"]}},
    {"sqs": {"queue": ["sqs:ReceiveMessage"], "dead-letter-queue": []}},
    {"sqs": {"queue": ["sqs:ReceiveMessage", "sqs:ReceiveMessage"]}},
])
def test_malformed_mapping_role_actions_are_rejected(roles):
    document = anchored()
    document["eventSourceMappingRoleActions"] = roles
    assert any(problem.startswith("eventSourceMappingRoleActions") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# on_failure_destination_role_actions: what sending a discarded batch's record needs on its destination
# --------------------------------------------------------------------------- #
QUEUE_FORMAT = "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"
SNS_TOPIC_FORMAT = "arn:${Partition}:sns:${Region}:${Account}:${TopicName}"
KAFKA_TOPIC_FORMAT = "arn:${Partition}:kafka:${Region}:${Account}:topic/${ClusterName}/${ClusterUuid}/${TopicName}"
BUCKET_FORMAT = "arn:${Partition}:s3:::${BucketName}"
OBJECT_FORMAT = "arn:${Partition}:s3:::${BucketName}/${ObjectName}"
DESTINATION_SERVICES = [
    with_resource(service("sqs", {}, ["SendMessage"]), "SendMessage", "queue", QUEUE_FORMAT),
    with_resource(service("sns", {}, ["Publish"]), "Publish", "topic", SNS_TOPIC_FORMAT),
    with_resource(with_resource(service("s3", {}, ["PutObject", "ListBucket", "ListAllMyBuckets"]),
                                "PutObject", "object", OBJECT_FORMAT), "ListBucket", "bucket", BUCKET_FORMAT),
    with_resource(service("kafka-cluster", {}, ["WriteData"]), "WriteData", "topic", KAFKA_TOPIC_FORMAT)]
QUEUE_SEND = [{"action": "sqs:SendMessage", "arnFormats": [QUEUE_FORMAT]}]
BUCKET_WRITE = [{"action": "s3:PutObject", "arnFormats": [OBJECT_FORMAT]},
                {"action": "s3:ListBucket", "arnFormats": [BUCKET_FORMAT]}]


def destination_permissions(**actions: list[str]) -> dict:
    return {"destinations": [{"destination": destination, "actions": needed}
                             for destination, needed in actions.items()]}


def test_a_destination_needs_the_guides_actions_in_its_order_by_namespace():
    assert r.on_failure_destination_role_actions(DESTINATION_SERVICES, destination_permissions(
        SQS=["sqs:SendMessage"], S3=["s3:PutObject", "s3:ListBucket"])) == {
        "s3": BUCKET_WRITE, "sqs": QUEUE_SEND}


def test_no_guide_gives_no_destination_role_actions():
    assert r.on_failure_destination_role_actions(DESTINATION_SERVICES, None) == {}


def test_a_destination_of_a_service_the_reference_does_not_hold_is_left_out():
    assert r.on_failure_destination_role_actions(DESTINATION_SERVICES[:1], destination_permissions(
        SQS=["sqs:SendMessage"], S3=["s3:PutObject"])) == {"sqs": QUEUE_SEND}


@pytest.mark.parametrize(("permissions", "message"), [
    (destination_permissions(S3=["s3:PutObject", "s3:WriteBucket"]),
     "gives \\['s3:WriteBucket'\\] on an S3 destination, which the reference puts on no resource"),
    (destination_permissions(S3=["s3:ListAllMyBuckets"]), "which the reference puts on no resource"),
    (destination_permissions(S3=["s3:PutObject", "sns:Publish"]), "actions of \\['s3', 'sns'\\] on an S3 destination"),
    (destination_permissions(S3=["s3:PutObject"], Bucket=["s3:ListBucket"]), "not of one namespace of its own"),
])
def test_destination_sources_that_no_longer_say_one_thing_fail_the_generation(permissions, message):
    with pytest.raises(ValueError, match=message):
        r.on_failure_destination_role_actions(DESTINATION_SERVICES, permissions)


def test_an_action_on_several_resources_carries_the_formats_of_each():
    s3 = with_resource(service("s3", {}, ["PutObject"]), "PutObject", "object", OBJECT_FORMAT)
    s3["Actions"][0]["Resources"].append({"Name": "accesspointobject"})
    access_point = "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}/object/${ObjectName}"
    s3["Resources"].append({"Name": "accesspointobject", "ARNFormats": [access_point]})
    assert r.on_failure_destination_role_actions([s3], destination_permissions(S3=["s3:PutObject"])) == {
        "s3": [{"action": "s3:PutObject", "arnFormats": [access_point, OBJECT_FORMAT]}]}


def test_the_vendored_destinations_give_the_guides_actions():
    assert r.on_failure_destination_role_actions(DESTINATION_SERVICES, r.load_sqs_mapping_permissions()) == {
        "kafka-cluster": [{"action": "kafka-cluster:WriteData", "arnFormats": [KAFKA_TOPIC_FORMAT]}],
        "s3": BUCKET_WRITE,
        "sns": [{"action": "sns:Publish", "arnFormats": [SNS_TOPIC_FORMAT]}], "sqs": QUEUE_SEND}


@pytest.mark.parametrize("roles", [
    None,
    {},
    {"s3": []},
    {"s3": ["s3:PutObject"]},
    {"s3": QUEUE_SEND},
    {"s3": BUCKET_WRITE + BUCKET_WRITE},
    {"s3": [{"action": "s3:PutObject", "arnFormats": []}]},
    {"s3": [{"action": "s3:PutObject", "arnFormats": ["object"]}]},
    {"s3": [{"action": "s3:PutObject"}]},
])
def test_malformed_destination_role_actions_are_rejected(roles):
    document = anchored()
    document["onFailureDestinationRoleActions"] = roles
    assert any(problem.startswith("onFailureDestinationRoleActions") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# caller_run_requests: what an operation's service reads and writes as its caller while it runs
# --------------------------------------------------------------------------- #
CALLER_SERVICES = [
    service("dynamodb", {}, ["BulkPutItems"]),
    acting_on(with_resource(with_resource(
        service("s3", {}, ["ListBucket", "GetObject", "PutObject", "AbortMultipartUpload", "ListAllMyBuckets"]),
        "ListBucket", "bucket", BUCKET_FORMAT), "GetObject", "object", OBJECT_FORMAT),
        ["PutObject", "AbortMultipartUpload"], "object")]
S3_CONFIGURATION = {"type": "structure", "members": {"S3Bucket": {"shape": "S3Bucket"},
                                                     "S3BucketOwner": {"shape": "S3BucketOwner"}}}
CALLER_MODELS = {
    "dynamodb": {
        "metadata": {"serviceAbbreviation": "DynamoDB", "serviceFullName": "Amazon DynamoDB",
                     "endpointPrefix": "dynamodb"},
        "operations": {"StartBulkPutItems": {"input": {"shape": "StartBulkPutItemsInput"}},
                       "ExportTableToPointInTime": {"input": {"shape": "ExportTableToPointInTimeInput"}}},
        "shapes": {"StartBulkPutItemsInput": {"type": "structure", "members": {
            "InputS3Configuration": {"shape": "InputS3Configuration"},
            "OutputS3Configuration": {"shape": "OutputS3Configuration"}}},
            "InputS3Configuration": S3_CONFIGURATION, "OutputS3Configuration": S3_CONFIGURATION,
            # S3BucketOwner is a member of another request too, which the lists do not mean.
            "ExportTableToPointInTimeInput": {"type": "structure", "members": {
                "S3BucketOwner": {"shape": "S3BucketOwner"}}}}},
    "s3": {"metadata": {"serviceAbbreviation": "Amazon S3", "serviceFullName": "Amazon Simple Storage Service"}},
    "kms": {"metadata": {"serviceAbbreviation": "KMS", "serviceFullName": "AWS Key Management Service"}},
}


def caller_models(name: str) -> dict:
    if name not in CALLER_MODELS:
        raise OSError(f"botocore has no model of {name}")
    return CALLER_MODELS[name]


def said(text: str, *code: str) -> dict:
    return {"text": text, "code": list(code)}


CALLER_CREDENTIALS = ("DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a "
                      "DynamoDB service principal, needs bucket access.")
READ_INPUT_LIST = {"lead": [said("To read input from another account:")], "steps": [
    [said("In the caller's identity policy, add the source bucket to AllowS3ReadInput.", "AllowS3ReadInput")],
    [said("In the bucket owner's account, add a bucket policy that grants the caller s3:ListBucket on the bucket and "
          "s3:GetObject on the input prefix.", "s3:ListBucket", "s3:GetObject")],
    [said("In InputS3Configuration, set S3BucketOwner to the bucket owner's account ID.", "InputS3Configuration",
          "S3BucketOwner")]]}
WRITE_OUTPUT_LIST = {"lead": [said("To output results to another account:")], "steps": [
    [said("In the caller's identity policy, allow s3:PutObject and s3:AbortMultipartUpload on the output prefix.",
          "s3:PutObject", "s3:AbortMultipartUpload")],
    [said("In OutputS3Configuration, set S3BucketOwner to the bucket owner's account ID.", "OutputS3Configuration",
          "S3BucketOwner")]]}
READ_INPUT_STATEMENT = {"sid": "AllowS3ReadInput", "effect": "Allow", "actions": ["s3:GetObject", "s3:ListBucket"],
                        "resources": ["arn:aws:s3:::amzn-s3-demo-bucket", "arn:aws:s3:::amzn-s3-demo-bucket/*"]}
BULK_PUT_STATEMENT = {"sid": "AllowBulkPutItems", "effect": "Allow", "actions": ["dynamodb:BulkPutItems"],
                      "resources": ["arn:aws:dynamodb:us-east-1:111122223333:table/MyTable"]}
CALLER_READS = [{"action": "s3:ListBucket", "arnFormats": [BUCKET_FORMAT], "endpoint": "dynamodb"},
                {"action": "s3:GetObject", "arnFormats": [OBJECT_FORMAT], "endpoint": "dynamodb"}]
CALLER_WRITES = [{"action": "s3:PutObject", "arnFormats": [OBJECT_FORMAT], "endpoint": "dynamodb"},
                 {"action": "s3:AbortMultipartUpload", "arnFormats": [OBJECT_FORMAT], "endpoint": "dynamodb"}]


def bulk_access(*lists: dict, credentials: str = CALLER_CREDENTIALS,
                statements: tuple = (READ_INPUT_STATEMENT, BULK_PUT_STATEMENT)) -> dict:
    """The bulk put items page's sections on access, as the fetcher vendors them, with `lists` in the first."""
    return {"page": "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html",
            "sections": [
                {"heading": "Cross-account access", "blocks": [{"sentences": [said(credentials)]}, *lists],
                 "examples": []},
                {"heading": "IAM permissions",
                 "blocks": [{"sentences": [said("Bulk put items requires the following IAM actions.")]}],
                 "examples": [{"lead": [said("The following IAM policy grants the minimum permissions.")],
                               "statements": list(statements)}]}]}


def with_step(listed: dict, *step: dict) -> dict:
    return {"lead": listed["lead"], "steps": [*listed["steps"], list(step)]}


def test_an_operation_reading_and_writing_as_its_caller_needs_each_listed_action_on_what_its_member_names():
    assert r.caller_run_requests(CALLER_SERVICES, bulk_access(READ_INPUT_LIST, WRITE_OUTPUT_LIST), caller_models) == {
        "dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS,
                                           "OutputS3Configuration": CALLER_WRITES}}}


def test_a_page_not_saying_its_service_uses_the_callers_credentials_gives_no_requests():
    source = bulk_access(READ_INPUT_LIST, credentials="DynamoDB uses a service principal to access Amazon S3.")
    assert r.caller_run_requests(CALLER_SERVICES, source, caller_models) == {}


def test_a_service_the_reference_does_not_hold_is_left_out():
    assert r.caller_run_requests(CALLER_SERVICES[:1], bulk_access(READ_INPUT_LIST), caller_models) == {}
    assert r.caller_run_requests(CALLER_SERVICES[1:], bulk_access(READ_INPUT_LIST), caller_models) == {}


@pytest.mark.parametrize(("source", "message"), [
    ({"sections": [{"heading": "Cross-account access", "examples": [], "blocks": [
        {"sentences": [said(CALLER_CREDENTIALS)]}, {"sentences": [said(CALLER_CREDENTIALS)]}]}]}, "2 times"),
    (bulk_access(), "lists nothing its caller needs in 'Cross-account access'"),
    (bulk_access(with_step(READ_INPUT_LIST, said("Allow kms:Decrypt.", "kms:Decrypt"))),
     r"actions of \['kms', 's3'\]"),
    (bulk_access(READ_INPUT_LIST, credentials=CALLER_CREDENTIALS.replace("Amazon S3", "Amazon S4")),
     "which botocore does not name Amazon S4"),
    (bulk_access(READ_INPUT_LIST, credentials=CALLER_CREDENTIALS.replace("DynamoDB uses", "Dynamo uses")),
     r"botocore names \[\] Dynamo, not one service"),
    (bulk_access(READ_INPUT_LIST, statements=(READ_INPUT_STATEMENT,)), "not one service"),
    (bulk_access({"lead": READ_INPUT_LIST["lead"], "steps": READ_INPUT_LIST["steps"][:2]}),
     "not one member of one operation"),
    (bulk_access(with_step(READ_INPUT_LIST, said("Or OutputS3Configuration.", "OutputS3Configuration"))),
     "not one member of one operation"),
    (bulk_access(READ_INPUT_LIST, statements=({**READ_INPUT_STATEMENT, "actions": ["s3:GetObject"]},
                                              BULK_PUT_STATEMENT)),
     r"names AllowS3ReadInput .* whose statement gives \['s3:GetObject'\]"),
    (bulk_access(with_step(WRITE_OUTPUT_LIST, said("And s3:ListAllMyBuckets.", "s3:ListAllMyBuckets"))),
     r"lists \['s3:ListAllMyBuckets'\] .* which the reference puts on no resource"),
    (bulk_access(READ_INPUT_LIST, READ_INPUT_LIST), "lists the requests on InputS3Configuration of "
                                                    "StartBulkPutItems twice"),
])
def test_caller_run_request_sources_that_no_longer_say_one_thing_fail_the_generation(source, message):
    with pytest.raises(ValueError, match=message):
        r.caller_run_requests(CALLER_SERVICES, source, caller_models)


def test_the_vendored_bulk_page_gives_what_a_bulk_operation_reads_and_writes_as_its_caller():
    # botocore's own models, as the generation reads them.
    assert r.caller_run_requests(CALLER_SERVICES, r.load_dynamodb_bulk_access()) == {
        "dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS,
                                           "OutputS3Configuration": CALLER_WRITES}}}


@pytest.mark.parametrize("requests", [
    None,
    [],
    {"dynamodb": []},
    {"dynamodb": {}},
    {"dynamodb": {"StartBulkPutItems": {}}},
    {"dynamodb": {"startBulkPutItems": {"InputS3Configuration": CALLER_READS}}},
    {"dynamodb": {"StartBulkPutItems": {"inputS3Configuration": CALLER_READS}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": []}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS + CALLER_READS}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
        {"action": "dynamodb:GetItem", "arnFormats": [OBJECT_FORMAT]}]}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS + [
        {**each, "endpoint": "dynamodb"} for each in QUEUE_SEND]}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [{"action": "s3:GetObject", "arnFormats": [],
                                                                  "endpoint": "dynamodb"}]}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [{"action": "s3:GetObject", "endpoint": "dynamodb"}]}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
        {key: value for key, value in each.items() if key != "endpoint"} for each in CALLER_READS]}}},
    {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [{**CALLER_READS[0], "endpoint": ""}]}}},
])
def test_malformed_caller_run_requests_are_rejected(requests):
    document = anchored()
    document["callerRunRequests"] = requests
    assert any(problem.startswith("callerRunRequests") for problem in r.validate(document, []))


def test_well_formed_caller_run_requests_validate():
    document = anchored()
    document["callerRunRequests"] = {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS,
                                                                        "OutputS3Configuration": CALLER_WRITES}}}
    assert r.validate(document, []) == []


# --------------------------------------------------------------------------- #
# caller_run_checks: what an operation's service checks again of its caller while it runs
# --------------------------------------------------------------------------- #
TABLE_FORMAT = "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}"
CHECKED_SERVICES = [with_resource(service("dynamodb", {}, ["BulkPutItems"]), "BulkPutItems", "table", TABLE_FORMAT),
                    service("kms", {}, ["Decrypt"])]
RECHECK = "DynamoDB checks the caller's permissions again while the operation runs."
LOSS = said("If the caller loses dynamodb:BulkPutItems on the table, or AWS KMS access to the table's customer managed "
            "key, the operation ends FAILED with DynamoDBAccessDeniedException or KmsAccessDeniedException.",
            "dynamodb:BulkPutItems", "FAILED", "DynamoDBAccessDeniedException", "KmsAccessDeniedException")
CALLING = said("In addition to the DynamoDB actions, the IAM principal that calls StartBulkPutItems needs the Amazon "
               "S3 permissions in the example policy.", "StartBulkPutItems")
KMS_STATEMENT = {"sid": "AllowKMSAccess", "effect": "Allow", "actions": ["kms:Decrypt", "kms:GenerateDataKey"],
                 "resources": ["arn:aws:kms:us-east-1:111122223333:key/key-id"]}
STARTED_HELD_USES = {"dynamodb": {"StartBulkPutItems": [{"action": "kms:Decrypt", "type": "key", "of": "table",
                                                    "held": "SSEDescription.KMSMasterKeyArn"}]}}
RUN_CHECKS = [{"action": "dynamodb:BulkPutItems", "arnFormats": [TABLE_FORMAT],
               "failureCode": "DynamoDBAccessDeniedException"},
              {"held": "kms", "failureCode": "KmsAccessDeniedException"}]
# The generated callerRunRequests and forwarded, as far as a bulk operation goes: S3 asks AWS KMS as its caller for
# the object it reads and the one it writes.
OBJECT_KEY_USE = {"type": "key", "viaService": "kms:ViaService", "endpoint": "s3",
                  "context": {"member": "EncryptionContext", "key": "aws:s3:arn", "arn": "object",
                              "bucketKeyArn": "bucket", "provided": True}}
RUNS = {"run_requests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": CALLER_READS,
                                                            "OutputS3Configuration": CALLER_WRITES}}},
        "forwarded_uses": {"s3": {"GetObject": [{"action": "kms:Decrypt", **OBJECT_KEY_USE}],
                                  "PutObject": [{"action": "kms:GenerateDataKey", **OBJECT_KEY_USE}]}}}


def failure_row(codes: list[str], cause: dict, remedy: dict) -> dict:
    """A row of the running page's table of failure codes, as the fetcher vendors it."""
    return {"codes": codes, "cause": cause, "remedy": remedy}


KMS_ROW = failure_row(["KmsAccessDeniedException", "KmsDisabledException"],
                      said("DynamoDB could not use an AWS KMS key for the table or the Amazon S3 objects during the "
                           "operation"), said("Check the key state and the caller's key permissions"))
TABLE_ROW = failure_row(["DynamoDBAccessDeniedException"],
                        said("The caller no longer has permission to write to the table"),
                        said("Restore dynamodb:BulkPutItems on the table, then resubmit the remainder",
                             "dynamodb:BulkPutItems"))
TIMEOUT_ROW = failure_row(["Timeout"], said("The operation exceeded the maximum processing time"),
                          said("Resubmit the remainder from the completion manifest"))


def failure_codes(*rows: dict) -> dict:
    """The running page's table of failure codes, as the fetcher vendors it, with `rows`."""
    return {"page": "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html",
            "lead": "The following table lists the failure codes that a FAILED operation can report.",
            "rows": list(rows)}


FAILURE_CODES = failure_codes(TIMEOUT_ROW, KMS_ROW, TABLE_ROW)


def rechecking(*blocks: dict, statements: tuple = (BULK_PUT_STATEMENT, KMS_STATEMENT)) -> dict:
    """The bulk put items page's IAM permissions section, as the fetcher vendors it, with `blocks` after its first."""
    return {"page": "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html",
            "sections": [{"heading": "IAM permissions",
                          "blocks": [{"sentences": [said("Bulk put items requires the following IAM actions.")]},
                                     *blocks],
                          "examples": [{"lead": [said("The following IAM policy grants the minimum permissions.")],
                                        "statements": list(statements)}]}]}


def paragraph(*sentences: dict) -> dict:
    return {"sentences": list(sentences)}


def loss_with(*code: str) -> dict:
    """The sentence on what the operation fails with, setting `code` as code."""
    return said(LOSS["text"], *code)


RECHECKED = rechecking(paragraph(CALLING), paragraph(said(RECHECK), LOSS))


def test_an_operation_its_service_checks_again_fails_each_lost_permission_with_its_services_code():
    assert r.caller_run_checks(CHECKED_SERVICES, RECHECKED, STARTED_HELD_USES, FAILURE_CODES, caller_models,
                               **RUNS) == {
        "dynamodb": {"StartBulkPutItems": RUN_CHECKS}}


def test_each_code_is_paired_with_the_check_its_row_names_not_its_place():
    swapped = said(LOSS["text"].replace("DynamoDBAccessDeniedException or KmsAccessDeniedException",
                                        "KmsAccessDeniedException or DynamoDBAccessDeniedException"),
                   "dynamodb:BulkPutItems", "FAILED", "KmsAccessDeniedException", "DynamoDBAccessDeniedException")
    source = rechecking(paragraph(CALLING), paragraph(said(RECHECK), swapped))
    assert r.caller_run_checks(CHECKED_SERVICES, source, STARTED_HELD_USES, FAILURE_CODES, caller_models, **RUNS) == {
        "dynamodb": {"StartBulkPutItems": [RUN_CHECKS[1], RUN_CHECKS[0]]}}


def test_each_code_is_paired_with_the_check_its_row_names_not_its_name():
    crossed = failure_codes(failure_row(["KmsAccessDeniedException"], TABLE_ROW["cause"], TABLE_ROW["remedy"]),
                            failure_row(["DynamoDBAccessDeniedException"], KMS_ROW["cause"], KMS_ROW["remedy"]))
    assert r.caller_run_checks(CHECKED_SERVICES, RECHECKED, STARTED_HELD_USES, crossed, caller_models, **RUNS) == {
        "dynamodb": {"StartBulkPutItems": [{"held": "kms", "failureCode": "DynamoDBAccessDeniedException"},
                                           {**RUN_CHECKS[0], "failureCode": "KmsAccessDeniedException"}]}}


def test_a_page_not_saying_its_service_checks_the_caller_again_gives_no_checks():
    source = rechecking(paragraph(CALLING), paragraph(said("Keep the caller's permissions in place.")))
    assert r.caller_run_checks(CHECKED_SERVICES, source, STARTED_HELD_USES, FAILURE_CODES, caller_models, **RUNS) == {}


# The page granting S3's requests too, so Amazon S3 is one of the services it can mean.
S3_RECHECKED = rechecking(paragraph(CALLING), paragraph(said(RECHECK), LOSS),
                          statements=(BULK_PUT_STATEMENT, READ_INPUT_STATEMENT, KMS_STATEMENT))
S3_SERVICES = CHECKED_SERVICES + CALLER_SERVICES[1:]


def test_a_held_checks_code_whose_row_names_a_service_asking_for_it_too_fails_that_services_requests_too():
    # "an AWS KMS key for the table or the Amazon S3 objects": S3's kms:Decrypt for GetObject and
    # kms:GenerateDataKey for PutObject, made as the caller for the operation's own requests to S3.
    assert r.caller_run_checks(S3_SERVICES, S3_RECHECKED, STARTED_HELD_USES, FAILURE_CODES, caller_models,
                               **RUNS) == {
        "dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["s3"]}]}}


def test_a_row_not_naming_a_service_fails_nothing_of_its_requests_with_the_code():
    table_key = failure_row(KMS_ROW["codes"],
                            said("DynamoDB could not use an AWS KMS key for the table during the operation"),
                            KMS_ROW["remedy"])
    assert r.caller_run_checks(S3_SERVICES, S3_RECHECKED, STARTED_HELD_USES,
                               failure_codes(TIMEOUT_ROW, table_key, TABLE_ROW), caller_models, **RUNS) == {
        "dynamodb": {"StartBulkPutItems": RUN_CHECKS}}


def test_a_service_the_reference_does_not_hold_fails_nothing_with_the_code():
    assert r.caller_run_checks(CHECKED_SERVICES, S3_RECHECKED, STARTED_HELD_USES, FAILURE_CODES, caller_models,
                               **RUNS) == {"dynamodb": {"StartBulkPutItems": RUN_CHECKS}}


@pytest.mark.parametrize("runs", [
    {**RUNS, "forwarded_uses": {}},
    {**RUNS, "run_requests": {}},
    {**RUNS, "forwarded_uses": {"s3": {"GetObject": [{"action": "sqs:SendMessage", **OBJECT_KEY_USE}]}}},
    {**RUNS, "forwarded_uses": {"s3": {"CopyObject": [{"action": "kms:Decrypt", **OBJECT_KEY_USE}]}}},
])
def test_a_row_naming_a_service_whose_requests_ask_nothing_of_the_one_checked_again_fails_the_generation(runs):
    with pytest.raises(ValueError, match="fails kms requests with KmsAccessDeniedException for s3 too, whose requests "
                                         "StartBulkPutItems makes as the caller have it make none to kms"):
        r.caller_run_checks(S3_SERVICES, S3_RECHECKED, STARTED_HELD_USES, FAILURE_CODES, caller_models, **runs)


def test_an_operations_service_the_reference_does_not_hold_is_left_out():
    assert r.caller_run_checks(CHECKED_SERVICES[1:], RECHECKED, STARTED_HELD_USES, FAILURE_CODES, caller_models,
                               **RUNS) == {}


@pytest.mark.parametrize(("source", "held", "failures", "message"), [
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK))), STARTED_HELD_USES, FAILURE_CODES,
     "but not what the operation fails with"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK), said("Items already written stay in the table."))),
     STARTED_HELD_USES, FAILURE_CODES, "but not what the operation fails with"),
    (rechecking(paragraph(said(RECHECK), LOSS)), STARTED_HELD_USES, FAILURE_CODES,
     r"names \[\] of dynamodb's operations"),
    (rechecking(paragraph(CALLING, said("Or ExportTableToPointInTime.", "ExportTableToPointInTime")),
                paragraph(said(RECHECK), LOSS)), STARTED_HELD_USES, FAILURE_CODES,
     r"names \['StartBulkPutItems', 'ExportTableToPointInTime'\] of dynamodb's operations"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK), loss_with(*LOSS["code"][:3]))), STARTED_HELD_USES,
     FAILURE_CODES, r"checks \['kms'\] again with no code"),
    (RECHECKED, STARTED_HELD_USES, failure_codes(TIMEOUT_ROW), r"checks \['dynamodb', 'kms'\] again with no code"),
    (RECHECKED, STARTED_HELD_USES, failure_codes(TIMEOUT_ROW, KMS_ROW, TABLE_ROW,
                                                 failure_row(["KmsAccessDeniedException"], KMS_ROW["cause"],
                                                             KMS_ROW["remedy"])),
     "lists KmsAccessDeniedException in 2 rows of its failure codes, not one"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK), loss_with(*LOSS["code"], "Timeout"))),
     STARTED_HELD_USES, FAILURE_CODES, r"with Timeout, whose row of the running page's failure codes names \[\]"),
    (RECHECKED, STARTED_HELD_USES, failure_codes(KMS_ROW, failure_row(["DynamoDBAccessDeniedException"],
                                                                      KMS_ROW["cause"], TABLE_ROW["remedy"])),
     r"with DynamoDBAccessDeniedException, whose row of the running page's failure codes names "
     r"\['dynamodb', 'kms'\]"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK), loss_with(*LOSS["code"], "KmsDisabledException"))),
     STARTED_HELD_USES, FAILURE_CODES, "fails a lost permission of kms with two codes"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK), loss_with("dynamodb:BulkPutItems", "dynamodb:PutItem",
                                                                         *LOSS["code"][1:]))),
     STARTED_HELD_USES, FAILURE_CODES, "two of one service"),
    (RECHECKED, {"dynamodb": {}}, FAILURE_CODES,
     r"checks kms access again, which StartBulkPutItems's requests on what its resource holds give nothing of"),
    (rechecking(paragraph(CALLING), paragraph(said(RECHECK.replace("DynamoDB checks", "Dynamo checks")), LOSS)),
     STARTED_HELD_USES, FAILURE_CODES, r"botocore names \[\] Dynamo, not one service"),
])
def test_caller_run_check_sources_that_no_longer_say_one_thing_fail_the_generation(source, held, failures, message):
    with pytest.raises(ValueError, match=message):
        r.caller_run_checks(CHECKED_SERVICES, source, held, failures, caller_models, **RUNS)


def test_an_action_checked_again_that_the_reference_puts_on_no_resource_fails_the_generation():
    with pytest.raises(ValueError, match="checks dynamodb:BulkPutItems again, which the reference puts on no resource"):
        r.caller_run_checks([service("dynamodb", {}, ["BulkPutItems"]), CHECKED_SERVICES[1]], RECHECKED,
                            STARTED_HELD_USES, FAILURE_CODES, caller_models, **RUNS)


def test_a_reference_lacking_a_service_or_an_action_checked_again_gives_no_checks():
    assert r.caller_run_checks(CHECKED_SERVICES[:1], RECHECKED, {}, FAILURE_CODES, caller_models, **RUNS) == {}
    assert r.caller_run_checks([service("dynamodb", {}, ["GetItem"]), CHECKED_SERVICES[1]], RECHECKED, {},
                               FAILURE_CODES, caller_models, **RUNS) == {}


def test_the_vendored_bulk_pages_give_what_a_bulk_operation_checks_again_of_its_caller():
    # botocore's own models, as the generation reads them.
    assert r.caller_run_checks(CHECKED_SERVICES + CALLER_SERVICES[1:], r.load_dynamodb_bulk_access(),
                               STARTED_HELD_USES, r.load_dynamodb_bulk_failure_codes(), **RUNS) == {
        "dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["s3"]}]}}


@pytest.mark.parametrize("checks", [
    None,
    [],
    {"dynamodb": {}},
    {"dynamodb": {"StartBulkPutItems": []}},
    {"dynamodb": {"startBulkPutItems": RUN_CHECKS}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], RUN_CHECKS[0]]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[0], "failureCode": ""}]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[0], "failureCode": "access denied"}]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[0], "action": "s3:GetObject"}]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[0], "arnFormats": []}]}},
    {"dynamodb": {"StartBulkPutItems": [{"action": "dynamodb:BulkPutItems",
                                         "failureCode": "DynamoDBAccessDeniedException"}]}},
    {"dynamodb": {"StartBulkPutItems": [{"held": "dynamodb", "failureCode": "KmsAccessDeniedException"}]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[1], "action": "kms:Decrypt"}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": []}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": None}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": "s3"}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["s3", "s3"]}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["S3"]}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["kms"]}]}},
    {"dynamodb": {"StartBulkPutItems": [RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["dynamodb"]}]}},
    {"dynamodb": {"StartBulkPutItems": [{**RUN_CHECKS[0], "through": ["s3"]}, RUN_CHECKS[1]]}},
])
def test_malformed_caller_run_checks_are_rejected(checks):
    document = anchored()
    document["callerRunChecks"] = checks
    assert any(problem.startswith("callerRunChecks") for problem in r.validate(document, []))


def test_well_formed_caller_run_checks_validate():
    document = anchored()
    document["callerRunChecks"] = {"dynamodb": {"StartBulkPutItems": [
        RUN_CHECKS[0], {"held": "kms", "failureCode": "S3AccessDenied"}]}}
    assert r.validate(document, []) == []
    document["callerRunChecks"] = {"dynamodb": {"StartBulkPutItems": [
        RUN_CHECKS[0], {**RUN_CHECKS[1], "through": ["s3"]}]}}
    assert r.validate(document, []) == []


# --------------------------------------------------------------------------- #
# exporter_grants, cluster_policy_refusals: what a scraper's Kafka exporter needs from the cluster's policy
# --------------------------------------------------------------------------- #
KAFKA_CLUSTER_FORMAT = "arn:${Partition}:kafka:${Region}:${Account}:cluster/${ClusterName}/${ClusterUuid}"
KAFKA_GROUP_FORMAT = "arn:${Partition}:kafka:${Region}:${Account}:group/${ClusterName}/${ClusterUuid}/${GroupName}"


def kafka_cluster_reference() -> dict:
    document = service("kafka-cluster", {}, ["Connect", "DescribeTopic", "DescribeGroup", "WriteData"])
    with_resource(document, "Connect", "cluster", KAFKA_CLUSTER_FORMAT)
    with_resource(document, "DescribeTopic", "topic", KAFKA_TOPIC_FORMAT)
    with_resource(document, "DescribeGroup", "group", KAFKA_GROUP_FORMAT)
    return acting_on(document, ["WriteData"], "topic")


def exporter_model(topics: str = "selects the Kafka topics to monitor",
                   groups: str = "selects the Kafka consumer groups to monitor") -> dict:
    """botocore's AMP model as far as the exporter's configuration goes."""
    return {"shapes": {
        "ExporterConfiguration": {"type": "structure", "union": True,
                                  "members": {"kafkaConfiguration": {"shape": "KafkaExporterConfiguration"}}},
        "KafkaExporterConfiguration": {"type": "structure", "members": {
            "clusterArn": {"shape": "MskClusterArn",
                           "documentation": "<p>The Amazon Resource Name (ARN) of the Amazon MSK cluster.</p>"},
            "topicFilter": {"shape": "KafkaExporterFilter",
                            "documentation": f"<p>An anchored RE2 regular expression that {topics}.</p>"},
            "consumerGroupFilter": {"shape": "KafkaExporterFilter",
                                    "documentation": f"<p>An anchored RE2 regular expression that {groups}.</p>"}}}}}


MSK_MODEL = {"shapes": {"ClusterType": {"type": "string", "enum": ["PROVISIONED", "SERVERLESS"]},
                        "ClusterState": {"type": "string", "enum": ["ACTIVE", "CREATING"]}}}
EXPORTER_GRANTS = {"kafkaConfiguration": [
    {"action": "kafka-cluster:Connect", "type": "cluster", "arnFormat": KAFKA_CLUSTER_FORMAT, "member": "clusterArn"},
    {"action": "kafka-cluster:DescribeTopic", "type": "topic", "arnFormat": KAFKA_TOPIC_FORMAT,
     "member": "topicFilter", "name": "TopicName"},
    {"action": "kafka-cluster:DescribeGroup", "type": "group", "arnFormat": KAFKA_GROUP_FORMAT,
     "member": "consumerGroupFilter", "name": "GroupName"}]}


def exporter_access(**changes) -> dict:
    """The vendored AMP user guide's page, with `changes` applied to its parts."""
    source = json.loads(json.dumps(r.load_aps_kafka_exporter_access()))
    for part, change in changes.items():
        change(source[part])
    return source


def test_the_exporter_needs_the_guides_actions_each_on_its_type_and_decided_for_its_member():
    assert r.exporter_grants([kafka_cluster_reference()], r.load_aps_kafka_exporter_access(),
                             exporter_model()) == EXPORTER_GRANTS


def test_a_reference_without_the_actions_namespace_gives_no_exporter_grants():
    assert r.exporter_grants([], r.load_aps_kafka_exporter_access(), exporter_model()) == {}


def drop_describe_group(document: dict) -> dict:
    document["Actions"] = [each for each in document["Actions"] if each["Name"] != "DescribeGroup"]
    return document


def two_variables(document: dict) -> dict:
    next(each for each in document["Resources"] if each["Name"] == "group")["ARNFormats"] = [
        "arn:${Partition}:kafka:${Region}:${Account}:group/${ClusterName}/${ClusterUuid}/${GroupName}/${Member}"]
    return document


def set_resource(action: str, resource: str):
    def change(policy: list[dict]):
        next(each for each in policy if each["action"] == action)["resource"] = resource
    return change


@pytest.mark.parametrize(("documents", "source", "model", "message"), [
    ([drop_describe_group(kafka_cluster_reference())], exporter_access(), exporter_model(),
     "names kafka-cluster:DescribeGroup, which the reference does not list"),
    ([kafka_cluster_reference()],
     exporter_access(policy=set_resource("kafka-cluster:DescribeTopic", "arn:aws:kafka:us-west-2:1:cluster/a/b")),
     exporter_model(), "fits 0 ARN formats"),
    ([kafka_cluster_reference()], exporter_access(), exporter_model(groups="selects the Kafka brokers to monitor"),
     "on its consumer groups, which 0 members"),
    ([kafka_cluster_reference()], exporter_access(), exporter_model(groups="selects the Kafka topics to monitor"),
     "on its topics, which 2 members"),
    ([kafka_cluster_reference()], exporter_access(exporter=lambda e: e.update(member="openSearchConfiguration")),
     exporter_model(), "which 0 shapes"),
    ([kafka_cluster_reference()], exporter_access(exporter=lambda e: e.update(clusterMember="domainArn")),
     exporter_model(), "names the cluster domainArn"),
    ([two_variables(kafka_cluster_reference())],
     exporter_access(policy=set_resource("kafka-cluster:DescribeGroup",
                                         "arn:aws:kafka:us-west-2:1:group/my-cluster/cluster-id/payments/*")),
     exporter_model(), "adds \\['GroupName', 'Member'\\]"),
])
def test_exporter_sources_that_no_longer_say_one_thing_fail_the_generation(documents, source, model, message):
    with pytest.raises(ValueError, match=message):
        r.exporter_grants(documents, source, model)


def test_the_clusters_refusing_a_policy_are_the_model_value_their_words_spell():
    assert r.cluster_policy_refusals([kafka_cluster_reference()], r.load_aps_kafka_exporter_access(), MSK_MODEL) == {
        "kafka": [{"shape": "ClusterType", "value": "SERVERLESS", "namespace": "kafka-cluster"}]}


def test_a_reference_without_either_namespace_gives_no_cluster_policy_refusals():
    assert r.cluster_policy_refusals([], r.load_aps_kafka_exporter_access(), MSK_MODEL) == {}


@pytest.mark.parametrize(("documents", "model", "message"), [
    ([kafka_cluster_reference()], {"shapes": {"ClusterType": {"type": "string", "enum": ["PROVISIONED"]}}},
     "which 0 values"),
    ([kafka_cluster_reference()], {"shapes": {**MSK_MODEL["shapes"],
                                              "BrokerType": {"type": "string", "enum": ["Serverless"]}}},
     "which 2 values"),
    ([service("kafka", {}, [])], MSK_MODEL, "a namespace the reference does not hold"),
])
def test_refusal_sources_that_no_longer_say_one_thing_fail_the_generation(documents, model, message):
    with pytest.raises(ValueError, match=message):
        r.cluster_policy_refusals(documents, r.load_aps_kafka_exporter_access(), model)


def test_the_vendored_table_holds_what_the_sources_give():
    table = json.loads((r.REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json").read_text())
    assert table["exporterGrants"] == EXPORTER_GRANTS
    assert table["clusterPolicyRefusals"] == r.cluster_policy_refusals(
        [kafka_cluster_reference()], r.load_aps_kafka_exporter_access(), MSK_MODEL)


@pytest.mark.parametrize("grants", [
    None,
    {"kafkaConfiguration": []},
    {"kafkaConfiguration": EXPORTER_GRANTS["kafkaConfiguration"][1:]},
    {"kafkaConfiguration": EXPORTER_GRANTS["kafkaConfiguration"] + EXPORTER_GRANTS["kafkaConfiguration"][1:2]},
    {"kafkaConfiguration": [EXPORTER_GRANTS["kafkaConfiguration"][0],
                            {**EXPORTER_GRANTS["kafkaConfiguration"][1], "name": "ClusterName"}]},
    {"kafkaConfiguration": [EXPORTER_GRANTS["kafkaConfiguration"][0],
                            {**EXPORTER_GRANTS["kafkaConfiguration"][1], "arnFormat": "topic"}]},
    {"kafkaConfiguration": [{**EXPORTER_GRANTS["kafkaConfiguration"][0], "filter": "^.*$"}]},
])
def test_malformed_exporter_grants_are_rejected(grants):
    document = anchored()
    document["exporterGrants"] = grants
    assert any(problem.startswith("exporterGrants") for problem in r.validate(document, []))


@pytest.mark.parametrize("refusals", [
    None,
    {"kafka": []},
    {"kafka": [{"shape": "ClusterType", "value": "SERVERLESS", "namespace": "kafka"}]},
    {"kafka": [{"shape": "ClusterType", "value": "", "namespace": "kafka-cluster"}]},
    {"kafka": [{"value": "SERVERLESS", "namespace": "kafka-cluster"}]},
])
def test_malformed_cluster_policy_refusals_are_rejected(refusals):
    document = anchored()
    document["clusterPolicyRefusals"] = refusals
    assert any(problem.startswith("clusterPolicyRefusals") for problem in r.validate(document, []))

# --------------------------------------------------------------------------- #
# credential_operations: the operation giving the temporary credentials a Data API call connects with
# --------------------------------------------------------------------------- #
CREDENTIALS = ("<p>Runs SQL.</p> <ul> <li><p>When connecting to a serverless workgroup, specify the workgroup name and "
               "database name. The user is derived. Also, permission to call the "
               "<code>redshift-serverless:GetCredentials</code> operation is required.</p></li> "
               "<li><p>When connecting to a cluster as an IAM identity, specify the cluster identifier and the database "
               "name. Also, permission to call the <code>redshift:GetClusterCredentialsWithIAM</code> operation is "
               "required.</p></li> <li><p>When connecting to a cluster as a database user, specify the cluster "
               "identifier, the database name, and the database user name. Also, permission to call the "
               "<code>redshift:GetClusterCredentials</code> operation is required.</p></li> </ul>")
DATA_API_MEMBERS = {
    "ClusterIdentifier": "<p>The cluster identifier. Required for a cluster.</p>",
    "ConnectedDatabase": "<p>A database name. The connected database.</p>",
    "Database": "<p>The name of the database. Required.</p>",
    "DbUser": "<p>The database user name. Optional.</p>",
    "WorkgroupName": "<p>The serverless workgroup name or Amazon Resource Name (ARN).</p>",
}


def data_api_model(documentation: str = CREDENTIALS, **members: str) -> dict:
    return {"operations": {"ExecuteStatement": {"input": {"shape": "Request"}, "documentation": documentation},
                           "ListStatements": {"documentation": "<p>Lists.</p>"}},
            "shapes": {"Request": {"type": "structure", "members": {
                name: {"shape": "String", "documentation": said}
                for name, said in {**DATA_API_MEMBERS, **members}.items()}}}}


def data_api_references(*redshift: str) -> list[dict]:
    return [{"Name": "redshift-data", "Operations": [{"Name": "ExecuteStatement"}]},
            {"Name": "redshift", "Operations": [{"Name": each} for each in redshift]}]


def test_each_choice_of_credentials_gives_the_operation_its_members_need():
    documents = data_api_references("GetClusterCredentials", "GetClusterCredentialsWithIAM")
    assert r.credential_operations(documents, data_api_model()) == {"redshift-data": {"ExecuteStatement": [
        {"members": ["ClusterIdentifier"], "operation": "redshift:GetClusterCredentialsWithIAM"},
        {"members": ["ClusterIdentifier", "DbUser"], "operation": "redshift:GetClusterCredentials"},
        {"members": ["WorkgroupName"], "operation": "redshift-serverless:GetCredentials"}]}}
    assert r.credential_operations(documents[1:], data_api_model()) == {}


def test_a_choice_of_credentials_it_cannot_read_fails_the_generation():
    documents = data_api_references("GetClusterCredentials", "GetClusterCredentialsWithIAM")
    with pytest.raises(ValueError, match="'database user name', which opens the documentation of .., not of one"):
        r.credential_operations(documents, data_api_model(DbUser="<p>Who.</p>"))
    with pytest.raises(ValueError, match="need redshift:GetClusterCredentials, no operation of the reference"):
        r.credential_operations(data_api_references("GetClusterCredentialsWithIAM"), data_api_model())
    with pytest.raises(ValueError, match="documents no redshift-data operation by the credentials"):
        r.credential_operations(documents, data_api_model("<p>Runs SQL.</p>"))
    with pytest.raises(ValueError, match="which its members do not tell apart"):
        r.credential_operations(documents, data_api_model(CREDENTIALS.replace(", and the database user name", "")
                                                          .replace("identifier, the database", "identifier and the database")))


@pytest.mark.parametrize("operations", [
    None, {"redshift-data": {}}, {"redshift-data": {"ExecuteStatement": []}},
    {"redshift-data": {"ExecuteStatement": [{"members": [], "operation": "redshift:GetClusterCredentials"}]}},
    {"redshift-data": {"ExecuteStatement": [{"members": ["DbUser"], "operation": "GetClusterCredentials"}]}},
])
def test_malformed_credential_operations_are_rejected(operations):
    document = anchored()
    document["credentialOperations"] = operations
    assert any(problem.startswith("credentialOperations") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# auth_tokens: what an IAM authentication token's connection is checked for
# --------------------------------------------------------------------------- #
def token_page(namespace: str, action: str, resources: list[str] | str, context: list[dict] | None = None,
               roles: dict[str, str] | None = None) -> dict:
    return {"namespace": namespace, "page": f"https://docs.aws.amazon.com/{namespace}/auth-iam.html",
            "sentence": f"The IAM identity needs an associated policy to grant the {action} action to the ...",
            "action": action,
            "roles": [{"sentence": f"Use {role_action} if you're using the {role} role.", "role": role,
                       "action": role_action} for role, role_action in (roles or {}).items()],
            "example": [{"Effect": "Allow", "Action": [action], "Resource": resources}],
            "contextKeys": context or []}


def keys_listed(resources: str, keys: list[str]) -> dict:
    """A guide's sentence listing the global condition keys a token connection to `resources` carries."""
    return {"sentence": f"When using IAM authentication with {resources}, ... are supported.", "resources": resources,
            "keys": keys}


SERVERLESS_KEYS = keys_listed("serverless caches with a VPC endpoint",
                              ["aws:VpcSourceIp", "aws:SourceVpc", "aws:SourceVpce", "aws:CurrentTime",
                               "aws:EpochTime", "aws:ResourceTag/%s"])
GROUP_KEYS = keys_listed("replication groups", ["aws:SourceIp", "aws:ResourceTag/%s"])
EC_ARNS = ["arn:aws:elasticache:us-east-1:123456789012:serverlesscache:cache-01",
           "arn:aws:elasticache:us-east-1:123456789012:user:iam-user-01"]
TOKEN_PERMISSIONS = {"namespaces": [
    token_page("elasticache", "elasticache:Connect", EC_ARNS, [SERVERLESS_KEYS, GROUP_KEYS]),
    token_page("memorydb", "memorydb:Connect", ["arn:aws:memorydb:us-east-1:123456789012:cluster/cluster-01",
                                                "arn:aws:memorydb:us-east-1:123456789012:user/iam-user-01"])]}


def test_a_token_connection_needs_the_action_each_guide_names_as_the_reference_spells_it():
    lower = {"namespaces": [TOKEN_PERMISSIONS["namespaces"][0],
                            {**TOKEN_PERMISSIONS["namespaces"][1], "action": "memorydb:connect"}]}
    expected = {"elasticache": {"action": "elasticache:Connect", "contextKeys": {
                    "replicationgroup": ["aws:SourceIp", "aws:ResourceTag/%s"],
                    "serverlesscache": ["aws:VpcSourceIp", "aws:SourceVpc", "aws:SourceVpce", "aws:CurrentTime",
                                        "aws:EpochTime", "aws:ResourceTag/%s"]}, "roles": {}},
                "memorydb": {"action": "memorydb:Connect", "contextKeys": {}, "roles": {}}}
    assert r.auth_tokens([EC_CONNECT, MDB_CONNECT], TOKEN_PERMISSIONS) == expected
    assert r.auth_tokens([EC_CONNECT, MDB_CONNECT], lower) == expected


DSQL_CLUSTER = "arn:aws:dsql:us-east-1:123456789012:cluster/my-cluster"
DSQL_PAGE = token_page("dsql", "dsql:DbConnect", DSQL_CLUSTER,
                       [{**keys_listed("cluster", ["aws:SourceVpc", "aws:SourceIp"]),
                         "resourcesSentence": "When someone tries to connect to your Aurora DSQL cluster, ..."}],
                       {"admin": "dsql:dbconnectadmin"})


def test_a_database_role_the_guide_names_another_action_for_needs_that_one():
    # "Use dsql:DbConnectAdmin if you're using the admin role", spelled here in lower case, which names the same action;
    # the statement grants it on one cluster, as the guide's sample does, and its key sentence names the cluster.
    assert r.auth_tokens([DSQL_CONNECT], {"namespaces": [DSQL_PAGE]}) == {
        "dsql": {"action": "dsql:DbConnect", "contextKeys": {"Cluster": ["aws:SourceVpc", "aws:SourceIp"]},
                 "roles": {"admin": "dsql:DbConnectAdmin"}}}


@pytest.mark.parametrize(("resources", "named"), [
    ("replication groups", "replicationgroup"),
    ("serverless caches with a VPC endpoint", "serverlesscache"),
    ("users", "user"),
    ("cache clusters", None),
])
def test_a_sentence_s_resources_name_the_type_they_spell(resources, named):
    assert r._named_type(resources, {"replicationgroup", "serverlesscache", "user"}) == named


def test_no_guide_gives_no_token_connection():
    assert r.auth_tokens([EC_CONNECT, MDB_CONNECT], None) == {}


@pytest.mark.parametrize(("pages", "documents", "message"), [
    ([token_page("elasticache", "elasticache:Connect",
                 ["arn:aws:elasticache:us-east-1:1:replicationgroup:g"])], [MDB_CONNECT], "gives no document for"),
    ([token_page("elasticache", "elasticache:Authenticate",
                 ["arn:aws:elasticache:us-east-1:1:replicationgroup:g"])], [EC_CONNECT], "does not list"),
    # A cache cluster is no resource type the reference lists for Connect.
    ([token_page("elasticache", "elasticache:Connect", ["arn:aws:elasticache:us-east-1:1:cluster:c",
                                                        "arn:aws:elasticache:us-east-1:1:user:u"])], [EC_CONNECT],
     "fit no resource type"),
    ([token_page("memorydb", "memorydb:Connect", ["arn:aws:memorydb:us-east-1:1:cluster/"])], [MDB_CONNECT],
     "fit no resource type"),
    ([token_page("memorydb", "memorydb:Connect", [])], [MDB_CONNECT], "fit no resource type"),
    ([token_page("memorydb", "memorydb:Connect", ["arn:aws:memorydb:us-east-1:1:cluster/c"])] * 2, [MDB_CONNECT],
     "twice"),
    # A cache cluster is no resource type of Connect, and a type gets its keys from one sentence.
    ([token_page("elasticache", "elasticache:Connect", EC_ARNS, [keys_listed("cache clusters", ["aws:SourceIp"])])],
     [EC_CONNECT], "spells no one resource type"),
    ([token_page("elasticache", "elasticache:Connect", EC_ARNS, [GROUP_KEYS, GROUP_KEYS])], [EC_CONNECT],
     "spells no one resource type"),
    ([token_page("elasticache", "elasticache:Connect", EC_ARNS, [keys_listed("replication groups", [])])],
     [EC_CONNECT], "spells no one resource type"),
    # A role's action has to be one the reference lists, and another than the one for every other role.
    ([{**DSQL_PAGE, "roles": [{**DSQL_PAGE["roles"][0], "action": "dsql:DbConnectRoot"}]}], [DSQL_CONNECT],
     "does not list"),
    ([{**DSQL_PAGE, "roles": [{**DSQL_PAGE["roles"][0], "action": "dsql:DbConnect"}]}], [DSQL_CONNECT],
     "names a database role twice, or the action for every other role for one"),
    ([{**DSQL_PAGE, "roles": DSQL_PAGE["roles"] * 2}], [DSQL_CONNECT],
     "names a database role twice, or the action for every other role for one"),
    ([token_page("dsql", "dsql:DbConnect", "arn:aws:dsql:us-east-1:1:witness/w")], [DSQL_CONNECT],
     "fit no resource type"),
    # An ARN fits the action its own statement grants: a cluster is no stream, whatever DbConnect acts on.
    ([{**DSQL_PAGE, "example": [*DSQL_PAGE["example"], {"Effect": "Allow", "Action": "dsql:DbConnectAdmin",
                                                         "Resource": DSQL_CLUSTER}]}],
     [{**DSQL_CONNECT, "Actions": [{"Name": "DbConnect", "Resources": [{"Name": "Cluster"}]},
                                   {"Name": "DbConnectAdmin", "Resources": [{"Name": "Stream"}]}]}],
     "fit no resource type"),
])
def test_token_permissions_that_no_longer_say_one_thing_fail_the_generation(pages, documents, message):
    with pytest.raises(ValueError, match=message):
        r.auth_tokens(documents, {"namespaces": pages})


@pytest.mark.parametrize("tokens", [
    None,
    {},
    {"memorydb": {"action": "memorydb:Connect", "contextKeys": {}, "roles": {}},
     "elasticache": {"action": "elasticache:Connect", "contextKeys": {}, "roles": {}}},
    {"elasticache": {"action": "memorydb:Connect", "contextKeys": {}, "roles": {}}},
    {"elasticache": {"action": "elasticache:", "contextKeys": {}, "roles": {}}},
    {"elasticache": {"action": "elasticache:Connect", "keys": {}, "roles": {}}},
    {"elasticache": "elasticache:Connect"},
    {"elasticache": {"action": "elasticache:Connect"}},
    {"elasticache": {"action": "elasticache:Connect", "contextKeys": {}}},
    {"elasticache": {"action": "elasticache:Connect", "contextKeys": [], "roles": {}}},
    {"elasticache": {"action": "elasticache:Connect", "contextKeys": {"user": [], "replicationgroup": ["aws:SourceIp"]},
                     "roles": {}}},
    {"elasticache": {"action": "elasticache:Connect", "contextKeys": {"replicationgroup": []}, "roles": {}}},
    {"elasticache": {"action": "elasticache:Connect", "contextKeys": {"replicationgroup": ["elasticache:Key"]},
                     "roles": {}}},
    {"dsql": {"action": "dsql:DbConnect", "contextKeys": {}, "roles": []}},
    {"dsql": {"action": "dsql:DbConnect", "contextKeys": {}, "roles": {"admin": "rds-db:connect"}}},
    {"dsql": {"action": "dsql:DbConnect", "contextKeys": {}, "roles": {"admin": "dsql:DbConnect"}}},
    {"dsql": {"action": "dsql:DbConnect", "contextKeys": {}, "roles": {"Admin": "dsql:DbConnectAdmin"}}},
    {"dsql": {"action": "dsql:DbConnect", "contextKeys": {},
              "roles": {"reader": "dsql:DbConnectReader", "admin": "dsql:DbConnectAdmin"}}},
])
def test_a_malformed_token_connection_is_rejected(tokens):
    document = anchored()
    document["authTokens"] = tokens
    assert any(problem.startswith("authTokens") for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# bearer_tokens: what a call made with a bearer token is checked for
# --------------------------------------------------------------------------- #
BEARER_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/api-keys-permissions.html"


def bearer_page(pairs: list[tuple[str, str]], values: list[tuple[str, str]] | None = None) -> dict:
    """The guide's page pairing each action with its condition key, and giving the key's value for each kind of key."""
    return {"page": BEARER_PAGE, "sentence": "Use ... with ...",
            "pairs": [{"action": action, "conditionKey": key} for action, key in pairs],
            "values": [{"sentence": f"{value} - Specifies {term} Amazon Bedrock API keys in the condition.",
                        "value": value, "term": term}
                       for value, term in values or [("SHORT_TERM", "short-term"), ("LONG_TERM", "long-term")]]}


BEARER_PERMISSIONS = {"bearerTokens": [bearer_page([
    ("bedrock:CallWithBearerToken", "bedrock:bearerTokenType"),
    ("bedrock-mantle:CallWithBearerToken", "bedrock-mantle:bearerTokenType")])]}


def test_a_bearer_token_call_needs_the_action_the_guide_pairs_with_its_key_as_the_reference_spells_them():
    expected = {namespace: {"action": f"{namespace}:CallWithBearerToken",
                            "conditionKey": f"{namespace}:BearerTokenType",
                            "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM"}
                for namespace in ("bedrock", "bedrock-mantle")}
    assert r.bearer_tokens([BEDROCK_BEARER, MANTLE_BEARER], BEARER_PERMISSIONS) == expected
    assert list(r.bearer_tokens([MANTLE_BEARER, BEDROCK_BEARER], BEARER_PERMISSIONS)) == ["bedrock", "bedrock-mantle"]
    lower = {"bearerTokens": [bearer_page([("bedrock:callwithbearertoken", "bedrock:bearertokentype")])]}
    assert r.bearer_tokens([BEDROCK_BEARER], lower) == {"bedrock": expected["bedrock"]}
    assert r.bearer_tokens([BEDROCK_BEARER], None) == {}


# The CloudWatch Logs guide's page, whose keys are of one kind.
LOGS_BEARER_PAGE = {"page": "https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/"
                            "CWL_HTTP_Endpoints_BearerTokenAuth.html",
                    "sentence": "The logs:CallWithBearerToken action controls the use of a CloudWatch Logs API key.",
                    "pairs": [{"action": "logs:CallWithBearerToken"}], "values": []}


def test_a_bearer_token_of_one_kind_needs_its_action_alone():
    assert r.bearer_tokens([LOGS_BEARER], {"bearerTokens": [LOGS_BEARER_PAGE]}) == {
        "logs": {"action": "logs:CallWithBearerToken"}}
    # The reference gives the action a condition key of its namespace, which nothing would value.
    with pytest.raises(ValueError, match=r"names logs:CallWithBearerToken without a condition key, and the reference "
                                         r"lists \['logs:BearerTokenType'\]"):
        r.bearer_tokens([bearer("logs")], {"bearerTokens": [LOGS_BEARER_PAGE]})


@pytest.mark.parametrize(("pages", "documents", "message"), [
    ([bearer_page([("bedrock:CallWithBearerToken", "bedrock:bearerTokenType")])], [MANTLE_BEARER],
     "gives no document for bedrock"),
    ([bearer_page([("bedrock:CallWithApiKey", "bedrock:bearerTokenType")])], [BEDROCK_BEARER],
     "api-keys-permissions.html names bedrock:CallWithApiKey, which the reference does not list"),
    ([bearer_page([("bedrock:CallWithBearerToken", "bedrock:apiKeyType")])], [BEDROCK_BEARER],
     "does not list among its condition keys"),
    ([bearer_page([("bedrock:CallWithBearerToken", "bedrock:bearerTokenType")])] * 2, [BEDROCK_BEARER], "twice"),
    ([bearer_page([("bedrock:CallWithBearerToken", "bedrock:bearerTokenType")],
                  [("SHORT_TERM", "short-term"), ("TEMPORARY", "short-term")])], [BEDROCK_BEARER],
     "not for short-term and long-term keys"),
])
def test_bearer_token_permissions_that_no_longer_say_one_thing_fail_the_generation(pages, documents, message):
    with pytest.raises(ValueError, match=message):
        r.bearer_tokens(documents, {"bearerTokens": pages})


@pytest.mark.parametrize("tokens", [
    None,
    {},
    {"bedrock-mantle": {"action": "bedrock-mantle:CallWithBearerToken", "conditionKey": "bedrock-mantle:BearerTokenType",
                        "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM"},
     "bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM"}},
    {"bedrock": {"action": "bedrock-mantle:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM"}},
    {"bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "aws:BearerTokenType",
                 "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM"}},
    {"bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "longTerm": "LONG_TERM", "shortTerm": "LONG_TERM"}},
    {"bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "longTerm": "long_term", "shortTerm": "SHORT_TERM"}},
    {"bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "shortTerm": "SHORT_TERM"}},
    {"bedrock": {"action": "bedrock:CallWithBearerToken", "conditionKey": "bedrock:BearerTokenType",
                 "longTerm": "LONG_TERM", "shortTerm": "SHORT_TERM", "values": []}},
    {"bedrock": "bedrock:CallWithBearerToken"},
    {"logs": {"action": "bedrock:CallWithBearerToken"}},
    {"logs": {"action": "logs:CallWithBearerToken", "conditionKey": "logs:BearerTokenType"}},
])
def test_a_malformed_bearer_token_section_is_rejected(tokens):
    document = anchored()
    document["bearerTokens"] = tokens
    assert any(problem.startswith("bearerTokens") for problem in r.validate(document, []))


# The S3 API reference's clauses (fetch_s3_api_permissions.py) and the S3 user guide's conditionally required rows
# (fetch_s3_required_actions.py), read against botocore's members and the headers it sends them in.
S3_CLAUSE_DOCUMENT = service("s3", {
    "CreateBucket": ["s3:CreateBucket", "s3:PutBucketAcl", "s3:PutBucketOwnershipControls"],
    "PutObject": ["s3:PutObject", "s3:PutObjectAcl", "s3:PutObjectRetention", "s3:PutObjectTagging"],
    "CopyObject": ["s3:PutObject", "s3:GetObject", "s3:GetObjectAnnotation", "s3:PutObjectAnnotation"],
    "DeleteObject": ["s3:DeleteObject", "s3:BypassGovernanceRetention"],
    "HeadObject": ["s3:GetObject", "s3:GetObjectLegalHold", "s3:GetObjectRetention"]},
    ["CreateBucket", "PutBucketAcl", "PutBucketOwnershipControls", "PutObject", "PutObjectAcl", "PutObjectRetention",
     "GetObject", "GetObjectAnnotation", "PutObjectAnnotation", "DeleteObject", "BypassGovernanceRetention",
     "GetObjectLegalHold", "GetObjectRetention"])
S3_CLAUSE_DOCUMENT["Actions"].append({"Name": "PutObjectTagging", "Annotations": {"Properties": {"IsTaggingOnly": True}}})
S3_CLAUSE_REQUESTS = {"s3": {
    "CreateBucket": {"ACL": "x-amz-acl", "Bucket": None, "ObjectOwnership": "x-amz-object-ownership"},
    "PutObject": {"ACL": "x-amz-acl", "Body": None, "Bucket": None, "Key": None, "Tagging": "x-amz-tagging"},
    "CopyObject": {"AnnotationDirective": "x-amz-object-annotation-directive", "Bucket": None, "Key": None}}}
S3_CLAUSE_RESPONSES = {"s3": {"HeadObject": {"ObjectLockLegalHoldStatus": "x-amz-object-lock-legal-hold",
                                      "ObjectLockMode": "x-amz-object-lock-mode"}}}
S3_CLAUSES = {
    "required": [
        {"operation": "CopyObject", "permissions": [
            {"action": "s3:GetObjectAnnotation", "member": "AnnotationDirective", "values": ["COPY"],
             "default": "COPY", "source": True},
            {"action": "s3:PutObjectAnnotation", "member": "AnnotationDirective", "values": ["COPY"],
             "default": "COPY"}]},
        {"operation": "CreateBucket", "permissions": [
            {"action": "s3:PutBucketAcl", "when": "ACL", "values": ["public-read"]}]},
        {"operation": "CreateBucket", "permissions": [
            {"action": "s3:PutBucketOwnershipControls", "header": "x-amz-object-ownership"}]},
        {"operation": "PutObject", "permissions": [{"action": "s3:PutObjectTagging", "when": "tag-set"}]}],
    "returnedOnlyIf": [{"operation": "HeadObject", "element": "ObjectLockMode", "action": "s3:GetObjectRetention",
                        "sentence": "This header is only returned if the requester has the s3:GetObjectRetention "
                                    "permission."}]}
S3_GUIDE_ROWS = {
    "CreateBucket": {"conditional": [{"actions": ["s3:PutBucketAcl"], "when": "ACL",
                                      "sentence": "Required if you want to use access control list (ACL)."}]},
    "PutObject": {"conditional": [
        {"actions": ["s3:PutObjectAcl"], "when": "ACL",
         "sentence": "Required if you want to put the object access control list (ACL)."},
        {"actions": ["s3:PutObjectRetention"],
         "sentence": "Required if you want to set an Object Lock retention configuration on an object."}]},
    "DeleteObject": {"conditional": [
        {"actions": ["s3:BypassGovernanceRetention"],
         "sentence": "Required if you want to delete an object that's protected by governance mode."}]},
    "HeadObject": {"conditional": [
        {"actions": ["s3:GetObjectLegalHold"], "when": "Object Lock legal hold status",
         "sentence": "Required if you want to get an object's current Object Lock legal hold status."},
        {"actions": ["kms:Decrypt"], "sentence": "Required if you want to get and decrypt an object."}]}}


def test_an_s3_clause_names_its_member_by_name_header_or_words_with_its_values_and_the_source_it_is_needed_on():
    # The API reference's clause names the values the guide's row does not, so the guide's row adds nothing to it; a
    # row whose words name no member, and a tagging action, give none. Each companion names its member's header.
    assert r.companions([S3_CLAUSE_DOCUMENT], None, S3_CLAUSE_REQUESTS, required=S3_CLAUSES, s3_page=S3_GUIDE_ROWS) == {"s3": {
        "CopyObject": [
            {"action": "s3:GetObjectAnnotation", "member": "AnnotationDirective",
             "header": "x-amz-object-annotation-directive", "values": ["COPY"], "default": "COPY", "source": True,
             "copied": True, "callerPolicyWhenChained": False},
            {"action": "s3:PutObjectAnnotation", "member": "AnnotationDirective",
             "header": "x-amz-object-annotation-directive", "values": ["COPY"], "default": "COPY", "copied": True,
             "callerPolicyWhenChained": False}],
        "CreateBucket": [
            {"action": "s3:PutBucketAcl", "member": "ACL", "header": "x-amz-acl", "values": ["public-read"],
             "callerPolicyWhenChained": False},
            {"action": "s3:PutBucketOwnershipControls", "member": "ObjectOwnership",
             "header": "x-amz-object-ownership", "callerPolicyWhenChained": False}],
        "PutObject": [{"action": "s3:PutObjectAcl", "member": "ACL", "header": "x-amz-acl",
                       "callerPolicyWhenChained": False}]}}
    document = anchored()
    document["companions"] = r.companions([S3_CLAUSE_DOCUMENT], None, S3_CLAUSE_REQUESTS, required=S3_CLAUSES, s3_page=S3_GUIDE_ROWS)
    assert r.validate(document, []) == []


def test_an_s3_clause_whose_action_the_reference_lacks_or_whose_member_botocore_lacks_gives_none():
    unlisted = service("s3", {"CopyObject": ["s3:PutObject", "s3:GetObject"]}, ["PutObject", "GetObject"])
    assert r.companions([unlisted], None, S3_CLAUSE_REQUESTS, required=S3_CLAUSES) == {}
    assert r.companions([S3_CLAUSE_DOCUMENT], None, {"s3": {"CopyObject": {"Bucket": None}, "CreateBucket": {},
                                                      "PutObject": {}}}, required=S3_CLAUSES, s3_page=S3_GUIDE_ROWS) == {}


def test_a_clause_naming_its_member_gives_an_action_the_reference_lists_but_not_among_the_operations():
    # The API reference's CopyObject page names the annotation actions, which the Service Reference lists but not
    # among CopyObject's; a clause naming its member only by words still needs the operation to list its action.
    document = service("s3", {"CopyObject": ["s3:PutObject", "s3:GetObject"],
                              "CreateBucket": ["s3:CreateBucket", "s3:PutBucketOwnershipControls"]},
                       ["PutObject", "GetObject", "GetObjectAnnotation", "PutObjectAnnotation", "CreateBucket",
                        "PutBucketAcl", "PutBucketOwnershipControls"])
    for action in document["Actions"]:
        if action["Name"] in {"GetObjectAnnotation", "PutObjectAnnotation"}:
            action["Resources"] = [{"Name": "object"}, {"Name": "accesspointobject"}]
    found = r.companions([document], None, S3_CLAUSE_REQUESTS, required=S3_CLAUSES)["s3"]
    assert [entry["types"] for entry in found["CopyObject"]] == [["accesspointobject", "object"]] * 2
    assert [each["action"] for each in found["CopyObject"]] == ["s3:GetObjectAnnotation", "s3:PutObjectAnnotation"]
    assert [each["action"] for each in found["CreateBucket"]] == ["s3:PutBucketOwnershipControls"]


def test_a_default_without_values_or_a_copied_mark_that_is_not_true_is_refused():
    document = anchored()
    document["companions"] = {"s3": {"CopyObject": [
        {"action": "s3:PutObjectAnnotation", "member": "AnnotationDirective", "default": "COPY",
         "callerPolicyWhenChained": False},
        {"action": "s3:PutObjectAnnotation", "member": "AnnotationDirective", "values": ["COPY"], "copied": False,
         "callerPolicyWhenChained": False}]}}
    assert len(r.validate(document, [])) == 2


def test_an_s3_response_element_and_a_guide_row_naming_a_response_member_gate_it_with_its_header():
    assert r.returned_only_if([S3_CLAUSE_DOCUMENT], S3_CLAUSES, S3_CLAUSE_RESPONSES, S3_GUIDE_ROWS) == {"s3": {"HeadObject": [
        {"member": "ObjectLockLegalHoldStatus", "action": "s3:GetObjectLegalHold",
         "header": "x-amz-object-lock-legal-hold"},
        {"member": "ObjectLockMode", "action": "s3:GetObjectRetention", "header": "x-amz-object-lock-mode"}]}}
    document = anchored()
    document["returnedOnlyIf"] = r.returned_only_if([S3_CLAUSE_DOCUMENT], S3_CLAUSES, S3_CLAUSE_RESPONSES, S3_GUIDE_ROWS)
    assert r.validate(document, []) == []
    document["returnedOnlyIf"] = {"s3": {"HeadObject": [{"member": "ObjectLockMode", "action": "s3:GetObjectRetention",
                                                         "header": "x amz"}]}}
    assert any("returnedOnlyIf s3:HeadObject" in problem for problem in r.validate(document, []))


def test_the_guides_conditionally_required_actions_are_kept_where_the_reference_lists_them_for_the_operation():
    # kms:Decrypt is not among HeadObject's actions in the reference, so it is left out.
    assert r.conditionally_required([S3_CLAUSE_DOCUMENT], S3_GUIDE_ROWS) == {"s3": {
        "CreateBucket": ["s3:PutBucketAcl"], "DeleteObject": ["s3:BypassGovernanceRetention"],
        "HeadObject": ["s3:GetObjectLegalHold"], "PutObject": ["s3:PutObjectAcl", "s3:PutObjectRetention"]}}
    assert r.conditionally_required([SECRETS], S3_GUIDE_ROWS) == {}
    document = anchored()
    document["conditionallyRequired"] = r.conditionally_required([S3_CLAUSE_DOCUMENT], S3_GUIDE_ROWS)
    assert r.validate(document, []) == []
    document["conditionallyRequired"] = {"s3": {"DeleteObject": ["BypassGovernanceRetention"]}}
    assert any("conditionallyRequired s3:DeleteObject" in problem for problem in r.validate(document, []))


def governance_model(documentation: str = "Indicates whether S3 Object Lock should bypass Governance-mode "
                                          "restrictions to process this operation.") -> dict:
    return {"operations": {"DeleteObject": {"input": {"shape": "DeleteObjectRequest"}}},
            "shapes": {"DeleteObjectRequest": {"members": {
                "Key": {"shape": "Key", "location": "uri", "locationName": "Key"},
                "BypassGovernanceRetention": {"shape": "BypassGovernanceRetention", "location": "header",
                                              "locationName": "x-amz-bypass-governance-retention",
                                              "documentation": documentation}}},
                "Key": {"type": "string"}, "BypassGovernanceRetention": {"type": "boolean"}}}


GOVERNANCE_ROWS = {"DeleteObject": {"conditional": [
    {"actions": ["s3:BypassGovernanceRetention"],
     "sentence": "Required if you want to delete an object that's protected by governance mode for Object Lock "
                 "retention."}]}}
HEADER_SENTENCE = {"headerPermissions": [{
    "operation": "DeleteObject", "element": "BypassGovernanceRetention",
    "sentence": "To use this header, you must have the s3:BypassGovernanceRetention permission.",
    "action": "s3:BypassGovernanceRetention"}]}


def test_a_governance_bypass_joins_the_guides_row_to_the_header_botocore_documents_overriding_governance_mode():
    assert r.governance_bypass([S3_CLAUSE_DOCUMENT], GOVERNANCE_ROWS, HEADER_SENTENCE, governance_model()) == {"s3": {
        "DeleteObject": {"action": "s3:BypassGovernanceRetention", "header": "x-amz-bypass-governance-retention"}}}
    assert r.governance_bypass([SECRETS], GOVERNANCE_ROWS, HEADER_SENTENCE, governance_model()) == {}
    document = anchored()
    document["governanceBypass"] = r.governance_bypass([S3_CLAUSE_DOCUMENT], GOVERNANCE_ROWS, None, governance_model())
    assert r.validate(document, []) == []
    document["governanceBypass"] = {"s3": {"DeleteObject": {"action": "BypassGovernanceRetention", "header": "x"}}}
    assert any("governanceBypass s3:DeleteObject" in problem for problem in r.validate(document, []))


def test_a_governance_bypass_that_is_not_one_action_and_one_header_or_that_the_api_reference_contradicts_is_refused():
    with pytest.raises(ValueError, match="not one action and one header"):
        r.governance_bypass([S3_CLAUSE_DOCUMENT], GOVERNANCE_ROWS, None, governance_model("Deletes the object."))
    contradicted = {"headerPermissions": [{**HEADER_SENTENCE["headerPermissions"][0], "action": "s3:DeleteObject"}]}
    with pytest.raises(ValueError, match="the user guide s3:BypassGovernanceRetention"):
        r.governance_bypass([S3_CLAUSE_DOCUMENT], GOVERNANCE_ROWS, contradicted, governance_model())
    unread = {"headerPermissions": [{**HEADER_SENTENCE["headerPermissions"][0], "operation": "PutObject"}]}
    with pytest.raises(ValueError, match="which no user guide row on governance mode reads"):
        r.governance_bypass([S3_CLAUSE_DOCUMENT], GOVERNANCE_ROWS, unread, governance_model())


def owner_account_page(operation: str, named: str | None = None, refusal: str | None = "405 Method Not Allowed",
                       root: str | None = "GetBucketPolicy</code>, <code>PutBucketPolicy</code>, and <code>"
                                          "DeleteBucketPolicy") -> str:
    """A botocore S3 page on an operation only the bucket owner's account may call, as botocore writes it."""
    page = (f"<p>If you are using an identity other than the root user of the Amazon Web Services account that owns "
            f"the bucket, the calling identity must both have the <code>{named or operation}</code> permissions on the "
            f"specified bucket and belong to the bucket owner's account in order to use this operation.</p>")
    if refusal:
        page += (f"<p>If you have the correct permissions, but you're not using an identity that belongs to the bucket "
                 f"owner's account, Amazon S3 returns a <code>{refusal}</code> error.</p>")
    if root:
        page += (f"<important><p>To ensure that bucket owners don't inadvertently lock themselves out of their own "
                 f"buckets, the root principal in a bucket owner's Amazon Web Services account can perform the "
                 f"<code>{root}</code> API actions, even if their bucket policy explicitly denies the root principal's "
                 f"access.</p></important>")
    return page


def owner_account_model(**pages: str) -> dict:
    return {"operations": {name: {"name": name, "documentation": page} for name, page in pages.items()}}


OWNER_ACCOUNT_REFERENCE = service("s3", {
    name: [f"s3:{name}"] for name in ("GetBucketPolicy", "PutBucketPolicy", "DeleteBucketPolicy", "GetBucketTagging")})


def test_the_operations_only_the_bucket_owners_account_may_call_come_from_botocores_pages():
    model = owner_account_model(**{name: owner_account_page(name) for name in
                                   ("GetBucketPolicy", "PutBucketPolicy", "DeleteBucketPolicy")},
                                GetBucketTagging="<p>Returns the tag set.</p>")
    rule = {"outside": {"status": 405, "code": "MethodNotAllowed"}, "rootPastPolicy": True}
    assert r.owner_account([OWNER_ACCOUNT_REFERENCE], model) == {"s3": {
        name: {"action": f"s3:{name}", **rule}
        for name in ("DeleteBucketPolicy", "GetBucketPolicy", "PutBucketPolicy")}}
    assert r.owner_account([SECRETS], model) == {}
    document = anchored()
    document["ownerAccount"] = r.owner_account([OWNER_ACCOUNT_REFERENCE], model)
    assert r.validate(document, []) == []
    document["ownerAccount"] = {"s3": {"GetBucketPolicy": {"action": "s3:GetBucketPolicy",
                                                           "outside": {"status": 405}, "rootPastPolicy": True}}}
    assert any("ownerAccount s3" in problem for problem in r.validate(document, []))


def test_an_owners_account_page_the_root_sentence_alone_names_leaves_the_root_to_its_bucket_policy():
    model = owner_account_model(GetBucketPolicy=owner_account_page("GetBucketPolicy", root=None))
    assert r.owner_account([OWNER_ACCOUNT_REFERENCE], model) == {"s3": {"GetBucketPolicy": {
        "action": "s3:GetBucketPolicy", "outside": {"status": 405, "code": "MethodNotAllowed"},
        "rootPastPolicy": False}}}


def test_an_owners_account_page_naming_another_action_giving_no_refusal_or_an_unnamed_root_operation_is_refused():
    with pytest.raises(ValueError, match="not the action the Service Reference lists"):
        r.owner_account([OWNER_ACCOUNT_REFERENCE],
                        owner_account_model(GetBucketPolicy=owner_account_page("GetBucketPolicy", "GetBucketTagging")))
    with pytest.raises(ValueError, match="not one refusal"):
        r.owner_account([OWNER_ACCOUNT_REFERENCE],
                        owner_account_model(GetBucketPolicy=owner_account_page("GetBucketPolicy", refusal=None)))
    with pytest.raises(ValueError, match="which no owner's-account sentence names"):
        r.owner_account([OWNER_ACCOUNT_REFERENCE],
                        owner_account_model(GetBucketPolicy=owner_account_page("GetBucketPolicy")))

def test_the_operations_refusing_every_anonymous_request_come_from_botocores_pages():
    reference = service("s3", {name: [f"s3:{name}"] for name in ("SelectObjectContent", "CreateBucket", "GetObject")})
    model = owner_account_model(
        SelectObjectContent="<p>You must have the <code>s3:GetObject</code> permission for this operation. Amazon S3 "
                            "Select does not support anonymous access.</p>",
        CreateBucket="<p>Not every string is an acceptable bucket name.</p><p>Anonymous requests are never allowed to "
                     "create buckets.</p>",
        GetObject="<p>These parameters cannot be used with an unsigned (anonymous) request.</p>")
    assert r.anonymous_refused([reference], model) == {"s3": ["CreateBucket", "SelectObjectContent"]}
    assert r.anonymous_refused([SECRETS], model) == {}
    document = anchored()
    document["anonymousRefused"] = r.anonymous_refused([reference], model)
    assert r.validate(document, []) == []
    document["anonymousRefused"] = {"s3": "SelectObjectContent"}
    assert any("anonymousRefused s3" in problem for problem in r.validate(document, []))
    with pytest.raises(ValueError, match="which the Service Reference does not list"):
        r.anonymous_refused([service("s3", {"GetObject": ["s3:GetObject"]})], model)

KMS_ALIAS_MODEL = {"operations": {"CreateAlias": {"input": {"shape": "CreateAliasRequest"}}},
                   "shapes": {"CreateAliasRequest": {"members": {"AliasName": {"documentation": (
                       "<p>Specifies the alias name. This value must begin with <code>alias/</code> followed by a "
                       "name, such as <code>alias/ExampleAlias</code>.</p>")}}}}}
DEFAULT_KEY_CONTEXT = {"defaultKey": {"alias": "aws/s3", "account": "uploading", "sentence": "If an AWS KMS key ..."}}


def test_the_key_a_write_naming_none_is_encrypted_under_is_the_guides_aws_managed_key_as_an_alias():
    assert r.default_kms_key(DEFAULT_KEY_CONTEXT, KMS_ALIAS_MODEL) == {"s3": "alias/aws/s3"}
    with pytest.raises(ValueError, match="gives no AWS managed key a write naming none"):
        r.default_kms_key({"values": []}, KMS_ALIAS_MODEL)
    document = anchored()
    document["defaultKmsKey"] = r.default_kms_key(DEFAULT_KEY_CONTEXT, KMS_ALIAS_MODEL)
    assert r.validate(document, []) == []
    document["defaultKmsKey"] = {"s3": "aws/s3"}
    assert any("defaultKmsKey s3" in problem for problem in r.validate(document, []))


def test_a_default_key_in_another_account_or_an_alias_rule_gone_is_refused():
    with pytest.raises(ValueError, match="not the uploading one"):
        r.default_kms_key({"defaultKey": {**DEFAULT_KEY_CONTEXT["defaultKey"], "account": "bucket owner's"}},
                          KMS_ALIAS_MODEL)
    with pytest.raises(ValueError, match="what an alias name begins with"):
        r.default_kms_key(DEFAULT_KEY_CONTEXT, {"operations": {}, "shapes": {}})

VERSIONED = {"s3": {"GetObject": {"parameter": "versionId", "without": "s3:GetObject", "with": "s3:GetObjectVersion"},
                    "GetObjectAttributes": {"parameter": "versionId", "without": "s3:GetObject",
                                            "with": "s3:GetObjectVersion"}}}
VERSION_SENTENCES = {"versionPermissions": [
    {"operation": "GetObjectAttributes", "versionId": True, "sentence": "If you pass a version ID ...",
     "actions": ["s3:GetObjectVersion", "s3:GetObjectVersionAttributes"]},
    {"operation": "GetObjectAttributes", "versionId": False, "sentence": "If you do not pass a version ID ...",
     "actions": ["s3:GetObject", "s3:GetObjectAttributes"]}]}


def test_a_version_choice_keeps_the_actions_the_api_reference_says_it_needs_beside_the_one_it_is_checked_as():
    together = r.versioned_together(VERSIONED, VERSION_SENTENCES)
    assert together["s3"]["GetObjectAttributes"] == {
        "parameter": "versionId", "without": "s3:GetObject", "with": "s3:GetObjectVersion",
        "alsoWith": ["s3:GetObjectVersionAttributes"], "alsoWithout": ["s3:GetObjectAttributes"]}
    assert together["s3"]["GetObject"] == VERSIONED["s3"]["GetObject"]
    assert r.versioned_together({}, VERSION_SENTENCES) == {}
    document = anchored()
    document["versioned"] = together
    assert r.validate(document, []) == []
    document["versioned"] = {"s3": {"GetObjectAttributes": {**together["s3"]["GetObjectAttributes"],
                                                            "alsoWith": ["GetObjectVersionAttributes"]}}}
    assert any("versioned s3:GetObjectAttributes" in problem for problem in r.validate(document, []))


def test_a_version_sentence_on_an_operation_with_no_choice_or_not_naming_its_action_is_refused():
    with pytest.raises(ValueError, match="but the generated version choice is None"):
        r.versioned_together({"s3": {"GetObject": VERSIONED["s3"]["GetObject"]}}, VERSION_SENTENCES)
    other = {"versionPermissions": [{**VERSION_SENTENCES["versionPermissions"][0], "actions": ["s3:GetObjectAcl"]}]}
    with pytest.raises(ValueError, match="need \\['s3:GetObjectAcl'\\]"):
        r.versioned_together(VERSIONED, other)


LOG_DELIVERY_SOURCE = {
    "policies": [
        {"sentence": "This policy grants permissions to the log delivery service.",
         "service": "logdelivery.elasticloadbalancing.amazonaws.com", "action": "s3:PutObject"},
        {"sentence": "The following policy grants permissions to the specified log delivery service. Use this policy "
                     "for load balancers in Outposts Zones.",
         "service": "logdelivery.elb.amazonaws.com", "action": "s3:PutObject"}],
    "legacyAccounts": {"sentence": "here are the IDs ...", "accounts": [
        {"region": "US East (N. Virginia)", "account": "127311923021"},
        {"region": "South America (São Paulo)", "account": "507241528517"}]}}
LOG_DELIVERY_PARTITIONS = {"partitions": [{"regions": [
    {"id": "us-east-1", "description": "US East (N. Virginia)"},
    {"id": "sa-east-1", "description": "South America (Sao Paulo)"}, {"id": "aws-global"}]}]}


def test_the_load_balancer_log_delivery_is_the_regional_policys_statement_and_the_legacy_accounts_by_region():
    delivery = r.load_balancer_log_delivery([], LOG_DELIVERY_SOURCE, LOG_DELIVERY_PARTITIONS)
    assert delivery == {"service": "logdelivery.elasticloadbalancing.amazonaws.com", "action": "s3:PutObject",
                        "legacyAccounts": {"sa-east-1": "507241528517", "us-east-1": "127311923021"}}
    document = anchored()
    document["loadBalancerLogDelivery"] = delivery
    assert r.validate(document, []) == []
    document["loadBalancerLogDelivery"] = {**delivery, "legacyAccounts": {"N. Virginia": "127311923021"}}
    assert any("loadBalancerLogDelivery" in problem for problem in r.validate(document, []))


VECTOR_LOGS_SOURCE = {
    "permissions": [
        {"bucket": "vector", "sentence": "On the vector bucket, you need s3vectors:PutVectorBucketLogging to turn "
                                         "logging on or off, and s3vectors:GetVectorBucketLogging to view it.",
         "actions": ["s3vectors:PutVectorBucketLogging", "s3vectors:GetVectorBucketLogging"]},
        {"bucket": "destination", "sentence": "On the destination bucket, you need s3:ListBucket.",
         "actions": ["s3:ListBucket"]},
        {"bucket": "destination", "sentence": "If you use the Amazon S3 console to turn on logging, you also need "
                                              "s3:PutBucketPolicy on the destination bucket.",
         "actions": ["s3:PutBucketPolicy"]}],
    "policies": [{"sentence": "...", "service": "logging.s3.amazonaws.com", "action": "s3:PutObject"}]}
VECTOR_LOGS_REFERENCE = [
    {"Name": "s3vectors", "Actions": [{"Name": "PutVectorBucketLogging"}]},
    {"Name": "s3", "Actions": [{"Name": "ListBucket", "Resources": [{"Name": "bucket"}]}, {"Name": "PutObject"}],
     "Resources": [{"Name": "bucket", "ARNFormats": ["arn:${Partition}:s3:::${BucketName}"]}]}]


def test_turning_on_a_vector_buckets_logging_needs_the_callers_access_to_the_destination_bucket():
    found = r.vector_bucket_logging_requests(VECTOR_LOGS_REFERENCE, VECTOR_LOGS_SOURCE)
    assert found == {"s3vectors": {"PutVectorBucketLogging": {"s3": [
        {"action": "s3:ListBucket", "arnFormats": ["arn:${Partition}:s3:::${BucketName}"], "endpoint": "s3vectors"}]}}}
    assert r._caller_requests_hold(found)
    assert r.vector_bucket_logging_requests(VECTOR_LOGS_REFERENCE[:1], VECTOR_LOGS_SOURCE) == {}
    assert r.vector_bucket_logging_requests(VECTOR_LOGS_REFERENCE[1:], VECTOR_LOGS_SOURCE) == {}
    with pytest.raises(ValueError, match="does not say what turning on"):
        r.vector_bucket_logging_requests(VECTOR_LOGS_REFERENCE, {"permissions": VECTOR_LOGS_SOURCE["permissions"][:1]})
    with pytest.raises(ValueError, match="needs s3:ListBucket"):
        r.vector_bucket_logging_requests([VECTOR_LOGS_REFERENCE[0], {"Name": "s3"}], VECTOR_LOGS_SOURCE)


def test_a_vector_buckets_logs_are_delivered_as_the_one_statement_of_the_guides_policy():
    delivery = r.vector_bucket_log_delivery(VECTOR_LOGS_REFERENCE, VECTOR_LOGS_SOURCE)
    assert delivery == {"service": "logging.s3.amazonaws.com", "action": "s3:PutObject"}
    document = anchored()
    document["vectorBucketLogDelivery"] = delivery
    assert r.validate(document, []) == []
    document["vectorBucketLogDelivery"] = {"service": "logging"}
    assert any("vectorBucketLogDelivery" in problem for problem in r.validate(document, []))
    with pytest.raises(ValueError, match="gives 2 policy statements"):
        r.vector_bucket_log_delivery([], {"policies": VECTOR_LOGS_SOURCE["policies"] * 2})
    with pytest.raises(ValueError, match="Service Reference does not list"):
        r.vector_bucket_log_delivery([{"Name": "s3", "Actions": []}], VECTOR_LOGS_SOURCE)


def test_a_load_balancer_log_delivery_the_tables_cannot_read_is_refused():
    with pytest.raises(ValueError, match="2 access log policy statements"):
        r.load_balancer_log_delivery([], {**LOG_DELIVERY_SOURCE, "policies": [
            {**LOG_DELIVERY_SOURCE["policies"][0]}, {**LOG_DELIVERY_SOURCE["policies"][0]}]}, LOG_DELIVERY_PARTITIONS)
    with pytest.raises(ValueError, match="which no partition names"):
        r.load_balancer_log_delivery([], LOG_DELIVERY_SOURCE, {"partitions": [{"regions": []}]})
    with pytest.raises(ValueError, match="which the Service Reference does not list"):
        r.load_balancer_log_delivery([{"Name": "s3", "Actions": [{"Name": "GetObject"}]}], LOG_DELIVERY_SOURCE,
                                     LOG_DELIVERY_PARTITIONS)


def cognito_statement(principal: str) -> dict:
    return {"principals": [principal], "actions": ["SES:SendEmail", "SES:SendRawEmail"],
            "resources": ["arn:aws:ses:us-east-1:111122223333:identity/support@example.com"],
            "sourceArns": ["arn:aws:cognito-idp:us-east-1:111122223333:userpool/us-east-1_EXAMPLE"],
            "sourceAccounts": ["111122223333"]}


COGNITO_SENDERS_SOURCE = {
    "_source": {"page": "https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-email.html"},
    "when": {"member": "EmailSendingAccount", "value": "COGNITO_DEFAULT", "sentence": "Complete this step only if ..."},
    "global": {"pool": "User pool Region", "ses": "Amazon SES Region", "sentence": "If your User pool Region ...",
               "statement": cognito_statement("email.cognito-idp")},
    "regional": {"option": "Alternate Region", "example": "me-central-1", "sentence": "If your Region is marked ...",
                 "exampleSentence": "Replace the example Region identifier ...",
                 "statement": cognito_statement("cognito-idp.me-central-1")},
    "other": {"value": "DEVELOPER", "sentence": "With the Amazon SES email configuration of DEVELOPER ...",
              "example": {"pool": "Middle East (UAE)", "ses": "Europe (Frankfurt)",
                          "principal": "cognito-idp.me-central-1", "sentence": "For example, ..."}},
    "regions": [
        {"region": "US East (N. Virginia)", "option": "Backwards compatible",
         "ses": ["US East (N. Virginia)", "Europe (Ireland)"], "marked": []},
        {"region": "South America (São Paulo)", "option": "In-Region only", "ses": ["South America (São Paulo)"],
         "marked": []},
        {"region": "Middle East (UAE)", "option": "Alternate Region", "ses": ["Europe (Frankfurt)", "Europe (Ireland)"],
         "marked": ["Europe (Ireland)"]},
        {"region": "Europe (Zurich)", "option": "Alternate Region", "ses": ["Europe (Ireland)", "Europe (Frankfurt)"],
         "marked": []},
    ],
    "footnote": {"sentence": "Used in user pools with the default email configuration.",
                 "configuration": "EmailConfiguration", "member": "SourceArn",
                 "format": "arn:${Partition}:ses:*:${Account}:identity/${IdentityName}", "formatSentence": "..."}}
COGNITO_SENDERS_PARTITIONS = {"partitions": [{"regions": [
    {"id": "us-east-1", "description": "US East (N. Virginia)"}, {"id": "eu-west-1", "description": "Europe (Ireland)"},
    {"id": "sa-east-1", "description": "South America (Sao Paulo)"},
    {"id": "me-central-1", "description": "Middle East (UAE)"},
    {"id": "eu-central-1", "description": "Europe (Frankfurt)"},
    {"id": "eu-central-2", "description": "Europe (Zurich)"}]}]}
COGNITO_SENDERS_DOCUMENTS = [{"Name": "ses", "Actions": [{"Name": "SendEmail"}, {"Name": "SendRawEmail"}]}]


def test_each_user_pool_region_gets_the_cognito_principal_its_row_of_the_regions_table_reads():
    senders = r.cognito_ses_senders(COGNITO_SENDERS_DOCUMENTS, COGNITO_SENDERS_SOURCE, COGNITO_SENDERS_PARTITIONS)
    actions = ["ses:SendEmail", "ses:SendRawEmail"]
    assert senders["member"] == "EmailSendingAccount"
    assert senders["value"] == "COGNITO_DEFAULT"
    assert (senders["configuration"], senders["sourceArn"]) == ("EmailConfiguration", "SourceArn")
    # A Region among its own SES Regions gets the global principal; one marked Alternate Region its Regional one,
    # the example Region of the statement replaced with its own.
    assert senders["regions"] == {
        "eu-central-2": {"principal": "cognito-idp.eu-central-2", "actions": actions,
                         "ses": ["eu-west-1", "eu-central-1"]},
        # A row marking one of its SES Regions with the footnote takes a SourceArn in the footnote's format.
        "me-central-1": {"principal": "cognito-idp.me-central-1", "actions": actions,
                         "ses": ["eu-central-1", "eu-west-1"], "anyRegion": "*"},
        "sa-east-1": {"principal": "email.cognito-idp", "actions": actions, "ses": ["sa-east-1"]},
        "us-east-1": {"principal": "email.cognito-idp", "actions": actions, "ses": ["us-east-1", "eu-west-1"]}}
    # Sending with its own SES configuration, each Region marked as the example's is uses the identity at the place
    # the example's is in its row: the first.
    assert senders["other"] == {"value": "DEVELOPER", "regions": {
        "eu-central-2": {"principal": "cognito-idp.eu-central-2", "actions": actions, "ses": ["eu-west-1"]},
        "me-central-1": {"principal": "cognito-idp.me-central-1", "actions": actions, "ses": ["eu-central-1"]}}}
    document = anchored()
    document["cognitoSesSenders"] = senders
    assert r.validate(document, []) == []
    document["cognitoSesSenders"] = {**senders, "regions": {"Middle East (UAE)": senders["regions"]["me-central-1"]}}
    assert any("cognitoSesSenders" in problem for problem in r.validate(document, []))
    assert r.cognito_ses_senders([], COGNITO_SENDERS_SOURCE, COGNITO_SENDERS_PARTITIONS) == {}


def test_cognito_senders_the_tables_cannot_read_are_refused():
    with pytest.raises(ValueError, match="which partitions.json does not"):
        r.cognito_ses_senders(COGNITO_SENDERS_DOCUMENTS, COGNITO_SENDERS_SOURCE, {"partitions": [{"regions": []}]})
    with pytest.raises(ValueError, match="no service principal"):
        r.cognito_ses_senders(COGNITO_SENDERS_DOCUMENTS, {**COGNITO_SENDERS_SOURCE, "regions": [
            {"region": "US East (N. Virginia)", "option": "In-Region only", "ses": ["Europe (Ireland)"]},
            *COGNITO_SENDERS_SOURCE["regions"][2:]]}, COGNITO_SENDERS_PARTITIONS)
    with pytest.raises(ValueError, match="not the Regional principal of its Region"):
        r.cognito_ses_senders(COGNITO_SENDERS_DOCUMENTS, {**COGNITO_SENDERS_SOURCE, "other": {
            **COGNITO_SENDERS_SOURCE["other"], "example": {
                **COGNITO_SENDERS_SOURCE["other"]["example"], "principal": "email.cognito-idp"}}},
                              COGNITO_SENDERS_PARTITIONS)
    with pytest.raises(ValueError, match="which the reference does not list"):
        r.cognito_ses_senders([{"Name": "ses", "Actions": [{"Name": "SendEmail"}]}], COGNITO_SENDERS_SOURCE,
                              COGNITO_SENDERS_PARTITIONS)
    with pytest.raises(ValueError, match="which is no ARN"):
        r.cognito_ses_senders(COGNITO_SENDERS_DOCUMENTS, {**COGNITO_SENDERS_SOURCE, "footnote": {
            **COGNITO_SENDERS_SOURCE["footnote"], "format": "ses:*"}}, COGNITO_SENDERS_PARTITIONS)


MISSING_OBJECT_PERMISSIONS = {"missingObjectPermissions": [
    {"operation": "GetObject", "sentence": "If the object that you request doesn't exist, ...",
     "resourceSentence": "If you have the s3:ListBucket permission on the bucket, ...", "action": "s3:ListBucket",
     "resource": "bucket"}]}
MISSING_OBJECT_DOCUMENTS = [{"Name": "s3", "Operations": [{"Name": "GetObject"}],
                             "Actions": [{"Name": "ListBucket", "Resources": [{"Name": "bucket"}]}]}]


def test_the_action_telling_a_missing_object_apart_is_kept_by_operation():
    found = r.missing_object(MISSING_OBJECT_DOCUMENTS, MISSING_OBJECT_PERMISSIONS, {})
    assert found == {"s3": {"GetObject": "s3:ListBucket"}}
    assert r.missing_object([], MISSING_OBJECT_PERMISSIONS) == {}
    document = anchored()
    document["missingObject"] = found
    assert r.validate(document, []) == []
    document["missingObject"] = {"s3": {"GetObject": "ListBucket"}}
    assert any("missingObject" in problem for problem in r.validate(document, []))


def test_a_missing_object_action_the_reference_does_not_give_the_resource_or_operation_is_refused():
    with pytest.raises(ValueError, match="resource types \\['object'\\]"):
        r.missing_object([{**MISSING_OBJECT_DOCUMENTS[0], "Actions": [
            {"Name": "ListBucket", "Resources": [{"Name": "object"}]}]}], MISSING_OBJECT_PERMISSIONS, {})
    with pytest.raises(ValueError, match="the Service Reference does not list it"):
        r.missing_object([{**MISSING_OBJECT_DOCUMENTS[0], "Operations": []}], MISSING_OBJECT_PERMISSIONS, {})
    twice = {"missingObjectPermissions": [MISSING_OBJECT_PERMISSIONS["missingObjectPermissions"][0],
                                          {**MISSING_OBJECT_PERMISSIONS["missingObjectPermissions"][0],
                                           "action": "s3:ListBucketVersions"}]}
    documents = [{**MISSING_OBJECT_DOCUMENTS[0], "Actions": [
        {"Name": "ListBucket", "Resources": [{"Name": "bucket"}]},
        {"Name": "ListBucketVersions", "Resources": [{"Name": "bucket"}]}]}]
    with pytest.raises(ValueError, match="two actions"):
        r.missing_object(documents, twice, {})


def test_what_aws_answered_a_read_of_a_missing_object_the_api_reference_says_nothing_of_is_kept_with_its_evidence():
    documents = [{**MISSING_OBJECT_DOCUMENTS[0], "Operations": [{"Name": "GetObject"},
                                                                {"Name": "SelectObjectContent"}]}]
    assert r.missing_object(documents, MISSING_OBJECT_PERMISSIONS) == {
        "s3": {"GetObject": "s3:ListBucket", "SelectObjectContent": "s3:ListBucket"}}
    evidence = "measured on AWS and published in https://github.com/floci-io/floci/pull/1"
    with pytest.raises(ValueError, match="no link"):
        r.missing_object(documents, MISSING_OBJECT_PERMISSIONS,
                         {("s3", "SelectObjectContent"): ("s3:ListBucket", "bucket", "measured on AWS")})
    with pytest.raises(ValueError, match="which the S3 API reference gives: take it out"):
        r.missing_object(documents, MISSING_OBJECT_PERMISSIONS,
                         {("s3", "GetObject"): ("s3:ListBucket", "bucket", evidence)})
    with pytest.raises(ValueError, match="resource types \\['bucket'\\]"):
        r.missing_object(documents, MISSING_OBJECT_PERMISSIONS,
                         {("s3", "SelectObjectContent"): ("s3:ListBucket", "object", evidence)})
    with pytest.raises(ValueError, match="the Service Reference does not list$"):
        r.missing_object(MISSING_OBJECT_DOCUMENTS, MISSING_OBJECT_PERMISSIONS,
                         {("s3", "SelectObjectContent"): ("s3:ListBucket", "bucket", evidence)})
    assert r.missing_object([], MISSING_OBJECT_PERMISSIONS) == {}

COPY_SOURCE_DOCUMENTS = [{"Name": "s3", "Actions": [{"Name": "GetObject"}, {"Name": "GetObjectVersion"},
                                                    {"Name": "PutObject"}],
                          "Operations": [{"Name": "CopyObject"}, {"Name": "GetObject"}]}]
COPY_SOURCE_PAGE = {
    "CopyObject": {"either": {"actions": ["s3:GetObject", "s3:GetObjectVersion"], "sentences": {
        "s3:GetObject": "Required if you want to copy an object from the source bucket without specifying versionId in "
                        "the request.",
        "s3:GetObjectVersion": "Required if you want to copy a specific version of an object from the source bucket by "
                               "specifying versionId in the request."}}, "required": ["s3:PutObject"]},
    "GetObject": {"either": {"actions": ["s3:GetObject", "s3:GetObjectVersion"], "sentences": {
        "s3:GetObject": "Required if you want to get an object without specifying versionId in the request.",
        "s3:GetObjectVersion": "Required if you want to get a specific version of an object by specifying versionId in "
                               "the request."}}},
}


def test_a_copy_reads_its_source_as_the_user_guides_either_row_naming_the_source_bucket_gives_it():
    found = r.copy_source(COPY_SOURCE_DOCUMENTS, COPY_SOURCE_PAGE)
    assert found == {"s3": {"CopyObject": {"without": "s3:GetObject", "with": "s3:GetObjectVersion"}}}
    assert r.copy_source([], COPY_SOURCE_PAGE) == {}
    assert r.copy_source(COPY_SOURCE_DOCUMENTS, None) == {}
    document = anchored()
    document["copySource"] = found
    assert r.validate(document, []) == []
    document["copySource"] = {"s3": {"CopyObject": {"without": "s3:GetObject"}}}
    assert any("copySource" in problem for problem in r.validate(document, []))
    document["copySource"] = {"s3": {"CopyObject": {"without": "GetObject", "with": "s3:GetObjectVersion"}}}
    assert any("copySource" in problem for problem in r.validate(document, []))


def test_a_source_read_the_row_names_in_one_sentence_alone_or_the_reference_does_not_list_is_refused():
    one = copy.deepcopy(COPY_SOURCE_PAGE)
    one["CopyObject"]["either"]["sentences"]["s3:GetObjectVersion"] = (
        "Required if you want to copy a specific version of an object by specifying versionId in the request.")
    with pytest.raises(ValueError, match="no choice of the source's version"):
        r.copy_source(COPY_SOURCE_DOCUMENTS, one)
    with pytest.raises(ValueError, match="does not list \\['s3:GetObjectVersion'\\]"):
        r.copy_source([{**COPY_SOURCE_DOCUMENTS[0], "Actions": [{"Name": "GetObject"}]}], COPY_SOURCE_PAGE)
    with pytest.raises(ValueError, match="does not list the operation"):
        r.copy_source([{**COPY_SOURCE_DOCUMENTS[0], "Operations": [{"Name": "GetObject"}]}], COPY_SOURCE_PAGE)


def test_the_vendored_user_guide_gives_both_copies_their_source_reads():
    page = r.load_s3_required()
    documents = [{"Name": "s3", "Actions": [{"Name": "GetObject"}, {"Name": "GetObjectVersion"}],
                  "Operations": [{"Name": name} for name in page]}]
    assert r.copy_source(documents, page) == {"s3": {
        "CopyObject": {"without": "s3:GetObject", "with": "s3:GetObjectVersion"},
        "UploadPartCopy": {"without": "s3:GetObject", "with": "s3:GetObjectVersion"}}}

WITHOUT_PERMISSIONS_DOCUMENTS = [{"Name": "sts", "Operations": [
    {"Name": "GetCallerIdentity", "SDK": [{"Name": "sts"}],
     "AuthorizedActions": [{"Name": "GetCallerIdentity", "Service": "sts"}]},
    {"Name": "GetSessionToken", "SDK": [{"Name": "sts"}],
     "AuthorizedActions": [{"Name": "GetSessionToken", "Service": "sts"}]},
    {"Name": "AssumeRole", "SDK": [{"Name": "sts"}], "AuthorizedActions": [{"Name": "AssumeRole", "Service": "sts"}]}]}]
WITHOUT_PERMISSIONS_DOCUMENTATION = {"sts": {
    "GetCallerIdentity": "<p>Returns details about the IAM user or role.</p> <note> <p>No permissions are required to "
                         "perform this operation. If an administrator attaches a policy ...</p> </note>",
    "GetSessionToken": "<p>Returns a set of temporary credentials.</p> <p> <b>No permissions are required for users "
                       "to perform this\n   operation.</b> You cannot use policies to control authentication.</p>",
    "AssumeRole": "<p>After the presigned URL is created, no additional permission is required to access it.</p>"}}


def test_the_actions_botocore_documents_as_needing_no_permission_are_kept_with_its_sentence():
    found = r.without_permissions(WITHOUT_PERMISSIONS_DOCUMENTS, WITHOUT_PERMISSIONS_DOCUMENTATION)
    assert found == {"sts:GetCallerIdentity": "No permissions are required to perform this operation.",
                     "sts:GetSessionToken": "No permissions are required for users to perform this operation."}
    document = anchored()
    document["withoutPermissions"] = found
    assert r.validate(document, []) == []
    document["withoutPermissions"] = {"sts:GetCallerIdentity": "Returns details about the IAM user or role."}
    assert any("withoutPermissions" in problem for problem in r.validate(document, []))


def test_an_operation_needing_no_permission_with_no_one_action_is_refused():
    documents = [{"Name": "sts", "Operations": [{"Name": "GetCallerIdentity", "SDK": [{"Name": "sts"}],
                                                 "AuthorizedActions": []}]}]
    with pytest.raises(ValueError, match="needing no permission"):
        r.without_permissions(documents, WITHOUT_PERMISSIONS_DOCUMENTATION)


def test_every_operation_botocore_documents_as_needing_no_permission_is_read_from_the_pinned_models():
    found = r.without_permissions(WITHOUT_PERMISSIONS_DOCUMENTS)
    assert set(found) == {"sts:GetCallerIdentity", "sts:GetSessionToken"}


NEEDED_ON_DOCUMENTS = [
    {"Name": "secretsmanager", "Operations": [
        {"Name": "RotateSecret", "SDK": [{"Name": "secretsmanager"}],
         "AuthorizedActions": [{"Name": "RotateSecret", "Service": "secretsmanager"}]},
        {"Name": "CancelRotateSecret", "SDK": [{"Name": "secretsmanager"}],
         "AuthorizedActions": [{"Name": "CancelRotateSecret", "Service": "secretsmanager"}]}]},
    {"Name": "lambda", "Actions": [{"Name": "InvokeFunction"}], "Operations": []}]
NEEDED_ON_MODEL = {
    "operations": {
        "RotateSecret": {"input": {"shape": "RotateSecretRequest"},
                         "documentation": "<p>Required permissions: <code>secretsmanager:RotateSecret</code>. You "
                                          "also need <code>lambda:InvokeFunction</code> permissions on the rotation "
                                          "function.</p>"},
        "CancelRotateSecret": {"input": {"shape": "CancelRotateSecretRequest"},
                               "documentation": "<p>Turns off automatic rotation.</p>"}},
    "shapes": {
        "RotateSecretRequest": {"type": "structure", "members": {
            "SecretId": {"shape": "SecretIdType", "documentation": "<p>The ARN or name of the secret.</p>"},
            "RotationLambdaARN": {"shape": "RotationLambdaARNType",
                                  "documentation": "<p>For secrets that use a Lambda rotation function to rotate, the "
                                                   "ARN of the Lambda rotation function.</p>"},
            "RotateImmediately": {"shape": "BooleanType",
                                  "documentation": "<p>Secrets Manager runs the testSecret step of the Lambda rotation "
                                                   "function.</p>"}}},
        "CancelRotateSecretRequest": {"type": "structure", "members": {
            "SecretId": {"shape": "SecretIdType"}}}}}


def test_the_actions_botocore_documents_an_operation_as_needing_on_what_a_member_names_are_kept_by_member():
    found = r.needed_on(NEEDED_ON_DOCUMENTS, {"secretsmanager": NEEDED_ON_MODEL})
    assert found == {"secretsmanager": {"RotateSecret": {"RotationLambdaARN": ["lambda:InvokeFunction"]}}}
    document = anchored()
    document["neededOn"] = found
    assert r.validate(document, []) == []
    document["neededOn"] = {"secretsmanager": {"RotateSecret": {"RotationLambdaARN": ["InvokeFunction"]}}}
    assert any("neededOn" in problem for problem in r.validate(document, []))


def test_a_needed_action_whose_words_name_no_one_member_is_refused():
    model = copy.deepcopy(NEEDED_ON_MODEL)
    model["shapes"]["RotateSecretRequest"]["members"]["RotationLambdaARN"]["documentation"] = "<p>The function.</p>"
    with pytest.raises(ValueError, match="0 members"):
        r.needed_on(NEEDED_ON_DOCUMENTS, {"secretsmanager": model})


def test_a_needed_action_the_reference_does_not_list_is_refused():
    documents = [NEEDED_ON_DOCUMENTS[0], {"Name": "lambda", "Actions": [{"Name": "InvokeAsync"}], "Operations": []}]
    with pytest.raises(ValueError, match="does not list"):
        r.needed_on(documents, {"secretsmanager": NEEDED_ON_MODEL})


POST_OBJECT_SOURCE = {"postObject": {"permission": "WRITE", "on": "bucket"},
                      "aclPermissions": {"WRITE": {"bucket": ["s3:PutObject"], "object": []},
                                         "READ": {"bucket": ["s3:ListBucket"], "object": ["s3:GetObject"]}}}
POST_OBJECT_DOCUMENTS = [{"Name": "s3", "Actions": [{"Name": "PutObject"}, {"Name": "ListBucket"}], "Operations": []}]


def test_a_browser_post_is_checked_as_the_actions_its_access_maps_to():
    found = r.post_object(POST_OBJECT_DOCUMENTS, POST_OBJECT_SOURCE)
    assert found == ["s3:PutObject"]
    document = anchored()
    document["postObject"] = found
    assert r.validate(document, []) == []
    document["postObject"] = []
    assert any("postObject" in problem for problem in r.validate(document, []))


def test_a_post_access_mapped_to_nothing_or_to_an_unlisted_action_is_refused():
    source = {**POST_OBJECT_SOURCE, "postObject": {"permission": "WRITE", "on": "object"}}
    with pytest.raises(ValueError, match="maps to no action"):
        r.post_object(POST_OBJECT_DOCUMENTS, source)
    with pytest.raises(ValueError, match="does not list"):
        r.post_object([{"Name": "s3", "Actions": [{"Name": "GetObject"}], "Operations": []}], POST_OBJECT_SOURCE)


def test_the_vendored_post_object_source_gives_s3_put_object():
    source = r.load_s3_post_object_permissions()
    assert r.post_object(POST_OBJECT_DOCUMENTS, source) == ["s3:PutObject"]


def test_a_browser_post_is_served_as_the_operation_its_form_fields_are_the_headers_of():
    source = {**POST_OBJECT_SOURCE, "postObject": {**POST_OBJECT_SOURCE["postObject"], "fields": "PutObject"}}
    documents = [{**POST_OBJECT_DOCUMENTS[0], "Operations": [{"Name": "PutObject"}, {"Name": "CopyObject"}]}]
    found = r.post_object_fields(documents, source)
    assert found == "s3:PutObject"
    assert r.post_object_fields([{"Name": "sqs", "Actions": [], "Operations": []}], source) is None
    assert r.post_object_fields(documents, None) is None
    document = anchored()
    document["postObjectFields"] = found
    assert r.validate(document, []) == []
    document["postObjectFields"] = "sqs:SendMessage"
    assert any("postObjectFields" in problem for problem in r.validate(document, []))
    with pytest.raises(ValueError, match="does not list"):
        r.post_object_fields([{**POST_OBJECT_DOCUMENTS[0], "Operations": [{"Name": "CopyObject"}]}], source)
    with pytest.raises(ValueError, match="does not list"):
        r.post_object_fields(documents, POST_OBJECT_SOURCE)


def test_a_browser_post_reads_a_header_from_its_form_only_where_the_page_names_a_form_field_of_its_name():
    source = {**POST_OBJECT_SOURCE, "postObject": {**POST_OBJECT_SOURCE["postObject"],
                                                   "formFields": ["x-amz-storage-class", "acl", "x-amz-meta-*"]}}
    found = r.post_object_form_fields(source)
    assert found == ["acl", "x-amz-meta-*", "x-amz-storage-class"]
    assert r.post_object_form_fields(POST_OBJECT_SOURCE) is None
    assert r.post_object_form_fields(None) is None
    document = anchored()
    document["postObjectFormFields"] = found
    assert r.validate(document, []) == []
    for wrong in ([], "acl", ["not a field"]):
        document["postObjectFormFields"] = wrong
        assert any("postObjectFormFields" in problem for problem in r.validate(document, []))


def test_the_vendored_post_object_source_names_no_form_field_for_a_conditional_or_acl_header():
    fields = r.post_object_form_fields(r.load_s3_post_object_permissions())
    assert {"x-amz-server-side-encryption", "x-amz-website-redirect-location", "x-amz-storage-class"} <= set(fields)
    assert not {"If-None-Match", "If-Match", "x-amz-acl"} & set(fields)


def test_a_browser_post_gives_the_objects_tags_in_the_form_field_the_source_names():
    source = {**POST_OBJECT_SOURCE, "postObject": {**POST_OBJECT_SOURCE["postObject"],
                                                   "tagging": {"field": "tagging", "document": "Tagging"}}}
    found = r.post_object_tagging_field(source)
    assert found == "tagging"
    assert r.post_object_tagging_field(POST_OBJECT_SOURCE) is None
    assert r.post_object_tagging_field(None) is None
    document = anchored()
    document["postObjectTaggingField"] = found
    assert r.validate(document, []) == []
    document["postObjectTaggingField"] = "not a field"
    assert any("postObjectTaggingField" in problem for problem in r.validate(document, []))


def test_the_vendored_post_object_source_gives_the_tagging_field():
    assert r.post_object_tagging_field(r.load_s3_post_object_permissions()) == "tagging"


def test_a_browser_posts_tags_stand_for_the_header_the_source_names():
    source = {**POST_OBJECT_SOURCE, "postObject": {**POST_OBJECT_SOURCE["postObject"],
                                                   "tagging": {"field": "tagging", "document": "Tagging",
                                                               "header": "x-amz-tagging"}}}
    found = r.post_object_tagging_header(source)
    assert found == "x-amz-tagging"
    assert r.post_object_tagging_header(POST_OBJECT_SOURCE) is None
    assert r.post_object_tagging_header(None) is None
    document = anchored()
    document["postObjectTaggingHeader"] = found
    assert r.validate(document, []) == []
    document["postObjectTaggingHeader"] = "not a header"
    assert any("postObjectTaggingHeader" in problem for problem in r.validate(document, []))
    assert r.post_object_tagging_header(r.load_s3_post_object_permissions()) == "x-amz-tagging"


def test_the_vendored_post_object_source_serves_a_post_as_put_object():
    source = r.load_s3_post_object_permissions()
    documents = [{**POST_OBJECT_DOCUMENTS[0], "Operations": [{"Name": "PutObject"}]}]
    assert r.post_object_fields(documents, source) == "s3:PutObject"


ALL_USERS = "http://acs.amazonaws.com/groups/global/AllUsers"
AUTHENTICATED_USERS = "http://acs.amazonaws.com/groups/global/AuthenticatedUsers"
LOG_DELIVERY = "http://acs.amazonaws.com/groups/s3/LogDelivery"
OWNERSHIP_SOURCE = {
    "settings": [
        {"setting": "Bucket owner enforced (default)", "acls": "ACLs disabled",
         "sentences": ["ACLs are disabled, and the bucket owner automatically owns every object in the bucket."]},
        {"setting": "Bucket owner preferred", "acls": "ACLs enabled",
         "sentences": ["The bucket owner owns and has full control over new objects that other accounts write to the "
                       "bucket with the bucket-owner-full-control canned ACL."]},
        {"setting": "Object writer", "acls": "ACLs enabled", "sentences": ["The uploading account owns the object."]}],
    "aclsDisabled": "After you disable ACLs, your bucket accepts only PUT requests that do not specify an ACL or PUT "
                    "requests with bucket owner full control ACLs, for example, the bucket-owner-full-control canned "
                    "ACL or equivalent forms of this ACL expressed in XML."}
OWNERSHIP_ENUMS = [["private", "public-read"], ["BucketOwnerPreferred", "ObjectWriter", "BucketOwnerEnforced"]]
OWNERSHIP_READ = {
    "BucketOwnerEnforced": {"aclsDisabled": True, "accepts": "bucket-owner-full-control"},
    "BucketOwnerPreferred": {"aclsDisabled": False, "ownedByBucketOwnerWith": "bucket-owner-full-control"},
    "ObjectWriter": {"aclsDisabled": False}}
ACL_GRANTS_SOURCE = {**POST_OBJECT_SOURCE, "newObjectsOnly": {
    "permission": "WRITE", "on": "bucket", "sentence": "Allows grantee to create new objects",
    "deletions": {"sentence": "To delete an object", "actions": ["s3:DeleteObject"]}},
    "defaultAcl": {"sentence": "When you create a bucket or an object, Amazon S3 creates a default ACL",
                   "owner": ["WRITE"]},
    "cannedAcls": {"sentence": "it adds the predefined grants to the ACL of the resource.", "rows": [
        {"acl": "public-read", "appliesTo": "Bucket and object",
         "permissions": ["Owner gets WRITE.", "The AllUsers group (see Who is a grantee?) gets READ access."]},
        {"acl": "aws-exec-read", "appliesTo": "Bucket and object",
         "permissions": ["Owner gets WRITE.",
                         "Amazon EC2 gets READ access to GET an Amazon Machine Image (AMI) bundle from Amazon S3."]},
        {"acl": "bucket-owner-full-control", "appliesTo": "Object",
         "permissions": ["Both the object owner and the bucket owner get WRITE over the object.",
                         "If you specify this canned ACL when creating a bucket, Amazon S3 ignores it."]},
        {"acl": "log-delivery-write", "appliesTo": "Bucket ",
         "permissions": ["The LogDelivery group gets WRITE and READ permissions on the bucket."]}]},
    "predefinedGroups": {"sentence": "Amazon S3 provides the following predefined groups:", "groups": [
        {"group": "Authenticated Users group", "uri": AUTHENTICATED_USERS,
         "sentences": ["This group represents all AWS accounts.",
                       "However, all requests must be signed (authenticated)."]},
        {"group": "All Users group", "uri": ALL_USERS,
         "sentences": ["The requests can be signed (authenticated) or unsigned (anonymous)."]},
        {"group": "Log Delivery group", "uri": LOG_DELIVERY,
         "sentences": ["WRITE permission on a bucket enables this group to write server access logs to the bucket."]}]},
    "objectOwnership": OWNERSHIP_SOURCE}
ACL_GRANTS_READ = {
    "defaultAcl": [{"owner": "", "permissions": ["WRITE"]}],
    "canned": {"public-read": {"on": ["bucket", "object"], "grants": [{"owner": "", "permissions": ["WRITE"]},
                                                                      {"group": ALL_USERS, "permissions": ["READ"]}]},
               "aws-exec-read": {"on": ["bucket", "object"],
                                 "grants": [{"owner": "", "permissions": ["WRITE"]},
                                            {"named": "Amazon EC2", "permissions": ["READ"]}]},
               "bucket-owner-full-control": {"on": ["object"],
                                             "grants": [{"owner": "object", "permissions": ["WRITE"]},
                                                        {"owner": "bucket", "permissions": ["WRITE"]}],
                                             "ignoredCreating": ["bucket"]},
               "log-delivery-write": {"on": ["bucket"],
                                      "grants": [{"group": LOG_DELIVERY, "permissions": ["WRITE", "READ"]}]}},
    "groups": {ALL_USERS: {"unsigned": True}, AUTHENTICATED_USERS: {"unsigned": False}, LOG_DELIVERY: {}},
    "objectOwnership": OWNERSHIP_READ}
ACL_GRANTS_DOCUMENTS = [{"Name": "s3", "Actions": [{"Name": "PutObject"}, {"Name": "ListBucket"},
                                                   {"Name": "GetObject"}, {"Name": "DeleteObject"}],
                         "Operations": []}]


def test_an_acl_grant_admits_the_actions_its_permission_maps_to_and_writes_new_objects_only():
    found = r.acl_grants(ACL_GRANTS_DOCUMENTS, ACL_GRANTS_SOURCE)
    assert found == {"permissions": {"READ": {"bucket": ["s3:ListBucket"], "object": ["s3:GetObject"]},
                                     "WRITE": {"bucket": ["s3:PutObject"], "object": []}},
                     "newObjectsOnly": ["s3:PutObject"], "ownersOnly": ["s3:DeleteObject"], **ACL_GRANTS_READ}
    document = anchored()
    document["aclGrants"] = found
    assert r.validate(document, []) == []
    document["aclGrants"] = {**found, "newObjectsOnly": ["s3:DeleteObject"]}
    assert any("aclGrants" in problem for problem in r.validate(document, []))
    document["aclGrants"] = {**found, "ownersOnly": []}
    assert any("aclGrants" in problem for problem in r.validate(document, []))
    document["aclGrants"] = {key: value for key, value in found.items() if key != "ownersOnly"}
    assert any("aclGrants" in problem for problem in r.validate(document, []))
    assert r.acl_grants([{"Name": "sqs", "Actions": [], "Operations": []}], ACL_GRANTS_SOURCE) == {}


def test_a_default_or_canned_acl_grant_not_one_grantee_given_mapped_permissions_is_not_well_formed():
    found = r.acl_grants(ACL_GRANTS_DOCUMENTS, ACL_GRANTS_SOURCE)
    document = anchored()
    for broken in ({**found, "defaultAcl": []},
                   {**found, "defaultAcl": [{"owner": "", "permissions": ["OWN"]}]},
                   {**found, "defaultAcl": [{"owner": "", "group": ALL_USERS, "permissions": ["READ"]}]},
                   {**found, "canned": {"private": {"on": ["bucket"], "grants": [{"group": "elsewhere",
                                                                                  "permissions": ["READ"]}]}}},
                   {**found, "canned": {"private": {"on": ["account"], "grants": found["defaultAcl"]}}},
                   {**found, "groups": {ALL_USERS: {"unsigned": "yes"}}},
                   {**found, "canned": {"private": {"on": ["bucket"], "grants": found["defaultAcl"],
                                                    "ignoredCreating": "bucket"}}},
                   {key: value for key, value in found.items() if key != "groups"}):
        document["aclGrants"] = broken
        assert any("aclGrants" in problem for problem in r.validate(document, [])), broken


def test_a_predefined_group_admits_an_unsigned_request_only_where_its_sentences_say_it_can_be_unsigned():
    assert r.acl_groups(ACL_GRANTS_SOURCE["predefinedGroups"]) == ACL_GRANTS_READ["groups"]
    said = {"groups": [{"group": "Twice group", "uri": "urn:twice",
                        "sentences": ["All requests must be signed (authenticated).",
                                      "The requests can be signed (authenticated) or unsigned (anonymous)."]}]}
    with pytest.raises(ValueError, match="says 2 times what requests a grant to the Twice group admits"):
        r.acl_groups(said)


@pytest.mark.parametrize("uri, unsaid", [(ALL_USERS, "unsigned"), (AUTHENTICATED_USERS, "only signed")])
def test_predefined_groups_none_of_which_reads_as_admitting_unsigned_or_only_signed_requests_are_refused(uri, unsaid):
    groups = [{**group, "sentences": [sentence.replace("requests", "calls") for sentence in group["sentences"]]}
              if group["uri"] == uri else group for group in ACL_GRANTS_SOURCE["predefinedGroups"]["groups"]]
    with pytest.raises(ValueError, match=f"admits {unsaid} requests"):
        r.acl_groups({**ACL_GRANTS_SOURCE["predefinedGroups"], "groups": groups})


@pytest.mark.parametrize("row, message", [
    ({"acl": "x", "appliesTo": "Object", "permissions": ["Owner gets OWN."]}, "does not map to access policy"),
    ({"acl": "x", "appliesTo": "Object", "permissions": ["The Nobody group gets READ."]}, "which 0 predefined groups"),
    ({"acl": "x", "appliesTo": "Account", "permissions": ["Owner gets READ."]}, r"applies to \[\]"),
    ({"acl": "x", "appliesTo": "Object", "permissions": ["Nobody is granted anything."]}, r"adds \[\]"),
    ({"acl": "x", "appliesTo": "Object",
      "permissions": ["Owner gets WRITE.", "The AllUsers group is given READ access."]},
     r"names \['READ'\] in .* which reads as no grant"),
])
def test_a_canned_acl_granting_an_unmapped_permission_or_an_unknown_group_or_nothing_is_refused(row, message):
    groups = r.acl_groups(ACL_GRANTS_SOURCE["predefinedGroups"])
    with pytest.raises(ValueError, match=message):
        r.canned_acls({"rows": [row]}, {"READ", "WRITE"}, ["bucket", "object"], groups)


def test_the_vendored_canned_acls_grant_as_the_overview_table_says():
    grants = r.load_s3_post_object_permissions()
    names = sorted({action.split(":")[1] for columns in grants["aclPermissions"].values()
                    for actions in columns.values() for action in actions})
    documents = [{"Name": "s3", "Actions": [{"Name": name} for name in names + ["DeleteObject"]], "Operations": []}]
    found = r.acl_grants(documents, grants)
    assert found["defaultAcl"] == [{"owner": "", "permissions": ["FULL_CONTROL"]}]
    assert found["canned"]["public-read-write"]["grants"][1] == {"group": ALL_USERS, "permissions": ["READ", "WRITE"]}
    assert found["canned"]["bucket-owner-read"] == {
        "on": ["object"], "grants": [{"owner": "object", "permissions": ["FULL_CONTROL"]},
                                     {"owner": "bucket", "permissions": ["READ"]}], "ignoredCreating": ["bucket"]}
    assert found["canned"]["log-delivery-write"]["grants"] == [{"group": LOG_DELIVERY,
                                                                "permissions": ["WRITE", "READ_ACP"]}]
    assert found["groups"] == ACL_GRANTS_READ["groups"]


def test_an_acl_grant_naming_an_unlisted_action_or_a_create_only_grant_mapped_to_nothing_is_refused():
    with pytest.raises(ValueError, match="does not list"):
        r.acl_grants([{"Name": "s3", "Actions": [{"Name": "PutObject"}], "Operations": []}], ACL_GRANTS_SOURCE)
    source = {**ACL_GRANTS_SOURCE, "newObjectsOnly": {"permission": "WRITE", "on": "object", "sentence": "x"}}
    with pytest.raises(ValueError, match="maps to no action"):
        r.acl_grants(ACL_GRANTS_DOCUMENTS, source)


def test_a_create_only_grant_given_no_deletion_or_an_unlisted_one_is_refused():
    grant = {key: value for key, value in ACL_GRANTS_SOURCE["newObjectsOnly"].items() if key != "deletions"}
    with pytest.raises(ValueError, match="names no action"):
        r.acl_grants(ACL_GRANTS_DOCUMENTS, {**ACL_GRANTS_SOURCE, "newObjectsOnly": grant})
    documents = [{**ACL_GRANTS_DOCUMENTS[0], "Actions": [action for action in ACL_GRANTS_DOCUMENTS[0]["Actions"]
                                                         if action["Name"] != "DeleteObject"]}]
    with pytest.raises(ValueError, match="does not list"):
        r.acl_grants(documents, ACL_GRANTS_SOURCE)


def test_each_object_ownership_setting_says_whether_it_disables_acls_and_which_canned_acl_it_reads():
    found = r.acl_grants(ACL_GRANTS_DOCUMENTS, ACL_GRANTS_SOURCE, OWNERSHIP_ENUMS)
    assert found["objectOwnership"] == OWNERSHIP_READ
    document = anchored()
    document["aclGrants"] = found
    assert r.validate(document, []) == []
    for broken in ({**OWNERSHIP_READ, "ObjectWriter": {"aclsDisabled": False, "accepts": "private"}},
                   {**OWNERSHIP_READ, "BucketOwnerEnforced": {"aclsDisabled": True}},
                   {**OWNERSHIP_READ, "BucketOwnerPreferred": {"aclsDisabled": False,
                                                               "ownedByBucketOwnerWith": "owner-only"}},
                   {**OWNERSHIP_READ, "ObjectWriter": {"aclsDisabled": "no"}}, {},
                   {"ObjectWriter": {"aclsDisabled": False}}):
        document["aclGrants"] = {**found, "objectOwnership": broken}
        assert any("aclGrants" in problem for problem in r.validate(document, [])), broken
    document["aclGrants"] = {key: value for key, value in found.items() if key != "objectOwnership"}
    assert any("aclGrants" in problem for problem in r.validate(document, []))
    without = {key: value for key, value in ACL_GRANTS_SOURCE.items() if key != "objectOwnership"}
    with pytest.raises(ValueError, match="no Object Ownership settings"):
        r.acl_grants(ACL_GRANTS_DOCUMENTS, without, OWNERSHIP_ENUMS)


@pytest.mark.parametrize("change, message", [
    (lambda source: {**source, "settings": source["settings"][:2]}, "0 enums spelling"),
    (lambda source: {**source, "settings": [{**source["settings"][0], "acls": "Disabled ACLs"}]
                     + source["settings"][1:]}, "not a setting under whether it disables ACLs"),
    (lambda source: {**source, "aclsDisabled": source["aclsDisabled"].replace("bucket-owner-full-control canned",
                                                                              "owner-only canned")},
     "naming no canned ACL"),
    (lambda source: {**source, "settings": [{**setting, "acls": "ACLs enabled"} for setting in source["settings"]]},
     "no setting disabling ACLs"),
    (lambda source: {**source, "settings": source["settings"][:1] + [
        {**source["settings"][1], "sentences": [sentence.replace("bucket-owner-full-control", "owner-only")
                                                for sentence in source["settings"][1]["sentences"]]}]
        + source["settings"][2:]}, "not one canned ACL"),
])
def test_object_ownership_read_otherwise_than_the_page_and_botocore_agree_is_refused(change, message):
    canned = r.acl_grants(ACL_GRANTS_DOCUMENTS, ACL_GRANTS_SOURCE)["canned"]
    with pytest.raises(ValueError, match=message):
        r.object_ownership(change(OWNERSHIP_SOURCE), canned, OWNERSHIP_ENUMS)


def test_the_vendored_object_ownership_is_read_against_botocores_enum():
    grants = r.load_s3_post_object_permissions()
    names = sorted({action.split(":")[1] for columns in grants["aclPermissions"].values()
                    for actions in columns.values() for action in actions})
    documents = [{"Name": "s3", "Actions": [{"Name": name} for name in names + ["DeleteObject"]], "Operations": []}]
    assert r.acl_grants(documents, grants)["objectOwnership"] == OWNERSHIP_READ


def test_the_vendored_acl_grants_admit_a_public_bucket_listing_and_a_new_object():
    grants = r.load_s3_post_object_permissions()
    names = sorted({action.split(":")[1] for columns in grants["aclPermissions"].values()
                    for actions in columns.values() for action in actions})
    documents = [{"Name": "s3", "Actions": [{"Name": name} for name in names], "Operations": []}]
    documents[0]["Actions"].append({"Name": "DeleteObject"})
    found = r.acl_grants(documents, grants)
    assert "s3:ListBucketVersions" in found["permissions"]["READ"]["bucket"]
    assert found["newObjectsOnly"] == ["s3:PutObject"]
    assert found["ownersOnly"] == ["s3:DeleteObject"]


GRANT_DOCUMENTS = [
    {"Name": "sns", "Actions": [{"Name": "Publish"}, {"Name": "Subscribe"}, {"Name": "GetTopicAttributes"}],
     "Operations": []},
    {"Name": "kms", "Actions": [{"Name": "CreateGrant"}, {"Name": "Decrypt"}, {"Name": "DescribeKey"},
                                {"Name": "GenerateDataKey"}, {"Name": "GenerateDataKeyPair"}, {"Name": "Encrypt"},
                                {"Name": "ReEncryptFrom"}, {"Name": "ReEncryptTo"}],
     "Operations": []}]
GRANTS = {"grants": [
    {"page": "iam-page", "service": "iam", "actions": ["SNS:Publish"], "resources": ["arn:aws:sns:us-east-1:1:t"]},
    {"page": "ses-page", "service": "ses", "actions": ["sns:Publish"], "resources": []},
    {"page": "ses-page", "service": "ses", "actions": ["kms:Decrypt", "kms:GenerateDataKey*"], "resources": ["*"]},
    {"page": "ses-page", "service": "ses", "actions": ["s3:PutObject"], "resources": []}]}


def test_the_actions_a_resource_policy_allows_a_service_are_spelled_as_the_reference_lists_them():
    found = r.service_grants(GRANT_DOCUMENTS, GRANTS)
    assert found == {"iam": {"sns": ["sns:Publish"]},
                     "ses": {"kms": ["kms:Decrypt", "kms:GenerateDataKey", "kms:GenerateDataKeyPair"],
                             "sns": ["sns:Publish"]}}
    document = anchored()
    document["serviceGrants"] = found
    assert r.validate(document, []) == []
    document["serviceGrants"] = {"scraper.aps": {"sns": ["sns:Publish"]}}
    assert r.validate(document, []) == []
    document["serviceGrants"] = {"ses": {"sns": ["kms:Decrypt"]}}
    assert any("serviceGrants" in problem for problem in r.validate(document, []))
    document["serviceGrants"] = {"scraper.aps.amazonaws.com/": {"sns": ["sns:Publish"]}}
    assert any("serviceGrants" in problem for problem in r.validate(document, []))


def test_a_granted_action_the_reference_does_not_list_is_refused():
    grants = {"grants": [{"page": "ses-page", "service": "ses", "actions": ["sns:Publishes"], "resources": []}]}
    with pytest.raises(ValueError, match="does not list"):
        r.service_grants(GRANT_DOCUMENTS, grants)


def test_the_vendored_grants_let_ses_iam_and_aps_publish_to_a_topic():
    found = r.service_grants(GRANT_DOCUMENTS, r.load_service_principal_grants())
    assert found["iam"] == {"sns": ["sns:Publish"]}
    assert found["ses"]["sns"] == ["sns:Publish"]
    assert found["aps"]["sns"] == ["sns:GetTopicAttributes", "sns:Publish"]


SCRAPER = "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"
REQUEST_DOCUMENTS = [
    {"Name": "sts", "Operations": [], "Actions": [
        {"Name": "AssumeRole", "Resources": [{"Name": "role"}],
         "ActionConditionKeys": ["sts:ExternalId", "sts:RoleSessionName"]}],
     "Resources": [{"Name": "role", "ARNFormats": ["arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"]}]},
    {"Name": "aps", "Operations": [], "Actions": [],
     "Resources": [{"Name": "scraper", "ARNFormats": ["arn:${Partition}:aps:${Region}:${Account}:scraper/${ScraperId}"]},
                   {"Name": "workspace",
                    "ARNFormats": ["arn:${Partition}:aps:${Region}:${Account}:workspace/${WorkspaceId}"]}]},
    {"Name": "ses", "Operations": [], "Actions": [{"Name": "SendEmail", "ActionConditionKeys": ["ses:FromAddress"]}]}]


def target_trust(page: str, external_id: str, **changes) -> dict:
    return {"page": page, "principals": ["arn:aws:iam::111122223333:role/Source"], "actions": ["sts:AssumeRole"],
            "resources": [], "conditions": {"StringEquals": {"sts:ExternalId": external_id}}, **changes}


def test_a_role_trusting_another_for_a_resource_gives_the_request_made_for_that_resource():
    source = {"awsPrincipalGrants": [
        target_trust("eks", "scraper_ARN"),
        target_trust("msk", SCRAPER),
        target_trust("opensearch", SCRAPER),
        {"page": "ses", "principals": ["123456789012"], "actions": ["ses:SendEmail"], "resources": [],
         "conditions": {"StringEquals": {"ses:FromAddress": "sender@example.com"}}},
        {"page": "vpc", "principals": ["arn:aws:iam::111122223333:role/PromUser"], "actions": ["sts:AssumeRole"],
         "resources": [], "conditions": {}}]}

    found = r.resource_requests(REQUEST_DOCUMENTS, source)

    assert found == {"aps": {"scraper": {"action": "sts:AssumeRole",
                                         "keys": {"sts:ExternalId": {"namespace": "aps", "type": "scraper"}}}}}
    document = anchored()
    document["resourceRequests"] = found
    assert r.validate(document, []) == []
    document["resourceRequests"] = {"aps": {"scraper": {
        "action": "sts:AssumeRole", "keys": {"sts:ExternalId": {"namespace": "aps", "type": "workspace"}}}}}
    assert any("resourceRequests" in problem for problem in r.validate(document, []))


def test_two_pages_giving_one_resources_request_differently_fail():
    like = target_trust("like", SCRAPER, conditions={"StringLike": {"sts:ExternalId": SCRAPER}})
    assert r.resource_requests(REQUEST_DOCUMENTS, {"awsPrincipalGrants": [target_trust("msk", SCRAPER), like]}) \
        == r.resource_requests(REQUEST_DOCUMENTS, {"awsPrincipalGrants": [target_trust("msk", SCRAPER)]})
    named = target_trust("named", SCRAPER, conditions={
        "StringEquals": {"sts:ExternalId": SCRAPER, "sts:RoleSessionName": SCRAPER}})
    with pytest.raises(ValueError, match="named gives the request for a aps scraper"):
        r.resource_requests(REQUEST_DOCUMENTS, {"awsPrincipalGrants": [target_trust("msk", SCRAPER), named]})


def test_the_vendored_trusts_give_a_scrapers_request_for_its_target_role():
    found = r.resource_requests(REQUEST_DOCUMENTS, r.load_service_principal_grants())
    assert found["aps"]["scraper"] == {"action": "sts:AssumeRole",
                                       "keys": {"sts:ExternalId": {"namespace": "aps", "type": "scraper"}}}


def role_chain(policy: str = "sts:AssumeRole", trust: str = "sts:AssumeRole", conditions: dict | None = None,
               resources: list[str] | None = None) -> dict:
    return {"roleChains": [{"service": "redshift", "page": "chaining", "policies": [
        {"principals": [], "actions": [policy],
         "resources": ["arn:aws:iam::111122223333:role/RoleB"] if resources is None else resources,
         "conditions": {}}], "trusts": [
        {"principals": ["arn:aws:iam::111122223333:role/RoleA"], "actions": [trust], "resources": [],
         "conditions": conditions or {}}],
        "limits": [{"page": "a", "maximum": 10}, {"page": "b", "maximum": 10}],
        "attached": {"page": "attaching", "sentence": "only if both the IAM role and the cluster are owned by "
                                                       "the same AWS account."}}],
        "roleDelegation": {"page": "delegating", "sentence": "Roles delegate access across accounts only within a "
                                                             "single partition."}}


REDSHIFT_CHAIN = {"redshift": {"action": "sts:AssumeRole", "maximum": 10, "attachedInAccount": True,
                               "assumedInPartition": True}}


def test_a_chain_of_roles_gives_what_its_guides_say_it_has_to_be():
    found = r.role_chains(REQUEST_DOCUMENTS, role_chain())
    assert found == REDSHIFT_CHAIN
    assert r.role_chains(REQUEST_DOCUMENTS, None) == {}
    assert r.role_chains(GRANT_DOCUMENTS, role_chain()) == {}
    document = anchored()
    document["roleChains"] = found
    assert r.validate(document, []) == []
    for broken in ("sts:AssumeRole", dict(REDSHIFT_CHAIN["redshift"], action="AssumeRole"),
                   dict(REDSHIFT_CHAIN["redshift"], maximum=0), dict(REDSHIFT_CHAIN["redshift"], maximum=True),
                   dict(REDSHIFT_CHAIN["redshift"], attachedInAccount="yes"), {"action": "sts:AssumeRole"}):
        document["roleChains"] = {"redshift": broken}
        assert any("roleChains" in problem for problem in r.validate(document, [])), broken


@pytest.mark.parametrize("changed", [
    {"limits": []}, {"limits": [{"page": "a", "maximum": 10}, {"page": "b", "maximum": 12}]}, {"attached": None},
    {"attached": {"page": "attaching", "sentence": "if the IAM role and the cluster are owned by any AWS account."}}])
def test_a_chain_of_roles_whose_guides_disagree_or_leave_a_rule_out_fails(changed):
    source = role_chain()
    source["roleChains"][0].update(changed)
    with pytest.raises(ValueError, match="the guides of redshift let a chain take"):
        r.role_chains(REQUEST_DOCUMENTS, source)
    source = role_chain()
    del source["roleDelegation"]
    with pytest.raises(ValueError, match="the guides of redshift let a chain take"):
        r.role_chains(REQUEST_DOCUMENTS, source)
    source["roleDelegation"] = {"page": "delegating", "sentence": "Roles delegate access across partitions."}
    with pytest.raises(ValueError, match="the guides of redshift let a chain take"):
        r.role_chains(REQUEST_DOCUMENTS, source)


@pytest.mark.parametrize("chain", [
    role_chain(trust="sts:TagSession"), role_chain("sts:AssumeRoles", "sts:AssumeRoles"),
    role_chain("ses:SendEmail", "ses:SendEmail"),
    role_chain(conditions={"StringEquals": {"sts:ExternalId": "id"}}),
    role_chain(resources=[]),
    role_chain(resources=["arn:aws:s3:::bucket"])])
def test_a_chain_of_roles_allowing_anything_but_one_unconditioned_action_on_a_role_fails(chain):
    with pytest.raises(ValueError, match="chaining gives the roles of a chain"):
        r.role_chains(REQUEST_DOCUMENTS, chain)


REGISTRY_DOCUMENTS = [
    {"Name": "events", "Actions": [{"Name": "RetrieveConnectionCredentials", "Resources": [{"Name": "connection"}]}],
     "Resources": [{"Name": "connection", "ARNFormats": [
         "arn:${Partition}:events:${Region}:${Account}:connection/${ConnectionName}"]}]},
    {"Name": "secretsmanager", "Actions": [{"Name": "GetSecretValue", "Resources": [{"Name": "Secret"}]}],
     "Resources": [{"Name": "Secret", "ARNFormats": [
         "arn:${Partition}:secretsmanager:${Region}:${Account}:secret:${SecretId}"]}]}]


def registry(action: str = "secretsmanager:GetSecretValue", conditions: dict | None = None,
             resource: str = "arn:aws:secretsmanager:us-east-1:111122223333:secret:events!connection/c/*") -> dict:
    return {"schemaRegistries": [{"page": "formats", "registry": "Confluent", "statements": [
        {"actions": ["events:RetrieveConnectionCredentials"], "conditions": {},
         "resources": ["arn:aws:events:us-east-1:111122223333:connection/c/*"]},
        {"actions": [action], "resources": [resource],
         "conditions": {"Bool": {"aws:ViaAWSService": "true"}} if conditions is None else conditions}]}]}


def test_reading_a_schema_needs_what_the_guides_policy_for_its_registry_gives():
    found = r.schema_registry_reads(REGISTRY_DOCUMENTS, registry())
    assert found == {"Confluent": [
        {"action": "events:RetrieveConnectionCredentials", "types": ["connection"]},
        {"action": "secretsmanager:GetSecretValue", "types": ["Secret"], "keys": {"aws:ViaAWSService": "true"}}]}
    assert r.schema_registry_reads(REGISTRY_DOCUMENTS[:1], registry()) == {}
    document = anchored()
    document["schemaRegistryReads"] = found
    assert r.validate(document, []) == []
    for broken in ([], [{"action": "GetSecretValue", "types": ["Secret"]}], [{"action": "a:B", "types": []}],
                   [{"action": "a:B", "types": ["c"], "keys": {"k": True}}]):
        document["schemaRegistryReads"] = {"Confluent": broken}
        assert any("schemaRegistryReads" in problem for problem in r.validate(document, [])), broken


@pytest.mark.parametrize("source", [
    registry("secretsmanager:ReadSecret"), registry(resource="arn:aws:s3:::bucket"),
    registry(conditions={"StringEquals": {"aws:ViaAWSService": "true"}}),
    registry(conditions={"Bool": {"aws:ViaAWSService": ["true", "false"]}})])
def test_a_registrys_policy_the_reference_does_not_bear_out_fails(source):
    with pytest.raises(ValueError, match="formats gives secretsmanager:"):
        r.schema_registry_reads(REGISTRY_DOCUMENTS, source)


def test_the_vendored_chain_gives_redshifts_hop():
    assert r.role_chains(REQUEST_DOCUMENTS, r.load_service_principal_grants()) == REDSHIFT_CHAIN


RECEIVING = "https://docs.aws.amazon.com/ses/latest/dg/receiving-email-permissions.html"
SHAPE_DOCUMENTS = GRANT_DOCUMENTS + [
    {"Name": "ses", "Actions": [{"Name": "CreateReceiptRule"}],
     "Operations": [{"Name": "CreateReceiptRule", "SDK": [{"Name": "ses"}]}]},
    {"Name": "s3", "Actions": [{"Name": "PutObject", "Resources": [{"Name": "object"}]},
                               {"Name": "ListBucket", "Resources": [{"Name": "bucket"}]}],
     "Resources": [{"Name": "bucket", "ARNFormats": ["arn:${Partition}:s3:::${BucketName}"]},
                   {"Name": "object", "ARNFormats": ["arn:${Partition}:s3:::${BucketName}/${ObjectName}"]}],
     "Operations": []},
    {"Name": "firehose", "Actions": [{"Name": "PutRecordBatch", "Resources": [{"Name": "deliverystream"}]}],
     "Resources": [{"Name": "deliverystream",
                    "ARNFormats": ["arn:${Partition}:firehose:${Region}:${Account}:deliverystream/${DeliveryStreamName}"]}],
     "Operations": []}]
SHAPE_GRANTS = {"grants": [
    {"page": RECEIVING, "service": "ses", "actions": ["s3:PutObject"], "resources": ["arn:aws:s3:::b/*"]},
    {"page": RECEIVING, "service": "ses", "actions": ["kms:GenerateDataKey*"], "resources": ["*"]},
    {"page": RECEIVING, "service": "ses", "actions": ["kms:GenerateDataKey", "kms:Decrypt"], "resources": ["*"]},
    {"page": RECEIVING, "service": "sns", "actions": ["kms:Encrypt"], "resources": ["*"]},
    {"page": "elsewhere", "service": "ses", "actions": ["sns:Publish"], "resources": []}]}
SHAPE_MODELS = {"ses": {"shapes": {
    "S3Action": {"type": "structure", "documentation": f'<p>See <a href="{RECEIVING}#s3">permissions</a>.</p>'},
    "BounceAction": {"type": "structure", "documentation": "<p>No page.</p>"}}}}


def test_what_a_shape_needs_a_resource_policy_to_allow_is_what_every_statement_of_its_linked_page_allows():
    found = r.service_shape_grants(SHAPE_DOCUMENTS, SHAPE_GRANTS, SHAPE_MODELS)
    assert found == {"ses": {"S3Action": {"kms": ["kms:GenerateDataKey"], "s3": ["s3:PutObject"]}}}
    document = anchored()
    document["serviceShapeGrants"] = found
    assert r.validate(document, []) == []
    for broken in ({"ses": {"S3Action": {"s3": []}}}, {"ses": {"S3Action": {"s3": ["kms:Decrypt"]}}}):
        document["serviceShapeGrants"] = broken
        assert any("serviceShapeGrants" in problem for problem in r.validate(document, []))


def test_a_shape_whose_linked_statements_share_nothing_needs_nothing_there():
    grants = {"grants": [{"page": RECEIVING, "service": "ses", "actions": ["kms:Decrypt"], "resources": ["*"]},
                         {"page": RECEIVING, "service": "ses", "actions": ["kms:Encrypt"], "resources": ["*"]}]}
    assert r.service_shape_grants(SHAPE_DOCUMENTS, grants, SHAPE_MODELS) == {}


def test_the_vendored_grants_give_a_receipt_rule_s3_action_what_its_bucket_and_key_must_allow():
    found = r.service_shape_grants(SHAPE_DOCUMENTS, r.load_service_principal_grants(), SHAPE_MODELS)
    assert found["ses"]["S3Action"]["s3"] == ["s3:PutObject"]
    assert found["ses"]["S3Action"]["kms"] == ["kms:GenerateDataKey"]


IMPORT = "https://docs.aws.amazon.com/ses/latest/dg/sending-email-suppression-list.html"
LISTS = "https://docs.aws.amazon.com/ses/latest/dg/sending-email-list-management.html"
OPERATION_DOCUMENTS = [
    {"Name": "ses", "Actions": [{"Name": "CreateImportJob"}], "Operations": [{"Name": "CreateImportJob"}]},
    {"Name": "s3", "Actions": [{"Name": "GetObject"}, {"Name": "GetObjectVersion"}], "Operations": []},
    {"Name": "kms", "Actions": [{"Name": "Decrypt"}, {"Name": "Encrypt"}], "Operations": []}]


def operation_grant(page: str, actions: list[str], conditions: dict | None = None,
                    operation: str = "CreateImportJob") -> dict:
    return {"page": page, "service": "ses", "actions": actions, "resources": ["*"], "operation": operation,
            "conditions": conditions or {}}


REFERER = {"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}
# The SES developer guide spells AWSACCOUNTID in the account field of an ARN, on another page of the guide.
ACCOUNT_FIELDS = [{"page": "https://docs.aws.amazon.com/ses/latest/dg/receiving-email-action-s3.html",
                   "value": "AWSACCOUNTID", "arn": "arn:aws:kms:REGION:AWSACCOUNTID:"}]
OPERATION_GRANTS = {"accountFields": ACCOUNT_FIELDS, "operationGrants": [
    operation_grant(IMPORT, ["s3:GetObject"], REFERER), operation_grant(IMPORT, ["kms:Decrypt"]),
    operation_grant(LISTS, ["s3:GetObject"], REFERER), operation_grant(LISTS, ["kms:Decrypt"])]}


def test_what_an_operation_needs_a_resource_policy_to_allow_is_what_its_guides_procedures_give():
    # SES's import steps let ses.amazonaws.com s3:GetObject the object under aws:Referer AWSACCOUNTID, the account
    # the import runs in, and kms:Decrypt the key.
    found = r.service_operation_grants(OPERATION_DOCUMENTS, OPERATION_GRANTS)
    assert found == {"ses": {"CreateImportJob": {
        "kms": {"actions": ["kms:Decrypt"]},
        "s3": {"actions": ["s3:GetObject"], "context": {"aws:Referer": "account"}}}}}
    document = anchored()
    document["serviceOperationGrants"] = found
    assert r.validate(document, []) == []
    for broken in ({"ses": {"CreateImportJob": {"s3": {"actions": []}}}},
                   {"ses": {"CreateImportJob": {"s3": {"actions": ["kms:Decrypt"]}}}},
                   {"ses": {"CreateImportJob": {"s3": {"actions": ["s3:GetObject"], "context": {"aws:Referer": "x"}}}}},
                   {"ses": {"CreateImportJob": {"kms": {"actions": ["kms:Decrypt"], "customerManagedKey": True}}}},
                   {"ses": {"CreateImportJob": {"kms": {"actions": ["kms:Decrypt"], "other": 1}}}}):
        document["serviceOperationGrants"] = broken
        assert any("serviceOperationGrants" in problem for problem in r.validate(document, []))


def test_statements_of_one_namespace_need_what_they_all_allow():
    grants = {"accountFields": ACCOUNT_FIELDS,
              "operationGrants": [operation_grant(IMPORT, ["s3:GetObject", "s3:GetObjectVersion"], REFERER),
                                  operation_grant(LISTS, ["s3:GetObject*"], REFERER)]}
    assert r.service_operation_grants(OPERATION_DOCUMENTS, grants)["ses"]["CreateImportJob"]["s3"]["actions"] == [
        "s3:GetObject", "s3:GetObjectVersion"]
    grants["operationGrants"].append(operation_grant(LISTS, ["s3:GetObjectVersion"], REFERER))
    assert r.service_operation_grants(OPERATION_DOCUMENTS, grants)["ses"]["CreateImportJob"]["s3"]["actions"] == [
        "s3:GetObjectVersion"]


@pytest.mark.parametrize("grants, refusal", [
    ([operation_grant(IMPORT, ["s3:GetObject"], {"StringLike": {"aws:Referer": "AWSACCOUNTID"}})],
     "conditioned on StringLike aws:Referer 'AWSACCOUNTID', which its guide"),
    ([operation_grant(IMPORT, ["s3:GetObject"], {"StringEquals": {"aws:SourceArn": "arn:aws:ses:*"}})],
     "conditioned on StringEquals aws:SourceArn 'arn:aws:ses:\\*', which its guide spells in the account field of "
     "no ARN"),
    # A value spelled in an account field by another guide's page says nothing of this guide's.
    ([operation_grant("https://docs.aws.amazon.com/prometheus/latest/userguide/imports.html", ["s3:GetObject"],
                      REFERER)], "conditioned on StringEquals aws:Referer 'AWSACCOUNTID', which its guide spells"),
    ([operation_grant(IMPORT, ["s3:GetObject"], REFERER), operation_grant(LISTS, ["s3:GetObject"])],
     "statements in s3 conditioned differently"),
    ([operation_grant(IMPORT, ["s3:GetObject"], REFERER, operation="ImportEverything")],
     "the guide prepares ses:ImportEverything, which the reference does not list"),
])
def test_an_operation_grant_conditioned_on_what_the_service_does_not_send_is_refused(grants, refusal):
    with pytest.raises(ValueError, match=refusal):
        r.service_operation_grants(OPERATION_DOCUMENTS, {"accountFields": ACCOUNT_FIELDS, "operationGrants": grants})


def test_a_condition_value_stands_for_the_account_only_as_its_guide_spells_it_in_an_arn():
    with pytest.raises(ValueError, match="which its guide spells in the account field of no ARN"):
        r.service_operation_grants(OPERATION_DOCUMENTS, {"accountFields": [],
                                                         "operationGrants": OPERATION_GRANTS["operationGrants"]})


@pytest.mark.parametrize("missing", ["operationGrants", "accountFields"])
def test_a_vendored_file_without_the_grants_or_the_account_fields_fails_the_generation(missing):
    with pytest.raises(KeyError, match=missing):
        r.service_operation_grants(OPERATION_DOCUMENTS, {key: value for key, value in OPERATION_GRANTS.items()
                                                         if key != missing})


def test_an_operation_of_a_service_the_reference_lacks_or_no_grants_give_nothing():
    assert r.service_operation_grants(OPERATION_DOCUMENTS[1:], OPERATION_GRANTS) == {}
    assert r.service_operation_grants(OPERATION_DOCUMENTS, {}) == {}
    assert r.service_operation_grants(OPERATION_DOCUMENTS, None) == {}


def test_the_vendored_grants_give_an_import_job_what_its_object_and_key_must_allow():
    found = r.service_operation_grants(OPERATION_DOCUMENTS, r.load_service_principal_grants())
    assert found["ses"]["CreateImportJob"] == {
        "kms": {"actions": ["kms:Decrypt"]},
        "s3": {"actions": ["s3:GetObject"], "context": {"aws:Referer": "account"}}}


TOPIC_KEYS = {
    "grants": [{"page": "ses-sns-page", "service": "ses", "actions": ["kms:GenerateDataKey", "kms:Decrypt"],
                "resources": ["*"]}],
    "topicKeys": {"page": "sns-page#keys", "actions": ["kms:GenerateDataKey*", "kms:Decrypt"],
                  "sources": [{"principals": ["ses"], "page": "ses-sns-page"},
                              {"principals": ["glacier"], "page": "glacier-page"}]}}


def test_what_a_topic_key_must_allow_a_service_is_the_sns_guides_statement_narrowed_by_the_services_page():
    found = r.topic_key_grants(GRANT_DOCUMENTS, TOPIC_KEYS)
    assert found == {"glacier": ["kms:GenerateDataKey", "kms:GenerateDataKeyPair", "kms:Decrypt"],
                     "ses": ["kms:GenerateDataKey", "kms:Decrypt"]}
    document = anchored()
    document["topicKeyGrants"] = found
    assert r.validate(document, []) == []
    document["topicKeyGrants"] = {"ses": ["kms:Decrypt", "sns:Publish"]}
    assert any("topicKeyGrants" in problem for problem in r.validate(document, []))
    assert r.topic_key_grants(GRANT_DOCUMENTS, {"grants": []}) == {}


REGIONAL_PAGE = "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-alertmanager-receiver-AMPpermission.html"
REGIONAL_PARTITIONS = {"partitions": [
    {"dnsSuffix": "amazonaws.com", "regions": [{"id": "af-south-1", "optIn": True}, {"id": "eu-south-1", "optIn": True},
                                               {"id": "us-east-1", "optIn": False}]},
    {"dnsSuffix": "amazonaws.com.cn", "regions": [{"id": "cn-north-1", "optIn": False}]}]}


def regional(region: str, principal: str) -> dict:
    return {"regionalPrincipals": [{"page": REGIONAL_PAGE, "region": region, "principal": principal}]}


def test_a_service_calls_another_region_from_an_opt_in_region_as_the_principal_its_guides_table_gives():
    source = {"regionalPrincipals": regional("eu-south-1", "eu-south-1.aps.amazonaws.com")["regionalPrincipals"]
              + regional("af-south-1", "af-south-1.aps.amazonaws.com")["regionalPrincipals"]
              + regional("af-south-1", "af-south-1.aps.amazonaws.com")["regionalPrincipals"]}
    assert r.regional_service_principals(source, REGIONAL_PARTITIONS) == {
        "aps": {"af-south-1": "af-south-1.aps.amazonaws.com", "eu-south-1": "eu-south-1.aps.amazonaws.com"}}
    # The Region's label is taken out wherever the principal holds it.
    assert r.regional_service_principals(regional("af-south-1", "aps.af-south-1.amazonaws.com"),
                                         REGIONAL_PARTITIONS) == {"aps": {"af-south-1": "aps.af-south-1.amazonaws.com"}}
    assert r.regional_service_principals(None, REGIONAL_PARTITIONS) == {}


@pytest.mark.parametrize("region, principal, refusal", [
    ("us-east-1", "us-east-1.aps.amazonaws.com", "not hold as an opt-in Region"),
    ("ap-east-9", "ap-east-9.aps.amazonaws.com", "not hold as an opt-in Region"),
    ("af-south-1", "af-south-1.aps.amazonaws.com.cn", "no principal of that Region"),
    ("af-south-1", "eu-south-1.aps.amazonaws.com", "no principal of that Region"),
])
def test_regional_service_principals_the_generator_cannot_place_are_refused(region, principal, refusal):
    with pytest.raises(ValueError, match=refusal):
        r.regional_service_principals(regional(region, principal), REGIONAL_PARTITIONS)


@pytest.mark.parametrize("source", [{}, {"regionalPrincipals": []}])
def test_a_vendored_file_giving_no_regional_principals_fails_the_generation(source):
    with pytest.raises(ValueError, match="gives no regionalPrincipals"):
        r.regional_service_principals(source, REGIONAL_PARTITIONS)


@pytest.mark.parametrize("section", [
    None, {}, {"aps": {}}, {"aps": {"af-south-1": "eu-south-1.aps.amazonaws.com"}},
    {"aps": {"eu-south-1": "eu-south-1.aps.amazonaws.com", "af-south-1": "af-south-1.aps.amazonaws.com"}},
    {"ses": {"af-south-1": "af-south-1.ses.amazonaws.com"}, "aps": {"af-south-1": "af-south-1.aps.amazonaws.com"}},
])
def test_a_document_whose_regional_principals_are_missing_or_malformed_does_not_validate(section):
    document = anchored()
    if section is None:
        del document["regionalServicePrincipals"]
    else:
        document["regionalServicePrincipals"] = section
    assert any(problem.startswith("regionalServicePrincipals") for problem in r.validate(document, []))


def test_two_principals_for_one_service_and_region_are_refused():
    source = {"regionalPrincipals": regional("af-south-1", "af-south-1.aps.amazonaws.com")["regionalPrincipals"]
              + regional("af-south-1", "aps.af-south-1.amazonaws.com")["regionalPrincipals"]}
    with pytest.raises(ValueError, match="another than the one it gives elsewhere"):
        r.regional_service_principals(source, REGIONAL_PARTITIONS)


def test_the_vendored_grants_give_amp_a_regional_principal_in_each_opt_in_region_its_table_lists():
    regional_principals = r.regional_service_principals(r.load_service_principal_grants(), r.load_partitions())
    assert regional_principals["aps"]["af-south-1"] == "af-south-1.aps.amazonaws.com"
    opt_in = {region["id"] for partition in r.load_partitions()["partitions"] for region in partition["regions"]
              if region.get("optIn")}
    assert set(regional_principals["aps"]) <= opt_in


def opt_in(form: str, page: str = "audit-page") -> dict:
    return {"grants": [{"page": "audit-page", "service": "redshift", "actions": ["s3:PutObject", "s3:GetBucketAcl"]},
                       {"page": "keys-page", "service": "redshift", "actions": ["kms:CreateGrant"]}],
            "optInPrincipalFormats": [{"page": page, "format": form}]}


def test_a_service_acts_from_each_opt_in_region_as_the_form_its_guide_gives_on_what_the_page_grants():
    found = r.opt_in_service_principals(opt_in("redshift.region.amazonaws.com"), REGIONAL_PARTITIONS)
    assert found == {"redshift": {"s3": {"af-south-1": "redshift.af-south-1.amazonaws.com",
                                         "eu-south-1": "redshift.eu-south-1.amazonaws.com"}}}
    document = anchored()
    document["optInServicePrincipals"] = found
    assert r.validate(document, []) == []
    document["optInServicePrincipals"] = {"redshift": {"s3": {"af-south-1": "redshift.amazonaws.com"}}}
    assert any(problem.startswith("optInServicePrincipals") for problem in r.validate(document, []))
    document["optInServicePrincipals"] = {}
    assert any(problem.startswith("optInServicePrincipals") for problem in r.validate(document, []))
    del document["optInServicePrincipals"]
    assert any(problem.startswith("optInServicePrincipals") for problem in r.validate(document, []))
    assert r.opt_in_service_principals(None, REGIONAL_PARTITIONS) == {}


@pytest.mark.parametrize("source", [
    opt_in("redshift.region.amazonaws.com", "another-page"), opt_in("ses.region.amazonaws.com"),
    opt_in("redshift.region.amazonaws.com.cn"), opt_in("redshift.region.example.com")])
def test_an_opt_in_form_no_grant_of_its_page_or_no_region_fits_is_refused(source):
    with pytest.raises(ValueError, match="no grant of the page is for or no opt-in Region"):
        r.opt_in_service_principals(source, REGIONAL_PARTITIONS)


@pytest.mark.parametrize("source", [{}, {"optInPrincipalFormats": []}])
def test_a_vendored_file_giving_no_opt_in_form_fails_the_generation(source):
    with pytest.raises(ValueError, match="gives no optInPrincipalFormats"):
        r.opt_in_service_principals(source, REGIONAL_PARTITIONS)


def test_the_vendored_grants_give_redshift_its_audit_logging_actions_and_a_principal_in_every_opt_in_region():
    source, partitions = r.load_service_principal_grants(), r.load_partitions()
    regions = {region["id"] for partition in partitions["partitions"] if partition["dnsSuffix"] == "amazonaws.com"
               for region in partition["regions"] if region.get("optIn")}
    found = r.opt_in_service_principals(source, partitions)["redshift"]["s3"]
    assert found == {region: f"redshift.{region}.amazonaws.com" for region in regions}


def test_the_vendored_sns_guide_has_ses_need_generate_data_key_and_decrypt_on_a_topic_key():
    assert r.topic_key_grants(GRANT_DOCUMENTS, r.load_service_principal_grants())["ses"] == [
        "kms:GenerateDataKey", "kms:Decrypt"]


SET_SOURCE = "arn:aws:ses:delivery-region:111122223333:configuration-set/configuration-set-name"
RULE_SET_SOURCE = "arn:aws:ses:us-east-1:888888888888:mailmanager-rule-set/*"
ROLE_POLICIES = {"grants": [], "rolePolicies": [
    {"page": "firehose-page", "service": "ses", "actions": ["firehose:PutRecordBatch"],
     "resources": ["arn:aws:firehose:us-east-1:111122223333:deliverystream/delivery-stream-name"],
     "sources": [SET_SOURCE]},
    {"page": "rules-page", "service": "ses", "actions": ["s3:ListBucket"], "resources": ["arn:aws:s3:::b"],
     "sources": [RULE_SET_SOURCE]},
    {"page": "rules-page", "service": "ses", "actions": ["s3:PutObject"], "resources": ["arn:aws:s3:::b/*"],
     "sources": [RULE_SET_SOURCE]},
    {"page": "rules-page", "service": "ses", "actions": ["s3:PutObject"], "resources": ["*"],
     "sources": [RULE_SET_SOURCE]},
    # A trust naming no source, or one several types' formats describe, ties its role to nothing.
    {"page": "untied-page", "service": "ses", "actions": ["s3:GetObject"], "resources": ["arn:aws:s3:::b/*"],
     "sources": []},
    {"page": "twin-page", "service": "ses", "actions": ["s3:GetObject"], "resources": ["arn:aws:s3:::b/*"],
     "sources": ["arn:aws:ses:region:111122223333:twin/name"]},
    # A rule's ARN fits the format of its rule set too, within which every rule's is.
    {"page": "receiving-page", "service": "ses", "actions": ["s3:PutObject"], "resources": ["arn:aws:s3:::b/*"],
     "sources": ["arn:aws:ses:region:111122223333:receipt-rule-set/rule_set_name:receipt-rule/receipt_rule_name"]}]}
ROLE_DOCUMENTS = [document for document in SHAPE_DOCUMENTS if document["Name"] != "ses"] + [
    {"Name": "ses", "Actions": [{"Name": "CreateReceiptRule"}], "Resources": [
        {"Name": "configuration-set",
         "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:configuration-set/${ConfigurationSetName}"]},
        {"Name": "mailmanager-rule-set",
         "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:mailmanager-rule-set/${RuleSetId}"]},
        {"Name": "receipt-rule-set",
         "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:receipt-rule-set/${ReceiptRuleSetName}"]},
        {"Name": "receipt-rule", "ARNFormats": [
            "arn:${Partition}:ses:${Region}:${Account}:receipt-rule-set/${ReceiptRuleSetName}:receipt-rule/"
            "${ReceiptRuleName}"]},
        *({"Name": name, "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:twin/${Name}"]}
          for name in ("twin", "other-twin"))]}]


def test_what_a_role_a_service_assumes_needs_is_by_its_trusts_source_and_the_types_its_resources_fit():
    found = r.service_role_grants(ROLE_DOCUMENTS, ROLE_POLICIES)
    assert found == {"ses": {
        "configuration-set": {
            "arnFormats": ["arn:${Partition}:ses:${Region}:${Account}:configuration-set/${ConfigurationSetName}"],
            "grants": {"firehose": [{"type": "deliverystream", "arnFormats": [
                "arn:${Partition}:firehose:${Region}:${Account}:deliverystream/${DeliveryStreamName}"],
                "actions": ["firehose:PutRecordBatch"]}]}},
        "mailmanager-rule-set": {
            "arnFormats": ["arn:${Partition}:ses:${Region}:${Account}:mailmanager-rule-set/${RuleSetId}"],
            "grants": {"s3": [
                {"type": "bucket", "arnFormats": ["arn:${Partition}:s3:::${BucketName}"], "actions": ["s3:ListBucket"]},
                {"type": "object", "arnFormats": ["arn:${Partition}:s3:::${BucketName}/${ObjectName}"],
                 "actions": ["s3:PutObject"]}]}},
        "receipt-rule": {
            "arnFormats": ["arn:${Partition}:ses:${Region}:${Account}:receipt-rule-set/${ReceiptRuleSetName}"
                           ":receipt-rule/${ReceiptRuleName}"],
            "grants": {"s3": [{"type": "object", "arnFormats": ["arn:${Partition}:s3:::${BucketName}/${ObjectName}"],
                               "actions": ["s3:PutObject"]}]}}}}
    document = anchored()
    document["serviceRoleGrants"] = found
    assert r.validate(document, []) == []
    document["serviceRoleGrants"] = {"ses": {"configuration-set": {"arnFormats": ["arn:aws:ses:::x"], "grants": {
        "s3": [{"type": "bucket", "arnFormats": ["arn:aws:s3:::b"], "actions": []}]}}}}
    assert any("serviceRoleGrants" in problem for problem in r.validate(document, []))
    document["serviceRoleGrants"] = {"ses": {"s3": [{"type": "bucket", "arnFormats": ["arn:aws:s3:::b"],
                                                     "actions": ["s3:ListBucket"]}]}}
    assert any("serviceRoleGrants" in problem for problem in r.validate(document, []))


def test_the_vendored_firehose_destination_role_is_trusted_for_a_configuration_set_and_may_put_record_batches():
    documents = [document for document in ROLE_DOCUMENTS if document["Name"] in ("firehose", "ses")]
    vendored = r.load_service_principal_grants()
    firehose = [policy for policy in vendored["rolePolicies"] if policy["page"].endswith("-firehose.html")]
    assert firehose and all(policy["sources"] for policy in firehose)
    found = r.service_role_grants(documents, dict(vendored, rolePolicies=firehose))
    assert [kind["actions"] for kind in found["ses"]["configuration-set"]["grants"]["firehose"]
            if kind["type"] == "deliverystream"] == [["firehose:PutRecordBatch"]]


def role_policy(page: str, actions: list[str], *resources: str) -> dict:
    return {"page": f"https://docs/{page}", "service": "redshift", "actions": actions, "resources": list(resources),
            "sentence": "An IAM role Amazon Redshift uses."}


def typed_document(name: str, formats: dict[str, str], actions: dict[str, list[str]]) -> dict:
    return {"Name": name, "Resources": [{"Name": kind, "ARNFormats": [each]} for kind, each in formats.items()],
            "Actions": [{"Name": action, "Resources": [{"Name": kind} for kind in kinds]}
                        for action, kinds in actions.items()]}


STREAM_FORMAT = "arn:${Partition}:kinesis:${Region}:${Account}:stream/${StreamName}"
CLUSTER_FORMAT = "arn:${Partition}:kafka:${Region}:${Account}:cluster/${ClusterName}/${ClusterUuid}"
TOPIC_FORMAT = "arn:${Partition}:kafka:${Region}:${Account}:topic/${ClusterName}/${ClusterUuid}/${TopicName}"
STREAMING_DOCUMENTS = [
    typed_document("kinesis", {"stream": STREAM_FORMAT,
                               "consumer":
                                   "arn:${Partition}:kinesis:${Region}:${Account}:${StreamType}/${StreamName}/x"},
                   {"GetRecords": ["stream"], "ListShards": ["stream"], "PutRecord": ["stream"], "ListStreams": [],
                    "Either": ["stream", "consumer"]}),
    typed_document("kafka-cluster", {"cluster": CLUSTER_FORMAT, "topic": TOPIC_FORMAT},
                   {"Connect": ["cluster"], "ReadData": ["topic"]})]
STREAM = "arn:aws:kinesis:*:111122223333:stream/*"
GUIDE_ROLES = {"guideRolePolicies": [
    role_policy("kinesis", ["kinesis:GetRecords", "kinesis:ListShards", "kinesis:PutRecord"], STREAM),
    role_policy("kinesis", ["kinesis:ListStreams"], "*"),
    role_policy("kinesis", ["kinesis:GetRecords", "kinesis:ListShards"], STREAM),
    role_policy("msk", ["kafka-cluster:ReadData", "kafka-cluster:Connect"],
                "arn:aws:kafka:*:111122223333:cluster/MyTestCluster/*",
                "arn:aws:kafka:*:111122223333:topic/MyTestCluster/*"),
    role_policy("any", ["kinesis:GetRecords"], "*"), role_policy("wildcard", ["kinesis:Get*", "kinesis:*"], STREAM),
    role_policy("either", ["kinesis:Either"], STREAM)]}


def test_what_a_role_a_guide_gives_the_policy_of_needs_is_by_the_page_and_the_type_each_action_acts_on():
    found = r.guide_role_grants(STREAMING_DOCUMENTS, GUIDE_ROLES)
    assert found == {"redshift": [
        {"page": "https://docs/kinesis", "grants": {"kinesis": [
            {"type": "stream", "arnFormats": [STREAM_FORMAT],
             "actions": ["kinesis:GetRecords", "kinesis:ListShards"]}]},
         "anywhere": {"kinesis": ["kinesis:ListStreams"]}},
        {"page": "https://docs/msk", "grants": {"kafka-cluster": [
            {"type": "cluster", "arnFormats": [CLUSTER_FORMAT], "actions": ["kafka-cluster:Connect"]},
            {"type": "topic", "arnFormats": [TOPIC_FORMAT], "actions": ["kafka-cluster:ReadData"]}]}}]}
    document = anchored()
    document["guideRoleGrants"] = found
    assert r.validate(document, []) == []
    for broken in ([], [{"page": "https://docs/x", "grants": {}}], [{"grants": found["redshift"][0]["grants"]}],
                   [dict(found["redshift"][0], anywhere={"kinesis": ["s3:ListAllMyBuckets"]})]):
        document["guideRoleGrants"] = {"redshift": broken}
        assert any(problem.startswith("guideRoleGrants") for problem in r.validate(document, []))


def test_a_role_a_guide_gives_the_trust_of_beside_its_policy_has_the_services_it_trusts():
    trust = {"page": "https://docs/kinesis", "service": "connectors.x", "actions": ["sts:AssumeRole"], "resources": []}
    grants = [trust, dict(trust, page="https://docs/other", service="other"),
              dict(trust, service="reader", actions=["kinesis:GetRecords"])]
    found = r.guide_role_grants(STREAMING_DOCUMENTS, dict(GUIDE_ROLES, grants=grants))
    assert [role.get("trusts") for role in found["redshift"]] == [["connectors.x"], None]
    document = dict(anchored(), guideRoleGrants=found)
    assert r.validate(document, []) == []
    document["guideRoleGrants"] = {"redshift": [dict(found["redshift"][0], trusts=["connectors.x.amazonaws.com/"])]}
    assert any(problem.startswith("guideRoleGrants") for problem in r.validate(document, []))


def test_what_an_integration_grants_an_app_is_by_its_service_and_a_service_without_a_reference_gives_none():
    source = {"integrations": [
        {"page": "topic-page", "service": "sns", "grants": [
            {"actions": ["sns:Publish"], "on": "on the topic when it connects as admin", "user": "admin"},
            {"actions": ["sns:Subscribe"], "on": "on all resources", "anywhere": True}]},
        {"page": "queue-page", "service": "sqs", "grants": [{"actions": ["sqs:SendMessage"], "on": "on the queue"}]}]}
    assert r.integration_grants(GRANT_DOCUMENTS, source) == {"sns": [
        {"actions": ["sns:Publish"], "user": "admin"}, {"actions": ["sns:Subscribe"], "anywhere": True}]}
    document = dict(anchored(), integrationGrants=r.integration_grants(GRANT_DOCUMENTS, source))
    assert r.validate(document, []) == []
    document["integrationGrants"] = {"sns": [{"actions": ["sqs:SendMessage"]}]}
    assert any(problem.startswith("integrationGrants") for problem in r.validate(document, []))
    source["integrations"][0]["grants"][0]["actions"] = ["sns:Publishes"]
    with pytest.raises(ValueError, match="topic-page allows sns:Publishes"):
        r.integration_grants(GRANT_DOCUMENTS, source)


def test_a_guides_role_policy_naming_an_unlisted_action_or_a_file_without_them_fails_the_generation():
    with pytest.raises(ValueError, match="which the reference does not list"):
        r.guide_role_grants(STREAMING_DOCUMENTS, {"guideRolePolicies": [role_policy("x", ["kinesis:Nope"], STREAM)]})
    with pytest.raises(ValueError, match="gives no guideRolePolicies"):
        r.guide_role_grants(STREAMING_DOCUMENTS, {})
    assert r.guide_role_grants(STREAMING_DOCUMENTS, None) == {}


@pytest.mark.parametrize("arn, arn_format, fits", [
    ("arn:aws:kafka:*:1:topic/c/*", TOPIC_FORMAT, True), ("arn:aws:kafka:*:1:topic/c/*", CLUSTER_FORMAT, False),
    ("arn:aws:kafka:us-east-1:1:topic/c", TOPIC_FORMAT, False), (STREAM, STREAM_FORMAT, True),
    ("arn:aws:kinesis:us-east-1:1:stream/", STREAM_FORMAT, False), ("*", STREAM_FORMAT, True),
    ("arn:aws:s3:::b/*", "arn:${Partition}:s3:::${BucketName}/${ObjectName}", True),
    ("arn:aws:s3:::b", "arn:${Partition}:s3:::${BucketName}/${ObjectName}", False),
    ("arn:aws:s3:::b/*", "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}", False)])
def test_a_policys_wildcard_may_span_several_variables_of_an_arn_format(arn, arn_format, fits):
    assert r._may_fit(arn, arn_format) is fits


def test_the_actions_needed_on_what_a_member_names_are_read_from_the_pinned_models():
    assert r.needed_on(NEEDED_ON_DOCUMENTS) == {
        "secretsmanager": {"RotateSecret": {"RotationLambdaARN": ["lambda:InvokeFunction"]}}}


SETTING_MODEL = {
    "operations": {
        "PutObject": {"input": {"shape": "PutObjectRequest"}},
        "PutObjectAcl": {"input": {"shape": "PutObjectAclRequest"}},
        "PutObjectRetention": {"input": {"shape": "PutObjectRetentionRequest"}},
    },
    "shapes": {
        "PutObjectRequest": {"type": "structure", "members": {
            "Bucket": {"shape": "BucketName", "location": "uri", "locationName": "Bucket"},
            "ACL": {"shape": "ObjectCannedACL", "location": "header", "locationName": "x-amz-acl"},
            "GrantRead": {"shape": "GrantRead", "location": "header", "locationName": "x-amz-grant-read"},
            "ObjectLockMode": {"shape": "ObjectLockMode", "location": "header",
                               "locationName": "x-amz-object-lock-mode"},
            "ObjectLockRetainUntilDate": {"shape": "Date", "location": "header",
                                          "locationName": "x-amz-object-lock-retain-until-date"},
            "StorageClass": {"shape": "StorageClass", "location": "header", "locationName": "x-amz-storage-class"},
        }},
        "PutObjectAclRequest": {"type": "structure", "payload": "AccessControlPolicy", "members": {
            "AccessControlPolicy": {"shape": "AccessControlPolicy"}}},
        "PutObjectRetentionRequest": {"type": "structure", "payload": "Retention", "members": {
            "Retention": {"shape": "ObjectLockRetention"}}},
        "AccessControlPolicy": {"type": "structure", "members": {"Grants": {"shape": "Grants"}}},
        "Grants": {"type": "list", "member": {"shape": "GrantRead"}},
        "ObjectLockRetention": {"type": "structure", "members": {
            "Mode": {"shape": "ObjectLockRetentionMode"}, "RetainUntilDate": {"shape": "Date"}}},
        "BucketName": {"type": "string"}, "GrantRead": {"type": "string"}, "Date": {"type": "timestamp"},
        "ObjectCannedACL": {"type": "string", "enum": ["private"]},
        "ObjectLockMode": {"type": "string", "enum": ["GOVERNANCE", "COMPLIANCE"]},
        "ObjectLockRetentionMode": {"type": "string", "enum": ["GOVERNANCE", "COMPLIANCE"]},
        "StorageClass": {"type": "string", "enum": ["STANDARD"]},
    }}
SETTING_PAGE = {"PutObject": {"conditional": [
    {"actions": ["s3:PutObjectAcl"], "sentence": "Required if you want to set the object access control list (ACL).",
     "when": "ACL"},
    {"actions": ["s3:PutObjectRetention"],
     "sentence": "Required if you want to set an Object Lock retention configuration on an object."}]}}
SETTING_METHODS = {"settingMethods": [{"operation": "PutObjectAcl", "sentence": "You can set access permissions ...",
                                       "methods": [{"sentence": "...", "headers": ["x-amz-acl"]},
                                                   {"sentence": "...", "headers": ["x-amz-grant-read",
                                                                                   "x-amz-grant-full-control"]}]}]}
SETTING_REQUIRED = {"s3": {"PutObject": ["s3:PutObjectAcl", "s3:PutObjectRetention"]}}


def test_the_headers_setting_what_a_conditionally_required_action_governs_are_kept_by_operation():
    found = r.setting_headers([], SETTING_PAGE, SETTING_METHODS, SETTING_REQUIRED, SETTING_MODEL)
    assert found == {"s3": {"PutObject": [
        {"action": "s3:PutObjectAcl", "headers": ["x-amz-grant-read"]},
        {"action": "s3:PutObjectRetention",
         "headers": ["x-amz-object-lock-mode", "x-amz-object-lock-retain-until-date"]}]}}
    document = anchored()
    document["settingHeaders"] = found
    assert r.validate(document, []) == []
    document["settingHeaders"] = {"s3": {"PutObject": [{"action": "s3:PutObjectAcl", "headers": []}]}}
    assert any("settingHeaders" in problem for problem in r.validate(document, []))


def test_a_header_setting_nothing_the_action_governs_or_an_action_not_required_is_left_out():
    mode = {**SETTING_MODEL, "shapes": {**SETTING_MODEL["shapes"],
                                        "ObjectLockMode": {"type": "string", "enum": ["GOVERNANCE"]}}}
    found = r.setting_headers([], SETTING_PAGE, SETTING_METHODS, SETTING_REQUIRED, mode)
    assert found["s3"]["PutObject"][1] == {"action": "s3:PutObjectRetention",
                                           "headers": ["x-amz-object-lock-retain-until-date"]}
    assert r.setting_headers([], SETTING_PAGE, SETTING_METHODS, {"s3": {"PutObject": []}}, SETTING_MODEL) == {}


def test_a_header_the_actions_own_operation_documents_as_it_does_a_ways_headers_sets_it_too():
    def header(name: str, documentation: str) -> dict:
        return {"shape": "Grant", "location": "header", "locationName": name,
                "documentation": f"<p>{documentation}</p><note><p>Not for directory buckets.</p></note>"}
    grants = {
        "ACL": header("x-amz-acl", "The canned ACL to apply to the bucket."),
        "GrantFullControl": header("x-amz-grant-full-control",
                                   "Allows grantee the read, write, read ACP, and write ACP permissions."),
        "GrantRead": header("x-amz-grant-read", "Allows grantee to list the objects in the bucket."),
        "GrantWrite": header("x-amz-grant-write", "Allows grantee to create new objects in the bucket."),
        "ExpectedBucketOwner": header("x-amz-expected-bucket-owner", "The account ID of the expected bucket owner."),
    }
    model = {**SETTING_MODEL, "shapes": {
        **SETTING_MODEL["shapes"], "Grant": {"type": "string"},
        "PutObjectRequest": {"type": "structure", "members": grants},
        "PutObjectAclRequest": {"type": "structure", "payload": "AccessControlPolicy",
                                "members": {**grants, "AccessControlPolicy": {"shape": "AccessControlPolicy"}}}}}
    found = r.setting_headers([], SETTING_PAGE, SETTING_METHODS, SETTING_REQUIRED, model)
    assert found == {"s3": {"PutObject": [{"action": "s3:PutObjectAcl", "headers": [
        "x-amz-grant-full-control", "x-amz-grant-read", "x-amz-grant-write"]}]}}
    # Headers whose documentation shares one word extend nothing.
    once = {**grants, "GrantFullControl": header("x-amz-grant-full-control", "Allows the grantee full control.")}
    apart = {**model, "shapes": {**model["shapes"], "PutObjectAclRequest": {
        **model["shapes"]["PutObjectAclRequest"],
        "members": {**once, "AccessControlPolicy": {"shape": "AccessControlPolicy"}}}}}
    assert r.setting_headers([], SETTING_PAGE, SETTING_METHODS, SETTING_REQUIRED, apart)["s3"]["PutObject"][0][
        "headers"] == ["x-amz-grant-full-control", "x-amz-grant-read"]


def test_a_member_whose_header_no_way_of_setting_holds_is_refused():
    other = {"settingMethods": [{**SETTING_METHODS["settingMethods"][0], "methods": [
        {"sentence": "...", "headers": ["x-amz-grant-read"]}]}]}
    with pytest.raises(ValueError, match="none of which is PutObject's ACL header x-amz-acl"):
        r.setting_headers([], SETTING_PAGE, other, SETTING_REQUIRED, SETTING_MODEL)

TARGET_SOURCE = {
    "targets": [
        {"page": "sqs", "title": "Amazon SQS queue target",
         "grants": [{"sentence": "The role needs sqs:SendMessage on the queue.", "actions": ["sqs:SendMessage"]},
                    {"sentence": "If the queue is encrypted with a customer managed key, the role also needs "
                                 "kms:GenerateDataKey and kms:Decrypt on that key.",
                     "actions": ["kms:GenerateDataKey", "kms:Decrypt"]}],
         "calls": [{"sentence": "EventBridge calls SendMessageBatch, so one target call carries up to 10 events.",
                    "operation": "SendMessageBatch"}]},
        {"page": "lambda", "title": "Lambda function target",
         "grants": [{"sentence": "The role needs lambda:InvokeFunction on the function.",
                     "actions": ["lambda:InvokeFunction"]}],
         "calls": [{"sentence": "One Invoke carries the whole batch as a JSON array.", "operation": "Invoke"}]},
        {"page": "bus", "title": "Event bus target: bus to bus",
         "grants": [{"sentence": "The role needs events:PutEvents on the destination bus.",
                     "actions": ["events:PutEvents"]}], "calls": []}],
    "deadLetter": [{"sentence": "sqs:SendMessage on the dead-letter queue in OnFailureConfiguration.Arn.",
                    "actions": ["sqs:SendMessage"]}]}
TARGET_DOCUMENTS = [
    {"Name": "sqs", "Operations": [{"Name": "SendMessage"}, {"Name": "SendMessageBatch"}],
     "Actions": [{"Name": "SendMessage", "Resources": [{"Name": "queue"}]}],
     "Resources": [{"Name": "queue", "ARNFormats": ["arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"]}]},
    {"Name": "lambda", "Operations": [{"Name": "Invoke"}],
     "Actions": [{"Name": "InvokeFunction", "Resources": [{"Name": "function"}]}],
     "Resources": [{"Name": "function",
                    "ARNFormats": ["arn:${Partition}:lambda:${Region}:${Account}:function:${FunctionName}"]}]}]
TARGET_RENAMED = {"sqs": {"SendMessageBatch": "sqs:SendMessage"}, "lambda": {"Invoke": "lambda:InvokeFunction"}}


def test_each_targets_call_is_kept_by_the_service_of_its_arn_with_the_dead_letter_action():
    delivery = r.subscriber_delivery(TARGET_DOCUMENTS, TARGET_SOURCE, TARGET_RENAMED)
    assert delivery == {"targets": {"lambda": "lambda:Invoke", "sqs": "sqs:SendMessageBatch"},
                        "deadLetter": "sqs:SendMessage"}
    document = anchored()
    document["subscriberDelivery"] = delivery
    assert r.validate(document, []) == []
    document["subscriberDelivery"] = {**delivery, "deadLetter": "SendMessage"}
    assert any("subscriberDelivery" in problem for problem in r.validate(document, []))


def test_a_call_no_grant_of_its_page_authorizes_is_refused():
    with pytest.raises(ValueError, match="0 of which authorize it"):
        r.subscriber_delivery(TARGET_DOCUMENTS, TARGET_SOURCE, {**TARGET_RENAMED, "sqs": {}})
    unlisted = [{**TARGET_DOCUMENTS[0], "Operations": [{"Name": "SendMessage"}]}, TARGET_DOCUMENTS[1]]
    with pytest.raises(ValueError, match="0 of which authorize it"):
        r.subscriber_delivery(unlisted, TARGET_SOURCE, TARGET_RENAMED)


def test_a_dead_letter_queue_given_another_number_of_actions_than_one_or_one_not_listed_is_refused():
    with pytest.raises(ValueError, match="dead-letter queue the actions \\[\\]"):
        r.subscriber_delivery(TARGET_DOCUMENTS, {**TARGET_SOURCE, "deadLetter": []}, TARGET_RENAMED)
    with pytest.raises(ValueError, match="which the Service Reference does not list"):
        r.subscriber_delivery(TARGET_DOCUMENTS, {**TARGET_SOURCE, "deadLetter": [
            {"sentence": "sqs:SendMessages on the dead-letter queue in OnFailureConfiguration.Arn.",
             "actions": ["sqs:SendMessages"]}]}, TARGET_RENAMED)


def test_two_pages_giving_a_call_for_targets_of_one_service_are_refused():
    twice = {**TARGET_SOURCE, "targets": [TARGET_SOURCE["targets"][0], TARGET_SOURCE["targets"][0]]}
    with pytest.raises(ValueError, match="give a call for sqs targets"):
        r.subscriber_delivery(TARGET_DOCUMENTS, twice, TARGET_RENAMED)


def linked(operation: str, invocation_type: str | None = None, default: bool = False) -> dict:
    """A paragraph of the parameters of a pipe's target that links `operation`, for one InvocationType if given."""
    about = {"invocationType": invocation_type, "default": default} if invocation_type else {}
    return {"operation": operation, **about, "sentence": "..."}


PIPE_SOURCE = {
    "sources": [
        {"title": "Amazon SQS execution role permissions", "sentence": "...",
         "actions": ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ListQueues", "logs:PutLogEvents"]},
        {"title": "Amazon MQ execution role permissions", "sentence": "...", "actions": ["mq:DescribeBroker"]}],
    "batch": {"sentence": "...", "targets": ["Amazon SQS queue", "Lambda function", "EventBridge event bus"]},
    "calls": [
        {"parameters": "LambdaFunctionParameters", "calls": [linked("Invoke", "REQUEST_RESPONSE", True)]},
        {"parameters": "StepFunctionStateMachineParameters", "calls": [
            linked("StartSyncExecution", "REQUEST_RESPONSE", True), linked("StartExecution", "FIRE_AND_FORGET")]},
        {"parameters": "EventBridgeEventBusParameters", "calls": [linked("PutEvents")]},
        {"parameters": "EcsTaskParameters", "calls": [linked("RunTask")]}]}
PIPE_DOCUMENTS = [
    {**TARGET_DOCUMENTS[0], "Actions": [
        *TARGET_DOCUMENTS[0]["Actions"], {"Name": "ListQueues", "Resources": []},
        *({"Name": name, "Resources": [{"Name": "queue"}]} for name in ("ReceiveMessage", "DeleteMessage"))]},
    TARGET_DOCUMENTS[1],
    {"Name": "states", "Operations": [{"Name": "StartExecution"}, {"Name": "StartSyncExecution"}],
     "Actions": [{"Name": name, "Resources": [{"Name": "statemachine"}]}
                 for name in ("StartExecution", "StartSyncExecution")],
     "Resources": [{"Name": "statemachine",
                    "ARNFormats": ["arn:${Partition}:states:${Region}:${Account}:stateMachine:${StateMachineName}"]}]},
    *({"Name": namespace, "Operations": [{"Name": "PutEvents"}],
       "Actions": [{"Name": "PutEvents", "Resources": [{"Name": kind}]}],
       "Resources": [{"Name": kind, "ARNFormats": ["arn:${Partition}:" + namespace + ":${Region}:${Account}:x/${X}"]}]}
      for namespace, kind in (("events", "event-bus"), ("personalize", "eventTracker")))]


def pipe_calls(*calls: dict) -> dict:
    return {**PIPE_SOURCE, "calls": [{"parameters": "StepFunctionStateMachineParameters", "calls": list(calls)}]}


def test_a_pipes_role_is_checked_for_its_sources_own_actions_and_the_call_its_target_gets():
    role = r.pipe_role(PIPE_DOCUMENTS, PIPE_SOURCE, TARGET_SOURCE, TARGET_RENAMED)
    assert role == {
        # An action on no resource, another service's and a source whose reference is not read are left out.
        "sources": {"sqs": {"queue": ["sqs:ReceiveMessage", "sqs:DeleteMessage"]}},
        "targets": {"events": {"default": "events:PutEvents"},
                    "lambda": {"REQUEST_RESPONSE": "lambda:Invoke", "default": "lambda:Invoke"},
                    "sqs": {"default": "sqs:SendMessageBatch"},
                    "states": {"FIRE_AND_FORGET": "states:StartExecution",
                               "REQUEST_RESPONSE": "states:StartSyncExecution",
                               "default": "states:StartSyncExecution"}}}
    document = anchored()
    document["pipeRole"] = role
    assert r.validate(document, []) == []
    for broken in ({**role, "sources": {"sqs": {"queue": ["logs:PutLogEvents"]}}},
                   {**role, "targets": {"states": {"FIRE_AND_FORGET": "states:StartExecution"}}}):
        document["pipeRole"] = broken
        assert any("pipeRole" in problem for problem in r.validate(document, []))


def test_a_target_the_batching_page_does_not_list_gets_no_call_of_the_other_guide_page():
    unlisted = {**PIPE_SOURCE, "batch": {"sentence": "...", "targets": ["Lambda function"]}}
    assert "sqs" not in r.pipe_role(PIPE_DOCUMENTS, unlisted, TARGET_SOURCE, TARGET_RENAMED)["targets"]


@pytest.mark.parametrize("source, problem", [
    ({**PIPE_SOURCE, "sources": [PIPE_SOURCE["sources"][0]] * 2}, "gives two sources of sqs"),
    ({**PIPE_SOURCE, "sources": [{"title": "SQS", "sentence": "...", "actions": ["sqs:ReadMessage"]}]},
     "needs sqs:ReadMessage, which the Service Reference"),
    ({**PIPE_SOURCE, "sources": [{"title": "SQS", "sentence": "...", "actions": ["sqs:ListQueues"]}]},
     "list for SQS has no action on a resource"),
    (pipe_calls(linked("StartSyncExecution"), linked("StartExecution")), "links two calls for default"),
    (pipe_calls(linked("StartExecution", "FIRE_AND_FORGET")), "links no default call"),
    ({**PIPE_SOURCE, "calls": [{"parameters": "SqsQueueParameters", "calls": [linked("SendMessage")]}]},
     "links sqs:SendMessage for sqs targets, and the EventBridge user guide gives sqs:SendMessageBatch")])
def test_a_pipes_source_or_target_the_pages_no_longer_say_one_thing_of_is_refused(source, problem):
    with pytest.raises(ValueError, match=problem):
        r.pipe_role(PIPE_DOCUMENTS, source, TARGET_SOURCE, TARGET_RENAMED)


RULE_TARGET_SOURCE = {
    "roles": [{"sentence": "Specify an IAM execution role using the EventBridge console, or by setting the RoleARN "
                           "parameter in PutTargets."}],
    "resourcePolicies": [
        {"section": "eb-lambda-permissions", "title": "AWS Lambda permissions",
         "statements": [{"principals": ["events.amazonaws.com"], "actions": ["lambda:InvokeFunction"]}]},
        {"section": "eb-sqs-permissions", "title": "Amazon SQS permissions",
         "statements": [{"principals": ["events.amazonaws.com", "delivery.logs.amazonaws.com"],
                         "actions": ["sqs:SendMessage"]}]},
        {"section": "eb-x-permissions", "title": "Amazon X permissions",
         "statements": [{"principals": ["events.amazonaws.com"], "actions": ["x:Send"]}]}]}
DEAD_LETTER_CODES = {
    "codes": ["FAILED_TO_ASSUME_ROLE", "NO_PERMISSIONS", "TIMEOUT"],
    "observations": [
        {"check": "behavioral/a/check_untrusted.py", "codes": ["FAILED_TO_ASSUME_ROLE"],
         "targetRoles": [["events.amazonaws.com"], ["lambda.amazonaws.com"]]},
        {"check": "behavioral/b/check_wrong_principal.py", "codes": ["FAILED_TO_ASSUME_ROLE", "TIMEOUT"],
         "targetRoles": [["s3.amazonaws.com"]]},
        {"check": "behavioral/c/check_no_permission.py", "codes": ["NO_PERMISSIONS"],
         "targetRoles": [["events.amazonaws.com"]]},
        {"check": "behavioral/d/check_unread.py", "codes": [], "targetRoles": [None]}]}


def test_each_resource_based_target_is_kept_by_the_service_of_its_arn_with_the_principal_every_policy_grants():
    targets = r.rule_targets(TARGET_DOCUMENTS, RULE_TARGET_SOURCE, DEAD_LETTER_CODES)
    assert targets == {"principal": "events.amazonaws.com",
                       "resourcePolicies": {"lambda": ["lambda:InvokeFunction"], "sqs": ["sqs:SendMessage"]},
                       "roleNotAssumed": "FAILED_TO_ASSUME_ROLE"}
    document = anchored()
    document["ruleTargets"] = targets
    assert r.validate(document, []) == []
    document["ruleTargets"] = {**targets, "principal": "events"}
    assert any("ruleTargets" in problem for problem in r.validate(document, []))
    document["ruleTargets"] = {**targets, "resourcePolicies": {"sqs": []}}
    assert any("ruleTargets" in problem for problem in r.validate(document, []))
    document["ruleTargets"] = {**targets, "roleNotAssumed": "failed"}
    assert any("ruleTargets" in problem for problem in r.validate(document, []))


def test_the_code_of_a_role_not_assumed_is_the_one_every_check_with_an_untrusting_target_role_compares():
    # Catches: a code read from checks whose roles all trust EventBridge, or one only some untrusting checks give.
    observations = DEAD_LETTER_CODES["observations"]
    assert r.role_not_assumed(DEAD_LETTER_CODES, "events.amazonaws.com") == "FAILED_TO_ASSUME_ROLE"
    disagreeing = {**observations[1], "codes": ["TIMEOUT"]}
    with pytest.raises(ValueError, match=r"\(2\) share the dead-letter codes \[\], not one"):
        r.role_not_assumed({**DEAD_LETTER_CODES, "observations": [observations[0], disagreeing]},
                           "events.amazonaws.com")
    with pytest.raises(ValueError, match=r"\(0\) share"):
        r.role_not_assumed({**DEAD_LETTER_CODES, "observations": observations[2:]}, "events.amazonaws.com")
    with pytest.raises(ValueError, match="TIMEOUT is not one the EventBridge user guide lists"):
        r.role_not_assumed({"codes": ["FAILED_TO_ASSUME_ROLE"], "observations": [
            {**observations[1], "codes": ["TIMEOUT"]}]}, "events.amazonaws.com")


def test_a_page_without_the_role_sentence_or_a_principal_every_policy_grants_is_refused():
    with pytest.raises(ValueError, match="role is its RoleARN"):
        r.rule_targets(TARGET_DOCUMENTS, {**RULE_TARGET_SOURCE, "roles": []}, DEAD_LETTER_CODES)
    other = {"section": "eb-y-permissions", "title": "Amazon Y permissions",
             "statements": [{"principals": ["delivery.logs.amazonaws.com"], "actions": ["y:Send"]}]}
    with pytest.raises(ValueError, match="share the service principals \\[\\], not one"):
        r.rule_targets(TARGET_DOCUMENTS, {**RULE_TARGET_SOURCE, "resourcePolicies": [
            RULE_TARGET_SOURCE["resourcePolicies"][0], other]}, DEAD_LETTER_CODES)


def test_a_section_granting_an_unlisted_action_or_two_services_or_a_service_twice_is_refused():
    def refused(match: str, *sections: dict):
        with pytest.raises(ValueError, match=match):
            r.rule_targets(TARGET_DOCUMENTS, {**RULE_TARGET_SOURCE, "resourcePolicies": list(sections)},
                           DEAD_LETTER_CODES)

    lambda_section, sqs_section = RULE_TARGET_SOURCE["resourcePolicies"][:2]
    refused("grant lambda:InvokeFunctions, which the Service Reference does not list",
            {**lambda_section, "statements": [{"principals": ["events.amazonaws.com"],
                                               "actions": ["lambda:InvokeFunctions"]}]})
    refused("not one", {**lambda_section, "statements": [{"principals": ["events.amazonaws.com"],
                                                         "actions": ["lambda:InvokeFunction", "sqs:SendMessage"]}]})
    refused("sections give sqs targets", sqs_section, {**sqs_section, "section": "eb-sqs-again"})


KMS_CONTEXT_KEYS = ["kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys"]
KMS_KEY_ACTIONS = {"Name": "kms", "Operations": [], "Actions": [
    {"Name": "Decrypt", "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService", *KMS_CONTEXT_KEYS]},
    {"Name": "GenerateDataKey", "Resources": [{"Name": "key"}],
     "ActionConditionKeys": ["kms:ViaService", *KMS_CONTEXT_KEYS]}]}
ORGANIZATIONS_ACCOUNT = {"Name": "organizations", "Operations": [], "Actions": [
    {"Name": "DescribeAccount", "Resources": [{"Name": "account"}]}]}
FORWARDING_ROWS = {
    "CopyObject": {"conditional": [
        {"actions": ["kms:Decrypt"], "sentence": "Required if you want to copy an AWS KMS customer managed key "
                                                 "encrypted object from the source bucket."},
        {"actions": ["s3:PutObjectTagging"], "sentence": "Required if you want to put the copied object with tags."},
        {"actions": ["kms:GenerateDataKey"], "sentence": "Required if you want to encrypt the copied object with an AWS "
                                                         "KMS customer managed key and put it to the destination "
                                                         "bucket."}]},
    "PutObject": {"conditional": [
        {"actions": ["organizations:DescribeAccount"], "sentence": "If you're using AWS Organizations, you must have "
                                                                   "the organizations:DescribeAccount permission."}]}}


# The S3 user guide's sentences on the encryption context, as tools/aws/fetch_s3_encryption_context.py copies them.
ENCRYPTION_CONTEXT = {
    "values": [
        {"bucketKey": False, "arn": "object", "sentence": "If you use SSE-KMS without enabling an S3 Bucket Key, the "
                                                          "object ARN is used as the encryption context."},
        {"bucketKey": True, "arn": "bucket", "sentence": "If you use SSE-KMS and enable an S3 Bucket Key, the bucket "
                                                         "ARN is used as the encryption context."}],
    "key": {"key": "aws:s3:arn", "sentence": "When it processes your PUT request, Amazon S3 appends the default "
                                             "encryption context of aws:s3:arn to the one that you provide."},
}
# KMS's requests in botocore: Decrypt's and GenerateDataKey's carry an EncryptionContext.
KMS_REQUESTS = {"kms": {"Decrypt": {"CiphertextBlob": None, "EncryptionContext": None},
                        "GenerateDataKey": {"KeyId": None, "EncryptionContext": None}}}
OBJECT_CONTEXT = {"member": "EncryptionContext", "key": "aws:s3:arn", "arn": "object", "bucketKeyArn": "bucket",
                  "provided": True}


def test_a_guide_row_naming_a_customer_managed_keys_action_is_forwarded_to_the_target_or_the_copys_source():
    # The S3 rows are the companions' and conditionally required actions'; a row on an account is about no key.
    documents = [service("s3", {"CopyObject": ["s3:PutObject", "s3:GetObject"], "PutObject": ["s3:PutObject"]}),
                 KMS_KEY_ACTIONS, ORGANIZATIONS_ACCOUNT]
    found = r.forwarded(documents, FORWARDING_ROWS, "s3", ENCRYPTION_CONTEXT, KMS_REQUESTS)
    # S3 makes the request, so aws:CalledVia names its principal.
    assert found == {"s3": {"CopyObject": [
        {"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "s3",
         "calledVia": "s3.amazonaws.com", "source": True, "context": OBJECT_CONTEXT},
        {"action": "kms:GenerateDataKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "s3",
         "calledVia": "s3.amazonaws.com", "context": OBJECT_CONTEXT}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert r.forwarded([KMS_KEY_ACTIONS], FORWARDING_ROWS, "s3", ENCRYPTION_CONTEXT, KMS_REQUESTS) == {}


def test_a_forwarded_request_sends_the_context_only_where_its_request_has_the_member_the_guide_names(monkeypatch):
    documents = [service("s3", {"CopyObject": ["s3:PutObject", "s3:GetObject"]}), KMS_KEY_ACTIONS]
    without = {"kms": {"Decrypt": {"CiphertextBlob": None}, "GenerateDataKey": {"KeyId": None}}}
    assert all("context" not in use for use in
               r.forwarded(documents, FORWARDING_ROWS, "s3", ENCRYPTION_CONTEXT, without)["s3"]["CopyObject"])
    monkeypatch.setattr(r, "load_s3_encryption_context", lambda: None)
    assert all("context" not in use for use in
               r.forwarded(documents, FORWARDING_ROWS, "s3", None, KMS_REQUESTS)["s3"]["CopyObject"])
    unnamed = {**ENCRYPTION_CONTEXT, "values": [{"bucketKey": False, "arn": "object", "sentence": "The object ARN."}]}
    with pytest.raises(ValueError, match="encryption context without an S3 Bucket Key"):
        r.forwarded(documents, FORWARDING_ROWS, "s3", unnamed, KMS_REQUESTS)


def test_a_forwarded_context_holds_the_bucket_arn_under_a_bucket_key_and_the_pairs_the_request_provides():
    # "If you use SSE-KMS and enable an S3 Bucket Key, the bucket ARN is used as the encryption context", and
    # "Amazon S3 appends the default encryption context of aws:s3:arn to the one that you provide".
    documents = [service("s3", {"CopyObject": ["s3:PutObject", "s3:GetObject"]}), KMS_KEY_ACTIONS]
    rows = FORWARDING_ROWS
    context = r.forwarded(documents, rows, "s3", ENCRYPTION_CONTEXT, KMS_REQUESTS)["s3"]["CopyObject"][1]["context"]
    assert context == OBJECT_CONTEXT
    assert r._forwarded_context_holds(context)
    assert not r._forwarded_context_holds({**context, "bucketKeyArn": "key"})
    assert not r._forwarded_context_holds({key: value for key, value in context.items() if key != "bucketKeyArn"})
    # A key sentence naming no pairs the request provides, or another key's, adds none.
    unprovided = {**ENCRYPTION_CONTEXT, "key": {"key": "aws:s3:arn", "sentence": "S3 sends aws:s3:arn."}}
    other = {**ENCRYPTION_CONTEXT, "key": {"key": "aws:s3:arn", "sentence": "Amazon S3 appends the default encryption "
                                                                           "context of aws:s3:key to the one that you "
                                                                           "provide."}}
    for source in (unprovided, other):
        found = r.forwarded(documents, rows, "s3", source, KMS_REQUESTS)["s3"]["CopyObject"][1]["context"]
        assert "provided" not in found and r._forwarded_context_holds(found)
    # No one sentence on the Bucket Key's choice fails rather than sending the object's ARN under one.
    keyless = {**ENCRYPTION_CONTEXT, "values": ENCRYPTION_CONTEXT["values"][:1]}
    with pytest.raises(ValueError, match="encryption context with an S3 Bucket Key"):
        r.forwarded(documents, rows, "s3", keyless, KMS_REQUESTS)


def test_a_forwarded_request_names_the_principal_it_is_called_via():
    use = {"action": "kms:Decrypt", "type": "key", "endpoint": "dynamodb", "calledVia": "dynamodb.amazonaws.com"}

    def told(used):
        return [each for each in r._section_problems({"forwarded": {"dynamodb": {"GetItem": [used]}}}, {})
                if each.startswith("forwarded ")]
    assert not told(use)
    assert told({**use, "calledVia": "dynamodb"})


def test_a_forwarded_context_of_pairs_holds_what_the_arn_gives_or_the_service_does():
    # DynamoDB's: "The value is the name of the table", and "The value is the account ID".
    context = {"member": "EncryptionContext",
               "pairs": {"aws:dynamodb:tableName": "name", "aws:dynamodb:subscriberId": "account"}}
    assert r._forwarded_context_holds(context)
    assert r._forwarded_context_holds({**context, "pairs": {"SecretARN": "arn", "SecretVersionId": "given"}})
    assert r._forwarded_context_holds({**context, "pairs": {"aws:lambda:EventSourceArn": "givenOrNone"}})
    assert r._forwarded_context_holds({**context, "pairs": {"aws:backup:backup-vault": "undocumented"}})
    # Verified Permissions sends the pairs a policy store was created with beside its own.
    assert r._forwarded_context_holds({**context, "provided": True})
    assert not r._forwarded_context_holds({**context, "provided": False})
    for changed in ({"pairs": {}}, {"pairs": {"aws:ebs:id": "region"}}, {"pairs": {"": "name"}}, {"key": "aws:ebs:id"},
                    {"member": None}, {"pairs": ["name"]}):
        assert not r._forwarded_context_holds({**context, **changed})


def test_a_pair_whose_value_no_page_gives_leaves_the_conditions_on_it_undecided():
    use = {"action": "kms:Decrypt", "type": "key", "endpoint": "backup", "viaService": "kms:ViaService",
           "context": {"member": "EncryptionContext", "pairs": {"aws:backup:backup-vault": "undocumented"}}}

    def told(used):
        return [each for each in r._section_problems({"forwarded": {"backup": {"CreateBackupVault": [used]}}}, {})
                if each.startswith("forwarded ")]
    assert not told({**use, "undocumented": ["kms:EncryptionContext:*"]})
    assert not told({**use, "undocumented": ["kms:EncryptionContext:aws:backup:backup-vault"]})
    assert told(use)
    assert told({**use, "undocumented": ["kms:EncryptionContextKeys"]})
    assert told({**use, "undocumented": ["kms:EncryptionContext:aws:backup:other"]})


def test_a_grants_context_is_held_in_its_constraints():
    context = {"member": "Constraints.EncryptionContextSubset", "pairs": {"aws:ebs:id": "name"}}
    assert r._forwarded_context_holds(context)
    for member in ("Constraints.", ".EncryptionContextSubset", "Constraints..EncryptionContextSubset", "constraints.X"):
        assert not r._forwarded_context_holds({**context, "member": member})


GRANT_CALLS = [{"key": "kms:GrantIsForAWSResource", "operations": ["CreateGrant", "RevokeGrant"]}]


def test_a_key_of_the_calls_a_service_makes_for_its_caller_is_given_to_the_actions_the_reference_lists_it_for():
    kms = {"Name": "kms", "Actions": [
        {"Name": name, "ActionConditionKeys": ["kms:ViaService", "kms:GrantIsForAWSResource"]}
        for name in ("CreateGrant", "RevokeGrant")]}
    found = r.forwarded_keys([kms], GRANT_CALLS)
    assert found == {"kms:CreateGrant": ["kms:GrantIsForAWSResource"], "kms:RevokeGrant": ["kms:GrantIsForAWSResource"]}
    document = anchored()
    document["forwardedKeys"] = found
    assert not any("forwardedKeys" in problem for problem in r.validate(document, []))
    assert r.forwarded_keys([], GRANT_CALLS) == {}
    del kms["Actions"][1]
    with pytest.raises(ValueError, match="RevokeGrant the key kms:GrantIsForAWSResource"):
        r.forwarded_keys([kms], GRANT_CALLS)


@pytest.mark.parametrize("keys", [{"kms:CreateGrant": []}, {"kms:CreateGrant": ["s3:prefix"]},
                                  {"CreateGrant": ["kms:GrantIsForAWSResource"]},
                                  {"kms:CreateGrant": "kms:GrantIsForAWSResource"}])
def test_forwarded_keys_that_are_not_an_action_s_own_are_refused(keys):
    document = anchored()
    document["forwardedKeys"] = keys
    assert any("forwardedKeys" in problem for problem in r.validate(document, []))


def test_a_forwarded_request_may_name_the_service_it_is_called_via_and_give_members_of_its_body():
    document = anchored()
    use = {"action": "kms:CreateGrant", "type": "key", "endpoint": "dynamodb", "calledVia": "dynamodb.amazonaws.com",
           "request": {"GranteePrincipal": "dynamodb.<Region>.amazonaws.com", "Operations": ["Decrypt"]}}
    document["forwarded"] = {"dynamodb": {"CreateTable": [use]}}
    assert not any("forwarded dynamodb" in problem for problem in r.validate(document, []))
    for changed in ({"calledVia": "dynamodb"}, {"request": {}}, {"request": {"Operations": []}},
                    {"request": {"Operations": [1]}}, {"request": ["Decrypt"]}):
        document["forwarded"] = {"dynamodb": {"CreateTable": [{**use, **changed}]}}
        assert any("forwarded dynamodb:CreateTable" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("request_, holds", [
    ({"GranteePrincipal": "dynamodb.<Region>.amazonaws.com", "Operations": ["Decrypt"]}, True),
    ({"GranteePrincipal": None, "Operations": ["Decrypt"]}, True),
    (None, False),
    ({"GranteePrincipal": "dynamodb.<Region>.amazonaws.com"}, False),
    ({"GranteePrincipal": "dynamodb.<Region>.amazonaws.com", "Operations": "Decrypt"}, False),
    ({"GranteePrincipal": "dynamodb.<Region>.amazonaws.com", "Operations": None}, False),
    ({"Operations": ["Decrypt"]}, False),
    ({"GranteePrincipal": ["dynamodb.<Region>.amazonaws.com"], "Operations": ["Decrypt"]}, False),
    ({"GranteePrincipal": None, "Constraints": None, "Operations": ["Decrypt"]}, True),
    # A grant AWS documents nothing of.
    ({"GranteePrincipal": None, "Constraints": None, "Operations": None}, True),
    ({"GranteePrincipal": None, "Constraints": None}, False),
    ({"GranteePrincipal": None, "Constraints": "a", "Operations": None}, False),
])
def test_a_forwarded_grant_must_give_its_operations_and_its_grantee(request_, holds):
    document = anchored()
    use = {"action": "kms:CreateGrant", "type": "key", "endpoint": "dynamodb"}
    document["forwarded"] = {"dynamodb": {"CreateTable": [use if request_ is None else {**use, "request": request_}]}}
    assert holds is not any("forwarded dynamodb:CreateTable" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("rows, kms", [
    # A key's action needed for a key the row does not call customer managed.
    ({"PutObject": {"conditional": [{"actions": ["kms:GenerateDataKey"],
                                     "sentence": "Required if you want to encrypt an object."}]}}, KMS_KEY_ACTIONS),
    # An action the reference does not list.
    ({"PutObject": {"conditional": [{"actions": ["kms:Encrypt"], "sentence": "Required if you want to encrypt an "
                                                                            "object with an AWS KMS customer managed "
                                                                            "key."}]}}, KMS_KEY_ACTIONS),
])
def test_a_forwarded_row_the_generator_cannot_read_fails_rather_than_dropping_a_check(rows, kms):
    with pytest.raises(ValueError, match="customer managed key"):
        r.forwarded([service("s3", {"PutObject": ["s3:PutObject"]}), kms], rows, "s3")


# The Step Functions guide's tables, as tools/aws/fetch_stepfunctions_kms_permissions.py copies them.
STATES_KMS = {
    "tables": [
        {"heading": "APIs using State Machine's AWS KMS key", "resource": "State Machine", "operations": {
            "CreateStateMachine": ["kms:DescribeKey", "kms:GenerateDataKey"], "StartExecution": [],
            "DescribeExecution": ["kms:Decrypt"]}},
        {"heading": "APIs using Activity's AWS KMS key", "resource": "Activity", "operations": {
            "GetActivityTask": ["kms:Decrypt"]}}],
    "option": {"option": "METADATA_ONLY", "sentence": "some API actions have an option (METADATA_ONLY)"},
    "context": {"named": "encryption context", "arn": "resource", "sentence": "the value is the resource ARN",
                "keys": {"State Machines": "aws:states:stateMachineArn", "Activities": "aws:states:activityArn"}},
    "executionRole": [
        {"kinds": ["Standard", "Asynchronous Express"], "resource": "State Machine",
         "actions": ["kms:Decrypt", "kms:GenerateDataKey"], "sentence": "your execution role requires"},
        {"kinds": ["Activity Task"], "resource": "Activity", "actions": ["kms:Decrypt"],
         "sentence": "the state machine execution role will require"}]}
STATES_OPERATIONS = ["CreateStateMachine", "StartExecution", "DescribeExecution", "GetActivityTask"]
STATES_MODEL = {
    "metadata": {"endpointPrefix": "states"},
    "operations": {name: {"input": {"shape": f"{name}Input"}} for name in STATES_OPERATIONS},
    "shapes": {**{f"{name}Input": {"members": {"name": {"shape": "Name"}}} for name in STATES_OPERATIONS},
               "DescribeExecutionInput": {"members": {"executionArn": {"shape": "Name"},
                                                      "includedData": {"shape": "IncludedData"}}},
               "Name": {"type": "string"}, "IncludedData": {"type": "string", "enum": ["ALL_DATA", "METADATA_ONLY"]}}}
STATES_REFERENCE = [service("states", {name: [f"states:{name}"] for name in STATES_OPERATIONS}),
                    {**KMS_KEY_ACTIONS, "Actions": KMS_KEY_ACTIONS["Actions"] + [
                        {"Name": "DescribeKey", "Resources": [{"Name": "key"}],
                         "ActionConditionKeys": ["kms:ViaService"]}]}]
STATES_REQUESTS = {"kms": {**KMS_REQUESTS["kms"], "DescribeKey": {"KeyId": None}}}


def states_forwarded(source=STATES_KMS, documents=STATES_REFERENCE, model=STATES_MODEL, requests=None):
    return r.stepfunctions_forwarded(documents, source, model, requests or STATES_REQUESTS)


def test_a_step_functions_operation_is_forwarded_for_the_actions_its_row_gives_in_their_order():
    # The guide shows Step Functions' requests to AWS KMS as invoked by its principal, which aws:CalledVia names.
    used = {"type": "key", "viaService": "kms:ViaService", "endpoint": "states", "calledVia": "states.amazonaws.com"}
    context = {"member": "EncryptionContext", "key": "aws:states:stateMachineArn", "arn": "resource"}
    found = states_forwarded()
    assert found == {"states": {
        "CreateStateMachine": [{"action": "kms:DescribeKey", **used},
                               {"action": "kms:GenerateDataKey", **used, "context": context}],
        "DescribeExecution": [{"action": "kms:Decrypt", **used, "context": context,
                               "unless": {"member": "includedData", "value": "METADATA_ONLY"}}],
        "GetActivityTask": [{"action": "kms:Decrypt", **used,
                             "context": {**context, "key": "aws:states:activityArn"}}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert states_forwarded(documents=[KMS_KEY_ACTIONS]) == {}


@pytest.mark.parametrize("changed, message", [
    # An operation the reference does not have, one in both tables, an action of another type, a resource no key is for.
    ({"tables": [{"resource": "Activity", "operations": {"StopActivity": ["kms:Decrypt"]}}]}, "StopActivity"),
    ({"tables": STATES_KMS["tables"] + [{"resource": "Activity",
                                         "operations": {"CreateStateMachine": ["kms:Decrypt"]}}]}, "named once"),
    ({"tables": [{"resource": "Activity", "operations": {"GetActivityTask": ["kms:CreateAlias"]}}]}, "key alone"),
    ({"tables": [{"resource": "Map Run", "operations": {"GetActivityTask": ["kms:Decrypt"]}}]}, "Map Run"),
])
def test_a_step_functions_row_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        states_forwarded(source={**STATES_KMS, **changed})


def states_execution_role(source=STATES_KMS, documents=STATES_REFERENCE, requests=None):
    return r.execution_role(documents, source, requests or STATES_REQUESTS)


def test_an_execution_role_needs_the_actions_its_sentence_gives_each_kind_and_no_via_service_key():
    context = {"member": "EncryptionContext", "key": "aws:states:stateMachineArn", "arn": "resource"}
    start = [{"action": "kms:Decrypt", "type": "key", "context": context},
             {"action": "kms:GenerateDataKey", "type": "key", "context": context}]
    found = states_execution_role()
    assert found == {"states": {
        "Activity Task": [{"action": "kms:Decrypt", "type": "key",
                           "context": {**context, "key": "aws:states:activityArn"}}],
        "Asynchronous Express": start, "Standard": start}}
    document = anchored()
    document["executionRole"] = found
    assert r.validate(document, []) == []
    assert states_execution_role(documents=[KMS_KEY_ACTIONS]) == {}


# A cryptographic operation's request in botocore without the context member, or no requests of AWS KMS at all.
@pytest.mark.parametrize("requests", [
    {"kms": {**STATES_REQUESTS["kms"], "Decrypt": {"CiphertextBlob": None}}},
    {"kms": {**STATES_REQUESTS["kms"], "GenerateDataKey": {"KeyId": None}}},
    {"states": {}},
])
def test_an_action_taking_the_context_whose_request_has_no_member_for_it_fails_rather_than_dropping_the_context(
        requests):
    with pytest.raises(ValueError, match="has no member EncryptionContext"):
        states_forwarded(requests=requests)
    with pytest.raises(ValueError, match="has no member EncryptionContext"):
        states_execution_role(requests=requests)


def test_an_action_the_reference_gives_no_context_key_carries_no_context_whatever_botocore_gives_it():
    # DescribeKey's request is given the member here, yet it is no cryptographic operation in the reference.
    requests = {"kms": {**STATES_REQUESTS["kms"], "DescribeKey": {"KeyId": None, "EncryptionContext": None}}}
    assert "context" not in states_forwarded(requests=requests)["states"]["CreateStateMachine"][0]


def test_the_vendored_step_functions_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_stepfunctions_kms_permissions(tmp_path / "stepfunctions-kms-permissions.json")


@pytest.mark.parametrize("needed, message", [
    ({"kinds": ["Standard", "Standard"], "resource": "State Machine", "actions": ["kms:Decrypt"]}, "twice"),
    ({"kinds": ["Standard"], "resource": "State Machine", "actions": ["kms:CreateAlias"]}, "key alone"),
    ({"kinds": ["Standard"], "resource": "Map Run", "actions": ["kms:Decrypt"]}, "Map Run"),
])
def test_an_execution_role_sentence_the_generator_cannot_read_fails_rather_than_dropping_a_check(needed, message):
    with pytest.raises(ValueError, match=message):
        states_execution_role(source={**STATES_KMS, "executionRole": [needed]})


@pytest.mark.parametrize("uses", [
    [], "kms:Decrypt", [{"action": "states:StartExecution", "type": "key"}], [{"action": "kms:Decrypt"}],
    [{"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService"}],
    [{"action": "kms:Decrypt", "type": "key", "context": {"member": "EncryptionContext"}}],
])
def test_a_malformed_execution_role_entry_is_refused(uses):
    document = anchored()
    document["executionRole"] = {"states": {"Standard": uses}}
    assert any("executionRole states:Standard" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("kinds", [[], {}, "Standard"])
def test_an_execution_role_namespace_without_its_kinds_is_refused(kinds):
    document = anchored()
    document["executionRole"] = {"states": kinds}
    assert any("executionRole states is not a map" in problem for problem in r.validate(document, []))


def test_two_members_taking_the_option_fail_rather_than_choosing_one():
    members = {"includedData": {"shape": "IncludedData"}, "returnedData": {"shape": "IncludedData"}}
    model = {**STATES_MODEL, "shapes": {**STATES_MODEL["shapes"], "DescribeExecutionInput": {"members": members}}}
    with pytest.raises(ValueError, match="METADATA_ONLY, not one"):
        states_forwarded(model=model)


# The AWS KMS developer guide's page on Parameter Store, as tools/aws/fetch_ssm_kms_permissions.py copies it.
SSM_KMS = {
    "permissions": [
        {"use": "encrypt", "tier": "standard", "action": "kms:Encrypt", "sentence": "the user needs kms:Encrypt"},
        {"use": "encrypt", "tier": "advanced", "action": "kms:GenerateDataKey", "sentence": "kms:GenerateDataKey"},
        {"use": "decrypt", "tier": "either", "action": "kms:Decrypt", "sentence": "the user needs kms:Decrypt"}],
    "option": {"member": "WithDecryption", "operation": "GetParameter", "value": "true", "kmsOperation": "Decrypt",
               "sentences": ["set the WithDecryption parameter of GetParameter to true"]},
    "context": {"named": "encryption context", "key": "PARAMETER_ARN", "arn": "parameter",
                "sentences": ["Key: PARAMETER_ARN"]}}
SSM_READS = ["GetParameter", "GetParameterHistory", "GetParameters", "GetParametersByPath"]
SSM_MODEL = {
    "metadata": {"endpointPrefix": "ssm"},
    "operations": {name: {"input": {"shape": f"{name}Request"}} for name in SSM_READS + ["PutParameter"]},
    "shapes": {**{f"{name}Request": {"members": {"Name": {"shape": "Name"},
                                                 "WithDecryption": {"shape": "Boolean"}}} for name in SSM_READS},
               "PutParameterRequest": {"members": {"Name": {"shape": "Name"}, "Value": {"shape": "Name"}}},
               "Name": {"type": "string"}, "Boolean": {"type": "boolean"}}}
SSM_REFERENCE = [{**service("ssm", {name: [f"ssm:{name}"] for name in SSM_READS}),
                  "Actions": [{"Name": name, "Resources": [{"Name": "parameter"}]} for name in SSM_READS]},
                 KMS_KEY_ACTIONS]


def ssm_forwarded(source=SSM_KMS, documents=SSM_REFERENCE, model=SSM_MODEL, requests=KMS_REQUESTS):
    return r.ssm_forwarded(documents, source, model, requests)


def test_a_parameter_store_read_taking_the_guides_member_is_forwarded_for_kms_decrypt_when_it_decrypts():
    used = [{"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "ssm",
             "when": {"member": "WithDecryption", "value": True},
             "context": {"member": "EncryptionContext", "key": "PARAMETER_ARN", "arn": "resource"}}]
    found = ssm_forwarded()
    assert found == {"ssm": {name: used for name in SSM_READS}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert ssm_forwarded(documents=[KMS_KEY_ACTIONS]) == {}


def test_parameter_store_s_decrypt_fails_where_the_kms_request_has_no_member_for_its_context():
    with pytest.raises(ValueError, match="has no member EncryptionContext"):
        ssm_forwarded(requests={"kms": {"Decrypt": {"CiphertextBlob": None}}})


def test_the_vendored_parameter_store_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_ssm_kms_permissions(tmp_path / "ssm-kms-permissions.json")


@pytest.mark.parametrize("source, model, documents, message", [
    # The decrypt permission naming another action than the operation Parameter Store calls, or none at all.
    ({**SSM_KMS, "option": {**SSM_KMS["option"], "kmsOperation": "ReEncrypt"}}, SSM_MODEL, SSM_REFERENCE,
     "ReEncrypt"),
    ({**SSM_KMS, "permissions": SSM_KMS["permissions"][:2]}, SSM_MODEL, SSM_REFERENCE, r"\[\]"),
    # An action the reference does not give a key alone.
    ({**SSM_KMS, "permissions": [{"use": "decrypt", "action": "kms:CreateAlias"}],
      "option": {**SSM_KMS["option"], "kmsOperation": "CreateAlias"}}, SSM_MODEL, SSM_REFERENCE, "key alone"),
    # The member as no boolean, and the operation the guide names it for not taking it.
    (SSM_KMS, {**SSM_MODEL, "shapes": {**SSM_MODEL["shapes"], "Boolean": {"type": "string"}}}, SSM_REFERENCE,
     "no boolean"),
    ({**SSM_KMS, "option": {**SSM_KMS["option"], "operation": "PutParameter"}}, SSM_MODEL, SSM_REFERENCE,
     "PutParameter"),
    # A read the reference gives another resource type than the parameter the context's ARN is of.
    (SSM_KMS, SSM_MODEL, [{**SSM_REFERENCE[0], "Actions": [
        {"Name": name, "Resources": [{"Name": "document"}]} for name in SSM_READS]}, KMS_KEY_ACTIONS], "document"),
])
def test_a_parameter_store_page_the_generator_cannot_read_fails_rather_than_dropping_a_check(source, model, documents,
                                                                                              message):
    with pytest.raises(ValueError, match=message):
        ssm_forwarded(source=source, model=model, documents=documents)


# The AMP user guide's "Encryption at rest" page, as tools/aws/fetch_aps_kms_permissions.py copies it.
APS_KMS = {
    "keyMember": {"resource": "workspace", "member": "KMS Key ARN", "sentence": "by entering a KMS Key ARN"},
    "keyPolicy": {"sid": "Allow access to Amazon Managed Service for Prometheus principal within your account",
                  "actions": ["kms:DescribeKey", "kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt"],
                  "viaService": "aps.region.amazonaws.com"},
    "events": [
        {"eventName": "CreateGrant", "userIdentity": "AssumedRole", "invokedBy": "aps.amazonaws.com",
         "request": {"retiringPrincipal": "aps.region.amazonaws.com",
                     "operations": ["GenerateDataKey", "Decrypt", "DescribeKey"],
                     "granteePrincipal": "aps.region.amazonaws.com"}},
        {"eventName": "GenerateDataKey", "userIdentity": "AWSService", "invokedBy": "aps.amazonaws.com",
         "request": {"encryptionContext": {"aws:aps:arn": "workspace"}, "keySpec": "AES_256"}},
        {"eventName": "DescribeKey", "userIdentity": "AssumedRole", "invokedBy": "aps.amazonaws.com",
         "request": {}}]}
APS_MODEL = {
    "metadata": {"endpointPrefix": "aps"},
    "operations": {"CreateWorkspace": {"input": {"shape": "CreateWorkspaceRequest"}},
                   "ListWorkspaces": {"input": {"shape": "ListWorkspacesRequest"}}},
    "shapes": {"CreateWorkspaceRequest": {"members": {"alias": {"shape": "S"}, "kmsKeyArn": {"shape": "S"}}},
               "ListWorkspacesRequest": {"members": {"alias": {"shape": "S"}}}, "S": {"type": "string"}}}
APS_KMS_MODEL = {
    "operations": {"CreateGrant": {"input": {"shape": "CreateGrantRequest"}},
                   "DescribeKey": {"input": {"shape": "DescribeKeyRequest"}}},
    "shapes": {"CreateGrantRequest": {"members": {name: {"shape": "S"} for name in (
                   "KeyId", "GranteePrincipal", "RetiringPrincipal", "Operations", "Constraints")}},
               "DescribeKeyRequest": {"members": {"KeyId": {"shape": "S"}}}, "S": {"type": "string"}}}
APS_REFERENCE = [service("aps", {"CreateWorkspace": ["aps:CreateWorkspace"]}),
                 {"Name": "kms", "Operations": [], "Actions": [
                     {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
                     for name in ("CreateGrant", "DescribeKey", "Decrypt", "GenerateDataKey")]}]


def aps_forwarded(source=APS_KMS, documents=APS_REFERENCE, model=APS_MODEL, kms_model=APS_KMS_MODEL):
    return r.aps_forwarded(documents, source, model, kms_model)


def test_a_workspace_naming_a_customer_managed_key_has_amp_make_the_caller_s_requests_the_guide_gives():
    found = aps_forwarded()
    # The key policy's order, the caller's requests alone: AMP makes GenerateDataKey and Decrypt as itself.
    assert found == {"aps": {"CreateWorkspace": [
        {"action": "kms:DescribeKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "aps",
         "calledVia": "aps.amazonaws.com"},
        {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "aps",
         "calledVia": "aps.amazonaws.com",
         "request": {"RetiringPrincipal": "aps.<Region>.amazonaws.com",
                     "Operations": ["GenerateDataKey", "Decrypt", "DescribeKey"],
                     "GranteePrincipal": "aps.<Region>.amazonaws.com"}}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert aps_forwarded(documents=APS_REFERENCE[1:]) == {}


def test_the_vendored_amp_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_aps_kms_permissions(tmp_path / "aps-kms-permissions.json")


@pytest.mark.parametrize("source, kms_model, documents, message", [
    # The key policy naming another endpoint, an event another service invokes, and a request the policy does not allow.
    ({**APS_KMS, "keyPolicy": {**APS_KMS["keyPolicy"], "viaService": "amp.region.amazonaws.com"}}, APS_KMS_MODEL,
     APS_REFERENCE, "amp.region.amazonaws.com"),
    ({**APS_KMS, "events": [{**APS_KMS["events"][0], "invokedBy": "eks.amazonaws.com"}]}, APS_KMS_MODEL,
     APS_REFERENCE, "invoked by eks.amazonaws.com"),
    ({**APS_KMS, "keyPolicy": {**APS_KMS["keyPolicy"], "actions": ["kms:DescribeKey"]}}, APS_KMS_MODEL,
     APS_REFERENCE, "not actions of its key policy statement"),
    # A parameter botocore's request has no member for, and an encryption context in a caller's request.
    ({**APS_KMS, "events": [{**APS_KMS["events"][0], "request": {"grantName": "x"}}]}, APS_KMS_MODEL, APS_REFERENCE,
     "with grantName"),
    ({**APS_KMS, "events": [{**APS_KMS["events"][0], "request": {"encryptionContext": {"aws:aps:arn": "workspace"}}}]},
     APS_KMS_MODEL, APS_REFERENCE, "with encryptionContext"),
    # An action the reference does not give a key alone, or without the ViaService key.
    (APS_KMS, APS_KMS_MODEL, [APS_REFERENCE[0], {"Name": "kms", "Operations": [], "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "alias"}], "ActionConditionKeys": ["kms:ViaService"]},
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}]}],
     "key alone"),
    (APS_KMS, APS_KMS_MODEL, [APS_REFERENCE[0], {"Name": "kms", "Operations": [], "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}]} for name in ("CreateGrant", "DescribeKey")]}],
     "does not give it"),
    # No operation taking the member the page names the key by.
    ({**APS_KMS, "keyMember": {**APS_KMS["keyMember"], "member": "KMS Key Id"}}, APS_KMS_MODEL, APS_REFERENCE,
     "no operation of botocore's model"),
])
def test_an_amp_page_the_generator_cannot_read_fails_rather_than_dropping_a_check(source, kms_model, documents,
                                                                                   message):
    with pytest.raises(ValueError, match=message):
        aps_forwarded(source=source, kms_model=kms_model, documents=documents)


APS_OWN_KMS_MODEL = {
    "operations": {**APS_KMS_MODEL["operations"],
                   "GenerateDataKey": {"input": {"shape": "GenerateDataKeyRequest"}},
                   "Decrypt": {"input": {"shape": "DecryptRequest"}}},
    "shapes": {**APS_KMS_MODEL["shapes"],
               "GenerateDataKeyRequest": {"members": {name: {"shape": "S"} for name in (
                   "KeyId", "KeySpec", "EncryptionContext")}},
               "DecryptRequest": {"members": {name: {"shape": "S"} for name in (
                   "KeyId", "EncryptionAlgorithm", "EncryptionContext")}}}}
APS_OWN = {**APS_KMS, "events": APS_KMS["events"] + [
    {"eventName": "Decrypt", "userIdentity": "AWSService", "invokedBy": "aps.amazonaws.com",
     "request": {"encryptionContext": {"aws:aps:arn": "workspace"}, "encryptionAlgorithm": "SYMMETRIC_DEFAULT"}}]}
APS_OWN_REFERENCE = [{**APS_REFERENCE[0], "Resources": [{"Name": "workspace"}, {"Name": "scraper"}]},
                     {**APS_REFERENCE[1], "Operations": [
                         {"Name": name, "AuthorizedActions": [{"Service": "kms", "Name": name}]}
                         for name in ("CreateGrant", "DescribeKey", "Decrypt", "GenerateDataKey")]}]


def aps_service_key_uses(source=APS_OWN, documents=APS_OWN_REFERENCE, kms_model=APS_OWN_KMS_MODEL):
    return r.aps_service_key_uses(documents, source, APS_MODEL, kms_model)


def test_amp_s_own_requests_to_kms_are_the_events_it_makes_as_itself_with_the_workspace_s_arn_as_their_context():
    found = aps_service_key_uses()
    # The events' order, AMP's own alone: CreateGrant and DescribeKey are the caller's.
    assert found == {"aps": [
        {"action": "kms:GenerateDataKey", "type": "key", "of": "workspace",
         "request": {"EncryptionContext": {"aws:aps:arn": "${Arn}"}, "KeySpec": "AES_256"}},
        {"action": "kms:Decrypt", "type": "key", "of": "workspace",
         "request": {"EncryptionAlgorithm": "SYMMETRIC_DEFAULT", "EncryptionContext": {"aws:aps:arn": "${Arn}"}}}]}
    document = anchored()
    document["serviceKeyUses"] = found
    assert r.validate(document, []) == []
    assert aps_service_key_uses(documents=APS_OWN_REFERENCE[1:]) == {}


def test_the_vendored_amp_page_gives_amp_s_own_requests_on_a_workspace_s_key():
    found = r.aps_service_key_uses(APS_OWN_REFERENCE, r.load_aps_kms_permissions(), APS_MODEL, APS_OWN_KMS_MODEL)
    assert [use["action"] for use in found["aps"]] == ["kms:GenerateDataKey", "kms:Decrypt"]
    assert all(use["of"] == "workspace" and use["request"]["EncryptionContext"] == {"aws:aps:arn": "${Arn}"}
               for use in found["aps"])


def _own_last(request):
    """APS_OWN with its last event, AMP's own Decrypt, sending `request`."""
    return {**APS_OWN, "events": APS_OWN["events"][:-1] + [{**APS_OWN["events"][-1], "request": request}]}


@pytest.mark.parametrize("source, documents, message", [
    # An event another service invokes than the rest, which aps_forwarded reads as AMP.
    ({**APS_OWN, "events": APS_OWN["events"][:-1] + [{**APS_OWN["events"][-1], "invokedBy": "eks.amazonaws.com"}]},
     APS_OWN_REFERENCE, "invoked by"),
    # An operation the reference authorizes with no action of the key policy's namespace, or with two.
    (APS_OWN, [APS_OWN_REFERENCE[0], {**APS_OWN_REFERENCE[1], "Operations": APS_OWN_REFERENCE[1]["Operations"][:2]}],
     "no one action of kms"),
    (APS_OWN, [APS_OWN_REFERENCE[0], {**APS_OWN_REFERENCE[1], "Operations": [
        {"Name": name, "AuthorizedActions": [{"Service": "kms", "Name": name}, {"Service": "kms", "Name": "Encrypt"}]}
        for name in ("Decrypt", "GenerateDataKey")]}], "no one action of kms"),
    # A key policy statement giving actions of two namespaces.
    ({**APS_OWN, "keyPolicy": {**APS_OWN["keyPolicy"], "actions": ["kms:Decrypt", "aps:QueryMetrics"]}},
     APS_OWN_REFERENCE, "not of the one namespace"),
    # An action the reference gives no one resource type.
    (APS_OWN, [APS_OWN_REFERENCE[0], {**APS_OWN_REFERENCE[1], "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}, {"Name": "alias"}]}
        for name in ("CreateGrant", "DescribeKey", "Decrypt", "GenerateDataKey")]}], "no one resource type"),
    # A map naming no resource type of AMP's, none, two, or two maps.
    (_own_last({"encryptionContext": {"aws:aps:arn": "domain"}}), APS_OWN_REFERENCE, "not one map"),
    (_own_last({}), APS_OWN_REFERENCE, "not one map"),
    (_own_last({"encryptionContext": {"aws:aps:arn": "workspace", "aws:aps:scraper": "scraper"}}), APS_OWN_REFERENCE,
     "not one map"),
    (_own_last({"encryptionContext": {"aws:aps:arn": "workspace"}, "tags": {"k": "workspace"}}), APS_OWN_REFERENCE,
     "not one map"),
    # A parameter botocore's request has no member for, the map's or another.
    (_own_last({"encryptionContext": {"aws:aps:arn": "workspace"}, "grantTokens": ["t"]}), APS_OWN_REFERENCE,
     "with grantTokens"),
    (_own_last({"context": {"aws:aps:arn": "workspace"}}), APS_OWN_REFERENCE, "with context"),
    # No request AMP makes as itself.
    ({**APS_OWN, "events": [event for event in APS_OWN["events"] if event["userIdentity"] != "AWSService"]},
     APS_OWN_REFERENCE, "as itself: its events changed"),
])
def test_an_amp_page_whose_own_requests_the_generator_cannot_read_fails_rather_than_dropping_a_check(source, documents,
                                                                                                   message):
    with pytest.raises(ValueError, match=message):
        aps_service_key_uses(source=source, documents=documents)


@pytest.mark.parametrize("section", [
    None, [], {"aps": []}, {"aps": [{"action": "kms:Decrypt"}]},
    {"aps": [{"action": "Decrypt", "type": "key", "of": "workspace", "request": {"C": {"k": "${Arn}"}}}]},
    {"aps": [{"action": "kms:Decrypt", "type": "", "of": "workspace", "request": {"C": {"k": "${Arn}"}}}]},
    {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "", "request": {"C": {"k": "${Arn}"}}}]},
    {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "workspace", "request": {"C": {"k": "arn"}}}]},
    # The placeholder in a member's name, which is never filled, beside another placeholder, or only in another.
    {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "workspace", "request": {"C": {"${Arn}": "x"}}}]},
    {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "workspace",
              "request": {"C": {"k": "${Arn}", "j": "${Region}"}}}]},
    {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "workspace", "request": {"C": {"k": "${Partition}"}}}]},
])
def test_a_document_whose_own_key_uses_are_missing_or_malformed_does_not_validate(section):
    document = anchored()
    if section is None:
        del document["serviceKeyUses"]
    else:
        document["serviceKeyUses"] = section
    assert any(problem.startswith("serviceKeyUses") for problem in r.validate(document, []))


@pytest.mark.parametrize("request_members", [{}, [], "GranteePrincipal", {"Granted Principal": "x"},
                                             {"GranteePrincipal": ""}, {"Operations": []}, {"Operations": [1]}])
def test_a_forwarded_request_whose_members_are_not_names_with_values_is_refused(request_members):
    document = anchored()
    document["forwarded"] = {"aps": {"CreateWorkspace": [
        {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "aps",
         "request": request_members}]}}
    assert any("forwarded aps:CreateWorkspace" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("use", [
    {"action": "s3:GetObject", "type": "object", "endpoint": "s3"},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "context": {**OBJECT_CONTEXT, "arn": "resource"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "unless": {"member": "includedData"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "unless": {"member": "includedData", "value": ""}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "unless": "METADATA_ONLY"},
    {"action": "kms:Decrypt", "type": "key"},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "viaService": "s3:ViaService"},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "source": False},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "member": "SSEKMSKeyId"},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "context": {**OBJECT_CONTEXT, "arn": "key"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "context": {"member": "EncryptionContext"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "context": {**OBJECT_CONTEXT, "key": "aws s3 arn"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "when": {"member": "WithDecryption", "value": "true"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "when": {"member": "WithDecryption"}},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3", "when": True},
    {"action": "kms:Decrypt", "type": "key", "endpoint": "s3",
     "context": {"member": "EncryptionContext", "key": "parameter_arn", "arn": "resource"}},
])
def test_a_forwarded_use_that_is_not_another_namespaces_action_on_a_type_is_refused(use):
    document = anchored()
    document["forwarded"] = {"s3": {"PutObject": [use]}}
    assert any("forwarded s3:PutObject" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("companion", [
    {"action": "s3:PutObjectAcl", "member": "ACL", "header": "x amz acl", "callerPolicyWhenChained": False},
    {"action": "s3:PutObjectAcl", "member": "ACL", "values": [], "callerPolicyWhenChained": False},
    {"action": "s3:PutObjectAcl", "member": "ACL", "values": "public-read", "callerPolicyWhenChained": False},
    {"action": "s3:PutObjectAcl", "member": "ACL", "source": False, "callerPolicyWhenChained": False},
    {"action": "s3:PutObjectAcl", "header": "x-amz-acl", "callerPolicyWhenChained": False},
])
def test_a_malformed_s3_companion_is_rejected(companion):
    document = anchored()
    document["companions"] = {"s3": {"PutObject": [companion]}}
    assert any("companions s3:PutObject" in problem for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# What a conditional request needs beside its operation's own action, and a delete's action on each entry
# --------------------------------------------------------------------------- #

WRITES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html"
DELETES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-deletes.html"
WRITES = ["PutObject", "CompleteMultipartUpload", "CopyObject"]
CONDITIONAL_REQUESTS = {
    "conditions": [
        {"page": WRITES_PAGE, "header": "If-None-Match", "actions": ["s3:PutObject"], "operations": WRITES,
         "sentence": "To perform conditional writes with the HTTP If-None-Match header you must have the s3:PutObject "
                     "permission."},
        {"page": WRITES_PAGE, "header": "If-Match", "actions": ["s3:PutObject", "s3:GetObject"], "operations": WRITES,
         "sentence": "To perform conditional writes with an HTTP If-Match header you must have the s3:PutObject and "
                     "s3:GetObject permissions."},
        {"page": DELETES_PAGE, "header": "If-Match", "value": "ETag", "actions": ["s3:DeleteObject", "s3:GetObject"],
         "operations": ["DeleteObject", "DeleteObjects"],
         "sentence": "To perform conditional deletes with the If-Match header with the ETag value, you must have the "
                     "s3:DeleteObject and s3:GetObject permissions."},
        {"page": DELETES_PAGE, "header": "If-Match", "value": "*", "actions": ["s3:DeleteObject"],
         "operations": ["DeleteObject", "DeleteObjects"],
         "sentence": "To perform conditional deletes with If-Match:*, you must have s3:DeleteObject permissions."}],
    "elements": [{"page": DELETES_PAGE, "operation": "DeleteObjects", "element": "ETag", "sentences": [
        "For conditionally deleting multiple objects using the DeleteObjects operation, you must provide the ETag "
        "value in the ETag element of the object in the XML request body."]}],
}
DELETE_SENTENCES = {
    "s3:DeleteObject": "Required if you want to remove an object without specifying versionId in the request.",
    "s3:DeleteObjectVersion": "Required if you want to remove a specific version of an object by specifying "
                              "versionId in the request.",
}
DELETES = {"section": "Object operations and permissions",
           "either": {"actions": ["s3:DeleteObject", "s3:DeleteObjectVersion"], "sentences": DELETE_SENTENCES}}
CONDITIONAL_PAGE = {**S3_PAGE, "DeleteObject": DELETES, "DeleteObjects": DELETES}
CONDITIONAL_DOCUMENT = {
    "Name": "s3",
    "Actions": [{"Name": "PutObject"}, {"Name": "GetObject"}, {"Name": "GetObjectVersion"},
                {"Name": "DeleteObject", "Resources": [{"Name": "accesspointobject"}, {"Name": "object"}]},
                {"Name": "DeleteObjectVersion", "Resources": [{"Name": "accesspointobject"}, {"Name": "object"}]}],
    "Operations": [],
}
CONDITIONAL_RENAMED = {"s3": {"CompleteMultipartUpload": "s3:PutObject", "CopyObject": "s3:PutObject"}}
CONDITIONAL_HEADERS = {
    **{operation: {"Bucket": None, "Key": None, "IfMatch": "If-Match", "IfNoneMatch": "If-None-Match"}
       for operation in WRITES},
    "DeleteObject": {"Bucket": None, "Key": None, "IfMatch": "If-Match", "VersionId": None},
    "DeleteObjects": {"Bucket": None, "Delete": None},
}
DELETE_ENTRIES = [("Delete", "Delete"), ("Delete.Objects", "ObjectIdentifierList"),
                  ("Delete.Objects[].Key", "ObjectKey"), ("Delete.Objects[].VersionId", "ObjectVersionId"),
                  ("Delete.Objects[].ETag", "ETag"), ("Delete.Quiet", "Quiet")]
CONDITIONAL_BODIES = {"DeleteObjects": DELETE_ENTRIES, "GetObject": []}
CONDITIONAL_REQUIRES = {"CompleteMultipartUpload": {"query": ["uploadId"]},
                        "CopyObject": {"headers": ["x-amz-copy-source"]}, "PutObject": {}}


def conditional_preconditions(source=CONDITIONAL_REQUESTS, renamed=None, headers=None, bodies=None, actions=None):
    document = {**CONDITIONAL_DOCUMENT, "Actions": actions or CONDITIONAL_DOCUMENT["Actions"]}
    return r.preconditions([document], source, CONDITIONAL_PAGE, CONDITIONAL_RENAMED if renamed is None else renamed,
                           CONDITIONAL_HEADERS if headers is None else headers,
                           CONDITIONAL_BODIES if bodies is None else bodies, CONDITIONAL_REQUIRES)


def test_a_conditional_request_needs_each_action_its_sentence_names_beside_the_one_its_operation_is_checked_as():
    # If-None-Match and If-Match:* name only the operation's own action, so they need nothing beside it; an ETag the
    # header's sentence for `*` names takes every value but that one. Each carries what botocore says the operation's
    # request requires, none where it requires nothing beside its path and body.
    write = {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match"}
    assert conditional_preconditions() == {"s3": {
        "CompleteMultipartUpload": [{**write, "requires": {"query": ["uploadId"]}}],
        "CopyObject": [{**write, "requires": {"headers": ["x-amz-copy-source"]}}],
        "DeleteObject": [{**write, "except": ["*"]}],
        "DeleteObjects": [{"action": "s3:GetObject", "member": "ETag", "entries": "Delete.Objects", "except": ["*"]}],
        "PutObject": [write]}}


def test_what_each_s3_request_requires_is_read_from_botocores_s3_model(tmp_path):
    directory = tmp_path / "s3" / "2006-03-01"
    directory.mkdir(parents=True)
    (directory / "service-2.json").write_text(json.dumps({
        "operations": {"CompleteMultipartUpload": {"input": {"shape": "CompleteMultipartUploadRequest"}},
                       "PutObject": {"input": {"shape": "PutObjectRequest"}}},
        "shapes": {"CompleteMultipartUploadRequest": {"required": ["Bucket", "Key", "UploadId"], "members": {
                       "Bucket": {"location": "uri", "locationName": "Bucket"},
                       "Key": {"location": "uri", "locationName": "Key"},
                       "UploadId": {"location": "querystring", "locationName": "uploadId"},
                       "IfMatch": {"location": "header", "locationName": "If-Match"}}},
                   "PutObjectRequest": {"required": ["Bucket", "Key"], "members": {
                       "Bucket": {"location": "uri", "locationName": "Bucket"},
                       "Key": {"location": "uri", "locationName": "Key"}}}}}), encoding="utf-8")
    assert r.s3_required_members(tmp_path) == {"CompleteMultipartUpload": {"query": ["uploadId"]}, "PutObject": {}}


@pytest.mark.parametrize("change", [
    # CopyObject checked as an action neither sentence names.
    {"renamed": {"s3": {"CompleteMultipartUpload": "s3:PutObject", "CopyObject": "s3:GetObject"}}},
    # A PutObject request botocore sends no If-Match header in.
    {"headers": {**CONDITIONAL_HEADERS, "PutObject": {"Bucket": None, "Key": None}}},
    # DeleteObjects' entries naming no ETag.
    {"bodies": {"DeleteObjects": [path for path in DELETE_ENTRIES if path[0] != "Delete.Objects[].ETag"]}},
    # An action the reference does not list.
    {"actions": [action for action in CONDITIONAL_DOCUMENT["Actions"] if action["Name"] != "GetObject"]},
    # A value named alone needing more than the operation's own action, which the file cannot say.
    {"source": {**CONDITIONAL_REQUESTS, "conditions": [
        {**CONDITIONAL_REQUESTS["conditions"][3], "actions": ["s3:DeleteObject", "s3:GetObject"]}]}},
])
def test_a_conditional_request_the_sources_do_not_settle_fails_the_generation(change):
    with pytest.raises(ValueError):
        conditional_preconditions(**change)


def test_a_reference_set_without_s3_gives_no_preconditions():
    assert r.preconditions([service("sqs", {})], CONDITIONAL_REQUESTS, CONDITIONAL_PAGE, {}, {}, {}, {}) == {}


def test_s3_with_no_conditional_request_pages_fails_the_generation():
    # Without the pages a conditional request would need nothing beside its own action.
    with pytest.raises(ValueError):
        r.preconditions([CONDITIONAL_DOCUMENT], None, CONDITIONAL_PAGE, {}, {}, {}, {})


def test_the_vendored_conditional_request_pages_are_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_s3_conditional_requests(tmp_path / "missing.json")


def test_a_delete_naming_its_versions_in_each_entry_is_checked_entry_by_entry_by_its_version_choice():
    versioned = {"s3": {"GetObject": {"parameter": "versionId", "without": "s3:GetObject",
                                      "with": "s3:GetObjectVersion"}}}
    assert r.s3_per_entry([CONDITIONAL_DOCUMENT], CONDITIONAL_PAGE, versioned, CONDITIONAL_BODIES) == {"s3": {
        "DeleteObjects": [{"action": "s3:DeleteObject", "type": "object",
                           "versioned": {"member": "VersionId", "with": "s3:DeleteObjectVersion"}}]}}
    # An entry whose key names none of the action's types.
    unkeyed = {"DeleteObjects": [path for path in DELETE_ENTRIES if path[0] != "Delete.Objects[].Key"]}
    with pytest.raises(ValueError):
        r.s3_per_entry([CONDITIONAL_DOCUMENT], CONDITIONAL_PAGE, versioned, unkeyed)


def test_a_built_document_carries_the_preconditions_and_per_entry_version_choice_and_validates():
    document = anchored()
    document["preconditions"] = conditional_preconditions()
    document["perEntry"] = {**document["perEntry"], **r.s3_per_entry(
        [CONDITIONAL_DOCUMENT], CONDITIONAL_PAGE, {}, CONDITIONAL_BODIES)}
    assert r.validate(document, []) == []


@pytest.mark.parametrize("precondition", [
    {"action": "s3:GetObject", "header": "If-Match"},
    {"action": "s3:GetObject", "member": "IfMatch"},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "entries": "Delete.Objects"},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If Match"},
    {"action": "s3:GetObject", "member": "ETag", "entries": "Delete.Objects[]"},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "except": []},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "except": "*"},
    {"action": "kms:Decrypt", "member": "IfMatch", "header": "If-Match"},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": {}},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": ["uploadId"]},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": {"query": []}},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": {"query": ["upload id"]}},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": {"headers": ["copy source"]}},
    {"action": "s3:GetObject", "member": "IfMatch", "header": "If-Match", "requires": {"body": ["Delete"]}},
])
def test_a_malformed_precondition_is_rejected(precondition):
    document = anchored()
    document["preconditions"] = {"s3": {"DeleteObject": [precondition]}}
    assert any("preconditions s3:DeleteObject" in problem for problem in r.validate(document, []))


@pytest.mark.parametrize("versioned", [
    "s3:DeleteObjectVersion",
    {"member": "VersionId"},
    {"member": "VersionId", "with": "kms:Decrypt"},
    {"member": "Version Id", "with": "s3:DeleteObjectVersion"},
])
def test_a_malformed_per_entry_version_choice_is_rejected(versioned):
    document = anchored()
    document["perEntry"] = {"s3": {"DeleteObjects": [{"action": "s3:DeleteObject", "type": "object",
                                                       "versioned": versioned}]}}
    assert any("perEntry s3:DeleteObjects" in problem for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# The actions a package manager's requests to a repository's endpoint are checked for
# --------------------------------------------------------------------------- #

REFERENCE_PAGE = "https://docs.aws.amazon.com/codeartifact/latest/ug/auth-and-access-control-permissions-reference.html"
REPOSITORY_ROW_ARN = "arn:aws:codeartifact:region-ID:account-ID:repository/my_domain/my_repo"


PACKAGE_ROW_ARN = ("arn:aws:codeartifact:region-ID:account-ID:package/my_domain/my_repo/package-format/namespace/"
                   "my_package")
PUBLISH_ROW = {"operation": "PublishPackageVersion",
               "permissions": [{"action": "codeartifact:PublishPackageVersion",
                                "sentences": ["Required to publish a package version to a repository."]}],
               "resources": [PACKAGE_ROW_ARN]}
METADATA_ROW = {"operation": "PutPackageMetadata",
                "permissions": [{"action": "codeartifact:PutPackageMetadata",
                                 "sentences": ["Required to publish Maven package versions to a repository, or to add "
                                               "or remove npm tags from npm package versions."]}],
                "resources": [PACKAGE_ROW_ARN]}
PACKAGE_FORMATS = {"codeartifact": ["npm", "pypi", "maven", "nuget", "generic", "ruby", "swift", "cargo"]}


def publishing(**changes) -> dict:
    """The repository policies page's publish permissions, as the fetcher copies them, with `changes`."""
    return {"sentence": "The codeartifact:PublishPackageVersion action is used to control permission to publish new "
                        "versions of a package. The resource used with this action must be a package.",
            "action": "codeartifact:PublishPackageVersion", "resource": "package",
            "formats": {"lead": "To grant permission to publish Maven and NuGet package versions, add the following "
                                "permissions in addition to codeartifact:PublishPackageVersion .",
                        "permissions": [
                            {"sentence": "NuGet: codeartifact:ReadFromRepository and specify the repository resource",
                             "format": "NuGet", "action": "codeartifact:ReadFromRepository",
                             "resource": "repository"},
                            {"sentence": "Maven: codeartifact:PutPackageMetadata", "format": "Maven",
                             "action": "codeartifact:PutPackageMetadata"}]}} | changes


def reference(*rows: dict, publish: dict | None = None) -> dict:
    """A vendored permissions reference giving `rows`, the read, publish and metadata rows unless given, and the
    repository policies page's publish permissions `publish`, as they stand unless given."""
    return {"_source": {"pages": ["copy", "policies", REFERENCE_PAGE]}, "publishPermissions": publish or publishing(),
            "permissionsReference": list(rows) or [
                {"operation": "CopyPackageVersions", "lead": "To copy package versions:",
                 "permissions": [{"action": "codeartifact:ReadFromRepository",
                                  "sentences": ["Required on the source repository."]}],
                 "resources": [REPOSITORY_ROW_ARN]},
                PUBLISH_ROW, METADATA_ROW,
                {"operation": "ReadFromRepository",
                 "permissions": [{"action": "codeartifact:ReadFromRepository",
                                  "sentences": ["Required to read from a repository using a package manager client."]}],
                 "resources": [REPOSITORY_ROW_ARN]}]}


READ_ROW = reference()["permissionsReference"][-1]


def test_a_package_managers_requests_are_checked_for_the_actions_the_pages_say_on_their_resource_types():
    assert r.package_endpoints([CODEARTIFACT_READ], reference(), PACKAGE_FORMATS) == {"codeartifact": {
        "read": [{"action": "codeartifact:ReadFromRepository", "resourceType": "repository"}],
        "publish": [{"action": "codeartifact:PublishPackageVersion", "resourceType": "package"}],
        "formatPublish": {"maven": [{"action": "codeartifact:PutPackageMetadata", "resourceType": "package"}],
                          "nuget": [{"action": "codeartifact:ReadFromRepository", "resourceType": "repository"}]},
        "tagChange": {"npm": [{"action": "codeartifact:PutPackageMetadata", "resourceType": "package"}]}}}


def test_a_reference_of_other_namespaces_gives_no_package_endpoint():
    assert r.package_endpoints([STS_BEARER], reference(), PACKAGE_FORMATS) == {}


def test_the_package_formats_are_botocores():
    assert {"maven", "npm", "nuget", "pypi", "cargo"} <= set(r.package_formats("codeartifact"))


def test_the_vendored_permissions_are_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_codeartifact_permissions(tmp_path / "codeartifact-permissions.json")


@pytest.mark.parametrize("documents, source, message", [
    ([CODEARTIFACT_READ], reference({"operation": "ReadFromRepository", "permissions": [
        {"action": "codeartifact:ReadFromRepository", "sentences": ["Required to read packages."]}],
        "resources": [REPOSITORY_ROW_ARN]}), "says no action is required to read"),
    ([{**CODEARTIFACT_READ, "Actions": []}], reference(), "does not list"),
    ([{**CODEARTIFACT_READ, "Actions": [{"Name": "ReadFromRepository", "Resources": []}]}], reference(),
     "0 resource types"),
    ([{**CODEARTIFACT_READ, "Actions": [{"Name": "ReadFromRepository",
                                         "Resources": [{"Name": "repository"}, {"Name": "domain"}]}]}],
     reference(), "2 resource types"),
    ([{**CODEARTIFACT_READ, "Resources": [{"Name": "repository", "ARNFormats": [
        "arn:${Partition}:codeartifact:${Region}:${Account}:repo/${DomainName}/${RepositoryName}"]}]}],
     reference(), "do not name"),
    # The same prefix, with a segment the guide's resource does not carry.
    ([{**CODEARTIFACT_READ, "Resources": [{"Name": "repository", "ARNFormats": [
        "arn:${Partition}:codeartifact:${Region}:${Account}:repository/${DomainName}/${RepositoryName}/${Format}"]}]}],
     reference(), "do not name"),
    ([{**CODEARTIFACT_READ, "Resources": []}], reference(), "do not name"),
])
def test_a_package_endpoint_the_pages_no_longer_say_one_thing_of_fails_the_generation(documents, source, message):
    with pytest.raises(ValueError, match=message):
        r.package_endpoints(documents, source, PACKAGE_FORMATS)


@pytest.mark.parametrize("source, message", [
    (reference(METADATA_ROW, READ_ROW), "is required to publish no package version"),
    (reference(publish=publishing(resource="repository")), "is checked on a repository, but the reference gives it "
                                                            "package"),
    (reference(publish=publishing(formats={**publishing()["formats"], "lead": "To grant permission to publish Maven "
               "and NuGet package versions, add the following permissions in addition to codeartifact:CopyPackageVersions ."
               })), "not in addition to codeartifact:PublishPackageVersion"),
    (reference(publish=publishing(formats={**publishing()["formats"],
                                           "permissions": publishing()["formats"]["permissions"][1:]})),
     "leads the permissions of the formats"),
    (reference(publish=publishing(formats={"lead": publishing()["formats"]["lead"].replace("Maven", "Gradle"),
                                           "permissions": publishing()["formats"]["permissions"]})),
     "names the package format Gradle"),
    (reference(publish=publishing(formats={**publishing()["formats"], "permissions": [
        {**publishing()["formats"]["permissions"][0], "resource": "domain"},
        publishing()["formats"]["permissions"][1]]})), "on domain, but the reference gives it"),
    (reference(publish=publishing(formats={**publishing()["formats"], "permissions": [
        {**publishing()["formats"]["permissions"][0], "action": "sts:GetServiceBearerToken"},
        publishing()["formats"]["permissions"][1]]})), "another namespace"),
    (reference(PUBLISH_ROW, {**METADATA_ROW, "permissions": [{**METADATA_ROW["permissions"][0], "sentences": [
        METADATA_ROW["permissions"][0]["sentences"][0].replace("publish Maven", "publish Swift")]}]}, READ_ROW),
     "is required to publish Swift package versions, which policies does not say"),
    (reference(PUBLISH_ROW, READ_ROW), "no action is required to add or remove a format's tags"),
    (reference(PUBLISH_ROW, {**METADATA_ROW, "resources": [REPOSITORY_ROW_ARN]}, READ_ROW), "do not name"),
])
def test_a_publish_the_pages_no_longer_say_one_thing_of_fails_the_generation(source, message):
    with pytest.raises(ValueError, match=message):
        r.package_endpoints([CODEARTIFACT_READ], source, PACKAGE_FORMATS)


VALID_ENDPOINTS = r.package_endpoints([CODEARTIFACT_READ], reference(), PACKAGE_FORMATS)["codeartifact"]


@pytest.mark.parametrize("endpoints", [
    None,
    {},
    {"codeartifact": {}},
    {"codeartifact": {**VALID_ENDPOINTS, "read": []}},
    {"codeartifact": {**VALID_ENDPOINTS, "read": [{"action": "codeartifact:ReadFromRepository"}]}},
    {"codeartifact": {**VALID_ENDPOINTS, "read": [{"action": "sts:GetServiceBearerToken",
                                                   "resourceType": "repository"}]}},
    {"codeartifact": {**VALID_ENDPOINTS, "read": [{"action": "codeartifact:ReadFromRepository",
                                                   "resourceType": ""}]}},
    {"codeartifact": {**VALID_ENDPOINTS, "read": VALID_ENDPOINTS["read"] * 2}},
    {"codeartifact": {**VALID_ENDPOINTS, "publish": []}},
    {"codeartifact": {key: value for key, value in VALID_ENDPOINTS.items() if key != "tagChange"}},
    {"codeartifact": {**VALID_ENDPOINTS, "extra": {}}},
    {"codeartifact": {**VALID_ENDPOINTS, "formatPublish": dict(reversed(VALID_ENDPOINTS["formatPublish"].items()))}},
    {"codeartifact": {**VALID_ENDPOINTS, "formatPublish": {"Maven": VALID_ENDPOINTS["formatPublish"]["maven"]}}},
    {"codeartifact": {**VALID_ENDPOINTS, "tagChange": {"npm": []}}},
    {"codeartifact": {**VALID_ENDPOINTS, "tagChange": [VALID_ENDPOINTS["tagChange"]["npm"]]}},
    {"sts": {**VALID_ENDPOINTS},
     "codeartifact": VALID_ENDPOINTS},
])
def test_a_malformed_package_endpoint_section_is_rejected(endpoints):
    document = anchored()
    document["packageEndpoints"] = endpoints
    assert any(problem.startswith("packageEndpoints is not") for problem in r.validate(document, []))


# What the Amazon Bedrock user guide's reranking permissions page and the API reference give, as
# fetch_bedrock_reranking_permissions.py vendors them.
RERANKED = "rerankingConfiguration.bedrockRerankingConfiguration.modelConfiguration.modelArn"
KB = "retrieveAndGenerateConfiguration.knowledgeBaseConfiguration"
VECTOR_RERANKED = f"{KB}.retrievalConfiguration.vectorSearchConfiguration.{RERANKED}"
GENERATING = f"{KB}.modelArn"
INVOKE_RERANKING = {"action": "bedrock:InvokeModel", "permission": "bedrock:InvokeModel, optionally scoped to the "
                    "reranking models", "models": ["reranking"]}


def reranking_source(invoke_models: list[str] | None = None) -> dict:
    return {"uses": [
        {"useCase": "Use reranking independently", "operation": "Rerank",
         "user": [{"action": "bedrock:Rerank", "permission": "bedrock:Rerank"}, INVOKE_RERANKING], "serviceRole": []},
        {"useCase": "Use reranking in a Retrieve workflow", "operation": "Retrieve",
         "user": [{"action": "bedrock:Retrieve", "permission": "bedrock:Retrieve"}],
         "serviceRole": [{"action": "bedrock:Rerank", "permission": "bedrock:Rerank"}, INVOKE_RERANKING]},
        {"useCase": "Use reranking in a RetrieveAndGenerate workflow", "operation": "RetrieveAndGenerate",
         "user": [{"action": "bedrock:RetrieveAndGenerate", "permission": "bedrock:RetrieveAndGenerate"},
                  {"action": "bedrock:Rerank", "permission": "bedrock:Rerank"},
                  {"action": "bedrock:InvokeModel", "permission": "bedrock:InvokeModel, optionally scoped to ...",
                   "models": invoke_models or ["reranking", "generating"]}],
         "serviceRole": []}],
        "members": [
            {"operation": "Rerank", "path": RERANKED, "model": "reranking",
             "sentence": "The ARN of the reranker model."},
            {"operation": "RetrieveAndGenerate", "path": GENERATING, "model": "generating",
             "sentence": "The ARN of the foundation model or inference profile used to generate a response."},
            {"operation": "RetrieveAndGenerate", "path": VECTOR_RERANKED, "model": "reranking",
             "sentence": "The ARN of the reranker model to use."},
            {"operation": "RetrieveAndGenerateStream", "path": GENERATING, "model": "generating",
             "sentence": "The ARN of the foundation model or inference profile used to generate a response."},
            {"operation": "RetrieveAndGenerateStream", "path": VECTOR_RERANKED, "model": "reranking",
             "sentence": "The ARN of the reranker model to use."}]}


def bedrock_runtime(invoke_types: list[str] | None = None) -> dict:
    """Bedrock's reference document: the agent runtime's operations, each authorized as one action and listed for one
    client, and the actions, InvokeModel on two model types."""
    operations = {"Rerank": "Rerank", "Retrieve": "Retrieve", "RetrieveAndGenerate": "RetrieveAndGenerate",
                  "RetrieveAndGenerateStream": "RetrieveAndGenerate"}
    return {"Name": "bedrock",
            "Operations": [{"Name": name, "AuthorizedActions": [{"Service": "bedrock", "Name": action}],
                            "SDK": [{"Name": "bedrock-agent-runtime"}]} for name, action in operations.items()],
            "Actions": [{"Name": "Rerank"}, {"Name": "Retrieve", "Resources": [{"Name": "knowledge-base"}]},
                        {"Name": "RetrieveAndGenerate"},
                        {"Name": "InvokeModel", "Resources": [{"Name": kind} for kind in (
                            ["foundation-model", "inference-profile"] if invoke_types is None else invoke_types)]}]}


def structure(**members: str) -> dict:
    return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}


def runtime_model() -> dict:
    """botocore's agent runtime client, its requests holding each model's ARN where the API reference says."""
    shapes = {"Arn": {"type": "string"},
              "ModelConfiguration": structure(modelArn="Arn"),
              "BedrockReranking": structure(modelConfiguration="ModelConfiguration"),
              "Reranking": structure(bedrockRerankingConfiguration="BedrockReranking"),
              "VectorSearch": structure(rerankingConfiguration="Reranking"),
              "Retrieval": structure(vectorSearchConfiguration="VectorSearch"),
              "KnowledgeBase": structure(modelArn="Arn", retrievalConfiguration="Retrieval"),
              "RetrieveAndGenerateConfiguration": structure(knowledgeBaseConfiguration="KnowledgeBase"),
              "RerankRequest": structure(rerankingConfiguration="Reranking"),
              "RetrieveAndGenerateRequest": structure(
                  retrieveAndGenerateConfiguration="RetrieveAndGenerateConfiguration"),
              "RetrieveRequest": structure()}
    return {"operations": {"Rerank": {"input": {"shape": "RerankRequest"}},
                           "Retrieve": {"input": {"shape": "RetrieveRequest"}},
                           "RetrieveAndGenerate": {"input": {"shape": "RetrieveAndGenerateRequest"}},
                           "RetrieveAndGenerateStream": {"input": {"shape": "RetrieveAndGenerateRequest"}}},
            "shapes": shapes}


def test_a_request_naming_a_reranker_model_needs_the_other_actions_its_use_gives_the_user():
    found = r.bedrock_reranking_companions([bedrock_runtime()], reranking_source(),
                                           {"bedrock-agent-runtime": runtime_model()})["bedrock"]
    types = ["foundation-model", "inference-profile"]
    assert found["Rerank"] == [{"action": "bedrock:InvokeModel", "member": RERANKED, "on": [RERANKED],
                                "types": types, "callerPolicyWhenChained": False}]
    # bedrock:Rerank, which the reference gives no resource type, on *; InvokeModel on both models the request names.
    for operation in ("RetrieveAndGenerate", "RetrieveAndGenerateStream"):
        assert found[operation] == [
            {"action": "bedrock:Rerank", "member": VECTOR_RERANKED, "anyResource": True, "keys": {},
             "callerPolicyWhenChained": False},
            {"action": "bedrock:InvokeModel", "member": VECTOR_RERANKED, "on": sorted([GENERATING, VECTOR_RERANKED]),
             "types": types, "callerPolicyWhenChained": False}]
    # The service role's permissions of a Retrieve are not its caller's.
    assert "Retrieve" not in found
    document = anchored()
    document["companions"] = {"bedrock": found}
    assert r.validate(document, []) == []
    assert r.bedrock_reranking_companions([bedrock_runtime()], None) == {}


@pytest.mark.parametrize("documents, source, model, message", [
    ([bedrock_runtime([])], reranking_source(), runtime_model(), "but the reference gives it the resource types"),
    ([bedrock_runtime()], reranking_source(["reranking", "embedding"]), runtime_model(), "names no such model"),
    ([{**bedrock_runtime(), "Operations": [operation for operation in bedrock_runtime()["Operations"]
                                           if operation["Name"] != "Rerank"]}],
     reranking_source(), runtime_model(), "does not authorize as bedrock:Rerank alone"),
    ([bedrock_runtime()], {**reranking_source(), "members": reranking_source()["members"][1:]}, runtime_model(),
     "names no reranker model"),
    ([bedrock_runtime()], reranking_source(), {**runtime_model(), "shapes": {
        **runtime_model()["shapes"], "ModelConfiguration": structure(modelId="Arn")}}, "no string member"),
    ([{**bedrock_runtime(), "Actions": [action for action in bedrock_runtime()["Actions"]
                                        if action["Name"] != "InvokeModel"]}],
     reranking_source(), runtime_model(), "does not list"),
])
def test_reranking_permissions_the_reference_or_botocore_do_not_bear_out_fail_the_generation(documents, source, model,
                                                                                            message):
    with pytest.raises(ValueError, match=message):
        r.bedrock_reranking_companions(documents, source, {"bedrock-agent-runtime": model})


# What the Amazon Bedrock user guide and API reference give of invoking a prompt, as
# fetch_bedrock_prompt_permissions.py vendors them.
PROMPT_MEMBER = "If you use a prompt created through Prompt management, specify the ARN of the prompt version."


def prompt_source(members: list[dict] | None = None) -> dict:
    return {"action": {"action": "bedrock:RenderPrompt",
                       "sentence": "bedrock:RenderPrompt \u2013 Required to invoke a prompt from Prompt management."},
            "renders": {"sentence": "RenderPrompt is a permission-only action that renders prompts, ...",
                        "operations": RENDERING},
            "members": [{"operation": name, "path": "/modelId", "sentence": PROMPT_MEMBER} for name in RENDERING]
            if members is None else members}


def prompt_runtime_model(label: str = "modelId", location: str = "uri") -> dict:
    """botocore's runtime client, each request giving the label of its URI the API reference says takes a prompt's ARN a
    string member."""
    suffixes = {"Converse": "converse", "ConverseStream": "converse-stream", "InvokeModel": "invoke",
                "InvokeModelWithResponseStream": "invoke-with-response-stream"}
    return {"operations": {name: {"http": {"requestUri": f"/model/{{{label}}}/{suffix}"},
                                  "input": {"shape": f"{name}Request"}} for name, suffix in suffixes.items()},
            "shapes": {"ModelId": {"type": "string"},
                       **{f"{name}Request": {"type": "structure", "members": {"modelId": {
                           "shape": "ModelId", "location": location, "locationName": "modelId"}}}
                          for name in suffixes}}}


def test_a_request_naming_a_prompt_needs_rendering_it():
    found = r.bedrock_prompt_companions([BEDROCK_ANCHOR], prompt_source(),
                                        {"bedrock-runtime": prompt_runtime_model()})["bedrock"]
    assert sorted(found) == RENDERING
    for operation in RENDERING:
        assert found[operation] == [{"action": "bedrock:RenderPrompt", "member": "/modelId", "on": ["/modelId"],
                                     "types": PROMPT_TYPES, "callerPolicyWhenChained": False}]
    document = anchored()
    document["companions"] = {"bedrock": found}
    assert r.validate(document, []) == []
    assert r.bedrock_prompt_companions([BEDROCK_ANCHOR], None) == {}


def bedrock_actions(without: str | None = None, **resources: list[str]) -> dict:
    """Bedrock's anchor with the action `without` left out, and each action named given those resource types."""
    return {**BEDROCK_ANCHOR, "Actions": [
        {**action, **({"Resources": [{"Name": kind} for kind in resources[action["Name"]]]}
                      if action["Name"] in resources else {})}
        for action in BEDROCK_ANCHOR["Actions"] if action["Name"] != without]}


CLUSTER_DOCUMENTATION = (
    "<p>Creates a cluster.</p> <p> <b>Required permissions</b> </p> <dl> <dt>dsql:CreateCluster</dt> <dd> <p>Required "
    "to create a cluster.</p> </dd> <dt>dsql:PutMultiRegionProperties</dt> <dd> <p>Permission to configure "
    "multi-Region properties for a cluster.</p> </dd> <dt>dsql:AddPeerCluster</dt> <dd> <p>When specifying "
    "<code>multiRegionProperties.clusters</code>, permission to add peer clusters.</p> <p>Resources:</p> <ul> <li> "
    "<p>Local cluster: <code>arn:aws:dsql:region:account-id:cluster/*</code> </p> </li> <li> <p>Each peer cluster: "
    "exact ARN of each specified peer cluster</p> </li> </ul> </dd> <dt>dsql:PutWitnessRegion</dt> <dd> <p>When "
    "specifying <code>multiRegionProperties.witnessRegion</code>, permission to set a witness Region.</p> </dd> </dl>")


def cluster_document(*extra: str, documentation: str = CLUSTER_DOCUMENTATION) -> tuple[dict, dict]:
    """Aurora DSQL's reference listing CreateCluster as authorized by its own action and `extra`, each acting on a
    cluster, and botocore's model of its client documenting the operation as `documentation` says."""
    document = {"Name": "dsql", "Operations": [{"Name": "CreateCluster", "SDK": [{"Name": "dsql"}],
                                                "AuthorizedActions": [{"Service": "dsql", "Name": name}
                                                                      for name in ("CreateCluster", *extra)]}],
        "Actions": [{"Name": name, "Resources": [{"Name": "Cluster"}]} for name in ("CreateCluster", *extra)]}
    model = {"operations": {"CreateCluster": {"input": {"shape": "CreateClusterInput"},
                                              "documentation": documentation}},
             "shapes": {"CreateClusterInput": {"type": "structure", "members": {
                 "multiRegionProperties": {"shape": "MultiRegionProperties"}}},
                 "MultiRegionProperties": {"type": "structure", "members": {
                     "witnessRegion": {"shape": "Region"}, "clusters": {"shape": "ClusterArnList"}}},
                 "Region": {"type": "string"}, "ClusterArn": {"type": "string"},
                 "ClusterArnList": {"type": "list", "member": {"shape": "ClusterArn"}}}}
    return document, {"dsql": model}


def test_botocore_documentation_needing_an_action_for_a_member_gives_it_where_the_request_gives_the_member():
    document, models = cluster_document("AddPeerCluster", "PutWitnessRegion", "PutMultiRegionProperties")
    peers = "multiRegionProperties.clusters.*"
    found = r.documented_companions([document], models)
    assert found == {"dsql": {"CreateCluster": [
        {"action": "dsql:AddPeerCluster", "member": peers, "types": ["Cluster"], "callerPolicyWhenChained": False},
        {"action": "dsql:AddPeerCluster", "member": peers, "on": [peers], "types": ["Cluster"],
         "callerPolicyWhenChained": False},
        {"action": "dsql:PutMultiRegionProperties", "member": peers, "types": ["Cluster"],
         "callerPolicyWhenChained": False},
        {"action": "dsql:PutMultiRegionProperties", "member": "multiRegionProperties.witnessRegion",
         "types": ["Cluster"], "callerPolicyWhenChained": False},
        {"action": "dsql:PutWitnessRegion", "member": "multiRegionProperties.witnessRegion", "types": ["Cluster"],
         "callerPolicyWhenChained": False}]}}
    built = anchored()
    built["companions"] = found
    assert r.validate(built, []) == []
    # A sentence needing the action for each thing a member lists gives it too, and one another reading gives the
    # operation is left to it.
    listed = ("<p>Updates a cluster.</p> <important> <p>When you list peer clusters in "
              "<code>multiRegionProperties.clusters</code>, you need dsql:AddPeerCluster for every peer cluster in "
              "your request.</p> </important>")
    document, models = cluster_document("AddPeerCluster", documentation=listed)
    assert r.documented_companions([document], models)["dsql"]["CreateCluster"][1]["on"] == [peers]
    assert r.documented_companions([document], models, {"dsql": {"CreateCluster": [
        {"action": "dsql:AddPeerCluster"}]}}) == {}


def test_an_entry_of_the_required_permissions_says_in_a_sentence_or_in_its_words_which_member_it_is_for():
    entry = "<dt>dsql:PutWitnessRegion</dt> <dd> <p>{}</p> <p>Resources: <code>{}</code> </p> </dd>".format
    local = "arn:aws:dsql:region:account-id:cluster/*"

    def read(text: str, resource: str = local) -> dict:
        document, models = cluster_document("PutWitnessRegion", documentation=entry(text, resource))
        return r.documented_companions([document], models)

    witness = {"dsql": {"CreateCluster": [{"action": "dsql:PutWitnessRegion", "types": ["Cluster"],
                                           "member": "multiRegionProperties.witnessRegion",
                                           "callerPolicyWhenChained": False}]}}
    assert read("Permission to set a witness Region.") == witness
    assert read("With this permission, you can set it. You need this permission when you specify "
                "<code>multiRegionProperties.witnessRegion</code>.") == witness
    # Words that no member is named as, and a thing the request names by its ID or its ARN, say nothing.
    assert read("Permission to retrieve cluster information.") == {}
    assert read("You need this permission when you specify <code>multiRegionProperties.witnessRegion</code>.",
                "</code>exact ARN of the source cluster<code>") == {}
    with pytest.raises(ValueError, match="for source, which its request does not hold as one member"):
        read("You need this permission when you specify <code>source</code>.")


def test_an_entry_for_what_a_list_of_the_request_omits_asks_for_it_on_what_the_resource_holds():
    peers = "multiRegionProperties.clusters"
    entry = ("<dt>dsql:RemovePeerCluster</dt> <dd> <p>Permission to remove peer clusters. When you list peer clusters "
             "in <code>{}</code>, you need this permission for each current peer cluster that your list omits.</p> "
             "</dd>").format
    document, models = cluster_document("RemovePeerCluster", documentation=entry(peers))
    companion = {"action": "dsql:RemovePeerCluster", "member": peers, "held": peers, "types": ["Cluster"],
                 "callerPolicyWhenChained": False}
    found = r.documented_companions([document], models)
    assert found == {"dsql": {"CreateCluster": [companion]}}
    built = anchored()
    built["companions"] = found
    assert r.validate(built, []) == []
    for broken in ({"held": "multiRegionProperties.peers"}, {"member": peers + ".*", "held": peers + ".*"},
                   {"types": []}):
        assert not r._companion_source_holds("dsql", {**companion, **broken}), broken
    document, models = cluster_document("RemovePeerCluster", documentation=entry("multiRegionProperties.peers"))
    with pytest.raises(ValueError, match="which its request does not hold as a list of ARNs"):
        r.documented_companions([document], models)


def test_words_after_the_verb_of_a_required_permission_name_the_member_it_is_needed_for():
    document = {"Name": "elasticache", "Operations": [{"Name": "DeleteReplicationGroup", "SDK": [
        {"Name": "elasticache"}], "AuthorizedActions": [{"Service": "elasticache", "Name": "DeleteReplicationGroup"},
                                                        {"Service": "elasticache", "Name": "CreateSnapshot"}]}],
                "Actions": [{"Name": "DeleteReplicationGroup", "Resources": [{"Name": "replicationgroup"}]},
                            {"Name": "CreateSnapshot", "Resources": [{"Name": "replicationgroup"},
                                                                     {"Name": "cluster"}]}]}
    model = {"operations": {"DeleteReplicationGroup": {
        "input": {"shape": "DeleteReplicationGroupMessage"},
        "documentation": "<p>Deletes a group.</p> <note> <p>CreateSnapshot permission is required to create a final "
                         "snapshot. Without this permission, the API call will fail.</p> </note>"}},
        "shapes": {"String": {"type": "string"}, "DeleteReplicationGroupMessage": {"type": "structure", "members": {
            "ReplicationGroupId": {"shape": "String"}, "FinalSnapshotIdentifier": {"shape": "String"}}}}}
    assert r.documented_companions([document], {"elasticache": model}) == {"elasticache": {"DeleteReplicationGroup": [
        {"action": "elasticache:CreateSnapshot", "member": "FinalSnapshotIdentifier", "types": ["replicationgroup"],
         "callerPolicyWhenChained": False}]}}


NAMES_DOCUMENTATION = (
    "<p>The names of the contact attributes to return.</p> <p>A request that specifies one or more names also requires "
    "permission for <code>ses:GetContact</code> on the contact list, in addition to <code>ses:ListContacts</code>. "
    "Without that permission, the request fails with an <code>AccessDeniedException</code>.</p>")
FILTER_DOCUMENTATION = (
    "<p>This filter selects contacts by their attribute values. A <code>ListContacts</code> request that contains this "
    "filter therefore also requires permission for <code>ses:GetContact</code> on the contact list, in addition to "
    "<code>ses:ListContacts</code>.</p>")


def contacts_document(names: str = NAMES_DOCUMENTATION, listed: tuple[str, ...] = ("ListContacts", "GetContact"),
                      kind: str = "contact-list") -> tuple[dict, dict]:
    """SES's reference listing ListContacts as authorized by `listed`, its other action on `kind`, and botocore's v2
    model of its request, whose names are documented as `names` says, holding a filter that holds itself."""
    document = {"Name": "ses", "Operations": [{"Name": "ListContacts", "SDK": [{"Name": "sesv2"}],
                                               "AuthorizedActions": [{"Service": "ses", "Name": name}
                                                                     for name in listed]}],
                "Actions": [{"Name": "ListContacts", "Resources": [{"Name": "contact-list"}]},
                            {"Name": "GetContact", "Resources": [{"Name": kind}]}]}
    model = {"operations": {"ListContacts": {"input": {"shape": "ListContactsRequest"}}}, "shapes": {
        "String": {"type": "string"}, "Names": {"type": "list", "member": {"shape": "String"}},
        "ListContactsRequest": {"type": "structure", "members": {
            "ContactListName": {"shape": "String", "location": "uri", "documentation": names},
            "Filter": {"shape": "ListContactsFilter", "documentation": "<p>A filter.</p>"},
            "AttributesToGet": {"shape": "Names", "documentation": names}}},
        "ListContactsFilter": {"type": "structure", "members": {
            "FilteredStatus": {"shape": "String"},
            "AttributeFilter": {"shape": "AttributeFilter", "documentation": FILTER_DOCUMENTATION}}},
        "AttributeFilter": {"type": "structure", "members": {
            "LogicalOperator": {"shape": "String"}, "Nested": {"shape": "AttributeFilter"}}}}}
    return document, {"sesv2": model}


def test_a_member_documented_as_also_requiring_a_permission_needs_it_where_the_request_gives_the_member():
    document, models = contacts_document()
    needed = [{"action": "ses:GetContact", "member": member, "types": ["contact-list"],
               "callerPolicyWhenChained": False} for member in ("AttributesToGet.*", "Filter.AttributeFilter.*")]
    assert r.documented_member_companions([document], models) == {"ses": {"ListContacts": needed}}
    assert r.companions([document], None, models=models) == {"ses": {"ListContacts": needed}}
    built = anchored()
    built["companions"] = {"ses": {"ListContacts": needed}}
    assert r.validate(built, []) == []
    assert json.loads(r.OUTPUT.read_text())["companions"]["ses"]["ListContacts"] == needed
    # One another reading gives the operation is left to it.
    assert r.documented_member_companions([document], models, {"ses": {"ListContacts": [
        {"action": "ses:GetContact"}]}}) == {}


def test_a_member_documented_for_another_operation_gives_this_one_nothing():
    document, models = contacts_document(NAMES_DOCUMENTATION.replace("ses:ListContacts", "ses:ListContactLists"))
    assert [companion["member"] for companion in r.documented_member_companions([document], models)["ses"][
        "ListContacts"]] == ["Filter.AttributeFilter.*"]


@pytest.mark.parametrize("changed, message", [
    ({"listed": ("ListContacts",)}, "which the reference does not list for the operation"),
    ({"kind": "identity"}, "on the contact list, which is no type the reference gives both"),
])
def test_a_member_documented_as_requiring_what_the_reference_does_not_give_fails_the_generation(changed, message):
    document, models = contacts_document(**changed)
    with pytest.raises(ValueError, match=message):
        r.documented_member_companions([document], models)


def deployment_document(members: dict[str, dict], other: str = "UpdateDeploymentGroup",
                        kinds: tuple[str, ...] = ("deploymentgroup",), own: tuple[str, ...] = ("deploymentgroup",),
                        tagging: bool = False) -> tuple[dict, dict]:
    """CodeDeploy's reference listing CreateDeployment, on the types `own`, as authorized by `other` too, on the types
    `kinds`, and botocore's model of its request, holding `members`."""
    document = {"Name": "codedeploy", "Operations": [{"Name": "CreateDeployment", "SDK": [{"Name": "codedeploy"}],
                                                      "AuthorizedActions": [{"Service": "codedeploy", "Name": name}
                                                                            for name in ("CreateDeployment", other)]}],
                "Actions": [{"Name": "CreateDeployment", "Resources": [{"Name": kind} for kind in own]},
                            {"Name": other, "Resources": [{"Name": kind} for kind in kinds],
                             "Annotations": {"Properties": {"IsTaggingOnly": tagging}}}]}
    model = {"operations": {"CreateDeployment": {"input": {"shape": "CreateDeploymentInput"}}}, "shapes": {
        "Boolean": {"type": "boolean"}, "String": {"type": "string"},
        "Priority": {"type": "string", "enum": ["NORMAL", "EXPEDITED"]},
        "Alarms": {"type": "structure", "members": {"enabled": {"shape": "Boolean", **members.pop("enabled", {})}}},
        "CreateDeploymentInput": {"type": "structure", "members": {"applicationName": {"shape": "String"}, **members}}}}
    return document, {"codedeploy": model}


ALARMS_DOCUMENTATION = (
    "<p>Overrides the alarms of the deployment group.</p> <note> <p>If you specify an "
    "<code>overrideAlarmConfiguration</code>, you need the <code>UpdateDeploymentGroup</code> IAM permission when "
    "calling <code>CreateDeployment</code>.</p> </note>")
PRIORITY_DOCUMENTATION = (
    "<p>To create an <code>EXPEDITED</code> deployment on any deployment group, you need permission for "
    "<code>codedeploy:StopDeployment</code> on that deployment group, because an expedited deployment can stop a "
    "waiting deployment.</p>")


def member_needs(members: dict[str, dict], **changed) -> list[dict]:
    """What `member_permission_companions` gives CreateDeployment whose request holds `members`."""
    document, models = deployment_document(members, **changed)
    found = r.member_permission_companions([document], models)
    assert r.companions([document], None, models=models) == found
    built = anchored()
    built["companions"] = found
    assert r.validate(built, []) == []
    return found.get("codedeploy", {}).get("CreateDeployment", [])


def test_a_member_documented_as_needing_a_permission_needs_it_where_the_request_gives_the_member():
    override = {"shape": "Alarms", "documentation": ALARMS_DOCUMENTATION}
    needed = {"action": "codedeploy:UpdateDeploymentGroup", "member": "overrideAlarmConfiguration",
              "types": ["deploymentgroup"], "callerPolicyWhenChained": False}
    # By its name alone: an override of nothing but a list, or of nothing, is given as well.
    assert member_needs({"overrideAlarmConfiguration": override}) == [needed]
    # The structure documented so is another member's too, which the sentence says nothing of.
    assert member_needs({"alarms": override}) == []
    # Nor does one say anything that the reference does not list, or lists as tagging, which another table checks.
    assert member_needs({"overrideAlarmConfiguration": override}, other="StopDeployment") == []
    assert member_needs({"overrideAlarmConfiguration": override}, tagging=True) == []
    # An action of types the operation's own is given none of acts on nothing the request names.
    assert member_needs({"overrideAlarmConfiguration": override}, kinds=("application",)) == []
    # One another reading gives the operation is left to it.
    document, models = deployment_document({"overrideAlarmConfiguration": override})
    assert r.member_permission_companions([document], models, {"codedeploy": {"CreateDeployment": [needed]}}) == {}
    # A structure within a structure of the request has no reading that tells whether it is given.
    models["codedeploy"]["shapes"]["Overrides"] = {"type": "structure",
                                                   "members": {"overrideAlarmConfiguration": override}}
    models["codedeploy"]["shapes"]["CreateDeploymentInput"]["members"] = {"overrides": {"shape": "Overrides"}}
    with pytest.raises(ValueError, match="which is read of a member of the request's own only"):
        r.member_permission_companions([document], models)


def test_a_value_documented_as_needing_a_permission_needs_it_where_the_request_sets_the_member_to_it():
    priority = {"shape": "Priority", "documentation": PRIORITY_DOCUMENTATION}
    needed = {"action": "codedeploy:StopDeployment", "member": "priority", "values": ["EXPEDITED"],
              "types": ["deploymentgroup"], "callerPolicyWhenChained": False}
    assert member_needs({"priority": priority}, other="StopDeployment") == [needed]
    # An action of no type is needed on the resource the sentence names, and on `*` where it names none.
    assert member_needs({"priority": priority}, other="StopDeployment", kinds=()) == [needed]
    anywhere = {**priority, "documentation": PRIORITY_DOCUMENTATION.replace(" on that deployment group", "")}
    assert member_needs({"priority": anywhere}, other="StopDeployment", kinds=()) == [
        {"action": "codedeploy:StopDeployment", "member": "priority", "values": ["EXPEDITED"], "anyResource": True,
         "keys": {}, "callerPolicyWhenChained": False}]
    # Where the operation has no type either, the action is needed where the operation is.
    assert member_needs({"priority": anywhere}, other="StopDeployment", kinds=(), own=()) == [
        {"action": "codedeploy:StopDeployment", "member": "priority", "values": ["EXPEDITED"],
         "callerPolicyWhenChained": False}]
    document, models = deployment_document({"priority": {**priority, "shape": "String"}}, other="StopDeployment")
    with pytest.raises(ValueError, match="EXPEDITED, which is no value of the member's enum"):
        r.member_permission_companions([document], models)


@pytest.mark.parametrize("sentence, value", [
    ("When this is <code>true</code>, you must have the <code>codedeploy:StopDeployment</code> permission on the "
     "deployment group to create it.", "true"),
    ("The <code>codedeploy:StopDeployment</code> permission is required if you set <code>enabled</code> to "
     "<code>false</code> in order to stop it.", "false"),
])
def test_a_flag_documented_as_needing_a_permission_needs_it_where_the_request_sets_it_so(sentence, value):
    assert member_needs({"overrideAlarmConfiguration": {"shape": "Alarms"},
                         "enabled": {"documentation": f"<p>{sentence}</p>"}}, other="StopDeployment") == [
        {"action": "codedeploy:StopDeployment", "member": "overrideAlarmConfiguration.enabled", "values": [value],
         "types": ["deploymentgroup"], "callerPolicyWhenChained": False}]


@pytest.mark.parametrize("sentence", [
    "To specify <code>description</code>, the calling principal must have permission for the "
    "<code>codedeploy:StopDeployment</code> action in addition to <code>codedeploy:CreateDeployment</code>.",
    "To use this field, you must also have the <code>codedeploy:StopDeployment</code> permission on the group.",
])
def test_a_member_documented_in_other_words_as_needing_a_permission_needs_it_too(sentence):
    assert member_needs({"description": {"shape": "String", "documentation": f"<p>{sentence}</p>"}},
                        other="StopDeployment") == [
        {"action": "codedeploy:StopDeployment", "member": "description", "types": ["deploymentgroup"],
         "callerPolicyWhenChained": False}]


def test_the_table_needs_the_permissions_the_documentation_of_a_member_asks_for():
    companions = json.loads(r.OUTPUT.read_text())["companions"]
    assert {(f"{namespace}:{operation}", companion["action"], companion.get("member"), *companion.get("values", []))
            for namespace, operation in (("acm-pca", "IssueCertificate"), ("cloudwatch", "PutCompositeAlarm"),
                                         ("cloudwatch", "PutMetricAlarm"), ("codedeploy", "CreateDeployment"),
                                         ("sts", "GetWebIdentityToken"))
            for companion in companions[namespace][operation]} >= {
        ("acm-pca:IssueCertificate", "acm-pca:GetCertificate", "ReturnValues", "CERTIFICATE"),
        ("cloudwatch:PutCompositeAlarm", "cloudwatch:ListTagsForResource",
         "ActionConfiguration.AlarmTagsPropagation.Enabled", "true"),
        ("cloudwatch:PutMetricAlarm", "cloudwatch:ListTagsForResource",
         "ActionConfiguration.AlarmTagsPropagation.Enabled", "true"),
        ("codedeploy:CreateDeployment", "codedeploy:StopDeployment", "priority", "EXPEDITED"),
        ("codedeploy:CreateDeployment", "codedeploy:UpdateDeploymentGroup", "overrideAlarmConfiguration"),
        ("sts:GetWebIdentityToken", "sts:SetWebIdentityTokenScope", "Scope")}


def copy_document(operation: str = "CopyDistribution", items: tuple[str, ...] = (
        "GetDistribution", "CreateDistribution", "CopyDistribution")) -> tuple[dict, dict]:
    """CloudFront's reference listing `operation` for the `cloudfront` client as authorized by its own action and each
    of `items`, and botocore's model of its request, whose documentation requires each of `items`."""
    listed = [{"Service": "cloudfront", "Name": name} for name in dict.fromkeys((operation, *items))]
    document = {"Name": "cloudfront", "Operations": [{"Name": operation, "SDK": [{"Name": "cloudfront"}],
                                                      "AuthorizedActions": listed}],
                "Actions": [{"Name": name, "Resources": [{"Name": "distribution"}]}
                            for name in dict.fromkeys((operation, *items, "CreateDistribution"))]}
    links = "".join(f'<li> <p> <a href="https://docs.aws.amazon.com/cloudfront/latest/APIReference/API_{item}.html">'
                    f"{item}</a> </p> </li>" for item in items)
    model = {"operations": {operation: {
        "input": {"shape": "In"},
        "documentation": f"<p>Creates a staging distribution.</p> <p>This API operation requires the following IAM "
                         f"permissions:</p> <ul> {links} </ul>"}},
        "shapes": {"String": {"type": "string"}, "In": {"type": "structure", "members": {
            "PrimaryDistributionId": {"shape": "String"}}}}}
    return document, {"cloudfront": model}


def test_the_permissions_an_operations_documentation_requires_are_needed_on_every_request():
    document, models = copy_document()
    assert r.documented_companions([document], models) == {"cloudfront": {"CopyDistribution": [
        {"action": "cloudfront:CreateDistribution", "always": True, "callerPolicyWhenChained": False},
        {"action": "cloudfront:GetDistribution", "always": True, "callerPolicyWhenChained": False}]}}
    # One the reference does not list for the operation is not read.
    document["Operations"][0]["AuthorizedActions"] = document["Operations"][0]["AuthorizedActions"][:2]
    assert r.documented_companions([document], models) == {"cloudfront": {"CopyDistribution": [
        {"action": "cloudfront:GetDistribution", "always": True, "callerPolicyWhenChained": False}]}}


def test_a_required_permission_is_checked_on_any_resource_without_a_type_and_unread_on_another_type():
    document, models = copy_document()
    for action in document["Actions"]:
        if action["Name"] == "GetDistribution":
            action["Resources"] = []
        if action["Name"] == "CreateDistribution":
            action["Resources"] = [{"Name": "origin-access-control"}]
    assert r.documented_companions([document], models) == {"cloudfront": {"CopyDistribution": [
        {"action": "cloudfront:GetDistribution", "always": True, "anyResource": True, "keys": {},
         "callerPolicyWhenChained": False}]}}


@pytest.mark.parametrize("sentence", [
    "The Identity and Access Management (IAM) permission required for this operation is <code>GetTable</code>.",
    "Before you can use this operation, your IAM permissions must allow the <code>glue:GetTable</code> action.",
    "The IAM principal invoking this operation must have the <code>glue:GetTable</code> permission."])
def test_the_one_permission_an_operations_documentation_requires_is_needed_on_every_request(sentence):
    document, models = copy_document("GetColumnStatisticsForTable", ("GetTable", "GetTables"))
    model = json.loads(json.dumps(models["cloudfront"]).replace("cloudfront", "glue"))
    model["operations"]["GetColumnStatisticsForTable"]["documentation"] = f"<p>Retrieves statistics.</p> <p>{sentence}</p>"
    document = json.loads(json.dumps(document).replace("cloudfront", "glue"))
    assert r.documented_companions([document], {"glue": model}) == {"glue": {"GetColumnStatisticsForTable": [
        {"action": "glue:GetTable", "always": True, "callerPolicyWhenChained": False}]}}


@pytest.mark.parametrize("listed, needed", [
    (("UpdateTable",), ["glue:UpdateTable"]),
    (("UpdateTable", "TagResource"), ["glue:UpdateTable"]),
    (("UpdateTable", "GetTable"), []),
    (("TagResource",), [])])
def test_a_required_permission_the_reference_does_not_list_is_the_one_other_it_does(listed, needed):
    operation = "DeleteColumnStatisticsForTable"
    document, models = copy_document(operation, listed)
    model = json.loads(json.dumps(models["cloudfront"]).replace("cloudfront", "glue"))
    model["operations"][operation]["documentation"] = (
        "<p>Retrieves table statistics of columns.</p> <p>The Identity and Access Management (IAM) permission required "
        "for this operation is <code>DeleteTable</code>.</p>")
    document = json.loads(json.dumps(document).replace("cloudfront", "glue"))
    for action in document["Actions"]:
        action["Annotations"] = {"Properties": {"IsTaggingOnly": action["Name"] == "TagResource"}}
    found = r.documented_companions([document], {"glue": model})
    assert [each["action"] for each in found.get("glue", {}).get(operation, [])] == needed


def test_a_required_permission_of_another_service_is_not_read():
    document, models = copy_document(items=("GetDistribution",))
    models["cloudfront"]["operations"]["CopyDistribution"]["documentation"] = (
        "<p>The IAM principal invoking this operation must have the <code>s3:GetDistribution</code> permission.</p>")
    assert r.documented_companions([document], models) == {}


def test_a_required_permission_naming_no_action_fails_the_generation():
    document, models = copy_document(items=("GetDistribution", "the distribution's origin"))
    with pytest.raises(ValueError, match="lists 'the distribution's origin' among the IAM permissions"):
        r.documented_companions([document], models)


def test_an_operation_is_not_given_the_action_it_is_checked_as_for_a_companion():
    document, models = copy_document("CreateDistributionWithTags", ("CreateDistribution", "GetDistribution"))
    assert r.companions([document], None, models=models, renamed={
        "cloudfront": {"CreateDistributionWithTags": "cloudfront:CreateDistribution"}}) == {
        "cloudfront": {"CreateDistributionWithTags": [
            {"action": "cloudfront:GetDistribution", "always": True, "callerPolicyWhenChained": False}]}}


def stop_document(listed: bool = True) -> tuple[dict, dict]:
    """RDS's reference listing StopDBInstance for the `rds` client, as authorized by rds:CreateDBSnapshot beside its own
    action where `listed`, and botocore's model of its request."""
    document = {"Name": "rds", "Operations": [{"Name": "StopDBInstance", "SDK": [{"Name": "rds"}],
                                               "AuthorizedActions": [{"Service": "rds", "Name": "StopDBInstance"}]
                                               + ([{"Service": "rds", "Name": "CreateDBSnapshot"}] if listed else [])}],
                "Actions": [{"Name": "StopDBInstance", "Resources": [{"Name": "db"}, {"Name": "snapshot"}]},
                            {"Name": "CreateDBSnapshot", "Resources": [{"Name": "db"}, {"Name": "snapshot"}]}]}
    model = {"operations": {"StopDBInstance": {"input": {"shape": "StopDBInstanceMessage"}}},
             "shapes": {"String": {"type": "string"}, "StopDBInstanceMessage": {"type": "structure", "members": {
                 "DBInstanceIdentifier": {"shape": "String"}, "DBSnapshotIdentifier": {"shape": "String"}}}}}
    return document, {"rds": model}


STOP_REFUSED = {"refusals": [{"problem": "Problem: RDS Instances not stopping when Create RDS Snapshots is Enabled",
                              "operation": "StopDBInstance", "action": "rds:CreateDBSnapshot"}]}


def test_a_request_a_guide_says_was_refused_without_an_action_needs_it_for_the_member_naming_its_object():
    document, models = stop_document()
    assert r.refused_companions([document], STOP_REFUSED, models) == {"rds": {"StopDBInstance": [
        {"action": "rds:CreateDBSnapshot", "member": "DBSnapshotIdentifier", "types": ["db", "snapshot"],
         "callerPolicyWhenChained": False}]}}
    assert r.refused_companions([document], None, models) == {}
    # An action the reference does not list for the operation is not read.
    document, models = stop_document(listed=False)
    assert r.refused_companions([document], STOP_REFUSED, models) == {}


def test_every_action_a_guide_says_one_request_was_refused_without_is_read():
    document, models = stop_document()
    document["Operations"][0]["AuthorizedActions"].append({"Service": "rds", "Name": "ModifyDBInstance"})
    document["Actions"].append({"Name": "ModifyDBInstance", "Resources": [{"Name": "db"}]})
    refusals = {"refusals": STOP_REFUSED["refusals"] + [
        {"problem": "Problem: RDS Instances not stopping", "operation": "StopDBInstance",
         "action": "rds:ModifyDBInstance"}]}
    assert [companion["action"] for companion in r.refused_companions([document], refusals, models)["rds"][
        "StopDBInstance"]] == ["rds:CreateDBSnapshot", "rds:ModifyDBInstance"]


RDS_USER_GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/"
AURORA_USER_GUIDE = "https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/"
BLUE_GREEN_PAGE = "blue-green-deployments-authorizing-access.html"


def blue_green_document() -> tuple[dict, dict]:
    """RDS's reference listing CreateBlueGreenDeployment and SwitchoverBlueGreenDeployment for the `rds` client, each
    authorized by the actions of the guides' lists beside its own, and botocore's model of their requests and of the
    deployment their responses describe."""
    creates = ["CreateBlueGreenDeployment", "AddTagsToResource", "CreateDBCluster", "CreateDBInstanceReadReplica"]
    switches = ["SwitchoverBlueGreenDeployment", "ModifyDBCluster", "ModifyDBInstance", "PromoteReadReplica"]
    document = {"Name": "rds", "Operations": [
        {"Name": name, "SDK": [{"Name": "rds"}], "AuthorizedActions": [{"Service": "rds", "Name": action}
                                                                        for action in actions]}
        for name, actions in (("CreateBlueGreenDeployment", creates), ("SwitchoverBlueGreenDeployment", switches))],
        "Actions": [{"Name": "CreateBlueGreenDeployment", "Resources": [{"Name": "cluster"}, {"Name": "db"},
                                                                        {"Name": "deployment"}]},
                    {"Name": "SwitchoverBlueGreenDeployment", "Resources": [{"Name": "deployment"}]},
                    {"Name": "AddTagsToResource", "Resources": [{"Name": "db"}],
                     "Annotations": {"Properties": {"IsTaggingOnly": True}}},
                    *({"Name": name, "Resources": [{"Name": "cluster"}]}
                      for name in ("CreateDBCluster", "ModifyDBCluster")),
                    *({"Name": name, "Resources": [{"Name": "db"}]}
                      for name in ("CreateDBInstanceReadReplica", "ModifyDBInstance", "PromoteReadReplica"))]}
    deployment = {"type": "structure", "members": {"Source": {"shape": "String"}, "Target": {"shape": "String"}}}
    model = {"operations": {
        "CreateBlueGreenDeployment": {"input": {"shape": "CreateMessage"}, "output": {"shape": "Result"}},
        "SwitchoverBlueGreenDeployment": {"input": {"shape": "SwitchoverMessage"}, "output": {"shape": "Result"}}},
        "shapes": {"String": {"type": "string"}, "BlueGreenDeployment": deployment,
                   "Result": {"type": "structure", "members": {
                       "BlueGreenDeployment": {"shape": "BlueGreenDeployment"}}},
                   "CreateMessage": {"type": "structure", "members": {"Source": {"shape": "String"}}},
                   "SwitchoverMessage": {"type": "structure", "members": {
                       "BlueGreenDeploymentIdentifier": {"shape": "String"}}}}}
    return document, {"rds": model}


def blue_green_sources(wildcards: bool = True) -> tuple[dict, dict, dict]:
    """The guides' lists for a user creating and switching over a blue/green deployment, each guide's paragraph saying
    only wildcards are supported where `wildcards`, each guide's examples of a create, and the request resources
    table's formats and the row of the create making the deployment."""
    lead = "The user who {} a blue/green deployment must have permissions to perform the following RDS operations:"
    lists = [{"page": guide + BLUE_GREEN_PAGE, "lead": lead.format(deed), "deed": deed,
              "thing": "blue/green deployment", "actions": actions}
             for guide, deed, actions in (
                 (AURORA_USER_GUIDE, "creates", ["rds:CreateBlueGreenDeployment", "rds:AddTagsToResource",
                                                 "rds:CreateDBCluster"]),
                 (AURORA_USER_GUIDE, "switches over", ["rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBCluster"]),
                 (RDS_USER_GUIDE, "creates", ["rds:CreateBlueGreenDeployment", "rds:CreateDBInstanceReadReplica"]),
                 (RDS_USER_GUIDE, "switches over", ["rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance",
                                                    "rds:PromoteReadReplica"]),
                 # A list of a deed whose own action it does not name is no deed of an operation.
                 (AURORA_USER_GUIDE, "creates", ["rds:CreateDBCluster"]))]
    # A list a condition leads names no deed of a user's.
    lists.append({"page": RDS_USER_GUIDE + BLUE_GREEN_PAGE, "lead": "To create a blue/green deployment, you need:",
                  "actions": ["rds:CreateBlueGreenDeployment", "rds:CreateDBCluster"]})
    paragraph = "These resources use an internally defined naming convention. Only wildcards (*) are supported."
    source = {"namespaces": {"rds": {"lists": lists, "sentences": [], "wildcards": [
        {"page": guide + BLUE_GREEN_PAGE, "paragraph": paragraph} for guide in (AURORA_USER_GUIDE, RDS_USER_GUIDE)
        if wildcards]}}}
    examples = {"namespaces": {"rds": {"examples": [
        {"operation": "CreateBlueGreenDeployment", "page": guide + "blue-green-deployments-creating.html",
         "request": {"Source": arn, "BlueGreenDeploymentName": "my-deployment"}, "response": None}
        for guide, arn in ((AURORA_USER_GUIDE, "arn:aws:rds:us-east-2:123456789012:cluster:auroradb"),
                           (RDS_USER_GUIDE, "arn:aws:rds:us-east-2:123456789012:db:mydb1"))]}}}
    table = {"arnFormats": {"rds": {
        "cluster": "arn:${Partition}:rds:${Region}:${Account}:cluster:${DbClusterInstanceName}",
        "db": "arn:${Partition}:rds:${Region}:${Account}:db:${DbInstanceName}",
        "deployment": "arn:${Partition}:rds:${Region}:${Account}:deployment:${DeploymentIdentifier}"}},
        "operations": {"rds:CreateBlueGreenDeployment": {"resources": [{"type": "deployment", "fill": {},
                                                                         "made": True}]}}}
    return source, examples, table


def test_a_guides_list_of_what_a_user_doing_a_deed_must_have_is_needed_on_star_for_what_the_guide_does_it_on():
    document, models = blue_green_document()
    source, examples, table = blue_green_sources()
    assert r.guide_list_companions([document], source, examples, table, models) == {"rds": {
        # Each guide's own examples give the types of what its create names; the tagging action is the tag-on-create
        # table's.
        "CreateBlueGreenDeployment": [
            {"action": "rds:CreateDBCluster", "member": "Source", "memberTypes": ["cluster"], "anyResource": True,
             "keys": {}, "callerPolicyWhenChained": False},
            {"action": "rds:CreateDBInstanceReadReplica", "member": "Source", "memberTypes": ["db"],
             "anyResource": True, "keys": {}, "callerPolicyWhenChained": False}],
        # A switchover names the deployment alone: what its record holds of the member the create named decides.
        "SwitchoverBlueGreenDeployment": [
            {"action": "rds:ModifyDBCluster", "held": "Source", "types": ["cluster"], "anyResource": True,
             "keys": {}, "callerPolicyWhenChained": False},
            {"action": "rds:ModifyDBInstance", "held": "Source", "types": ["db"], "anyResource": True, "keys": {},
             "callerPolicyWhenChained": False},
            {"action": "rds:PromoteReadReplica", "held": "Source", "types": ["db"], "anyResource": True, "keys": {},
             "callerPolicyWhenChained": False}]}}
    # A page saying nothing of what policies name the deed's resources by gives none.
    assert r.guide_list_companions([document], blue_green_sources(wildcards=False)[0], examples, table,
                                   models) == {}
    assert r.guide_list_companions([document], None, examples, table, models) == {}


def test_an_action_needed_on_the_databases_a_deployment_names_is_not_needed_on_star_too():
    document, models = blue_green_document()
    source, examples, table = blue_green_sources()
    listed = r.guide_list_companions([document], source, examples, table, models)
    named = {"rds": {"CreateBlueGreenDeployment": [
        {"action": "rds:CreateDBInstanceReadReplica", "member": "Source", "on": ["Source"], "types": ["db"],
         "callerPolicyWhenChained": False}],
        "SwitchoverBlueGreenDeployment": [
            {"action": action, "held": "Target", "types": ["db"], "callerPolicyWhenChained": False}
            for action in ("rds:ModifyDBInstance", "rds:PromoteReadReplica")]}}
    left = r.left_to(listed, named)
    assert {operation: [(entry["action"], entry.get("memberTypes") or entry["types"]) for entry in needed]
            for operation, needed in left["rds"].items()} == {
        "CreateBlueGreenDeployment": [("rds:CreateDBCluster", ["cluster"])],
        "SwitchoverBlueGreenDeployment": [("rds:ModifyDBCluster", ["cluster"])]}
    # An action both guides list keeps the types the other reading leaves out.
    both = {"rds": {"DeleteBlueGreenDeployment": [
        {"action": "rds:DeleteDBInstance", "held": "Source", "types": ["cluster", "db"], "anyResource": True,
         "keys": {}, "callerPolicyWhenChained": False}]}}
    named = {"rds": {"DeleteBlueGreenDeployment": [
        {"action": "rds:DeleteDBInstance", "held": "Target", "types": ["db"], "callerPolicyWhenChained": False}]}}
    assert r.left_to(both, named)["rds"]["DeleteBlueGreenDeployment"][0]["types"] == ["cluster"]
    assert r.left_to(both, {}) == both


def test_a_member_beside_what_the_record_holds_is_a_setting_or_the_list_taking_its_place():
    def holds(**fields) -> bool:
        return r._companion_source_holds("rds", {"action": "rds:ModifyDBCluster", "callerPolicyWhenChained": False,
                                                 "types": ["cluster"], **fields})

    assert holds(member="EngineVersion", held="DBClusterGroupMembers.DBClusterArn")
    assert not holds(member="EngineVersion", held="DBClusterGroupMembers.DBClusterArn.Name")
    # The request gives the list the record holds anew: each may lie deeper in the request.
    assert holds(member="multiRegionProperties.clusters", held="multiRegionProperties.clusters")
    assert not holds(member="multiRegionProperties.clusters", held="multiRegionProperties.witnessRegion")
    # On `*` where the record holds a thing of those types, with no member beside it.
    assert holds(held="Source", anyResource=True, keys={})
    assert not holds(held="Source", member="EngineVersion", anyResource=True, keys={})


def test_a_guides_sentence_on_a_setting_needs_the_action_on_each_thing_the_resource_holds():
    document = {"Name": "rds", "Operations": [{"Name": "ModifyDBClusterGroup", "SDK": [{"Name": "rds"}],
                                               "AuthorizedActions": [{"Service": "rds", "Name": "ModifyDBClusterGroup"},
                                                                     {"Service": "rds", "Name": "ModifyDBCluster"}]}],
                "Actions": [{"Name": "ModifyDBClusterGroup", "Resources": [{"Name": "cluster-group"}]},
                            {"Name": "ModifyDBCluster", "Resources": [{"Name": "cluster"}, {"Name": "pg"}]}]}
    shapes = {"String": {"type": "string"},
              "Member": {"type": "structure", "members": {"DBClusterArn": {"shape": "String"}}},
              "Members": {"type": "list", "member": {"shape": "Member"}},
              "DBClusterGroup": {"type": "structure", "members": {"DBClusterGroupMembers": {"shape": "Members"}}},
              "Result": {"type": "structure", "members": {"DBClusterGroup": {"shape": "DBClusterGroup"}}},
              "ModifyMessage": {"type": "structure", "members": {"DBClusterGroupIdentifier": {"shape": "String"},
                                                                 "EngineVersion": {"shape": "String"}}}}
    models = {"rds": {"operations": {"ModifyDBClusterGroup": {"input": {"shape": "ModifyMessage"},
                                                              "output": {"shape": "Result"}}}, "shapes": shapes}}
    sentence = {"page": AURORA_USER_GUIDE + "databaseclustergroups-iam.html",
                "sentence": "A ModifyDBClusterGroup call that changes the engine version also authorizes "
                            "rds:ModifyDBCluster on each member cluster.",
                "operation": "ModifyDBClusterGroup", "setting": "engine version", "action": "rds:ModifyDBCluster",
                "each": "member cluster"}
    source = {"namespaces": {"rds": {"lists": [], "sentences": [sentence], "wildcards": []}}}
    assert r.guide_sentence_companions([document], source, models) == {"rds": {"ModifyDBClusterGroup": [
        {"action": "rds:ModifyDBCluster", "member": "EngineVersion", "held": "DBClusterGroupMembers.DBClusterArn",
         "types": ["cluster", "pg"], "callerPolicyWhenChained": False}]}}
    del shapes["ModifyMessage"]["members"]["EngineVersion"]
    with pytest.raises(ValueError, match="changing the engine version also authorizes rds:ModifyDBCluster"):
        r.guide_sentence_companions([document], source, models)


def test_a_refusal_whose_action_names_no_member_of_the_request_fails_the_generation():
    document, models = stop_document()
    del models["rds"]["shapes"]["StopDBInstanceMessage"]["members"]["DBSnapshotIdentifier"]
    with pytest.raises(ValueError, match="whose DBSnapshot names no member of its request"):
        r.refused_companions([document], STOP_REFUSED, models)
    document, models = stop_document()
    document["Actions"][1]["Resources"] = [{"Name": "cluster-snapshot"}]
    with pytest.raises(ValueError, match="no type of the operation's own resources"):
        r.refused_companions([document], STOP_REFUSED, models)


@pytest.mark.parametrize("extra, documentation", [
    # An entry saying no when, an action the reference does not list for the operation, or a tagging one.
    ("PutMultiRegionProperties", CLUSTER_DOCUMENTATION.replace(" multi-Region properties", " several Regions")),
    ("TagResource", CLUSTER_DOCUMENTATION.replace("dsql:AddPeerCluster", "dsql:TagResource")),
])
def test_an_entry_saying_no_when_or_of_an_action_not_listed_or_tagging_gives_none(extra, documentation):
    document, models = cluster_document(extra, documentation=documentation)
    if extra == "TagResource":
        document["Actions"][1]["Annotations"] = {"Properties": {"IsTaggingOnly": True}}
    assert r.documented_companions([document], models) == {}


def test_documentation_naming_a_member_its_request_does_not_hold_fails_the_generation():
    document, models = cluster_document("AddPeerCluster", documentation=CLUSTER_DOCUMENTATION.replace(
        "multiRegionProperties.clusters", "multiRegionProperties.peers"))
    with pytest.raises(ValueError, match="does not hold as one member"):
        r.documented_companions([document], models)


def flag_document(namespace: str, operation: str, action: str, client: str, types: list[str],
                  tagging: bool = False, own: list[str] | None = None) -> dict:
    """`namespace`'s reference listing `operation` for `client` as authorized by its own action, which acts on `own`
    (`types` unless given), and `action`, which acts on `types`, a tagging action where `tagging` says so."""
    return {"Name": namespace, "Operations": [
        {"Name": operation, "SDK": [{"Name": client}], "AuthorizedActions": [
            {"Service": namespace, "Name": operation}, {"Service": namespace, "Name": action}]}],
        "Actions": [{"Name": operation, "Resources": [{"Name": kind} for kind in (types if own is None else own)]},
                    {"Name": action, "Resources": [{"Name": kind} for kind in types],
                     **({"Annotations": {"Properties": {"IsTaggingOnly": True}}} if tagging else {})}]}


def flag_model(operation: str, member: str, shape: str = "Boolean", **held: str) -> dict:
    """botocore's model of a client whose `operation`'s request holds `member` of `shape`, located as `held` says."""
    return {"operations": {operation: {"input": {"shape": f"{operation}Request"}}},
            "shapes": {"Boolean": {"type": "boolean"}, "String": {"type": "string"},
                       f"{operation}Request": {"type": "structure", "members": {
                           member: {"shape": shape, **held}, "logGroupName": {"shape": "String"}}}}}


def test_a_boolean_member_named_after_an_action_the_reference_lists_asks_for_it_when_set():
    documents = [flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"],
                               own=["log-group", "log-stream"]),
                 flag_document("states", "TestState", "RevealSecrets", "stepfunctions", []),
                 flag_document("emr-serverless", "GetDashboardForJobRun", "AccessSystemProfileLogs", "emr-serverless",
                               ["jobRun"])]
    models = {"logs": flag_model("GetLogEvents", "unmask"), "stepfunctions": flag_model("TestState", "revealSecrets"),
              "emr-serverless": flag_model("GetDashboardForJobRun", "accessSystemProfileLogs",
                                           location="querystring", locationName="accessSystemProfileLogs")}
    found = r.member_flag_companions(documents, models)
    assert found == {
        "logs": {"GetLogEvents": [{"action": "logs:Unmask", "member": "unmask", "values": ["true"],
                                   "types": ["log-group"], "callerPolicyWhenChained": False}]},
        "states": {"TestState": [{"action": "states:RevealSecrets", "member": "revealSecrets", "values": ["true"],
                                  "anyResource": True, "keys": {}, "callerPolicyWhenChained": False}]},
        "emr-serverless": {"GetDashboardForJobRun": [
            {"action": "emr-serverless:AccessSystemProfileLogs", "member": "?accessSystemProfileLogs",
             "values": ["true"], "types": ["jobRun"], "callerPolicyWhenChained": False}]}}
    document = anchored()
    document["companions"] = found
    assert r.validate(document, []) == []


@pytest.mark.parametrize("document, models, given", [
    # A member of the action's name that is no flag, or a flag the request sends in a header.
    (flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"]),
     {"logs": flag_model("GetLogEvents", "unmask", "String")}, None),
    (flag_document("s3", "DeleteObject", "BypassGovernanceRetention", "s3", ["object"]),
     {"s3": flag_model("DeleteObject", "BypassGovernanceRetention", location="header",
                       locationName="x-amz-bypass-governance-retention")}, None),
    # A tagging action, which a request's tags ask for.
    (flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"], tagging=True),
     {"logs": flag_model("GetLogEvents", "unmask")}, None),
    # An action another reading already gives the operation.
    (flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"]),
     {"logs": flag_model("GetLogEvents", "unmask")},
     {"logs": {"GetLogEvents": [{"action": "logs:Unmask", "member": "unmask"}]}}),
    # A client the pinned botocore does not model.
    (flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"]), {"logs": None}, None),
    # An action of a type the operation's own action does not act on: GetLogEvents names a log stream.
    (flag_document("logs", "GetLogEvents", "Unmask", "logs", ["log-group"], own=["log-stream"]),
     {"logs": flag_model("GetLogEvents", "unmask")}, None),
])
def test_a_member_that_is_no_flag_of_the_action_or_an_action_given_otherwise_gives_none(document, models, given):
    assert r.member_flag_companions([document], models, given) == {}


def passing_document(form: str = "arn:${Partition}:glue:${Region}:${Account}:connection/${ConnectionName}",
                     documentation: str = "<p>The name of the Glue connection used for the VPC.</p>",
                     member: str = "glueConnectionName") -> tuple[dict, dict]:
    """Glue's reference listing CreateTableOptimizer as authorized by glue:PassConnection beside its own action, the
    connections' ARNs of `form`, and botocore's model of its request, whose VPC configuration holds `member`."""
    document = {"Name": "glue", "Operations": [{"Name": "CreateTableOptimizer", "SDK": [{"Name": "glue"}],
                                                "AuthorizedActions": [
                                                    {"Service": "glue", "Name": "CreateTableOptimizer"},
                                                    {"Service": "glue", "Name": "PassConnection"}]}],
                "Actions": [{"Name": "CreateTableOptimizer", "Resources": [{"Name": "table"}]},
                            {"Name": "PassConnection", "Resources": [{"Name": "connection"}]}],
                "Resources": [{"Name": "connection", "ARNFormats": [form]}]}
    model = {"operations": {"CreateTableOptimizer": {"input": {"shape": "In"}}},
             "shapes": {"String": {"type": "string"},
                        "Vpc": {"type": "structure", "members": {member: {"shape": "String",
                                                                          "documentation": documentation}}},
                        "Configuration": {"type": "structure", "members": {"vpcConfiguration": {"shape": "Vpc"}}},
                        "In": {"type": "structure", "members": {"Configurations": {"shape": "List"},
                                                                "ConnectionType": {"shape": "String"}}},
                        "List": {"type": "list", "member": {"shape": "Configuration"}}}}
    return document, {"glue": model}


def test_a_member_naming_what_an_action_passes_asks_for_it_on_the_resource_of_that_name():
    document, models = passing_document()
    path = "Configurations.*.vpcConfiguration.glueConnectionName"
    found = r.passed_name_companions([document], models)
    assert found == {"glue": {"CreateTableOptimizer": [
        {"action": "glue:PassConnection", "member": path, "on": [path], "named": True, "types": ["connection"],
         "callerPolicyWhenChained": False}]}}
    built = anchored()
    built["companions"] = found
    assert r.validate(built, []) == []
    # An action another reading gives the operation is left to it.
    assert r.passed_name_companions([document], models, {"glue": {"CreateTableOptimizer": [
        {"action": "glue:PassConnection"}]}}) == {}


@pytest.mark.parametrize("held", [
    # A resource whose ARN its name is not in, as a QuickSight dataset's.
    {"form": "arn:${Partition}:glue:${Region}:${Account}:connection/${ResourceId}"},
    # A member that is no name of one: a connection's type, or one botocore says something else of.
    {"member": "ConnectionType"},
    {"documentation": "<p>The type of the connection.</p>"},
])
def test_a_member_that_names_no_resource_an_action_passes_gives_none(held):
    document, models = passing_document(**held)
    assert r.passed_name_companions([document], models) == {}


@pytest.mark.parametrize("change", [{"named": False}, {"types": ["connection", "table"]}, {"on": ["a.c"]},
                                    {"member": "/a", "on": ["/a"]}, {"or": []}, {"or": ["glue:PassConnection"]},
                                    {"or": ["iam:PassRole"]}, {"without": "a"}])
def test_a_companion_named_by_a_member_takes_the_name_from_it_and_one_type(change):
    built = anchored()
    built["companions"] = {"glue": {"CreateTableOptimizer": [
        {"action": "glue:PassConnection", "member": "a.b", "on": ["a.b"], "named": True, "types": ["connection"],
         "callerPolicyWhenChained": False, **change}]}}
    assert r.validate(built, []) != []


def cluster_delete_model(member: str = "DeleteDBInstances", entry: str = "DBInstanceIdentifier") -> dict:
    """botocore's model of RDS's DeleteDBCluster, whose response describes the cluster with the instances in it."""
    model = flag_model("DeleteDBCluster", member)
    model["operations"]["DeleteDBCluster"]["output"] = {"shape": "DeleteDBClusterResult"}
    model["shapes"].update({
        "DeleteDBClusterResult": {"type": "structure", "members": {"DBCluster": {"shape": "DBCluster"}}},
        "DBCluster": {"type": "structure", "members": {"DBClusterMembers": {"shape": "DBClusterMemberList"},
                                                       "DBClusterIdentifier": {"shape": "String"}}},
        "DBClusterMemberList": {"type": "list", "member": {"shape": "DBClusterMember"}},
        "DBClusterMember": {"type": "structure", "members": {entry: {"shape": "String"},
                                                             "IsClusterWriter": {"shape": "Boolean"}}}})
    return model


def test_a_flag_named_after_an_actions_plural_asks_for_it_on_each_such_thing_the_resource_describes():
    documents = [flag_document("rds", "DeleteDBCluster", "DeleteDBInstance", "rds", ["db"], own=["cluster"])]
    assert r.member_flag_companions(documents, {"rds": cluster_delete_model()}) == {"rds": {"DeleteDBCluster": [
        {"action": "rds:DeleteDBInstance", "member": "DeleteDBInstances", "values": ["true"],
         "held": "DBClusterMembers.DBInstanceIdentifier", "types": ["db"], "callerPolicyWhenChained": False}]}}
    # A description naming no such thing, or a plural that is no flag, gives none.
    assert r.member_flag_companions(documents, {"rds": cluster_delete_model(entry="ClusterName")}) == {}
    unflagged = cluster_delete_model()
    unflagged["shapes"]["DeleteDBClusterRequest"]["members"]["DeleteDBInstances"]["shape"] = "String"
    assert r.member_flag_companions(documents, {"rds": unflagged}) == {}
    companion = {"action": "rds:DeleteDBInstance", "member": "DeleteDBInstances", "values": ["true"],
                 "held": "DBClusterMembers.DBInstanceIdentifier", "types": ["db"]}
    assert r._companion_source_holds("rds", companion)
    for broken in ({"values": ["false"]}, {"held": "A.B.C"}, {"member": "Delete.Instances"}, {"types": []}):
        assert not r._companion_source_holds("rds", {**companion, **broken}), broken


def test_a_flag_set_to_false_asks_for_the_action_that_disables_what_it_enables():
    document = flag_document("rds", "ModifyDBCluster", "DisableInternetAccessGateway", "rds", ["cluster"])
    models = {"rds": flag_model("ModifyDBCluster", "EnableInternetAccessGateway")}
    found = r.member_flag_companions([document], models)
    assert found == {"rds": {"ModifyDBCluster": [
        {"action": "rds:DisableInternetAccessGateway", "member": "EnableInternetAccessGateway", "values": ["false"],
         "types": ["cluster"], "callerPolicyWhenChained": False}]}}
    anchor = anchored()
    anchor["companions"] = found
    assert r.validate(anchor, []) == []
    # A flag named after the action itself is the one that asks for it, and what is no flag asks for nothing.
    own = flag_model("ModifyDBCluster", "DisableInternetAccessGateway")
    own["shapes"]["ModifyDBClusterRequest"]["members"]["EnableInternetAccessGateway"] = {"shape": "Boolean"}
    companion = r.member_flag_companions([document], {"rds": own})["rds"]["ModifyDBCluster"][0]
    assert (companion["member"], companion["values"]) == ("DisableInternetAccessGateway", ["true"])
    text = flag_model("ModifyDBCluster", "EnableInternetAccessGateway", "String")
    assert r.member_flag_companions([document], {"rds": text}) == {}


def test_a_member_one_client_of_the_operation_holds_as_no_flag_gives_none():
    document = flag_document("rds", "CreateDBCluster", "EnableVpcNetworking", "rds", ["cluster"])
    document["Operations"][0]["SDK"].append({"Name": "neptune"})
    models = {"rds": flag_model("CreateDBCluster", "EnableVPCNetworking"),
              "neptune": flag_model("CreateDBCluster", "logGroupName")}
    assert r.member_flag_companions([document], models)["rds"]["CreateDBCluster"][0]["member"] == "EnableVPCNetworking"
    models["neptune"] = flag_model("CreateDBCluster", "EnableVPCNetworking", "String")
    assert r.member_flag_companions([document], models) == {}


@pytest.mark.parametrize("companion", [
    {"action": "logs:Unmask", "member": "?unmask", "callerPolicyWhenChained": False},
    {"action": "logs:Unmask", "member": "?unmask", "header": "x-unmask", "values": ["true"],
     "callerPolicyWhenChained": False},
])
def test_a_flag_companion_naming_no_values_or_a_header_beside_a_query_member_is_rejected(companion):
    document = anchored()
    document["companions"] = {"logs": {"GetLogEvents": [companion]}}
    assert r.validate(document, []) != []


@pytest.mark.parametrize("documents, source, model, message", [
    ([bedrock_actions(RenderPrompt=[])], prompt_source(), prompt_runtime_model(), "gives it no resource type"),
    ([bedrock_actions("RenderPrompt")], prompt_source(), prompt_runtime_model(), "does not list"),
    ([{**BEDROCK_ANCHOR, "Operations": [operation for operation in BEDROCK_ANCHOR["Operations"]
                                        if operation["Name"] != "Converse"]}],
     prompt_source(), prompt_runtime_model(), "lists for no one client"),
    ([BEDROCK_ANCHOR], prompt_source(prompt_source()["members"][1:]), prompt_runtime_model(), "names no prompt in"),
    ([BEDROCK_ANCHOR], prompt_source([*prompt_source()["members"], {
        "operation": "CountTokens", "path": "/modelId", "sentence": PROMPT_MEMBER}]), prompt_runtime_model(),
     "does not say bedrock:RenderPrompt renders prompts for"),
    ([BEDROCK_ANCHOR], prompt_source(), prompt_runtime_model(label="modelArn"), "no string member"),
    ([BEDROCK_ANCHOR], prompt_source(), prompt_runtime_model(location="querystring"), "no string member"),
])
def test_prompt_permissions_the_reference_or_botocore_do_not_bear_out_fail_the_generation(documents, source, model,
                                                                                         message):
    with pytest.raises(ValueError, match=message):
        r.bedrock_prompt_companions(documents, source, {"bedrock-runtime": model})


# What the Amazon Bedrock user guide gives of applying a guardrail, as fetch_bedrock_guardrail_permissions.py and
# fetch_bedrock_guardrail_conditions.py vendor it.
GUARDRAIL_PERMISSIONS = {"actions": [
    {"action": "bedrock:ApplyGuardrail",
     "sentence": "bedrock:ApplyGuardrail – Required to apply a guardrail during model invocation."},
    {"action": "bedrock:GetGuardrail",
     "sentence": "bedrock:GetGuardrail – Required to use a guardrail during model invocation."}]}
GUARDRAIL_COMPANIONS = [{"action": f"bedrock:{name}", "keyResource": "bedrock:GuardrailIdentifier",
                         "callerPolicyWhenChained": False} for name in ("ApplyGuardrail", "GetGuardrail")]


def guardrail_keys(operations: list[str] = RENDERING, kind: str = "guardrail") -> dict:
    return {"keys": [{"key": "bedrock:GuardrailIdentifier", "operations": operations, "member": "guardrailIdentifier",
                      "type": kind, "arn": "arn:${Partition}:bedrock:${Region}:${Account}:guardrail/${GuardrailId}"}]}


def guarding(applying: list[str] = RENDERING, kinds: tuple[str, ...] = ("guardrail", "guardrail-profile")) -> dict:
    """Bedrock's anchor with `applying` listing bedrock:ApplyGuardrail beside their own action, which acts on
    `kinds`. No operation lists bedrock:GetGuardrail beside its own, as in the reference."""
    return {**BEDROCK_ANCHOR, "Operations": [
        {**operation, "AuthorizedActions": [*operation["AuthorizedActions"],
                                            *([{"Service": "bedrock", "Name": "ApplyGuardrail"}]
                                              if operation["Name"] in applying else [])]}
        for operation in BEDROCK_ANCHOR["Operations"]],
        "Actions": [{**action, "Resources": [{"Name": kind} for kind in kinds]}
                    if action["Name"] == "ApplyGuardrail" else action for action in BEDROCK_ANCHOR["Actions"]]}


def test_a_model_invocation_applying_a_guardrail_needs_applying_and_getting_it_on_the_guardrail_it_names():
    found = r.bedrock_guardrail_companions([guarding()], GUARDRAIL_PERMISSIONS, guardrail_keys())["bedrock"]
    # The operations are those the key page says apply a guardrail; ApplyGuardrail is checked as the action itself.
    assert sorted(found) == RENDERING
    for operation in RENDERING:
        assert found[operation] == GUARDRAIL_COMPANIONS
    # The prerequisites are enough on their own: the reference lists bedrock:GetGuardrail for none of them.
    assert r.bedrock_guardrail_companions([guarding(applying=[])], GUARDRAIL_PERMISSIONS,
                                          guardrail_keys())["bedrock"] == found
    document = anchored()
    document["companions"] = {"bedrock": found}
    assert r.validate(document, []) == []
    assert r.bedrock_guardrail_companions([guarding()], None, guardrail_keys()) == {}


def test_a_key_resource_of_another_namespace_is_malformed():
    document = anchored()
    document["companions"] = {"bedrock": {"Converse": [{"action": "bedrock:ApplyGuardrail",
                                                        "keyResource": "kms:EncryptionContextKeys",
                                                        "callerPolicyWhenChained": False}]}}
    assert r.validate(document, []) != []


def without_action(document: dict, name: str) -> dict:
    return {**document, "Actions": [action for action in document["Actions"] if action["Name"] != name]}


def with_action_on(document: dict, name: str, kinds: tuple[str, ...]) -> dict:
    return {**document, "Actions": [{**action, "Resources": [{"Name": kind} for kind in kinds]}
                                    if action["Name"] == name else action for action in document["Actions"]]}


@pytest.mark.parametrize("documents, keys, message", [
    ([guarding(kinds=("guardrail-profile",))], guardrail_keys(), "gives 0 keys"),
    ([guarding()], guardrail_keys(kind="prompt"), "gives 0 keys"),
    ([with_action_on(guarding(), "GetGuardrail", ("guardrail-profile",))], guardrail_keys(), "gives 0 keys"),
    ([guarding()], guardrail_keys(RENDERING[1:]), "names no guardrail in"),
    ([guarding()], guardrail_keys([*RENDERING, "InvokeAgent"]), "lists no operation"),
    ([without_action(guarding(), "ApplyGuardrail")], guardrail_keys(), "does not list"),
    ([without_action(guarding(), "GetGuardrail")], guardrail_keys(), "does not list"),
])
def test_guardrail_permissions_the_reference_or_the_key_page_do_not_bear_out_fail_the_generation(documents, keys,
                                                                                                 message):
    with pytest.raises(ValueError, match=message):
        r.bedrock_guardrail_companions(documents, GUARDRAIL_PERMISSIONS, keys)


# What the trusted access programs pages give, as fetch_bedrock_scope_permissions.py vendors them.
PROGRAMS = "https://docs.aws.amazon.com/bedrock/latest/userguide/trusted-access-programs.html"
PSP = "https://docs.aws.amazon.com/bedrock/latest/userguide/openai-private-safety-processing.html"
EFS = "https://docs.aws.amazon.com/bedrock/latest/userguide/anthropic-efs-enterprise-data-controls.html"


def storage_row(page: str, scope: str, provider: str, also: list[str], where: dict | None = None) -> dict:
    paths = {"Organization": f"/v1/data_retention/organization-storage/{provider}",
             "Project": f"/v1/projects/{{projectIdentifier}}/data_retention/storage/{provider}"}
    return {"page": page, "scope": scope, "permissions": "...", "own": f"bedrock:*{scope}DataRetentionStorage",
            "also": also, **({"where": where} if where else {}), "delegatedAdministrator": [], "path": paths[scope]}


def scope_source(storage: list[dict] | None = None) -> dict:
    return {"organizationScope": {
        "page": PROGRAMS, "sentences": ["..."], "action": "organizations:DescribeOrganization",
        "delegatedAdministrator": "organizations:ListDelegatedAdministrators",
        "operations": [{"operation": "StartTrustedAccessProgramOrganizationApplication", "sentence": "Requires ..."}]},
        "storage": [storage_row(EFS, "Organization", "anthropic", ["organizations:DescribeOrganization"], {"on": "*"}),
                    storage_row(EFS, "Project", "anthropic", []),
                    storage_row(PSP, "Organization", "openai", ["organizations:DescribeOrganization"], {"on": "*"}),
                    storage_row(PSP, "Project", "openai", ["bedrock:UpdateProject", "bedrock:GetProject"],
                                {"on": "type", "type": "project"})] if storage is None else storage}


def bedrock_control(project_types: list[str] | None = None) -> dict:
    """Bedrock's reference document: the storage operations, each authorized as its own action and the API key's, and
    an organization operation, each listed for the control plane's client."""
    names = ["PutOrganizationDataRetentionStorage", "GetOrganizationDataRetentionStorage",
             "PutProjectDataRetentionStorage", "StartTrustedAccessProgramOrganizationApplication"]
    project = [{"Name": kind} for kind in (["project"] if project_types is None else project_types)]
    return {"Name": "bedrock",
            "Operations": [{"Name": name, "AuthorizedActions": [{"Service": "bedrock", "Name": name},
                                                                {"Service": "bedrock", "Name": "CallWithBearerToken"}],
                            "SDK": [{"Name": "bedrock"}]} for name in names],
            "Actions": [{"Name": "PutOrganizationDataRetentionStorage"},
                        {"Name": "GetOrganizationDataRetentionStorage"},
                        {"Name": "PutProjectDataRetentionStorage", "Resources": [{"Name": "project"}]},
                        {"Name": "StartTrustedAccessProgramOrganizationApplication"}, {"Name": "CallWithBearerToken"},
                        {"Name": "UpdateProject", "Resources": project}, {"Name": "GetProject", "Resources": project}]}


ORGANIZATIONS = {"Name": "organizations", "Operations": [], "Actions": [{"Name": "DescribeOrganization"}]}
CONTROL_MODEL = {"operations": {
    "PutOrganizationDataRetentionStorage": {"http": {"requestUri": "/v1/data_retention/organization-storage/"
                                                                   "{modelProvider}"}},
    "GetOrganizationDataRetentionStorage": {"http": {"requestUri": "/v1/data_retention/organization-storage/"
                                                                   "{modelProvider}"}},
    "PutProjectDataRetentionStorage": {"http": {"requestUri": "/v1/projects/{projectIdentifier}/data_retention/"
                                                              "storage/{modelProvider}"}}}}


def test_the_organization_and_project_scopes_give_their_operations_the_actions_their_callers_need():
    found = r.bedrock_scope_companions([bedrock_control(), ORGANIZATIONS], scope_source(),
                                       {"bedrock": CONTROL_MODEL})["bedrock"]
    assert found["StartTrustedAccessProgramOrganizationApplication"] == [
        {"action": "organizations:DescribeOrganization", "always": True, "anyResource": True, "keys": {},
         "callerPolicyWhenChained": False}]
    # Both programs give an organization's storage DescribeOrganization, each for its provider's.
    describe = {"action": "organizations:DescribeOrganization", "member": "/modelProvider",
                "values": ["anthropic", "openai"], "anyResource": True, "keys": {}, "callerPolicyWhenChained": False}
    assert found["PutOrganizationDataRetentionStorage"] == [describe]
    assert found["GetOrganizationDataRetentionStorage"] == [describe]
    # Only the OpenAI program gives a project's storage the project's actions.
    assert found["PutProjectDataRetentionStorage"] == [
        {"action": f"bedrock:{action}", "member": "/modelProvider", "values": ["openai"], "types": ["project"],
         "callerPolicyWhenChained": False} for action in ("UpdateProject", "GetProject")]
    document = anchored()
    document["companions"] = {"bedrock": found}
    assert r.validate(document, []) == []
    assert r.bedrock_scope_companions([bedrock_control(), ORGANIZATIONS], None) == {}


@pytest.mark.parametrize("documents, source, message", [
    ([bedrock_control(), {**ORGANIZATIONS, "Actions": [{"Name": "DescribeOrganization",
                                                        "Resources": [{"Name": "organization"}]}]}],
     scope_source(), "gives a resource type"),
    ([bedrock_control(["model"]), ORGANIZATIONS], scope_source(), "on the project ARN"),
    ([bedrock_control(), ORGANIZATIONS],
     scope_source([storage_row(PSP, "Organization", "openai", ["organizations:DescribeOrganization"],
                               {"on": "*"}) | {"path": "/v1/data_retention/storage/openai"}]), "does not take"),
    ([bedrock_control(), ORGANIZATIONS],
     scope_source([storage_row(PSP, "Organization", "openai", ["organizations:DescribeOrganization"],
                               {"on": "*"}) | {"own": "bedrock:*AccountDataRetentionStorage"}]), "names no operation"),
    ([bedrock_control(), ORGANIZATIONS],
     scope_source([storage_row(PSP, "Project", "openai", ["bedrock:UpdateProject"], {"on": "*"})]),
     "on \\*, but the reference gives it the resource types"),
    ([bedrock_control()], scope_source(), "does not list"),
])
def test_scope_permissions_the_reference_or_botocore_do_not_bear_out_fail_the_generation(documents, source, message):
    with pytest.raises(ValueError, match=message):
        r.bedrock_scope_companions(documents, source, {"bedrock": CONTROL_MODEL})


@pytest.mark.parametrize("companion", [
    # A member on its own any value of which calls for it, or no keys, for one checked on *.
    {"action": "organizations:DescribeOrganization", "member": "modelProvider", "anyResource": True, "keys": {},
     "callerPolicyWhenChained": False},
    {"action": "organizations:DescribeOrganization", "member": "/modelProvider", "values": ["openai"],
     "anyResource": True, "callerPolicyWhenChained": False},
    {"action": "organizations:DescribeOrganization", "member": "/modelProvider", "values": [],
     "anyResource": True, "keys": {}, "callerPolicyWhenChained": False},
    {"action": "organizations:DescribeOrganization", "member": "/model provider", "anyResource": True, "keys": {},
     "callerPolicyWhenChained": False},
    # Checked on what a slash naming no label of the URI names, on paths out of order or repeated, or of no type.
    {"action": "bedrock:InvokeModel", "member": "a.b", "on": ["/model.provider"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "/", "on": ["/"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "a.b", "on": ["c.d", "a.b"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "a.b", "on": ["a.b", "a.b"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "a.b", "on": ["a.b"], "types": [], "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "a.b", "on": ["a.b"], "callerPolicyWhenChained": False},
    {"action": "bedrock:InvokeModel", "member": "a..b", "on": ["a..b"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    # Another namespace's action on a type that namespace does not give, or on no member's value.
    {"action": "secretsmanager:GetSecretValue", "member": "a.b", "on": ["a.b"], "types": ["foundation-model"],
     "callerPolicyWhenChained": False},
    {"action": "secretsmanager:GetSecretValue", "member": "a.b", "types": ["Secret"], "callerPolicyWhenChained": False},
])
def test_a_malformed_companion_a_path_to_a_member_calls_for_is_rejected(companion):
    document = anchored()
    document["companions"] = {"bedrock": {"Rerank": [companion]}}
    assert any("companions bedrock:Rerank" in problem for problem in r.validate(document, []))


SSM_GET_ACTIONS = {"Name": "ssm", "Operations": [], "Actions": [
    {"Name": "GetParameter", "Resources": [{"Name": "parameter"}]},
    {"Name": "GetParameters", "Resources": [{"Name": "parameter"}]}]}
SECRET_READS = {"Name": "secretsmanager", "Operations": [], "Actions": [
    {"Name": "GetSecretValue", "Resources": [{"Name": "Secret"}]}]}
SECRET_REFERENCES = {
    "path": {"path": "/aws/reference/secretsmanager/",
             "sentence": "When you reference a Secrets Manager secret, the name must begin with the following "
                         "reserved path: /aws/reference/secretsmanager/."},
    "operations": {"operations": ["GetParameter", "GetParameters"],
                   "sentence": "You can only retrieve Secrets Manager secrets by using the GetParameter and "
                               "GetParameters API operations."},
    "refusal": {"sentence": "If you reference a Secrets Manager secret in a Parameter Store parameter, and you "
                            "don't have permission to access that secret, then the reference fails."},
    "permission": {"action": "secretsmanager:GetSecretValue",
                   "sentence": "secretsmanager:GetSecretValue \u2014 Required if you are referencing a Secrets Manager "
                               "secret either directly or if your Systems Manager Parameter Store parameter is "
                               "referencing a Secrets Manager secret in a task definition."}}


def test_each_read_of_a_parameter_referencing_a_secret_needs_the_permission_the_guide_names_on_it():
    found = r.secret_references([SSM_GET_ACTIONS, SECRET_READS], SECRET_REFERENCES)
    reference = {"action": "secretsmanager:GetSecretValue", "type": "Secret", "path": "/aws/reference/secretsmanager/"}
    assert found == {"ssm:GetParameter": reference, "ssm:GetParameters": reference}
    document = anchored()
    document["secretReferences"] = found
    assert r.validate(document, []) == []
    assert r.secret_references([SECRET_READS], SECRET_REFERENCES) == {}


def test_a_reference_the_service_reference_does_not_list_fails_rather_than_dropping_a_check():
    with pytest.raises(ValueError, match="the resource types \\[\\], not one"):
        r.secret_references([SSM_GET_ACTIONS], SECRET_REFERENCES)
    with pytest.raises(ValueError, match="GetParametersByPath reads a secret"):
        r.secret_references([SSM_GET_ACTIONS, SECRET_READS], {**SECRET_REFERENCES, "operations": {
            "operations": ["GetParameter", "GetParametersByPath"], "sentence": "x"}})


@pytest.mark.parametrize("reference", [
    "secretsmanager:GetSecretValue",
    {"action": "secretsmanager:GetSecretValue", "type": "Secret"},
    {"action": "ssm:GetParameter", "type": "Secret", "path": "/aws/reference/secretsmanager/"},
    {"action": "secretsmanager:GetSecretValue", "type": "Secret", "path": "aws/reference"},
    {"action": "secretsmanager:GetSecretValue", "type": "Secret", "path": "/aws/reference/secretsmanager/",
     "viaService": "secretsmanager:ViaService"},
])
def test_a_malformed_secret_reference_is_refused(reference):
    document = anchored()
    document["secretReferences"] = {"ssm:GetParameter": reference}
    assert any("secretReferences ssm:GetParameter" in problem for problem in r.validate(document, []))


# --------------------------------------------------------------------------- #
# API Gateway's additional authorization controls
# --------------------------------------------------------------------------- #

def _members(**members) -> dict:
    return {"type": "structure", "members": {name: spec if isinstance(spec, dict) else {"shape": spec}
                                             for name, spec in members.items()}}


def _apigateway_model() -> dict:
    """A REST API, a domain name holding mutual TLS settings, a portal including products, and their routes."""
    label = {"shape": "String", "location": "uri"}
    shapes = {
        "String": {"type": "string"}, "Blob": {"type": "blob"},
        "Strings": {"type": "list", "member": {"shape": "String"}},
        "MapOfString": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
        "Op": {"type": "string", "enum": ["add", "remove", "replace", "move", "copy", "test"]},
        "PatchOperation": _members(op="Op", path="String", value="String"),
        "PatchOperations": {"type": "list", "member": {"shape": "PatchOperation"}},
        "MutualTlsAuthentication": _members(truststoreUri="String"),
        "RestApi": _members(id="String", name="String", policy="String"),
        "DomainName": _members(domainName="String", domainNameArn="String",
                               mutualTlsAuthentication="MutualTlsAuthentication"),
        "Portal": _members(portalId="String", includedPortalProductArns="Strings"),
        "CreateRestApiRequest": _members(name="String", policy="String", tags="MapOfString"),
        "UpdateRestApiRequest": _members(restApiId={**label, "locationName": "restapi_id"},
                                         patchOperations="PatchOperations"),
        "ImportRestApiRequest": {**_members(body="Blob"), "payload": "body"},
        "DomainNameRequest": _members(domainName={**label, "locationName": "domain_name"}),
        "UpdateDomainNameRequest": _members(domainName={**label, "locationName": "domain_name"},
                                            patchOperations="PatchOperations"),
        "TagResourceRequest": _members(resourceArn={**label, "locationName": "resource_arn"}, tags="MapOfString"),
        "PortalRequest": _members(portalId={**label, "locationName": "portalId"}),
    }
    routes = {"CreateRestApi": ("POST", "CreateRestApiRequest", "RestApi"),
              "UpdateRestApi": ("PATCH", "UpdateRestApiRequest", "RestApi"),
              "ImportRestApi": ("POST", "ImportRestApiRequest", "RestApi"),
              "GetDomainName": ("GET", "DomainNameRequest", "DomainName"),
              "UpdateDomainName": ("PATCH", "UpdateDomainNameRequest", "DomainName"),
              "DeleteDomainName": ("DELETE", "DomainNameRequest", None),
              "TagResource": ("PUT", "TagResourceRequest", None),
              "GetPortal": ("GET", "PortalRequest", "Portal"),
              "PublishPortal": ("POST", "PortalRequest", None)}
    operations = {name: {"http": {"method": method, "requestUri": "/"}, "input": {"shape": request},
                         **({"output": {"shape": output}} if output else {})}
                  for name, (method, request, output) in routes.items()}
    return {"metadata": {"protocol": "rest-json", "apiVersion": "2015-07-09"}, "operations": operations,
            "shapes": shapes}


APIGATEWAY_LISTED = {"CreateRestApi": ["POST", "UpdateRestApiPolicy"],
                     "UpdateRestApi": ["DELETE", "PATCH", "UpdateRestApiPolicy"],
                     "ImportRestApi": ["POST", "UpdateRestApiPolicy"],
                     "UpdateDomainName": ["AddCertificateToDomain", "PATCH", "RemoveCertificateFromDomain"],
                     "DeleteDomainName": ["DELETE", "RemoveCertificateFromDomain"],
                     "TagResource": ["PATCH", "PUT"],
                     "PublishPortal": ["GetPortalProduct", "POST"]}
APIGATEWAY_TYPES = {"UpdateRestApiPolicy": ["RestApi"], "AddCertificateToDomain": ["DomainName"],
                    "RemoveCertificateFromDomain": ["DomainName"], "GetPortalProduct": ["PortalProduct"],
                    "PATCH": ["DomainName", "RestApi"]}
APIGATEWAY_SOURCE = {
    "actions": [{"model": "apigateway", "action": "AddCertificateToDomain",
                 "description": "Grants permission to add certificates for mutual TLS authentication to a domain name"},
                {"model": "apigateway", "action": "RemoveCertificateFromDomain",
                 "description": "Grants permission to remove certificates for mutual TLS authentication from a domain "
                                "name"}],
    "tagging": {"action": "PATCH"},
    "policy": {"extension": "x-amazon-apigateway-policy", "description": "Specifies a resource policy for a REST API."},
    "disabling": [{"model": "apigateway", "command": "update-domain-name", "op": "replace",
                   "path": "/mutualTlsAuthentication/truststoreUri"},
                  {"model": "apigatewayv2", "command": "update-domain-name", "option": "mutual-tls-authentication",
                   "member": "TruststoreUri"}]}
APIGATEWAY_ROLES = {"patchPath": {"model": "apigateway"},
                    "documents": [{"model": "apigateway", "operation": "ImportRestApi", "member": "body"}]}


def _apigateway_reference() -> dict:
    return {"Name": "apigateway",
            "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in kinds]}
                        for name, kinds in APIGATEWAY_TYPES.items()],
            "Operations": [{"Name": name, "SDK": [{"Name": "apigateway", "Method": name, "Package": "Boto3"}],
                            "AuthorizedActions": [{"Service": "apigateway", "Name": action} for action in listed]}
                           for name, listed in APIGATEWAY_LISTED.items()]}


def test_api_gateway_s_controls_are_bound_to_what_the_request_carries_or_the_resource_holds():
    found, unbound = r.apigateway_companions([_apigateway_reference()], APIGATEWAY_SOURCE, APIGATEWAY_ROLES,
                                             models={"apigateway": _apigateway_model()})
    policy = {"action": "apigateway:UpdateRestApiPolicy", "callerPolicyWhenChained": False}
    certificate = {"callerPolicyWhenChained": False}
    assert found == {"apigateway": {
        # By its name: a create carrying the member, an update patching its path, an import's definition giving it.
        "CreateRestApi": [{**policy, "member": "policy"}],
        "UpdateRestApi": [{**policy, "member": "patchOperations[path=/policy].op"}],
        "ImportRestApi": [{**policy, "member": "x-amazon-apigateway-policy"}],
        # By its description, each for the patch operation of its verb, adding for a replacing one too, which is read as
        # removing where it leaves the path empty, and held where the request names no such patch.
        "UpdateDomainName": [
            {"action": "apigateway:AddCertificateToDomain", **certificate,
             "member": "patchOperations[path=/mutualTlsAuthentication].op", "values": ["add", "replace"]},
            {"action": "apigateway:RemoveCertificateFromDomain", **certificate,
             "member": "patchOperations[path=/mutualTlsAuthentication].op", "values": ["remove"]}],
        "DeleteDomainName": [{"action": "apigateway:RemoveCertificateFromDomain", **certificate,
                              "held": "mutualTlsAuthentication"}],
        # By its types, on the ARNs the record holds of them, and tags' PATCH on the resource the URI names.
        "PublishPortal": [{"action": "apigateway:GetPortalProduct", "held": "includedPortalProductArns",
                           "types": ["PortalProduct"], "callerPolicyWhenChained": False}],
        "TagResource": [{"action": "apigateway:PATCH", "member": "/resource_arn", "on": ["/resource_arn"],
                         "types": ["DomainName", "RestApi"], "callerPolicyWhenChained": False}]}}
    # Another method listed beside the route's own is bound to nothing a source names.
    assert unbound == ["UpdateRestApi (apigateway): DELETE"]


def test_a_body_giving_a_truststore_needs_the_action_adding_it_and_an_empty_one_the_action_removing_it():
    label = {"shape": "String", "location": "uri", "locationName": "domainName"}
    truststore = {"shape": "MutualTlsAuthenticationInput", "locationName": "mutualTlsAuthentication"}
    model = {"metadata": {"protocol": "rest-json", "apiVersion": "2018-11-29"},
             "operations": {"UpdateDomainName": {"http": {"method": "PATCH", "requestUri": "/v2/domainnames"},
                                                 "input": {"shape": "UpdateDomainNameRequest"},
                                                 "output": {"shape": "UpdateDomainNameResponse"}}},
             "shapes": {"String": {"type": "string"},
                        "MutualTlsAuthenticationInput": _members(TruststoreUri="String"),
                        "UpdateDomainNameRequest": _members(DomainName=label, MutualTlsAuthentication=truststore),
                        "UpdateDomainNameResponse": _members(DomainName="String", MutualTlsAuthentication=truststore)}}
    reference = _apigateway_reference()
    reference["Operations"] = [{**operation, "SDK": [{"Name": "apigatewayv2", "Method": "UpdateDomainName",
                                                      "Package": "Boto3"}]}
                               for operation in reference["Operations"] if operation["Name"] == "UpdateDomainName"]
    source = {**APIGATEWAY_SOURCE, "actions": [{**action, "model": "apigatewayv2"}
                                               for action in APIGATEWAY_SOURCE["actions"]]}
    member = {"member": "mutualTlsAuthentication.*", "callerPolicyWhenChained": False}
    added = {"action": "apigateway:AddCertificateToDomain", **member, "emptied": False}
    removed = {"action": "apigateway:RemoveCertificateFromDomain", **member, "emptied": True}
    assert r.apigateway_companions([reference], source, APIGATEWAY_ROLES, models={"apigatewayv2": model}) == (
        {"apigateway": {"UpdateDomainName": [added, removed]}}, [])
    document = anchored()
    document["companions"] = {"apigateway": {"UpdateDomainName": [added, removed]}}
    assert r.validate(document, []) == []
    # Without the page showing an empty value, nothing says which of the two a request needs.
    assert r.apigateway_companions([reference], {**source, "disabling": []}, APIGATEWAY_ROLES,
                                   models={"apigatewayv2": model}) == (
        {}, ["UpdateDomainName (apigatewayv2): AddCertificateToDomain",
             "UpdateDomainName (apigatewayv2): RemoveCertificateFromDomain"])


@pytest.mark.parametrize("changed", [{"emptied": "true"}, {"member": "mutualTlsAuthentication"}, {"values": ["x"]},
                                     {"carried": "aws:PrincipalTag/x"}])
def test_a_malformed_companion_an_empty_value_calls_for_is_refused(changed):
    document = anchored()
    document["companions"] = {"apigateway": {"UpdateDomainName": [{
        "action": "apigateway:RemoveCertificateFromDomain", "member": "mutualTlsAuthentication.*", "emptied": True,
        "callerPolicyWhenChained": False, **changed}]}}
    assert any("companions apigateway:UpdateDomainName" in problem for problem in r.validate(document, []))


def test_api_gateway_s_controls_need_their_sources():
    assert r.apigateway_companions([_apigateway_reference()], None, APIGATEWAY_ROLES,
                                   models={"apigateway": _apigateway_model()}) == ({}, [])
    # Without the patch path's model or the imported documents, a patch or a definition binds nothing.
    found, unbound = r.apigateway_companions([_apigateway_reference()], APIGATEWAY_SOURCE, {},
                                             models={"apigateway": _apigateway_model()})
    assert "UpdateRestApi" not in found["apigateway"] and "ImportRestApi" not in found["apigateway"]
    assert "UpdateRestApi (apigateway): UpdateRestApiPolicy" in unbound
    assert "ImportRestApi (apigateway): UpdateRestApiPolicy" in unbound


# --------------------------------------------------------------------------- #
# stepFunctionsTasks: the calls of a task's integration, the HTTP Task's checks, the keys of a task's assumed role
# --------------------------------------------------------------------------- #

STATE_MACHINE_FORMAT = "arn:${Partition}:states:${Region}:${Account}:stateMachine:${StateMachineName}"
EXECUTION_FORMAT = "arn:${Partition}:states:${Region}:${Account}:execution:${StateMachineName}:${ExecutionId}"
STATES_TASKS = {"Name": "states", "Operations": [], "Actions": [
    {"Name": "InvokeHTTPEndpoint"}, {"Name": "StartExecution", "Resources": [{"Name": "statemachine"}]},
    {"Name": "DescribeExecution", "Resources": [{"Name": "execution"}, {"Name": "express"}]},
    {"Name": "RedriveExecution", "Resources": [{"Name": "execution"}]}],
                "Resources": [{"Name": "activity", "ARNFormats": ["arn:${Partition}:states:${Region}:${Account}:"
                                                                  "activity:${ActivityName}"]},
                              {"Name": "execution", "ARNFormats": [EXECUTION_FORMAT]},
                              {"Name": "labelled execution", "ARNFormats": [
                                  "arn:${Partition}:states:${Region}:${Account}:execution:${StateMachineName}/"
                                  "${MapRunLabel}:${ExecutionId}"]},
                              {"Name": "statemachine", "ARNFormats": [STATE_MACHINE_FORMAT]}],
                "ConditionKeys": [{"Name": "states:HTTPEndpoint"}, {"Name": "states:HTTPMethod"}]}
EMR_TASKS = {"Name": "elasticmapreduce", "Operations": [], "Actions": [
    {"Name": "RunJobFlow"}, {"Name": "ListInstanceFleets"}, {"Name": "ModifyInstanceFleet"},
    {"Name": "AddJobFlowSteps"}, {"Name": "DescribeStep"}, {"Name": "CancelSteps"}]}
ECS_TASKS = {"Name": "ecs", "Operations": [], "Actions": [
    {"Name": "RunTask"}, {"Name": "StopTask"}, {"Name": "DescribeTasks"}, {"Name": "DescribeTaskDefinition"},
    {"Name": "TagResource"}]}
EVENTS_TASKS = {"Name": "events", "Operations": [],
                "Actions": [{"Name": "RetrieveConnectionCredentials", "Resources": [{"Name": "connection"}]},
                            {"Name": "PutTargets"}, {"Name": "PutRule"}, {"Name": "DescribeRule"}],
                "Resources": [{"Name": "connection", "ARNFormats": [
                    "arn:${Partition}:events:${Region}:${Account}:connection/${ConnectionName}"]}]}
SECRETS_TASKS = {**SECRETS_OPERATIONS, "Operations": []}
STS_TASKS = {"Name": "sts", "Operations": [], "Actions": [
    {"Name": "AssumeRole", "ActionConditionKeys": ["sts:ExternalId", "sts:RoleSessionName"],
     "Resources": [{"Name": "role"}]}]}
IAM_TASKS = {"Name": "iam", "Operations": [], "Actions": [], "Resources": [
    {"Name": "role", "ARNFormats": ["arn:${Partition}:iam::${Account}:role/${RoleNameWithPath}"]}]}
TASK_DOCUMENTS = [STATES_TASKS, EMR_TASKS, ECS_TASKS, EVENTS_TASKS, SECRETS_TASKS, STS_TASKS, IAM_TASKS]
FLEET_FIRST = {"operation": "ListInstanceFleets", "member": "InstanceFleetId",
               "sentence": "At runtime the InstanceFleetId is determined automatically by the service integration by "
                           "calling ListInstanceFleets and parsing the result."}
MACHINE = "arn:aws:states:us-east-2:111122223333:stateMachine:testCrossAccount"
TRUST = {"page": "concepts", "sentence": "The `sts:ExternalId` field further controls who can assume the role.",
         "statement": {"actions": ["sts:AssumeRole"], "principal": {"AWS": "arn:aws:iam::111122223333:role/Execution"},
                       "conditions": {"StringEquals": {"sts:ExternalId": MACHINE}}}}


def task_source() -> dict:
    return {
        "integrations": [{"page": "connect-emr", "service": "elasticmapreduce", "apis": [
            {"api": "createCluster", "operations": ["RunJobFlow"]},
            {"api": "createCluster.sync", "operations": ["RunJobFlow"]},
            {"api": "modifyInstanceFleetByName", "operations": ["ModifyInstanceFleet"], "calledFirst": FLEET_FIRST},
            {"api": "addStep", "operations": ["AddJobFlowSteps"]},
            {"api": "cancelStep", "operations": ["CancelSteps"]}]}],
        "httpTask": {
            "resource": "http:invoke",
            "permissions": ["states:InvokeHTTPEndpoint", "events:RetrieveConnectionCredentials",
                            "secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"],
            "policy": [
                {"actions": ["states:InvokeHTTPEndpoint"],
                 "resources": ["arn:aws:states:us-east-2:123456789012:stateMachine:myStateMachine"],
                 "conditions": {"StringEquals": {"states:HTTPMethod": "GET"},
                                "StringLike": {"states:HTTPEndpoint": "https://api.stripe.com/*"}}},
                {"actions": ["events:RetrieveConnectionCredentials"],
                 "resources": ["arn:aws:events:us-east-2:123456789012:connection/oauth_connection/aeabd89e"]},
                {"actions": ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"],
                 "resources": ["arn:aws:secretsmanager:*:*:secret:events!connection/*"]}],
            "scopes": [{"action": "states:InvokeHTTPEndpoint", "resource": "state machine", "sentence": "You can..."}],
            "fields": {"ApiEndpoint": ["https://api.stripe.com/v1/customers"], "Method": ["GET"]}},
        "assumedRoles": [copy.deepcopy(TRUST), {**copy.deepcopy(TRUST), "page": "tutorial"}],
        "syncTasks": {
            "polling": {"sentence": "Polling ...", "named": ["Describe", "Get"]},
            "events": {"sentence": "... so the role requires ...",
                       "named": ["events:PutTargets", "events:PutRule", "events:DescribeRule"]},
            "cancelling": {"sentence": "Cancelling ...", "named": ["Cancel", "Stop", "Terminate", "Delete"]},
            "integrations": [
                {"page": "connect-ecs", "service": "ecs", "sync": ["runTask"], "policies": [
                    {"heading": None, "tab": "Run a Job (.sync)", "pattern": "sync", "statements": [
                        {"actions": ["ecs:RunTask", "ecs:StopTask", "ecs:DescribeTasks", "ecs:TagResource",
                                     "ecs:DescribeTaskDefinition", "iam:PassRole"], "resources": ["*"]},
                        {"actions": ["events:PutTargets", "events:PutRule", "events:DescribeRule"],
                         "resources": ["arn:aws:events:us-east-1:1:rule/StepFunctionsGetEventsForECSTaskRule"]}]},
                    {"heading": None, "tab": "Request Response and Callback (.waitForTaskToken)", "pattern": "other",
                     "statements": [{"actions": ["ecs:RunTask", "ecs:TagResource", "ecs:DescribeTaskDefinition"],
                                     "resources": ["*"]}]}]},
                {"page": "connect-emr", "service": "elasticmapreduce", "sync": ["addStep"], "policies": [
                    {"heading": "`addStep`", "api": "addStep", "statements": [{"actions": [
                        "elasticmapreduce:AddJobFlowSteps", "elasticmapreduce:describeStep",
                        "elasticmapreduce:CancelSteps"]}]},
                    {"heading": "`cancelStep`", "api": "cancelStep",
                     "statements": [{"actions": ["elasticmapreduce:CancelSteps"]}]}]},
                # A page with no policy, saying where its permissions are instead, gives nothing.
                {"page": "connect-emr-eks", "service": "emr-containers", "sync": ["startJobRun"], "policies": [],
                 "permissionsAt": "To learn about configuring IAM permissions ..., see [How Step Functions ...]"}]},
        "distributedMap": [
            {"section": "Example of IAM policy for running a Distributed Map state", "statements": [
                {"actions": ["states:StartExecution"], "resources": ["arn:aws:states:us-east-1:1:stateMachine:m"]},
                {"actions": ["states:DescribeExecution"], "resources": ["arn:aws:states:us-east-1:1:execution:m:*"]}]},
            {"section": "Example of IAM policy for redriving a Distributed Map", "statements": [
                {"actions": ["states:RedriveExecution"],
                 "resources": ["arn:aws:states:us-east-2:1:execution:m/label:*"]}]}]}


def test_a_task_needs_what_the_guide_says_its_calls_and_the_http_task_need():
    assert r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()) == {
        "calls": {"elasticmapreduce:addStep": ["elasticmapreduce:AddJobFlowSteps"],
                  "elasticmapreduce:cancelStep": ["elasticmapreduce:CancelSteps"],
                  "elasticmapreduce:createCluster": ["elasticmapreduce:RunJobFlow"],
                  "elasticmapreduce:modifyInstanceFleetByName": ["elasticmapreduce:ListInstanceFleets",
                                                                 "elasticmapreduce:ModifyInstanceFleet"]},
        "http": {"resource": "http:invoke", "checks": [
            {"action": "states:InvokeHTTPEndpoint", "type": "statemachine",
             "keys": {"states:HTTPEndpoint": "ApiEndpoint", "states:HTTPMethod": "Method"}},
            {"action": "events:RetrieveConnectionCredentials", "type": "connection"},
            {"action": "secretsmanager:GetSecretValue", "type": "Secret"},
            {"action": "secretsmanager:DescribeSecret", "type": "Secret"}]},
        "assumedRole": {"action": "sts:AssumeRole", "keys": {"sts:ExternalId": {"namespace": "states",
                                                                                "type": "statemachine"}}},
        # What a .sync task needs besides its own call and its other patterns' grants (DescribeTaskDefinition), by
        # the guide's verbs, each spelled as the reference spells it; an API needing nothing more is left out.
        "sync": {"ecs:RunTask": {"poll": ["ecs:DescribeTasks"], "cancel": ["ecs:StopTask"],
                                 "events": ["events:DescribeRule", "events:PutRule", "events:PutTargets"]},
                 "elasticmapreduce:AddJobFlowSteps": {"poll": ["elasticmapreduce:DescribeStep"],
                                                      "cancel": ["elasticmapreduce:CancelSteps"], "events": []}},
        # A Map Run's needs by purpose, each on the one type of the action its resource fits.
        "distributedMap": {"redriving": [{"action": "states:RedriveExecution", "type": "execution"}],
                           "running": [{"action": "states:StartExecution", "type": "statemachine"},
                                       {"action": "states:DescribeExecution", "type": "execution"}]}}


def test_a_reference_without_step_functions_gives_no_task_needs():
    assert r.stepfunctions_tasks([EMR_TASKS], task_source()) == {}


def _changed_source(change) -> dict:
    source = task_source()
    change(source)
    return source


@pytest.mark.parametrize("change", [
    # A call the reference does not list, and a .sync row naming other calls than its API's.
    lambda source: source["integrations"][0]["apis"][0].update(operations=["CreateCluster"]),
    lambda source: source["integrations"][0]["apis"][1].update(operations=["RunJobFlow", "ListInstanceFleets"]),
    # A permission granted in no statement or in two, on a resource no type of it fits, or that the reference lacks.
    lambda source: source["httpTask"]["policy"].pop(1),
    lambda source: source["httpTask"]["policy"].append(copy.deepcopy(source["httpTask"]["policy"][1])),
    lambda source: source["httpTask"]["policy"][1].update(resources=["arn:aws:events:us-east-2:1:rule/r"]),
    lambda source: source["httpTask"]["permissions"].append("events:RetrieveCredentials"),
    # An action of no resource type the page scopes nowhere.
    lambda source: source["httpTask"].update(scopes=[]),
    # A condition on a key the reference does not list, matching no field or several, or of another operator.
    lambda source: source["httpTask"]["policy"][0]["conditions"]["StringEquals"].update({"states:Other": "GET"}),
    lambda source: source["httpTask"]["policy"][0]["conditions"]["StringEquals"].update({"states:HTTPMethod": "PUT"}),
    lambda source: source["httpTask"]["fields"].update(Path=["GET"]),
    lambda source: source["httpTask"]["policy"][0].update(conditions={"ArnLike": {"states:HTTPMethod": "GET"}}),
    # A trust policy conditioning a key the reference does not list for the action, or on no resource of it, or
    # differing between the pages.
    lambda source: source["assumedRoles"][0]["statement"].update(
        conditions={"StringEquals": {"sts:SourceIdentity": MACHINE}}),
    lambda source: source["assumedRoles"][0]["statement"].update(
        conditions={"StringEquals": {"sts:ExternalId": "my-external-id"}}),
    lambda source: source["assumedRoles"][1]["statement"].update(conditions={}),
    lambda source: source["assumedRoles"][0]["statement"].update(principal={"Service": "states.amazonaws.com"}),
    lambda source: source.update(assumedRoles=[]),
    # An events action, or one of the API's own namespace, the reference does not list.
    lambda source: source["syncTasks"]["events"]["named"].append("events:PutEvents"),
    lambda source: source["syncTasks"]["integrations"][0]["policies"][0]["statements"][0]["actions"].append(
        "ecs:DescribeTask"),
    # A policy whose own call is neither named as its API nor given by the guide's table.
    lambda source: source["syncTasks"]["integrations"][0].update(sync=["runTasks"]),
    # A page with no policy not saying where its permissions are.
    lambda source: source["syncTasks"]["integrations"][2].pop("permissionsAt"),
    # No policy for running a Distributed Map, whose run Floci checks.
    lambda source: source["distributedMap"].pop(0),
    # A Distributed Map policy saying no purpose, or granted on a resource no type of its action fits.
    lambda source: source["distributedMap"][0].update(section="Distributed Map permissions"),
    lambda source: source["distributedMap"][0]["statements"][1].update(
        resources=["arn:aws:states:us-east-1:1:stateMachine:m"]),
    # A statement granted on a resource that fits its action's type, and on one that fits none.
    lambda source: source["distributedMap"][0]["statements"][0].update(
        resources=["arn:aws:states:us-east-1:1:stateMachine:m", "arn:aws:states:us-east-1:1:activity:a"]),
])
def test_a_guide_the_reference_does_not_bear_out_fails_the_generation(change):
    with pytest.raises(ValueError):
        r.stepfunctions_tasks(TASK_DOCUMENTS, _changed_source(change))


@pytest.mark.parametrize("broken", [
    {"calls": {}, "http": {}, "assumedRole": {}, "sync": {}, "distributedMap": {}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()), "calls": {"elasticmapreduce:addStep": ["emr:AddSteps"]}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "http": {"resource": "http:invoke", "checks": [{"action": "states:InvokeHTTPEndpoint"}]}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "assumedRole": {"action": "sts:AssumeRole", "keys": {"sts:ExternalId": "statemachine"}}},
    # A poll of another namespace than the call's, a .sync task needing nothing, unsorted needs, no Map needs.
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "sync": {"ecs:RunTask": {"poll": ["events:DescribeRule"], "cancel": [], "events": []}}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "sync": {"ecs:RunTask": {"poll": [], "cancel": [], "events": []}}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "sync": {"ecs:RunTask": {"poll": ["ecs:Get", "ecs:Describe"], "cancel": [], "events": []}}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()), "distributedMap": {}},
    {**r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()),
     "distributedMap": {"redriving": [{"action": "states:RedriveExecution", "type": "execution"}]}},
    {key: value for key, value in r.stepfunctions_tasks(TASK_DOCUMENTS, task_source()).items() if key != "sync"},
])
def test_a_malformed_step_functions_task_section_is_refused(broken):
    document = r.build(ANCHOR_SERVICES, "a test", [])
    document["stepFunctionsTasks"] = r.stepfunctions_tasks(TASK_DOCUMENTS, task_source())
    assert r.validate(document, []) == []
    assert any(problem.startswith("stepFunctionsTasks is not") for problem in
               r.validate(dict(document, stepFunctionsTasks=broken), []))


# --------------------------------------------------------------------------- #
# companions: the secret a Data API request names, read as its caller
# --------------------------------------------------------------------------- #

def data_api_models() -> dict:
    """botocore's Data API request naming the cluster and the secret by ARN, and Secrets Manager's naming its secret by
    an id."""
    return {"rds-data": {"operations": {"ExecuteStatement": {"input": {"shape": "ExecuteStatementRequest"}}},
                         "shapes": {"Arn": {"type": "string"}, "SqlStatement": {"type": "string"},
                                    "ExecuteStatementRequest": {"type": "structure", "members": {
                                        "resourceArn": {"shape": "Arn"}, "secretArn": {"shape": "Arn"},
                                        "sql": {"shape": "SqlStatement"}}}}},
            "secretsmanager": {"operations": {"GetSecretValue": {"input": {"shape": "GetSecretValueRequest"}}},
                               "shapes": {"SecretIdType": {"type": "string"},
                                          "GetSecretValueRequest": {"type": "structure", "members": {
                                              "SecretId": {"shape": "SecretIdType"}}}}}}


def data_api_source(*statements: dict) -> dict:
    return {"minimumPolicy": {"statements": list(statements) or [
        {"actions": ["secretsmanager:GetSecretValue"],
         "resources": ["arn:aws:secretsmanager:*:*:secret:rds-db-credentials/*"]},
        {"actions": ["rds-data:ExecuteStatement"], "resources": ["arn:aws:rds:us-east-2:111122223333:cluster:prod"]}]}}


def test_another_namespaces_companion_on_what_the_request_names_is_of_that_namespaces_types():
    document = anchored()
    document["companions"] = {"rds-data": {"ExecuteStatement": [
        {"action": "secretsmanager:GetSecretValue", "member": "secretArn", "on": ["secretArn"], "types": ["Secret"],
         "callerPolicyWhenChained": False}]}}
    assert r.validate(document, [], types={"secretsmanager": frozenset({"Secret"})}) == []
    assert r.validate(document, []) == []
    assert any("companions rds-data:ExecuteStatement" in problem
               for problem in r.validate(document, [], types={"secretsmanager": frozenset({"SecretVersion"})}))


def test_the_types_of_a_namespace_are_the_service_references():
    secrets = {"Name": "secretsmanager", "Resources": [
        {"Name": "Secret", "ARNFormats": ["arn:${Partition}:secretsmanager:${Region}:${Account}:secret:${SecretId}"]}]}
    assert r.resource_types([secrets, {"Name": "rds-data"}]) == {"secretsmanager": frozenset({"Secret"}),
                                                                 "rds-data": frozenset()}
    assert "Secret" in r.resource_types()["secretsmanager"]


def test_a_data_api_request_needs_reading_the_secret_it_names():
    assert r.rds_data_companions([RDS_DATA, SECRETS_OPERATIONS], data_api_source(), data_api_models()) == {
        "rds-data": {"ExecuteStatement": [{"action": "secretsmanager:GetSecretValue", "member": "secretArn",
                                           "on": ["secretArn"], "types": ["Secret"],
                                           "callerPolicyWhenChained": False}]}}
    assert r.rds_data_companions([RDS_DATA, SECRETS_OPERATIONS], None) == {}


@pytest.mark.parametrize("statements", [
    # The secret's read on a resource no type of it fits, so the statements pair in no way.
    [{"actions": ["secretsmanager:GetSecretValue"], "resources": ["arn:aws:s3:::bucket"]},
     {"actions": ["rds-data:ExecuteStatement"], "resources": ["arn:aws:rds:us-east-2:111122223333:cluster:prod"]}],
    # The Data API's operations granted twice, so they pair in two ways.
    [{"actions": ["secretsmanager:GetSecretValue"], "resources": ["arn:aws:secretsmanager:*:*:secret:rds/*"]},
     {"actions": ["rds-data:ExecuteStatement"], "resources": ["arn:aws:rds:us-east-2:111122223333:cluster:prod"]},
     {"actions": ["rds-data:ExecuteStatement"], "resources": ["arn:aws:rds:us-east-2:111122223333:cluster:test"]}],
])
def test_a_minimum_policy_pairing_in_no_way_or_several_fails_the_generation(statements):
    with pytest.raises(ValueError):
        r.rds_data_companions([RDS_DATA, SECRETS_OPERATIONS], data_api_source(*statements), data_api_models())


def secretsmanager_documents() -> list[dict]:
    """The Service Reference's Secrets Manager operations and the AWS KMS actions they have Secrets Manager ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    return [{"Name": "secretsmanager", "Operations": [{"Name": name} for name in (
                "BatchGetSecretValue", "CreateSecret", "GetSecretValue", "PutSecretValue", "ReplicateSecretToRegions",
                "UpdateSecret")]},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in (
                "Decrypt", "Encrypt", "GenerateDataKey")]}]


def test_a_secretsmanager_read_asks_kms_to_decrypt_and_a_write_for_a_data_key_via_secretsmanager() -> None:
    found = r.secretsmanager_forwarded(secretsmanager_documents(), r.load_secretsmanager_kms_permissions())
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "secretsmanager",
           "calledVia": "secretsmanager.amazonaws.com",
           "context": {"member": "EncryptionContext", "pairs": {"SecretARN": "arn", "SecretVersionId": "given"}}}
    assert found == {"secretsmanager": {
        "BatchGetSecretValue": [{"action": "kms:Decrypt", **use}],
        "CreateSecret": [{"action": "kms:GenerateDataKey", **use}, {"action": "kms:Decrypt", **use}],
        "GetSecretValue": [{"action": "kms:Decrypt", **use}],
        "PutSecretValue": [{"action": "kms:GenerateDataKey", **use}],
        "ReplicateSecretToRegions": [{"action": "kms:Decrypt", **use}, {"action": "kms:GenerateDataKey", **use},
                                     {"action": "kms:Encrypt", **use}],
        "UpdateSecret": [{"action": "kms:GenerateDataKey", **use}, {"action": "kms:Decrypt", **use}],
    }}
    assert r.secretsmanager_forwarded([document for document in secretsmanager_documents()
                                       if document["Name"] != "secretsmanager"],
                                      r.load_secretsmanager_kms_permissions()) == {}


def test_secretsmanager_kms_uses_the_pages_do_not_give_are_refused() -> None:
    source = r.load_secretsmanager_kms_permissions()
    # PutSecretValue's API reference names no KMS action, so the encryption page decides.
    unlisted = {**source, "calls": {**source["calls"], "GenerateDataKey": {
        **source["calls"]["GenerateDataKey"], "operations": {"CreateSecret": "x"}}}}
    with pytest.raises(ValueError, match="does not list PutSecretValue"):
        r.secretsmanager_forwarded(secretsmanager_documents(), unlisted)
    # The API reference saying an action is not needed after all, or that one more is, fails rather than being ignored.
    update = source["required"]["UpdateSecret"]
    for changed in ({"notNeeded": [{"sentence": "x", "actions": ["kms:Decrypt"]}]},
                    {"needed": update["needed"] + [{"sentence": "x", "actions": ["kms:DescribeKey"]}]}):
        contradicted = {**source, "required": {**source["required"], "UpdateSecret": {**update, **changed}}}
        with pytest.raises(ValueError, match="the UpdateSecret API reference says"):
            r.secretsmanager_forwarded(secretsmanager_documents(), contradicted)
    # So does a page giving the requests another encryption context than the two pairs the table carries.
    for pairs in ({"SecretARN": "secret"}, {**source["context"]["pairs"], "SecretName": "name"}):
        with pytest.raises(ValueError, match="encryption context is not"):
            r.secretsmanager_forwarded(secretsmanager_documents(),
                                       {**source, "context": {**source["context"], "pairs": pairs}})
    # An operation the reference does not list is left out, as `forwarded` leaves one out.
    assert r.secretsmanager_forwarded(secretsmanager_documents(), source, {"RotateSecret": ("kms:Decrypt",)}) == {}


def logs_documents(**changed: dict) -> list[dict]:
    """The Service Reference's CloudWatch Logs operations and the AWS KMS actions the guide's statements match."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    written = {"FilterLogEvents": False, "GetLogEvents": False, "PutLogEvents": True, "StartQuery": False}
    return [{"Name": "logs",
             "Operations": [{"Name": name} for name in ("AssociateKmsKey", "CreateLogGroup", *written)],
             "Actions": [{"Name": name, "Annotations": {"Properties": {"IsWrite": writes}}}
                         for name, writes in written.items()], **changed},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in (
                "Decrypt", "DescribeKey", "Encrypt", "GenerateDataKey", "GenerateMac", "ReEncryptFrom", "ReEncryptTo")]
                + [{"Name": "DescribeCustomKeyStores"}]}]


LOGS_KMS_REQUESTS = {"kms": {"DescribeKey": {"KeyId": None}, "ReEncrypt": {"SourceEncryptionContext": None}, **{
    name: {"KeyId": None, "EncryptionContext": None} for name in ("Decrypt", "Encrypt", "GenerateDataKey")}}}


def test_a_log_groups_reads_need_decrypt_and_its_writes_one_of_what_the_guide_gives_a_caller() -> None:
    source = r.load_logs_kms_permissions()
    found = r.logs_forwarded(logs_documents(), source, LOGS_KMS_REQUESTS)
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "logs", "calledVia": "logs.amazonaws.com"}
    data = {**use, "context": {"member": "EncryptionContext", "key": "aws:logs:arn", "arn": "resource"}}
    assert found == {"logs": {
        "AssociateKmsKey": [{"action": "kms:DescribeKey", **use}],
        "CreateLogGroup": [{"action": "kms:DescribeKey", **use}],
        "FilterLogEvents": [{"action": "kms:Decrypt", **data}],
        "GetLogEvents": [{"action": "kms:Decrypt", **data}],
        "PutLogEvents": [{"action": f"kms:{name}", **data} for name in ("Decrypt", "Encrypt", "GenerateDataKey")],
        "StartQuery": [{"action": "kms:Decrypt", **data}],
    }}
    assert r.logs_forwarded(logs_documents()[1:], source, LOGS_KMS_REQUESTS) == {}
    grants = r.service_grants(logs_documents(), r.with_logs_grant({"grants": []}, source))
    assert grants == {"logs": {"kms": [f"kms:{name}" for name in (
        "Decrypt", "DescribeCustomKeyStores", "DescribeKey", "Encrypt", "GenerateDataKey", "ReEncryptFrom",
        "ReEncryptTo")]}}


@pytest.mark.parametrize("changed, message", [
    ({"viaService": {"key": "kms:ViaService", "value": "s3.region.amazonaws.com"}}, "endpoint"),
    ({"context": {"key": "aws:logs:arn", "arn": "log stream"}}, "not of the log group"),
    ({"associate": {"operations": ["CreateLogGroup"], "action": "kms:Decrypt", "statement": ["kms:Describe*"]}},
     "which its statement does not allow"),
    ({"service": {"reading": ["kms:GenerateMac"]}}, "not one action"),
    ({"readWrite": {"operations": ["GetLogEvents"], "statement": ["kms:Unlisted*", "kms:Decrypt"]}},
     "does not list"),
    ({"readWrite": {"operations": ["GetLogRecord"], "statement": ["kms:Decrypt"]}}, "does not say whether"),
])
def test_logs_kms_permissions_the_reference_does_not_bear_out_are_refused(changed: dict, message: str) -> None:
    source = {**r.load_logs_kms_permissions(), **changed}
    with pytest.raises(ValueError, match=message):
        r.logs_forwarded(logs_documents(), source, LOGS_KMS_REQUESTS)


def test_a_logs_operation_the_reference_does_not_list_or_a_read_with_no_context_is_refused() -> None:
    source = r.load_logs_kms_permissions()
    with pytest.raises(ValueError, match="names .'AssociateKmsKey', 'CreateLogGroup'"):
        r.logs_forwarded(logs_documents(Operations=[{"Name": name} for name in source["readWrite"]["operations"]]),
                         source, LOGS_KMS_REQUESTS)
    with pytest.raises(ValueError, match="an encryption context"):
        r.logs_forwarded(logs_documents(), source, {"kms": {}})


def test_a_log_anomaly_detectors_key_needs_what_its_create_handler_does() -> None:
    source = r.load_logs_kms_permissions()
    documents = logs_documents()
    documents[0]["Operations"].append({"Name": "CreateLogAnomalyDetector"})
    handlers = {"AWS::Logs::LogAnomalyDetector": {"handlers": {"create": [
        "logs:CreateLogAnomalyDetector", "kms:Encrypt", "kms:DescribeKey"]}}}
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "logs", "calledVia": "logs.amazonaws.com"}
    context = {"context": {"member": "EncryptionContext", "key": "aws:logs:arn", "arn": "resource"}}
    found = r.logs_forwarded(documents, source, LOGS_KMS_REQUESTS, handlers)["logs"]
    assert found["CreateLogAnomalyDetector"] == [{"action": "kms:Encrypt", **use, **context},
                                                 {"action": "kms:DescribeKey", **use}]
    handlers["AWS::Logs::LogAnomalyDetector"]["handlers"]["create"] = ["logs:CreateLogAnomalyDetector"]
    with pytest.raises(ValueError, match="needs no AWS KMS action any more"):
        r.logs_forwarded(documents, source, LOGS_KMS_REQUESTS, handlers)


def test_signing_a_hosted_zone_needs_what_the_handler_and_the_consoles_policy_both_have() -> None:
    key = {"Resources": [{"Name": "key"}]}
    documents = [{"Name": "route53", "Operations": [{"Name": name} for name in r.ROUTE53_SIGNING]},
                 {"Name": "kms", "Actions": [{"Name": name, **key} for name in ("DescribeKey", "GetPublicKey", "Sign")]}]
    use = {"type": "key", "endpoint": "route53"}
    needed = [{"action": "kms:DescribeKey", **use}, {"action": "kms:Sign", **use}]
    assert r.route53_forwarded(documents) == {"route53": {name: needed for name in r.ROUTE53_SIGNING}}
    assert r.route53_forwarded(documents[1:]) == {}
    grants = r.service_grants(documents, r.with_route53_signer({"grants": []}))
    assert grants["dnssec-route53"] == {"kms": ["kms:DescribeKey", "kms:GetPublicKey", "kms:Sign"]}
    lists = {kind: {"handlers": {handler: ["kms:DescribeKey"] for _, handler in r.ROUTE53_SIGNING.values()}}
             for kind, _ in r.ROUTE53_SIGNING.values()}
    with pytest.raises(ValueError, match="needs no kms:Sign any more"):
        r.route53_forwarded(documents, lists)


def dynamodb_documents(**changed: dict) -> list[dict]:
    """The Service Reference's DynamoDB operations of each kind and the AWS KMS actions the guide lists."""
    def action(name: str, kind: str, data: bool) -> dict:
        return {"Name": name, "Resources": [{"Name": kind}], "Annotations": {"Properties": {"IsDataPlane": data}}}

    context = ["kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys", "kms:ViaService"]
    return [{"Name": "dynamodb",
             "Operations": [{"Name": name, "AuthorizedActions": [{"Name": name}]} for name in (
                 "CreateTable", "DescribeTable", "ExportTableToPointInTime", "GetItem", "GetRecords", "PutItem",
                 "SearchVectors", "StartBulkPutItems")],
             "Actions": [action("CreateTable", "table", False), action("DescribeTable", "table", False),
                         action("ExportTableToPointInTime", "table", False), action("GetItem", "table", True),
                         action("GetRecords", "stream", True), action("PutItem", "table", True),
                         action("SearchVectors", "index", True), action("StartBulkPutItems", "table", False)],
             **changed},
            {"Name": "kms", "Actions": [
                {"Name": name, "Resources": [{"Name": "key"}],
                 "ActionConditionKeys": ["kms:ViaService"] if name == "DescribeKey" else context}
                for name in ("CreateGrant", "Decrypt", "DescribeKey", "Encrypt", "GenerateDataKey",
                             "GenerateDataKeyWithoutPlaintext", "ReEncryptFrom", "ReEncryptTo")]}]


DYNAMODB_KMS_REQUESTS = {"kms": {
    "CreateGrant": {name: None for name in ("KeyId", "GranteePrincipal", "GranteeServicePrincipal", "RetiringPrincipal",
                                            "RetiringServicePrincipal", "Operations", "Constraints")},
    "ReEncrypt": {"SourceEncryptionContext": None, "DestinationEncryptionContext": None},
    **{name: {"KeyId": None, "EncryptionContext": None} for name in ("Decrypt", "Encrypt", "GenerateDataKey",
                                                                     "GenerateDataKeyWithoutPlaintext")}}}
DYNAMODB_MODEL = {
    "metadata": {"endpointPrefix": "dynamodb"},
    "operations": {"CreateTable": {"input": {"shape": "CreateTableInput"}},
                   "GetItem": {"input": {"shape": "GetItemInput"}},
                   "DescribeTable": {"input": {"shape": "DescribeTableInput"}}},
    "shapes": {"CreateTableInput": {"type": "structure", "members": {"SSESpecification": {"shape": "SSE"}}},
               "SSE": {"type": "structure", "members": {"KMSMasterKeyId": {"shape": "String"}}},
               "GetItemInput": {"type": "structure", "members": {"TableName": {"shape": "String"}}},
               # A replica's key, in an entry of a list, is not the table's.
               "DescribeTableInput": {"type": "structure", "members": {"Replicas": {"shape": "Replicas"}}},
               "Replicas": {"type": "list", "member": {"shape": "SSE"}}, "String": {"type": "string"}}}


def test_choosing_a_tables_key_needs_what_the_guide_lists_and_accessing_the_table_decrypt() -> None:
    source = r.load_dynamodb_kms_permissions()
    found = r.dynamodb_forwarded(dynamodb_documents(), source, DYNAMODB_MODEL, DYNAMODB_KMS_REQUESTS)["dynamodb"]
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "dynamodb", "calledVia": "dynamodb.amazonaws.com"}
    pairs = {"aws:dynamodb:tableName": "name", "aws:dynamodb:subscriberId": "account"}
    data = {"action": "kms:Decrypt", **use, "context": {"member": "EncryptionContext", "pairs": pairs}}
    assert set(found) == {"CreateTable", "ExportTableToPointInTime", "GetItem", "PutItem", "SearchVectors",
                          "StartBulkPutItems"}
    assert all(uses == [data] for name, uses in found.items() if name != "CreateTable")
    chosen = {each["action"]: each for each in found["CreateTable"]}
    assert list(chosen) == source["select"]["actions"]
    assert chosen["kms:DescribeKey"] == {"action": "kms:DescribeKey", **use}
    assert chosen["kms:ReEncryptFrom"]["context"]["member"] == "SourceEncryptionContext"
    assert chosen["kms:ReEncryptTo"]["context"]["member"] == "DestinationEncryptionContext"
    assert chosen["kms:CreateGrant"] == {
        "action": "kms:CreateGrant", **use, "context": {"member": "Constraints.EncryptionContextSubset", "pairs": pairs},
        "request": {"GranteePrincipal": "dynamodb.<Region>.amazonaws.com",
                    "RetiringPrincipal": "dynamodb.<Region>.amazonaws.com", "Operations": source["grant"]["operations"]}}
    assert r.dynamodb_forwarded(dynamodb_documents()[1:], source, DYNAMODB_MODEL, DYNAMODB_KMS_REQUESTS) == {}


@pytest.mark.parametrize("changed, message", [
    ({"viaService": {"key": "kms:ViaService", "value": "s3.*.amazonaws.com"}}, "not DynamoDB's endpoint"),
    ({"context": {"aws:dynamodb:tableName": {"holds": "name of the table"}}}, "not the table's name and its account"),
    ({"access": {"action": "kms:GenerateMac"}}, "that accessing a table needs kms:GenerateMac"),
    ({"select": {"actions": ["kms:Decrypt"]}}, "leave out its grant"),
    ({"select": {"actions": ["kms:Unlisted"]}}, "does not give a key alone"),
])
def test_dynamodb_kms_permissions_the_reference_does_not_bear_out_are_refused(changed: dict, message: str) -> None:
    source = {**r.load_dynamodb_kms_permissions(), **changed}
    with pytest.raises(ValueError, match=message):
        r.dynamodb_forwarded(dynamodb_documents(), source, DYNAMODB_MODEL, DYNAMODB_KMS_REQUESTS)


def test_a_dynamodb_grant_or_operation_the_sources_disagree_on_is_refused() -> None:
    source = r.load_dynamodb_kms_permissions()
    grant = {**source["grant"], "constraintKeys": ["aws:dynamodb:tableName"]}
    with pytest.raises(ValueError, match="grant is constrained to"):
        r.dynamodb_forwarded(dynamodb_documents(), {**source, "grant": grant}, DYNAMODB_MODEL, DYNAMODB_KMS_REQUESTS)
    with pytest.raises(ValueError, match="does not list"):
        r.dynamodb_forwarded(dynamodb_documents(Operations=[
            {"Name": "PutItem", "AuthorizedActions": [{"Name": "PutItem"}]}]), source, DYNAMODB_MODEL,
            DYNAMODB_KMS_REQUESTS)
    without = {"kms": {**DYNAMODB_KMS_REQUESTS["kms"], "Decrypt": {"KeyId": None}}}
    with pytest.raises(ValueError, match="gives AWS KMS Decrypt no member EncryptionContext"):
        r.dynamodb_forwarded(dynamodb_documents(), source, DYNAMODB_MODEL, without)


EC2_AND_KMS = [{"Name": "ec2"}, *dynamodb_documents()[1:]]


def volume_keys(source: dict, via: dict | None = None, requests: dict | None = None) -> dict:
    return r.volume_keys(EC2_AND_KMS, source, r.load_via_services() if via is None else via,
                         DYNAMODB_KMS_REQUESTS if requests is None else requests)


def test_a_volumes_key_needs_what_the_guides_say_of_each_of_its_uses() -> None:
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "ec2", "calledVia": "ec2.amazonaws.com"}
    data = {**use, "context": {"member": "EncryptionContext", "pairs": {"aws:ebs:id": "given"}}}
    generate = {"action": "kms:GenerateDataKeyWithoutPlaintext", **data}
    decrypt = {"action": "kms:Decrypt", **data}
    assert volume_keys(r.load_ebs_kms_permissions()) == {"ec2": {
        "Encrypt": [generate],
        "EncryptUnencryptedSnapshot": [
            {"action": "kms:CreateGrant", **use,
             "request": {**dict.fromkeys(("GranteePrincipal", "GranteeServicePrincipal", "RetiringPrincipal",
                                         "RetiringServicePrincipal", "Constraints")),
                         "Operations": ["GenerateDataKeyWithoutPlaintext", "Decrypt"]}},
            generate, decrypt],
        "DecryptSnapshot": [decrypt],
        # The launch's Decrypt is the instance's own request, so attaching needs none of the caller.
        "Attach": [{"action": "kms:CreateGrant", **use,
                    "context": {"member": "Constraints.EncryptionContextSubset", "pairs": {"aws:ebs:id": "given"}},
                    "request": {"GranteePrincipal": "arn:<Partition>:sts::<Account>:assumed-role/"
                                                    "aws:ec2-infrastructure/<InstanceId>",
                                "Operations": ["Decrypt"]}}]}}
    assert r.volume_keys(EC2_AND_KMS[1:], r.load_ebs_kms_permissions(), {}, DYNAMODB_KMS_REQUESTS) == {}


@pytest.mark.parametrize("field, changed, message", [
    ("required", {"actions": ["kms:CreateGrant", "kms:Decrypt"]}, "leave out"),
    ("volume", {"action": "kms:GenerateDataKey"}, "not the kms:GenerateDataKey of every volume"),
    ("encryptedSnapshot", {"create": ["kms:Decrypt"]}, "from an encrypted snapshot need"),
    ("encryptedSnapshot", {"attach": ["kms:Decrypt"]}, "not one grant beside"),
    ("unencryptedSnapshot", {"attach": ["kms:CreateGrant", "kms:Encrypt"]}, "not one grant beside"),
    ("unencryptedSnapshot", {"create": ["kms:Encrypt"]}, "leave out"),
    ("launch", {"grant": {"action": "kms:CreateGrant", "constraint": "encryptionContextSubset",
                          "constraintKeys": ["aws:other"]}}, "constrained to"),
    ("failure", {"launchNeeds": "Nothing."}, "no longer needs an encrypted snapshot's key for decryption"),
])
def test_ebs_kms_permissions_the_sources_disagree_on_are_refused(field: str, changed: dict, message: str) -> None:
    source = r.load_ebs_kms_permissions()
    with pytest.raises(ValueError, match=message):
        volume_keys({**source, field: {**source[field], **changed}})


def test_a_volume_key_without_its_endpoint_or_its_requests_members_is_refused() -> None:
    source = r.load_ebs_kms_permissions()
    for via in ({}, {r.EBS_VIA_SERVICE: "ebs.AWS_region.amazonaws.com"}):
        with pytest.raises(ValueError, match="not Amazon EC2's endpoint for EBS"):
            volume_keys(source, via)
    for action, member in (("Decrypt", "EncryptionContext"), ("CreateGrant", "GranteePrincipal"),
                           ("CreateGrant", "Constraints"), ("CreateGrant", "Operations")):
        kms = DYNAMODB_KMS_REQUESTS["kms"]
        without = {"kms": {**kms, action: {name: None for name in kms[action] if name != member}}}
        with pytest.raises(ValueError, match=f"gives AWS KMS {action} no member .*{member}"):
            volume_keys(source, requests=without)


def test_a_volume_key_section_is_held_to_what_a_forwarded_request_is() -> None:
    keys = volume_keys(r.load_ebs_kms_permissions())

    def told() -> list[str]:
        return [each for each in r._section_problems({"volumeKeys": keys}, {}) if each.startswith("volumeKeys")]

    assert not told()
    keys["ec2"]["Encrypt"][0]["action"] = "ec2:CreateVolume"
    assert len(told()) == 1 and told()[0].startswith("volumeKeys ec2:Encrypt")
def sqs_documents() -> list[dict]:
    """The Service Reference's Amazon SQS operations and the AWS KMS actions they have Amazon SQS ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    return [{"Name": "sqs", "Operations": [{"Name": name} for name in (
                "ReceiveMessage", "SendMessage", "SendMessageBatch", "DeleteMessage")]},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in ("Decrypt", "GenerateDataKey")]}]


def test_an_sqs_send_asks_kms_for_a_data_key_and_to_decrypt_and_a_receive_to_decrypt_via_sqs() -> None:
    found = r.sqs_forwarded(sqs_documents(), r.load_sqs_kms_permissions(), r.load_via_services())
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "sqs", "calledVia": "sqs.amazonaws.com",
           "context": {"member": "EncryptionContext", "key": "aws:sqs:arn", "arn": "resource"}}
    send = [{"action": "kms:GenerateDataKey", **use}, {"action": "kms:Decrypt", **use}]
    assert found == {"sqs": {"ReceiveMessage": [{"action": "kms:Decrypt", **use}], "SendMessage": send,
                             "SendMessageBatch": send}}
    assert r.sqs_forwarded([document for document in sqs_documents() if document["Name"] != "sqs"],
                           r.load_sqs_kms_permissions(), r.load_via_services()) == {}


def test_sqs_kms_uses_the_pages_do_not_give_are_refused() -> None:
    source = r.load_sqs_kms_permissions()
    via = r.load_via_services()
    # The page saying the consumer needs more than kms:Decrypt fails rather than being ignored.
    wider = {**source, "consumer": {**source["consumer"], "needed": ["kms:Decrypt", "kms:GenerateDataKey"]}}
    with pytest.raises(ValueError, match="ReceiveMessage needs"):
        r.sqs_forwarded(sqs_documents(), wider, via)
    # An operation no sentence of the page gives a need is refused, an unlisted one is left out.
    narrower = {**source, "producer": {**source["producer"], "operations": ["SendMessage"]}}
    with pytest.raises(ValueError, match="does not say what SendMessageBatch needs"):
        r.sqs_forwarded(sqs_documents(), narrower, via)
    with pytest.raises(ValueError, match="does not say what DeleteMessage needs"):
        r.sqs_forwarded(sqs_documents(), source, via, {"DeleteMessage": ("kms:Decrypt",)})
    assert r.sqs_forwarded(sqs_documents(), source, via, {"PurgeQueue": ("kms:Decrypt",)}) == {}


def test_an_sqs_endpoint_the_kms_guide_names_otherwise_or_an_action_without_a_key_is_refused() -> None:
    source = r.load_sqs_kms_permissions()
    with pytest.raises(ValueError, match="ViaService value"):
        r.sqs_forwarded(sqs_documents(), source, {r.SQS_VIA_SERVICE_NAME: "queue.AWS_region.amazonaws.com"})
    with pytest.raises(ValueError, match="ViaService value"):
        r.sqs_forwarded(sqs_documents(), source, {})
    documents = sqs_documents()
    documents[1]["Actions"][0]["Resources"] = [{"Name": "key"}, {"Name": "alias"}]
    with pytest.raises(ValueError, match="does not give a key alone"):
        r.sqs_forwarded(documents, source, r.load_via_services())


def test_the_services_that_send_to_a_queue_are_given_the_actions_of_its_producer() -> None:
    source = r.load_sqs_kms_permissions()
    via = r.load_via_services()
    assert set(source["eventSources"]["actions"]) == set(source["producer"]["needed"])
    for changed in ({"sources": source["eventSources"]["sources"], "actions": ["kms:Decrypt"]},
                    {"sources": {}, "actions": source["eventSources"]["actions"]}):
        with pytest.raises(ValueError, match="services that send to a queue"):
            r.sqs_forwarded(sqs_documents(), {**source, "eventSources": changed}, via)




def sns_documents() -> list[dict]:
    """The Service Reference's Amazon SNS operations and the AWS KMS actions they have Amazon SNS ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    return [{"Name": "sns", "Operations": [{"Name": name} for name in ("Publish", "PublishBatch", "Subscribe")]},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in ("Decrypt", "GenerateDataKey")]}]


def test_an_sns_publish_asks_kms_for_a_data_key_and_to_decrypt_via_sns() -> None:
    found = r.sns_forwarded(sns_documents(), r.load_sns_kms_permissions(), r.load_via_services())
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "sns", "calledVia": "sns.amazonaws.com",
           "context": {"member": "EncryptionContext", "key": "aws:sns:topicArn", "arn": "resource"}}
    publish = [{"action": "kms:GenerateDataKey", **use}, {"action": "kms:Decrypt", **use}]
    assert found == {"sns": {"Publish": publish, "PublishBatch": publish}}
    assert r.sns_forwarded([document for document in sns_documents() if document["Name"] != "sns"],
                           r.load_sns_kms_permissions(), r.load_via_services()) == {}


def test_sns_kms_uses_the_pages_do_not_give_are_refused() -> None:
    source = r.load_sns_kms_permissions()
    via = r.load_via_services()
    # A publisher page needing another action than the table asks for fails rather than being ignored.
    wider = {**source, "producer": {**source["producer"], "needed": ["kms:GenerateDataKey*", "kms:Decrypt",
                                                                     "kms:Encrypt"]}}
    with pytest.raises(ValueError, match="needs kms:Encrypt"):
        r.sns_forwarded(sns_documents(), {**wider, "eventSources": {**source["eventSources"],
                                                                    "actions": wider["producer"]["needed"]}}, via)
    # An action the page does not say a publisher needs is refused, and so is leaving out one it does.
    with pytest.raises(ValueError, match="does not say a publisher needs"):
        r.sns_forwarded(sns_documents(), source, via,
                        {"Publish": ("kms:GenerateDataKey", "kms:Decrypt", "kms:Encrypt")})
    with pytest.raises(ValueError, match="says a publisher needs kms:Decrypt"):
        r.sns_forwarded(sns_documents(), source, via, {"Publish": ("kms:GenerateDataKey",)})
    # An operation the API pages give no AWS KMS errors is refused, an unlisted one is left out.
    with pytest.raises(ValueError, match="do not give Subscribe"):
        r.sns_forwarded(sns_documents(), source, via, {"Subscribe": ("kms:Decrypt",)})
    assert r.sns_forwarded(sns_documents(), source, via, {"Unsubscribe": ("kms:Decrypt",)}) == {}


def test_an_sns_endpoint_the_kms_guide_names_otherwise_or_an_action_without_a_key_is_refused() -> None:
    source = r.load_sns_kms_permissions()
    with pytest.raises(ValueError, match="ViaService value"):
        r.sns_forwarded(sns_documents(), source, {r.SNS_VIA_SERVICE_NAME: "topic.AWS_region.amazonaws.com"})
    with pytest.raises(ValueError, match="ViaService value"):
        r.sns_forwarded(sns_documents(), source, {})
    documents = sns_documents()
    documents[1]["Actions"][0]["Resources"] = [{"Name": "key"}, {"Name": "alias"}]
    with pytest.raises(ValueError, match="does not give a key alone"):
        r.sns_forwarded(documents, source, r.load_via_services())


def test_the_services_that_publish_to_a_topic_are_given_the_actions_of_its_publisher() -> None:
    source = r.load_sns_kms_permissions()
    via = r.load_via_services()
    assert source["eventSources"]["actions"] == source["producer"]["needed"]
    for changed in ({**source["eventSources"], "actions": ["kms:Decrypt"]},
                    {**source["eventSources"], "sources": {}}):
        with pytest.raises(ValueError, match="services that publish to a topic"):
            r.sns_forwarded(sns_documents(), {**source, "eventSources": changed}, via)


def lambda_documents() -> list[dict]:
    """The Service Reference's Lambda operations and the AWS KMS actions they have Lambda ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    return [{"Name": "lambda", "Operations": [{"Name": name} for name in (
                "CreateEventSourceMapping", "CreateFunction", "DeleteEventSourceMapping", "GetEventSourceMapping",
                "GetFunction", "Invoke", "ListEventSourceMappings", "ListFunctions", "UpdateEventSourceMapping")]},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in (
                "CreateGrant", "Decrypt", "DescribeKey", "Encrypt", "GenerateDataKey")]}]


def lambda_model() -> dict:
    """botocore's Lambda model in little: a function's configuration holding `EnvironmentResponse`, which a function's
    requests set as `Environment` beside `KMSKeyArn`, and an event source mapping's holding `FilterCriteriaError`, whose
    requests set `FilterCriteria` beside `KMSKeyArn`."""
    def shape(**members: str) -> dict:
        return {"type": "structure", "members": {name: {"shape": each} for name, each in members.items()}}
    return {"metadata": {"endpointPrefix": "lambda"}, "operations": {
        "CreateEventSourceMapping": {"input": {"shape": "SetMappingRequest"}, "output": {"shape": "Mapping"}},
        "UpdateEventSourceMapping": {"input": {"shape": "SetMappingRequest"}, "output": {"shape": "Mapping"}},
        "GetEventSourceMapping": {"input": {"shape": "MappingRequest"}, "output": {"shape": "Mapping"}},
        "DeleteEventSourceMapping": {"input": {"shape": "MappingRequest"}, "output": {"shape": "Mapping"}},
        "ListEventSourceMappings": {"input": {"shape": "ListRequest"}, "output": {"shape": "ListMappingsResponse"}},
        "CreateFunction": {"input": {"shape": "CreateFunctionRequest"}, "output": {"shape": "FunctionConfiguration"}},
        "GetFunction": {"input": {"shape": "GetFunctionRequest"}, "output": {"shape": "GetFunctionResponse"}},
        "Invoke": {"input": {"shape": "InvocationRequest"}, "output": {"shape": "InvocationResponse"}},
        "ListFunctions": {"input": {"shape": "ListRequest"}, "output": {"shape": "ListFunctionsResponse"}}},
        "shapes": {
            "SetMappingRequest": shape(KMSKeyArn="String", FilterCriteria="FilterCriteria"),
            "MappingRequest": shape(UUID="String"), "ListMappingsResponse": shape(EventSourceMappings="Mapping"),
            "Mapping": shape(KMSKeyArn="String", FilterCriteria="FilterCriteria",
                             FilterCriteriaError="FilterCriteriaError"),
            "FilterCriteria": shape(Filters="String"), "FilterCriteriaError": shape(ErrorCode="String"),
            "CreateFunctionRequest": shape(Environment="Environment", KMSKeyArn="String"),
            "FunctionConfiguration": shape(Environment="EnvironmentResponse", KMSKeyArn="String"),
            "GetFunctionRequest": shape(FunctionName="String"),
            "GetFunctionResponse": shape(Configuration="FunctionConfiguration"),
            "InvocationRequest": shape(FunctionName="String"), "InvocationResponse": shape(Payload="String"),
            "ListRequest": shape(Marker="String"), "ListFunctionsResponse": shape(Functions="FunctionList"),
            "FunctionList": {"type": "list", "member": {"shape": "FunctionConfiguration"}},
            "Environment": shape(Variables="String"), "EnvironmentResponse": shape(Variables="String"),
            "String": {"type": "string"}}}


def test_a_lambda_function_read_asks_kms_to_decrypt_and_setting_its_key_to_create_a_grant_and_encrypt() -> None:
    found = r.lambda_forwarded(lambda_documents(), r.load_lambda_kms_permissions(), lambda_model())
    plain = {"type": "key", "viaService": "kms:ViaService", "endpoint": "lambda", "calledVia": "lambda.amazonaws.com"}
    use = {**plain, "context": {"member": "EncryptionContext", "pairs": {"aws:lambda:FunctionArn": "arn"}}}
    # No AWS page gives the grant's grantee, its operations or its encryption context constraints: it names no grantee,
    # carries the operation of decrypting the variables, and no context.
    grant = {"action": "kms:CreateGrant", **plain, "request": {"GranteePrincipal": None, "Operations": ["Decrypt"]}}
    decrypt = [{"action": "kms:Decrypt", **use}]
    functions = {name: uses for name, uses in found["lambda"].items() if "EventSourceMapping" not in name}
    # Invoke returns no environment variables, so it is given no use.
    assert functions == {
        "CreateFunction": [grant, {"action": "kms:Encrypt", **use}] + decrypt,
        "GetFunction": decrypt,
        "ListFunctions": decrypt}
    assert r.lambda_forwarded([document for document in lambda_documents() if document["Name"] != "lambda"],
                              r.load_lambda_kms_permissions(), lambda_model()) == {}


def test_a_lambda_mapping_asks_kms_for_a_data_key_to_set_filter_criteria_and_to_decrypt_them_to_show_them() -> None:
    found = r.lambda_forwarded(lambda_documents(), r.load_lambda_kms_permissions(), lambda_model())["lambda"]
    plain = {"type": "key", "viaService": "kms:ViaService", "endpoint": "lambda", "calledVia": "lambda.amazonaws.com"}
    context = {"context": {"member": "EncryptionContext", "pairs": {
        "aws:lambda:FunctionArn": "arn", "aws:lambda:EventSourceArn": "givenOrNone"}}}
    show = [{"action": "kms:Decrypt", **plain, **context}]
    encrypt = [{"action": "kms:DescribeKey", **plain}, {"action": "kms:GenerateDataKey", **plain, **context}]
    # ListEventSourceMappings redacts the criteria, so it asks for nothing.
    assert {name: uses for name, uses in found.items() if "EventSourceMapping" in name} == {
        "CreateEventSourceMapping": encrypt + show, "UpdateEventSourceMapping": encrypt + show,
        "GetEventSourceMapping": show, "DeleteEventSourceMapping": show}


def test_what_the_lambda_pages_and_the_model_say_of_filter_criteria_have_to_agree() -> None:
    source = r.load_lambda_kms_permissions()
    said = source["filterCriteria"]
    with pytest.raises(ValueError, match="encryption context keys"):
        r.lambda_forwarded(lambda_documents(), {**source, "filterCriteria": {
            **said, "context": {**said["context"], "keys": ["aws:lambda:FunctionArn"]}}}, lambda_model())
    with pytest.raises(ValueError, match="encrypt filter criteria"):
        r.lambda_forwarded(lambda_documents(), {**source, "filterCriteria": {
            **said, "encrypts": {**said["encrypts"], "operations": ["CreateEventSourceMapping"]}}}, lambda_model())
    shows_none = lambda_model()
    shows_none["shapes"]["Mapping"]["members"].pop("FilterCriteriaError")
    with pytest.raises(ValueError, match="encrypt filter criteria"):
        r.lambda_forwarded(lambda_documents(), source, shows_none)
    without_data_key = lambda_documents()
    without_data_key[1]["Actions"] = [action for action in without_data_key[1]["Actions"]
                                      if action["Name"] != "GenerateDataKey"]
    with pytest.raises(ValueError, match="kms:GenerateDataKey, which the Service Reference does not give a key alone"):
        r.lambda_forwarded(without_data_key, source, lambda_model())


def test_a_lambda_operation_the_reference_does_not_list_is_left_out() -> None:
    documents = lambda_documents()
    documents[0]["Operations"] = [{"Name": "CreateFunction"}]
    assert list(r.lambda_forwarded(documents, r.load_lambda_kms_permissions(), lambda_model())["lambda"]) == [
        "CreateFunction"]


def test_what_the_lambda_pages_give_other_than_lambdas_endpoint_key_and_actions_is_refused() -> None:
    source = r.load_lambda_kms_permissions()
    with pytest.raises(ValueError, match="not Lambda's endpoint"):
        r.lambda_forwarded(lambda_documents(), {**source, "viaService": {**source["viaService"],
                                                                         "value": "lambda-api.AWS_region"}},
                           lambda_model())
    with pytest.raises(ValueError, match="aws:lambda:FunctionArn holding the function's ARN"):
        r.lambda_forwarded(lambda_documents(), {**source, "context": {**source["context"], "key": "aws:lambda:Name"}},
                           lambda_model())
    # An action the Service Reference gives no key alone, or does not list, is no check to drop silently.
    without_grant = lambda_documents()
    without_grant[1]["Actions"] = [action for action in without_grant[1]["Actions"] if action["Name"] != "CreateGrant"]
    with pytest.raises(ValueError, match="kms:CreateGrant, which the Service Reference does not give a key alone"):
        r.lambda_forwarded(without_grant, source, lambda_model())


def kinesis_documents() -> list[dict]:
    """The Service Reference's Amazon Kinesis Data Streams operations and the AWS KMS actions they ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    names = ("PutRecord", "PutRecords", "GetRecords", "SubscribeToShard", "DescribeStream")
    return [{"Name": "kinesis", "Operations": [{"Name": name} for name in names]},
            {"Name": "kms", "Actions": [{"Name": name, **kms_action} for name in ("Decrypt", "GenerateDataKey")]}]


def test_a_kinesis_put_asks_kms_for_a_data_key_and_a_read_to_decrypt_via_kinesis() -> None:
    found = r.kinesis_forwarded(kinesis_documents(), r.load_kinesis_stream_key_permissions(), r.load_via_services())
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "kinesis", "calledVia": "kinesis.amazonaws.com",
           "context": {"member": "EncryptionContext", "key": "aws:kinesis:arn", "arn": "resource"}}
    put = [{"action": "kms:GenerateDataKey", **use}]
    read = [{"action": "kms:Decrypt", **use}]
    assert found == {"kinesis": {"GetRecords": read, "PutRecord": put, "PutRecords": put, "SubscribeToShard": read}}
    assert r.kinesis_forwarded([document for document in kinesis_documents() if document["Name"] != "kinesis"],
                               r.load_kinesis_stream_key_permissions(), r.load_via_services()) == {}


def test_kinesis_kms_uses_the_pages_do_not_give_are_refused() -> None:
    source = r.load_kinesis_stream_key_permissions()
    via = r.load_via_services()
    # A producer asking for an action the page does not say it needs, or a consumer for the producer's, is refused.
    with pytest.raises(ValueError, match="does not say its caller needs"):
        r.kinesis_forwarded(kinesis_documents(), source, via, {"PutRecord": ("kms:GenerateDataKey", "kms:Encrypt")})
    with pytest.raises(ValueError, match="does not say its caller needs"):
        r.kinesis_forwarded(kinesis_documents(), source, via, {"GetRecords": ("kms:GenerateDataKey",)})
    # An operation the API pages give no AWS KMS errors is refused, an unlisted one is left out.
    with pytest.raises(ValueError, match="do not give DescribeStream"):
        r.kinesis_forwarded(kinesis_documents(), source, via, {"DescribeStream": ("kms:Decrypt",)})
    assert r.kinesis_forwarded(kinesis_documents(), source, via, {"ListShards": ("kms:Decrypt",)}) == {}


def test_a_kinesis_endpoint_the_kms_guide_names_otherwise_or_an_action_without_a_key_is_refused() -> None:
    source = r.load_kinesis_stream_key_permissions()
    with pytest.raises(ValueError, match="ViaService value"):
        r.kinesis_forwarded(kinesis_documents(), source,
                            {r.KINESIS_VIA_SERVICE_NAME: "streams.AWS_region.amazonaws.com"})
    with pytest.raises(ValueError, match="ViaService value"):
        r.kinesis_forwarded(kinesis_documents(), source, {})
    documents = kinesis_documents()
    documents[1]["Actions"][0]["Resources"] = [{"Name": "key"}, {"Name": "alias"}]
    with pytest.raises(ValueError, match="does not give a key alone"):
        r.kinesis_forwarded(documents, source, r.load_via_services())


def test_a_kinesis_guide_whose_condition_key_or_policies_changed_is_refused() -> None:
    source = r.load_kinesis_stream_key_permissions()
    via = r.load_via_services()
    moved = {**source, "encryptionContext": {**source["encryptionContext"], "conditionKey": "kms:ViaService"}}
    with pytest.raises(ValueError, match="condition key does not match"):
        r.kinesis_forwarded(kinesis_documents(), moved, via)
    producer = {**source["producer"], "example": {**source["producer"]["example"], "alsoAllows": ["kinesis:PutRecord"]}}
    with pytest.raises(ValueError, match="no longer give"):
        r.kinesis_forwarded(kinesis_documents(), {**source, "producer": producer}, via)


def events_documents() -> list[dict]:
    """The Service Reference's Amazon EventBridge operations and the AWS KMS action they ask for."""
    kms_action = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    names = ("DescribeRule", "DisableRule", "EnableRule", "ListRules", "ListTargetsByRule", "PutRule",
             "ListRuleNamesByTarget", "PutTargets", "PutEvents", "DeleteRule")
    return [{"Name": "events", "Operations": [{"Name": name} for name in names]},
            {"Name": "kms", "Actions": [{"Name": "Decrypt", **kms_action}]}]


def test_an_eventbridge_rule_operation_asks_kms_to_decrypt_via_events_as_the_page_says() -> None:
    found = r.events_forwarded(events_documents(), r.load_eventbridge_kms_permissions(), r.load_via_services())
    use = [{"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "events",
            "context": {"member": "EncryptionContext", "key": "aws:events:event-bus:arn", "arn": "resource"}}]
    assert found == {"events": {name: use for name in (
        "DescribeRule", "DisableRule", "EnableRule", "ListRuleNamesByTarget", "ListRules", "ListTargetsByRule", "PutRule",
        "PutTargets")}}
    assert "PutEvents" not in found["events"] and "DeleteRule" not in found["events"]
    assert r.events_forwarded([document for document in events_documents() if document["Name"] != "events"],
                              r.load_eventbridge_kms_permissions(), r.load_via_services()) == {}


def test_an_eventbridge_operation_the_reference_does_not_list_or_an_endpoint_named_otherwise_is_refused() -> None:
    source = r.load_eventbridge_kms_permissions()
    documents = events_documents()
    documents[0]["Operations"] = [operation for operation in documents[0]["Operations"] if operation["Name"] != "PutRule"]
    with pytest.raises(ValueError, match="lists PutRule, which the Service Reference does not list"):
        r.events_forwarded(documents, source, r.load_via_services())
    with pytest.raises(ValueError, match="ViaService value"):
        r.events_forwarded(events_documents(), source, {r.EVENTBRIDGE_VIA_SERVICE_NAME: "events.amazonaws.com"})
    with pytest.raises(ValueError, match="ViaService value"):
        r.events_forwarded(events_documents(), source, {})


def test_an_eventbridge_action_without_a_key_or_a_page_whose_condition_key_changed_is_refused() -> None:
    source = r.load_eventbridge_kms_permissions()
    via = r.load_via_services()
    documents = events_documents()
    documents[1]["Actions"][0]["Resources"] = [{"Name": "key"}, {"Name": "alias"}]
    with pytest.raises(ValueError, match="does not give a key alone"):
        r.events_forwarded(documents, source, via)
    moved = {**source, "encryptionContext": {**source["encryptionContext"], "conditionKey": "kms:ViaService"}}
    with pytest.raises(ValueError, match="condition key does not match"):
        r.events_forwarded(events_documents(), moved, via)


EVENTS_KEYED = ("CreateEventBus", "UpdateEventBus", "CreateArchive", "UpdateArchive", "CreateConnection",
                "UpdateConnection")
EVENTS_KEY_ACTIONS = ("DescribeKey", "GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "Encrypt", "Decrypt",
                      "ReEncryptFrom", "ReEncryptTo")
# A re-encryption's request holds two contexts, whose members the generator tells apart by the action.
EVENTS_KMS_MODEL = {
    "operations": {**{name: {"input": {"shape": name}} for name in EVENTS_KEY_ACTIONS if "ReEncrypt" not in name},
                   "ReEncrypt": {"input": {"shape": "ReEncrypt"}}},
    "shapes": {"DescribeKey": {"type": "structure", "members": {"KeyId": {"shape": "KeyId"}}},
               **{name: {"type": "structure", "members": {"EncryptionContext": {"shape": "Context"}}}
                  for name in ("GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "Encrypt", "Decrypt")},
               "ReEncrypt": {"type": "structure", "members": {"SourceEncryptionContext": {"shape": "Context"},
                                                              "DestinationEncryptionContext": {"shape": "Context"}}},
               "Context": {"type": "map"}, "KeyId": {"type": "string"}}}


def events_key_documents(*without: str) -> list[dict]:
    """The Service Reference's EventBridge and the AWS KMS actions on the key it encrypts with, but for `without`."""
    return [{"Name": "events", "Operations": [{"Name": name} for name in (*EVENTS_KEYED, "DescribeEventBus")]},
            {"Name": "kms", "Actions": [
                {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": [
                    "kms:RequestAlias", "kms:ViaService", *([] if name == "DescribeKey" else [
                        "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys"])]}
                for name in EVENTS_KEY_ACTIONS if name not in without]}]


def events_key_model(member: str = "KmsKeyIdentifier") -> dict:
    return {"metadata": {"endpointPrefix": "events"},
            "operations": {**{name: {"input": {"shape": "Encrypted"}} for name in EVENTS_KEYED},
                           # An answer that holds the member names no key.
                           "DescribeEventBus": {"input": {"shape": "Named"}, "output": {"shape": "Encrypted"}}},
            "shapes": {"Named": {"type": "structure", "members": {"Name": {"shape": "Text"}}},
                       "Encrypted": {"type": "structure", "members": {member: {"shape": "Text"}}},
                       "Text": {"type": "string"}}}


def events_key_handlers(**changed: list[str]) -> dict:
    """What the handlers of the three types need, each kind's create and update alike but for a connection's."""
    bus = [f"kms:{name}" for name in EVENTS_KEY_ACTIONS]
    needed = {"EventBus": (bus, bus), "Archive": (["kms:DescribeKey", "kms:Decrypt"],) * 2,
              "Connection": (["kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt"],
                             ["kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt", "kms:Encrypt"]),
              **{kind: (actions, actions) for kind, actions in changed.items()}}
    return {f"AWS::Events::{kind}": {"handlers": {
        "create": [f"events:Create{kind}", "events:DescribeEventBus", *create],
        "update": [f"events:Update{kind}", *update]}} for kind, (create, update) in needed.items()}


def events_keys(read, documents=None, source=None, model=None, handlers=None):
    return read(documents or events_key_documents(), source or r.load_eventbridge_kms_permissions(),
                model or events_key_model(), EVENTS_KMS_MODEL, handlers or events_key_handlers())


def the_actions(found: dict) -> dict[str, list[str]]:
    return {name: [use["action"].removeprefix("kms:") for use in uses] for name, uses in found["events"].items()}


def test_whoever_gives_an_event_bus_an_archive_or_a_connection_a_key_is_asked_what_aws_lists() -> None:
    found = events_keys(r.events_key_requests)
    # For an event bus the guide's own list, in its order, and not what else its handlers need.
    bus = ["GenerateDataKeyWithoutPlaintext", "Decrypt", "Encrypt", "ReEncryptFrom", "ReEncryptTo", "DescribeKey"]
    assert the_actions(found) == {
        "CreateEventBus": bus, "UpdateEventBus": bus, "CreateArchive": ["DescribeKey", "Decrypt"],
        "UpdateArchive": ["DescribeKey", "Decrypt"], "CreateConnection": ["DescribeKey", "GenerateDataKey", "Decrypt"],
        "UpdateConnection": ["DescribeKey", "GenerateDataKey", "Decrypt", "Encrypt"]}
    of_an_archive = {"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "events",
                     "context": {"member": "EncryptionContext", "pairs": {"aws:events:event-bus:arn": "arn"}},
                     "undocumented": ["kms:RequestAlias"]}
    assert found["events"]["CreateArchive"][1] == of_an_archive
    # A connection's requests come through AWS Secrets Manager, for the secret that holds its authorization.
    assert found["events"]["CreateConnection"][2] == {
        **of_an_archive, "endpoint": "secretsmanager",
        "context": {"member": "EncryptionContext", "pairs": {"SecretARN": "arn"}}}
    assert "context" not in found["events"]["CreateArchive"][0]
    assert [each for each in r._section_problems({"forwarded": found}, {}) if each.startswith("forwarded ")] == []
    for missing in (0, 1):
        assert events_keys(r.events_key_requests, documents=[events_key_documents()[missing]]) == {}
        assert events_keys(r.events_principal_keys, documents=[events_key_documents()[missing]]) == {}


def test_eventbridge_itself_is_asked_what_the_guides_key_policies_allow_it() -> None:
    found = events_keys(r.events_principal_keys)
    archive = ["GenerateDataKey", "Decrypt", "ReEncryptFrom", "ReEncryptTo", "DescribeKey"]
    assert the_actions(found) == {
        "CreateEventBus": ["GenerateDataKey", "Decrypt", "DescribeKey"],
        "UpdateEventBus": ["GenerateDataKey", "Decrypt", "DescribeKey"],
        "CreateArchive": archive, "UpdateArchive": archive}
    assert {tuple(use["undocumented"]) for uses in found["events"].values() for use in uses} == {("kms:RequestAlias",)}
    assert [each for each in r._section_problems({"principalKeys": found}, {})
            if each.startswith("principalKeys")] == []


def test_the_vendored_sources_of_eventbridges_keys_give_the_vendored_requests() -> None:
    vendored, source = json.loads(r.OUTPUT.read_text()), r.load_eventbridge_kms_permissions()
    handlers = json.loads(r.CFN_HANDLER_PERMISSIONS.read_text())["types"]
    asked = {name: [use["action"] for use in uses] for name, uses in vendored["forwarded"]["events"].items()}
    assert asked["CreateEventBus"] == asked["UpdateEventBus"] == source["busKey"]["needed"]
    for kind in ("Archive", "Connection"):
        for name in ("create", "update"):
            assert asked[name.capitalize() + kind] == [
                action for action in handlers["AWS::Events::" + kind]["handlers"][name] if action.startswith("kms:")]
    own = vendored["principalKeys"]["events"]
    assert set(own) == {"CreateEventBus", "UpdateEventBus", "CreateArchive", "UpdateArchive"}
    assert {use["action"] for use in own["CreateEventBus"]} == set(source["busKeyPolicy"]["needed"])
    assert own["CreateEventBus"][0]["action"] == own["CreateArchive"][0]["action"] == "kms:GenerateDataKey"


def changed_source(section: str, **changed) -> dict:
    source = r.load_eventbridge_kms_permissions()
    return {**source, section: {**source[section], **changed}}


@pytest.mark.parametrize("changed, message", [
    ({"handlers": events_key_handlers(Archive=[])}, "not what the Amazon EventBridge user guide lists"),
    ({"handlers": events_key_handlers(EventBus=["kms:Decrypt"])}, "not what the Amazon EventBridge user guide lists"),
    ({"handlers": events_key_handlers(Connection=["kms:Decrypt"])}, "not what the Amazon EventBridge user guide lists"),
    ({"model": events_key_model("KmsKey")}, "with a KmsKeyIdentifier, not one operation"),
    ({"source": changed_source("connectionKey", viaService="events.*.amazonaws.com")}, "not AWS Secrets Manager"),
    ({"documents": events_key_documents("Decrypt")}, "kms:Decrypt"),
])
def test_what_the_caller_who_names_a_key_needs_fails_when_unread_rather_than_dropping_a_check(changed, message) -> None:
    with pytest.raises(ValueError, match=message):
        events_keys(r.events_key_requests, **changed)


@pytest.mark.parametrize("changed, message", [
    ({"source": changed_source("busKeyPolicy", principal="pipes.amazonaws.com")}, "not EventBridge"),
    ({"source": changed_source("archiveKeyPolicy", conditions=["aws:SourceArn"])}, "not EventBridge"),
    ({"source": changed_source("sourceConditions", conditions=["aws:SourceArn"])}, "not to the event bus and the account"),
    ({"model": events_key_model("KmsKey")}, "with a KmsKeyIdentifier, not one operation"),
    ({"documents": events_key_documents("ReEncryptFrom", "ReEncryptTo")}, "ReEncrypt"),
])
def test_what_eventbridge_itself_needs_fails_when_unread_rather_than_dropping_a_check(changed, message) -> None:
    with pytest.raises(ValueError, match=message):
        events_keys(r.events_principal_keys, **changed)


# --------------------------------------------------------------------------- #
# companions: the action a delivery source needs of the service sending its logs
# --------------------------------------------------------------------------- #

LOGS_DELIVERY = {"Name": "logs", "Operations": [
    {"Name": "PutDeliverySource", "AuthorizedActions": [{"Service": "logs", "Name": "PutDeliverySource"},
                                                        {"Service": "logs", "Name": "TagResource"}],
     "SDK": [{"Name": "logs"}]}], "Actions": [
    {"Name": "PutDeliverySource", "Resources": [{"Name": "delivery-source"}]}]}
VENDING = [{"Name": "s3", "Actions": [{"Name": "AllowVendedLogDeliveryForResource", "Resources": [{"Name": "bucket"}]},
                                      {"Name": "GetObject", "Resources": [{"Name": "object"}]}]},
           {"Name": "context", "Actions": [
               {"Name": "AllowVendedLogDeliveryForResource", "Resources": [{"Name": "agent-context"}]}]},
           {"Name": "elasticloadbalancing", "Actions": [{"Name": "AllowVendedLogDeliveryForResource"}]},
           {"Name": "workmail", "Actions": [{"Name": "DescribeOrganization", "Resources": [{"Name": "organization"}]}]},
           {"Name": "events", "Actions": [
               {"Name": "AllowVendedLogDeliveryForResource",
                "Resources": [{"Name": "event-bus"}, {"Name": "subscriber"}]}]}]
FORMATTED = {"s3": frozenset({"bucket", "object"}), "events": frozenset({"event-bus"}),
             "elasticloadbalancing": frozenset({"loadbalancer/app/"})}


def vended_log_models(member: dict | None = None) -> dict:
    """botocore's PutDeliverySource request naming the resource that sends the logs by its ARN."""
    return {"logs": {"operations": {"PutDeliverySource": {"input": {"shape": "PutDeliverySourceRequest"}}},
                     "shapes": {"Arn": {"type": "string"}, "LogType": {"type": "string"},
                                "PutDeliverySourceRequest": {"type": "structure", "members": member or {
                                    "resourceArn": {"shape": "Arn"}, "logType": {"shape": "LogType"}}}}}}


def vended_log_source(**changed) -> dict:
    callers = [{"operation": "PutDeliverySource", "own": "logs:PutDeliverySource",
                "action": "s3:AllowVendedLogDeliveryForResource", "page": "s3"},
               {"operation": "PutDeliverySource", "action": "context:AllowVendedLogDeliveryForResource",
                "member": "resourceArn", "page": "context"}]
    callers[changed.pop("caller", 0)].update(changed)
    return {"authorization": {"action": "AllowVendedLogDeliveryForResource"}, "callers": callers}


def test_a_delivery_source_needs_the_vending_services_action_on_the_resource_it_names():
    assert r.vended_log_companions([LOGS_DELIVERY, *VENDING], vended_log_source(), vended_log_models(),
                                   FORMATTED) == {
        "logs": {"PutDeliverySource": [
            {"action": "events:AllowVendedLogDeliveryForResource", "member": "resourceArn", "on": ["resourceArn"],
             "types": ["event-bus"], "callerPolicyWhenChained": False},
            {"action": "s3:AllowVendedLogDeliveryForResource", "member": "resourceArn", "on": ["resourceArn"],
             "types": ["bucket"], "callerPolicyWhenChained": False}]}}
    assert r.vended_log_companions([LOGS_DELIVERY, *VENDING], None) == {}
    # A reference of some namespaces only, as a verification reads, gives the operation's none.
    assert r.vended_log_companions(VENDING, vended_log_source(), vended_log_models(), FORMATTED) == {}


@pytest.mark.parametrize("source, member", [
    # Another operation, another own action, or another member named.
    (vended_log_source(caller=1, operation="CreateDelivery"), None),
    (vended_log_source(caller=1, own="logs:CreateDelivery"), None),
    (vended_log_source(member="sourceArn"), None),
    # An action of another name, or one a namespace the reference gives does not list.
    (vended_log_source(action="s3:PutBucketLogging"), None),
    (vended_log_source(action="workmail:AllowVendedLogDeliveryForResource"), None),
    # The operation's own action not the reference's, or a member its request does not hold as a string.
    (vended_log_source(own="logs:CreateDelivery"), None),
    (vended_log_source(), {"logType": {"shape": "LogType"}}),
    (vended_log_source(), {"resourceArn": {"shape": "PutDeliverySourceRequest"}}),
])
def test_guides_naming_the_check_otherwise_fail_the_generation(source, member):
    with pytest.raises(ValueError):
        r.vended_log_companions([LOGS_DELIVERY, *VENDING], source, vended_log_models(member), FORMATTED)


# --------------------------------------------------------------------------- #
# companions: the user pool a load balancer signs users in with
# --------------------------------------------------------------------------- #

LOAD_BALANCING = {"Name": "elasticloadbalancing", "Operations": [
    {"Name": name, "AuthorizedActions": [{"Service": "elasticloadbalancing", "Name": name}], "SDK": [{"Name": "elbv2"}]}
    for name in ("CreateRule", "DeleteRule")]}
USER_POOLS = {"Name": "cognito-idp", "Actions": [
    {"Name": "DescribeUserPoolClient", "Resources": [{"Name": "userpool"}]}, {"Name": "ListUserPools"}]}


def sign_in_models(pool: str = "UserPoolArn") -> dict:
    """botocore's CreateRule request, each of whose actions may name a user pool, and a DeleteRule request."""
    return {"elbv2": {"operations": {"CreateRule": {"input": {"shape": "CreateRuleInput"}},
                                     "DeleteRule": {"input": {"shape": "DeleteRuleInput"}}},
                      "shapes": {"Arn": {"type": "string"},
                                 "DeleteRuleInput": {"type": "structure", "members": {"RuleArn": {"shape": "Arn"}}},
                                 "CreateRuleInput": {"type": "structure", "members": {
                                     "ListenerArn": {"shape": "Arn"}, "Actions": {"shape": "Actions"}}},
                                 "Actions": {"type": "list", "member": {"shape": "Action"}},
                                 "Action": {"type": "structure", "members": {
                                     "TargetGroupArn": {"shape": "Arn"}, "Cognito": {"shape": "CognitoConfig"}}},
                                 "CognitoConfig": {"type": "structure", "members": {pool: {"shape": "Arn"}}}}}}


def sign_in_source(action: str = "cognito-idp:DescribeUserPoolClient") -> dict:
    return {"_source": {"pages": ["https://docs.aws.amazon.com/elasticloadbalancing/latest/application/page.html"]},
            "permissions": [{"action": action}]}


def test_a_request_naming_the_user_pool_to_sign_users_in_with_needs_the_guides_action_on_it():
    assert r.load_balancer_cognito_companions([LOAD_BALANCING, USER_POOLS], sign_in_source(), sign_in_models()) == {
        "elasticloadbalancing": {"CreateRule": [
            {"action": "cognito-idp:DescribeUserPoolClient", "member": "Actions.*.Cognito.UserPoolArn",
             "on": ["Actions.*.Cognito.UserPoolArn"], "types": ["userpool"], "callerPolicyWhenChained": False}]}}
    assert r.load_balancer_cognito_companions([LOAD_BALANCING, USER_POOLS], None) == {}
    # A reference of some namespaces only, as a verification reads, gives none without either.
    for documents in ([LOAD_BALANCING], [USER_POOLS]):
        assert r.load_balancer_cognito_companions(documents, sign_in_source(), sign_in_models()) == {}


CODE_DEPLOY = {"Name": "codedeploy", "Actions": [
    {"Name": "CreateDeployment", "Resources": [{"Name": "deploymentgroup"}]},
    {"Name": "GetDeploymentConfig", "Resources": [{"Name": "deploymentconfig"}]},
    {"Name": "GetApplicationRevision", "Resources": [{"Name": "application"}]},
    {"Name": "RegisterApplicationRevision", "Resources": [{"Name": "application"}]},
    {"Name": "GetDeployment", "Resources": [{"Name": "deploymentgroup"}]}], "Operations": [
    {"Name": "CreateDeployment", "SDK": [{"Name": "codedeploy"}], "AuthorizedActions": [
        {"Service": "codedeploy", "Name": name} for name in ("CreateDeployment", "GetDeploymentConfig",
                                                             "GetApplicationRevision", "RegisterApplicationRevision")]}]}
DEPLOYMENT_CONFIG = {"action": "codedeploy:GetDeploymentConfig", "types": ["deploymentconfig"],
                     "callerPolicyWhenChained": False}


def deployment_models(config: str = "<p>If not specified, the value configured in the deployment group is used as the "
                                    "default.</p>", required: tuple[str, ...] = ("applicationName",)) -> dict:
    """botocore's CreateDeployment request and those of the actions it needs, each requiring what names its resource."""
    names = {"applicationName": {"shape": "Name"}, "revision": {"shape": "Revision"}}
    return {"codedeploy": {
        "operations": {name: {"input": {"shape": f"{name}Input"}} for name in (
            "CreateDeployment", "GetDeploymentConfig", "GetApplicationRevision", "RegisterApplicationRevision",
            "GetDeployment")},
        "shapes": {"Name": {"type": "string"}, "Revision": {"type": "structure", "members": {}},
                   "CreateDeploymentInput": {"type": "structure", "required": list(required), "members": {
                       **names, "deploymentGroupName": {"shape": "Name"},
                       "deploymentConfigName": {"shape": "Name", "documentation": config}}},
                   "GetDeploymentConfigInput": {"type": "structure", "required": ["deploymentConfigName"],
                                                "members": {"deploymentConfigName": {"shape": "Name"}}},
                   "GetDeploymentInput": {"type": "structure", "required": ["deploymentId"],
                                          "members": {"deploymentId": {"shape": "Name"}}},
                   **{f"{name}ApplicationRevisionInput": {"type": "structure", "members": names,
                                                          "required": ["applicationName", "revision"]}
                      for name in ("Get", "Register")}}}}


def deployment_source(*needs: list[str]) -> dict:
    return {"_source": {"pages": ["https://docs.aws.amazon.com/codedeploy/latest/userguide/page.html"]},
            "permissions": [{"operation": "CreateDeployment",
                             "needs": [{"actions": actions, "on": "thing"} for actions in needs]}]}


def test_a_deployment_needs_its_configuration_and_either_action_of_its_revision():
    source = deployment_source(["GetDeploymentConfig"], ["GetApplicationRevision", "RegisterApplicationRevision"])
    given = {**DEPLOYMENT_CONFIG, "member": "deploymentConfigName", "on": ["deploymentConfigName"], "named": True}
    held = {**DEPLOYMENT_CONFIG, "held": "deploymentConfigName", "without": "deploymentConfigName"}
    revision = {"action": "codedeploy:GetApplicationRevision", "or": ["codedeploy:RegisterApplicationRevision"],
                "member": "applicationName", "on": ["applicationName"], "named": True, "types": ["application"],
                "callerPolicyWhenChained": False}
    assert r.deployment_companions([CODE_DEPLOY], source, deployment_models()) == {
        "codedeploy": {"CreateDeployment": [given, held, revision]}}
    assert all(r._companion_source_holds("codedeploy", companion) for companion in (given, held, revision))
    # A request that has to give the configuration takes none from the deployment group.
    models = deployment_models("", ("applicationName", "deploymentConfigName"))
    assert r.deployment_companions([CODE_DEPLOY], source, models) == {
        "codedeploy": {"CreateDeployment": [given, revision]}}
    assert r.deployment_companions([CODE_DEPLOY], None, deployment_models()) == {}
    assert r.deployment_companions([USER_POOLS], source, deployment_models()) == {}
    for broken in ({"without": "a.b"}, {"without": None}, {"types": []}, {"member": "deploymentConfigName"}):
        assert not r._companion_source_holds("codedeploy", {**held, **broken}), broken


@pytest.mark.parametrize("source, models, said", [
    # An action the reference does not list for the operation, two of different types, one whose resource no member of
    # the request names, and a member botocore does not say the default of.
    (deployment_source(["DeleteApplication"]), deployment_models(), "does not list"),
    (deployment_source(["GetApplicationRevision", "GetDeploymentConfig"]), deployment_models(), "does not list"),
    (deployment_source(["GetDeployment"]), deployment_models(), "does not list"),
    (deployment_source(["GetDeploymentConfig"]), deployment_models("<p>The configuration.</p>"), "does not say where"),
    (deployment_source(["GetDeploymentConfig"]), deployment_models(
        "If not specified, the value configured in the application is used as the default."), "does not say where"),
])
def test_what_a_deployment_needs_that_nothing_places_fails_the_generation(source, models, said):
    with pytest.raises(ValueError, match=said):
        r.deployment_companions([CODE_DEPLOY], source, models)


BLUE_GREEN_OPERATIONS = {"CreateBlueGreenDeployment": ["AddTagsToResource", "CreateDBInstanceReadReplica"],
                         "SwitchoverBlueGreenDeployment": ["ModifyDBInstance", "PromoteReadReplica"],
                         "DeleteBlueGreenDeployment": ["DeleteDBInstance"]}
RELATIONAL = {"Name": "rds", "Actions": [
    *({"Name": name, "Resources": [{"Name": "deployment"}]} for name in BLUE_GREEN_OPERATIONS),
    {"Name": "AddTagsToResource", "Resources": [{"Name": "cluster"}, {"Name": "db"}]},
    {"Name": "CreateDBInstanceReadReplica", "Resources": [{"Name": "cluster"}, {"Name": "db"}, {"Name": "pg"}]},
    {"Name": "ModifyDBInstance", "Resources": [{"Name": "db"}, {"Name": "pg"}]},
    {"Name": "PromoteReadReplica", "Resources": [{"Name": "db"}]},
    {"Name": "DeleteDBInstance", "Resources": [{"Name": "db"}]}], "Operations": [
    {"Name": name, "SDK": [{"Name": "rds"}], "AuthorizedActions": [
        {"Service": "rds", "Name": action} for action in (name, *needs)]}
    for name, needs in BLUE_GREEN_OPERATIONS.items()]}


def blue_green_models(blue: str = "source database is the production database in the blue",
                      green: str = "target database is the clone database in the green") -> dict:
    """botocore's requests of a deployment's operations, each answered with the deployment, and those of the actions."""
    identifier = {"required": ["Identifier"], "members": {"Identifier": {"shape": "Text"}}}
    requests = {"CreateBlueGreenDeployment": {"required": ["Name", "Source"], "members": {
                    "Name": {"shape": "Text"}, "Source": {"shape": "Text"}}},
                "SwitchoverBlueGreenDeployment": identifier, "DeleteBlueGreenDeployment": identifier,
                "AddTagsToResource": {"members": {"ResourceName": {"shape": "Text"}}},
                "CreateDBInstanceReadReplica": {"members": {
                    "DBInstanceIdentifier": {"shape": "Text"}, "SourceDBInstanceIdentifier": {"shape": "Text"}}},
                "ModifyDBInstance": {"members": {
                    "DBInstanceIdentifier": {"shape": "Text"}, "NewDBInstanceIdentifier": {"shape": "Text"}}},
                "PromoteReadReplica": {"members": {"DBInstanceIdentifier": {"shape": "Text"}}},
                "DeleteDBInstance": {"members": {"DBInstanceIdentifier": {"shape": "Text"}}}}
    return {"rds": {
        "operations": {name: {"input": {"shape": f"{name}Input"}, **(
            {"output": {"shape": "Answer"}} if name in BLUE_GREEN_OPERATIONS else {})} for name in requests},
        "shapes": {"Text": {"type": "string"},
                   "Answer": {"type": "structure", "members": {"BlueGreenDeployment": {"shape": "Deployment"}}},
                   "Deployment": {"type": "structure", "members": {
                       "Identifier": {"shape": "Text", "documentation": "<p>The identifier.</p>"},
                       "Source": {"shape": "Text", "documentation":
                                  f"<p>The source database.</p> <p>Before switchover, the {blue} environment.</p>"},
                       "Target": {"shape": "Text", "documentation":
                                  f"<p>The target database.</p> <p>Before switchover, the {green} environment.</p>"}}},
                   **{f"{name}Input": {"type": "structure", **request} for name, request in requests.items()}}}}


def blue_green_source(needs: dict[str, list[str]] = BLUE_GREEN_OPERATIONS) -> dict:
    return {"_source": {"pages": ["https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/page.html"]},
            "permissions": [{"operation": f"rds:{name}", "needs": [f"rds:{action}" for action in actions]}
                            for name, actions in needs.items()],
            "renames": "Renames the DB instances in the both environments."}


def test_a_blue_green_deployment_needs_what_it_does_to_its_instances():
    on = {"member": "Source", "on": ["Source"], "types": ["db"], "callerPolicyWhenChained": False}
    held = {"types": ["db"], "callerPolicyWhenChained": False}
    found = r.blue_green_companions([RELATIONAL], blue_green_source(), blue_green_models())
    assert found == {"rds": {
        # What the create makes has a name of the service's own; only the replica is made from the instance it names.
        "CreateBlueGreenDeployment": [{"action": "rds:AddTagsToResource", **on, "makes": True},
                                      {"action": "rds:CreateDBInstanceReadReplica", **on},
                                      {"action": "rds:CreateDBInstanceReadReplica", **on, "makes": True}],
        # Only the action that can give an instance another identifier is needed in both environments.
        "SwitchoverBlueGreenDeployment": [{"action": "rds:ModifyDBInstance", "held": "Target", **held},
                                          {"action": "rds:ModifyDBInstance", "held": "Source", **held},
                                          {"action": "rds:PromoteReadReplica", "held": "Target", **held}],
        "DeleteBlueGreenDeployment": [{"action": "rds:DeleteDBInstance", "held": "Target", **held}]}}
    assert all(r._companion_source_holds("rds", companion) for needed in found["rds"].values() for companion in needed)
    assert r.blue_green_companions([RELATIONAL], None, blue_green_models()) == {}
    assert r.blue_green_companions([USER_POOLS], blue_green_source(), blue_green_models()) == {}
    makes = found["rds"]["CreateBlueGreenDeployment"][0]
    for broken in ({"makes": False}, {"types": ["cluster", "db"]}, {"named": True}, {"or": ["ec2:CreateDBInstance"]}):
        assert not r._companion_source_holds("rds", {**makes, **broken}), broken


@pytest.mark.parametrize("source, models", [
    # An action the reference does not list for the operation, one that acts on no DB instance, and a deployment
    # botocore describes with no green environment, or with two.
    (blue_green_source({"DeleteBlueGreenDeployment": ["PromoteReadReplica"]}), blue_green_models()),
    (blue_green_source({"DeleteBlueGreenDeployment": ["DeleteBlueGreenDeployment", "DeleteDBInstance"]}),
     blue_green_models()),
    (blue_green_source(), blue_green_models(green="target database is a database in the other")),
    (blue_green_source(), blue_green_models(blue="source database is the clone database in the green")),
])
def test_what_a_blue_green_deployment_needs_that_nothing_places_fails_the_generation(source, models):
    with pytest.raises(ValueError, match="does not list for it on one type, or botocore does not say"):
        r.blue_green_companions([RELATIONAL], source, models)


@pytest.mark.parametrize("source, models", [
    # An action the reference does not list, one it gives no type, or one no request names a resource of.
    (sign_in_source("cognito-idp:DescribeUserPool"), sign_in_models()),
    (sign_in_source("cognito-idp:ListUserPools"), sign_in_models()),
    (sign_in_source(), sign_in_models(pool="UserPoolDomain")),
])
def test_an_action_the_guide_names_that_no_request_calls_for_fails_the_generation(source, models):
    with pytest.raises(ValueError, match="no request of elasticloadbalancing names a resource of it"):
        r.load_balancer_cognito_companions([LOAD_BALANCING, USER_POOLS], source, models)


# --------------------------------------------------------------------------- #
# companions: the secret a structure of the request names, and the key it is encrypted with
# --------------------------------------------------------------------------- #

LOGS_FILTERS = {"Name": "logs", "Operations": [
    {"Name": name, "AuthorizedActions": [{"Service": "logs", "Name": name}], "SDK": [{"Name": "logs"}]}
    for name in ("PutAccountPolicy", "PutLogEvents", "PutSubscriptionFilter")]}
KMS_ACTIONS = {"Name": "kms", "Actions": [
    {"Name": "Decrypt", "ActionConditionKeys": ["kms:ViaService"], "Resources": [{"Name": "key"}]}]}
SECRET_AND_KEY = ("<p>Each method references a secret.</p> <p>You must have <code>secretsmanager:GetSecretValue</code> "
                  "permission on the secret and <code>kms:Decrypt</code> permission on its key. The secret's policy "
                  "must allow the service.</p>")
SAME_FIELDS = ("<p> <b>OtlpDestination</b> The OTLP endpoint to deliver log events to, instead of "
               "<code>DestinationArn</code>. It takes the same fields as <a href=\"x\">OtlpDestinationConfiguration"
               "</a>, with names that start with an uppercase letter:</p> <p>The secret must "
               "allow the service to read it, as described in <a href=\"y\">HttpAuthentication</a>.</p>")


def secret_and_key_models(documentation: str = SECRET_AND_KEY, secret: str = "secretArn",
                          described: dict | None = None, same_fields: str = SAME_FIELDS) -> dict:
    """botocore's CloudWatch Logs requests delivering to an OTLP endpoint with a secret, and what Secrets Manager's and
    AWS KMS's models say of the secret's key."""
    def structure(documentation: str = "", **members: str) -> dict:
        return {"type": "structure", "documentation": documentation,
                "members": {name: {"shape": shape} for name, shape in members.items()}}

    policy = structure(policyName="String", policyDocument="String")
    policy["members"]["policyDocument"]["documentation"] = same_fields
    return {"logs": {
        "operations": {name: {"input": {"shape": name + "Request"}} for name in (
            "PutAccountPolicy", "PutLogEvents", "PutSubscriptionFilter")},
        "shapes": {"String": {"type": "string"}, "PutAccountPolicyRequest": policy,
                   "PutLogEventsRequest": structure(logGroupName="String"),
                   "PutSubscriptionFilterRequest": structure(filterName="String",
                                                             otlpDestination="OtlpDestinationConfiguration"),
                   "OtlpDestinationConfiguration": structure(endpoint="String", authentication="HttpAuthentication"),
                   "HttpAuthentication": structure(documentation, apiKey="ApiKey", bearerToken="BearerToken"),
                   "ApiKey": structure(headerName="String", **{secret: "String"}),
                   "BearerToken": structure(**{secret: "String"})}},
        "secretsmanager": {
            "metadata": {"endpointPrefix": "secretsmanager"},
            "operations": {"DescribeSecret": {"output": {"shape": "DescribeSecretResponse"}}},
            "shapes": {"String": {"type": "string"}, "DescribeSecretResponse": {
                "type": "structure", "members": described or {"ARN": {"shape": "String"},
                                                              "KmsKeyId": {"shape": "String"}}}}},
        "kms": {"operations": {"Decrypt": {"input": {"shape": "DecryptRequest"}}},
                "shapes": {"DecryptRequest": structure(CiphertextBlob="Blob", EncryptionContext="Context")}}}


def secret_and_key_source(**changed) -> dict:
    """The vendored Secrets Manager pages, each section `changed` names with the members it gives."""
    source = r.load_secretsmanager_kms_permissions()
    return {**source, **{section: {**source[section], **values} for section, values in changed.items()}}


SECRET_AND_KEY_DOCUMENTS = [LOGS_FILTERS, SECRETS_OPERATIONS, KMS_ACTIONS]


def test_a_request_naming_a_secret_needs_its_read_and_the_decrypt_that_read_asks_kms_for():
    found = r.secret_and_key_companions(SECRET_AND_KEY_DOCUMENTS, secret_and_key_source(), secret_and_key_models())
    forwarded = {"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "secretsmanager",
                 "calledVia": "secretsmanager.amazonaws.com", "held": "KmsKeyId", "context": {
                     "member": "EncryptionContext", "pairs": {"SecretARN": "arn", "SecretVersionId": "givenOrNone"}}}

    def needed(path: str) -> dict:
        return {"action": "secretsmanager:GetSecretValue", "member": path, "on": [path], "types": ["Secret"],
                "forwarded": forwarded, "callerPolicyWhenChained": False}

    # The structure's own path, and the one a JSON document of the same fields writes with uppercase names; an
    # operation whose request holds neither needs nothing.
    assert found == {"logs": {
        "PutAccountPolicy": [needed("policyDocument#OtlpDestination.Authentication.ApiKey.SecretArn"),
                             needed("policyDocument#OtlpDestination.Authentication.BearerToken.SecretArn")],
        "PutSubscriptionFilter": [needed("otlpDestination.authentication.apiKey.secretArn"),
                                  needed("otlpDestination.authentication.bearerToken.secretArn")]}}
    assert all(r._companion_source_holds("logs", companion) for needs in found["logs"].values() for companion in needs)
    assert r.secret_and_key_companions(SECRET_AND_KEY_DOCUMENTS, None) == {}
    # A reference of some namespaces only, as a verification reads, gives none.
    assert r.secret_and_key_companions([LOGS_FILTERS], secret_and_key_source(), secret_and_key_models()) == {}


@pytest.mark.parametrize("source, model", [
    # A structure naming no secret by its ARN, or a key the secret's record names in no member.
    ({}, {"secret": "secretName"}),
    ({}, {"described": {"ARN": {"shape": "String"}}}),
    # An action the reference does not list, or not for the resource the sentence names.
    ({}, {"documentation": SECRET_AND_KEY.replace("GetSecretValue", "ReadSecret")}),
    ({}, {"documentation": SECRET_AND_KEY.replace("on the secret and", "on the parameter and")}),
    # Either sentence reworded, which would otherwise drop what it gives.
    ({}, {"documentation": SECRET_AND_KEY.replace("You must have", "You need")}),
    ({}, {"same_fields": SAME_FIELDS.replace("It takes the same fields as", "Its fields are those of")}),
    # Pages saying the read needs another action, another endpoint, another context, or none with a Decrypt.
    ({"required": {"GetSecretValue": {"needed": [{"actions": ["kms:DescribeKey"]}], "notNeeded": []}}}, {}),
    ({"viaService": {"value": "secrets.<Region>.amazonaws.com"}}, {}),
    ({"context": {"pairs": {"SecretARN": "parameter", "SecretVersionId": "version of the secret"}}}, {}),
    ({"context": {"operations": ["GenerateDataKey"]}}, {}),
])
def test_a_secret_and_key_described_otherwise_fails_the_generation(source, model):
    with pytest.raises(ValueError):
        r.secret_and_key_companions(SECRET_AND_KEY_DOCUMENTS, secret_and_key_source(**source),
                                    secret_and_key_models(**model))


@pytest.mark.parametrize("changed", [
    {"action": "secretsmanager:DescribeSecret"}, {"held": ""}, {"viaService": "kms:CallerAccount"}, {"source": True},
    {"calledVia": "secretsmanager"},
    {"context": {"member": "EncryptionContext", "key": "SecretARN", "arn": "object"}}])
def test_a_companions_forwarded_request_names_another_service_and_what_the_record_holds(changed):
    companion = r.secret_and_key_companions(SECRET_AND_KEY_DOCUMENTS, secret_and_key_source(),
                                            secret_and_key_models())["logs"]["PutSubscriptionFilter"][0]
    assert not r._companion_source_holds("logs", {**companion, "forwarded": {**companion["forwarded"], **changed}})


# --------------------------------------------------------------------------- #
# companions: the action an SES send carrying a configuration override needs
# --------------------------------------------------------------------------- #

SES_SENDS = {"Name": "ses", "Operations": [
    {"Name": "SendEmail", "AuthorizedActions": [{"Service": "ses", "Name": "SendEmail"},
                                                {"Service": "ses", "Name": "SendRawEmail"}],
     "SDK": [{"Name": "ses"}, {"Name": "sesv2"}]},
    {"Name": "SendBulkEmail", "AuthorizedActions": [{"Service": "ses", "Name": "SendBulkEmail"}],
     "SDK": [{"Name": "sesv2"}]}], "Actions": [
    {"Name": "SendEmail", "Resources": [{"Name": "identity"}]},
    {"Name": "SendRawEmail", "Resources": [{"Name": "identity"}]},
    {"Name": "SendBulkEmail", "Resources": [{"Name": "identity"}]},
    {"Name": "ApplyTrackingConfigurationOverrides",
     "ActionConditionKeys": ["ses:ClickTrackingEnabled", "ses:OpenTrackingEnabled"]}]}


def ses_override_models(tracking: dict | None = None) -> dict:
    """botocore's v1 SendEmail, with no overrides, and v2's SendEmail and SendBulkEmail carrying them."""
    v2 = {"FeatureStatus": {"type": "string", "enum": ["ENABLED", "DISABLED"]},
          "TrackingConfigurationOverrides": tracking or {"type": "structure", "members": {
              "OpenTrackingEnabled": {"shape": "FeatureStatus"}, "ClickTrackingEnabled": {"shape": "FeatureStatus"}}},
          "ConfigurationOverrides": {"type": "structure", "members": {
              "Tracking": {"shape": "TrackingConfigurationOverrides"}}}}
    for operation in ("SendEmail", "SendBulkEmail"):
        v2[f"{operation}Request"] = {"type": "structure", "members": {
            "ConfigurationOverrides": {"shape": "ConfigurationOverrides"}}}
    return {"ses": {"operations": {"SendEmail": {"input": {"shape": "SendEmailRequest"}}},
                    "shapes": {"SendEmailRequest": {"type": "structure", "members": {"Source": {"shape": "S"}}},
                               "S": {"type": "string"}}},
            "sesv2": {"operations": {"SendEmail": {"input": {"shape": "SendEmailRequest"}},
                                     "SendBulkEmail": {"input": {"shape": "SendBulkEmailRequest"}}},
                      "shapes": v2}}


def ses_override_source(**changed) -> dict:
    """The page's sentences as tools/aws/fetch_ses_override_permissions.py copies them."""
    source = {
        "parameter": {"parameter": "ConfigurationOverrides", "operations": ["SendEmail", "SendBulkEmail"]},
        "members": {"parameter": "ConfigurationOverrides"},
        "categories": [{"category": "Tracking", "settings": ["OpenTrackingEnabled", "ClickTrackingEnabled"]}],
        "requirements": [{"category": "Tracking", "own": ["ses:SendEmail", "ses:SendBulkEmail"],
                          "action": "ses:ApplyTrackingConfigurationOverrides"}],
        "conditionKeys": [{"action": "ses:ApplyTrackingConfigurationOverrides",
                           "keys": ["ses:OpenTrackingEnabled", "ses:ClickTrackingEnabled"]}]}
    source.update(changed)
    return source


def test_a_send_carrying_a_tracking_override_needs_the_overrides_action_on_any_resource_with_its_settings():
    tracking = {"action": "ses:ApplyTrackingConfigurationOverrides", "member": "ConfigurationOverrides.Tracking.*",
                "anyResource": True, "keys": {
                    "ses:OpenTrackingEnabled": {"member": "ConfigurationOverrides.Tracking.OpenTrackingEnabled"},
                    "ses:ClickTrackingEnabled": {"member": "ConfigurationOverrides.Tracking.ClickTrackingEnabled"}},
                "callerPolicyWhenChained": False}
    assert r.ses_override_companions([SES_SENDS], ses_override_source(), ses_override_models()) == {
        "ses": {"SendBulkEmail": [tracking], "SendEmail": [tracking]}}
    assert r.ses_override_companions([SES_SENDS], None) == {}
    # A reference of other namespaces only gives the action's none.
    assert r.ses_override_companions([RDS_DATA], ses_override_source(), ses_override_models()) == {}


def test_the_vendored_page_and_botocore_give_a_tracking_override_its_action():
    tracking = r.ses_override_companions([SES_SENDS], r.load_ses_override_permissions())
    assert tracking == r.ses_override_companions([SES_SENDS], ses_override_source(), ses_override_models())
    companions = json.loads(r.OUTPUT.read_text())["companions"]["ses"]
    for operation in ("SendEmail", "SendBulkEmail"):
        assert [each for each in companions[operation]
                if each["action"] == "ses:ApplyTrackingConfigurationOverrides"] == tracking["ses"][operation]


@pytest.mark.parametrize("documents, source, models, message", [
    ([SES_SENDS], ses_override_source(members={"parameter": "Overrides"}), None, "what each member of Overrides is"),
    ([SES_SENDS], ses_override_source(categories=[]), None, "gives no Tracking row"),
    ([{**SES_SENDS, "Actions": SES_SENDS["Actions"][:3]}], ses_override_source(), None, "does not list"),
    ([{**SES_SENDS, "Actions": SES_SENDS["Actions"][:3] + [{**SES_SENDS["Actions"][3],
                                                            "Resources": [{"Name": "identity"}]}]}],
     ses_override_source(), None, "gives it a resource type"),
    ([SES_SENDS], ses_override_source(conditionKeys=[]), None, "but the reference gives it"),
    ([SES_SENDS], ses_override_source(categories=[{"category": "Tracking", "settings": ["OpenTrackingEnabled"]}]),
     None, "name no setting of its Tracking category"),
    ([SES_SENDS], ses_override_source(parameter={"parameter": "ConfigurationOverrides",
                                                 "operations": ["SendEmail", "SendTemplatedEmail"]}),
     None, "no ses operation SendTemplatedEmail"),
    ([SES_SENDS], ses_override_source(requirements=[{"category": "Tracking", "own": ["ses:SendRawEmail"],
                                                     "action": "ses:ApplyTrackingConfigurationOverrides"}]),
     None, "no ses operation SendBulkEmail authorized as one of"),
    ([SES_SENDS], ses_override_source(), ses_override_models({"type": "structure", "members": {
        "OpenTrackingEnabled": {"shape": "FeatureStatus"}}}), "holding"),
])
def test_a_page_the_reference_or_botocore_no_longer_agrees_with_fails_the_generation(documents, source, models,
                                                                                    message):
    with pytest.raises(ValueError, match=message):
        r.ses_override_companions(documents, source, models or ses_override_models())


STACKS = {"Name": "cloudformation", "Operations": [
    {"Name": "CreateStack", "AuthorizedActions": [{"Service": "cloudformation", "Name": "CreateStack"}],
     "SDK": [{"Name": "cloudformation"}]},
    {"Name": "SetStackPolicy", "AuthorizedActions": [{"Service": "cloudformation", "Name": "SetStackPolicy"}],
     "SDK": [{"Name": "cloudformation"}]},
    {"Name": "UpdateStack", "AuthorizedActions": [{"Service": "cloudformation", "Name": "SetStackPolicy"},
                                                  {"Service": "cloudformation", "Name": "UpdateStack"}],
     "SDK": [{"Name": "cloudformation"}]}], "Actions": [
    {"Name": name, "Resources": [{"Name": "stack"}]} for name in ("CreateStack", "SetStackPolicy", "UpdateStack")]}
STACK_POLICY = {"requirements": [{"purpose": "modify the policy", "action": "cloudformation:SetStackPolicy"}]}


def stack_models(update: dict | None = None) -> dict:
    """botocore's CloudFormation, whose requests give a stack policy in a body or by a URL."""
    policy = {"StackName": {"shape": "S", "documentation": "The name of the stack."},
              "StackPolicyBody": {"shape": "S", "documentation": "<p>Structure with the stack policy body.</p>"},
              "StackPolicyURL": {"shape": "S", "documentation": "<p>Location of the <i>stack</i> policy.</p>"}}
    requests = {"CreateStack": policy, "SetStackPolicy": policy, "UpdateStack": update or {
        **policy, "StackPolicyDuringUpdateBody": {
            "shape": "S", "documentation": "Structure that contains the temporary overriding stack policy body."}}}
    return {"cloudformation": {
        "operations": {name: {"input": {"shape": f"{name}Input"}} for name in requests},
        "shapes": {"S": {"type": "string"}, **{f"{name}Input": {"type": "structure", "members": members}
                                               for name, members in requests.items()}}}}


def test_an_update_giving_a_stack_policy_needs_the_action_that_sets_one_on_the_stack():
    needed = [{"action": "cloudformation:SetStackPolicy", "member": member, "types": ["stack"],
               "callerPolicyWhenChained": False}
              for member in ("StackPolicyBody", "StackPolicyURL", "StackPolicyDuringUpdateBody")]
    assert r.stack_policy_companions([STACKS], STACK_POLICY, stack_models()) == {
        "cloudformation": {"UpdateStack": needed}}
    assert r.stack_policy_companions([STACKS], None) == {}
    # A reference of other namespaces only gives the action's none.
    assert r.stack_policy_companions([RDS_DATA], STACK_POLICY, stack_models()) == {}


def test_the_vendored_page_and_botocore_give_an_update_the_action_for_each_policy():
    needed = r.stack_policy_companions([STACKS], r.load_stack_policy_permissions())["cloudformation"]
    assert sorted(each["member"] for each in needed["UpdateStack"]) == [
        "StackPolicyBody", "StackPolicyDuringUpdateBody", "StackPolicyDuringUpdateURL", "StackPolicyURL"]
    assert json.loads(r.OUTPUT.read_text())["companions"]["cloudformation"] == needed


@pytest.mark.parametrize("documents, models, message", [
    ([{**STACKS, "Actions": STACKS["Actions"][:1]}], None, "does not list"),
    ([{**STACKS, "Actions": [{"Name": "SetStackPolicy"}]}], None, "gives it no resource type"),
    ([STACKS], stack_models({"StackPolicyBody": {"shape": "S", "documentation": "The stack policy."}}),
     "that action's own request gives a stack policy in"),
    ([STACKS], stack_models({"StackPolicyBody": {"shape": "S", "documentation": "A stack policy."},
                             "StackPolicyURL": {"shape": "S", "documentation": "A stack policy."},
                             "StackPolicyMode": {"shape": "S", "documentation": "A mode."}}), "as no stack policy"),
])
def test_a_stack_policy_the_reference_or_botocore_no_longer_agrees_with_fails_the_generation(documents, models,
                                                                                            message):
    with pytest.raises(ValueError, match=message):
        r.stack_policy_companions(documents, STACK_POLICY, models or stack_models())


SES_IDENTITIES = {"Name": "ses", "Operations": [
    {"Name": "CreateEmailIdentity", "AuthorizedActions": [{"Service": "ses", "Name": "CreateEmailIdentity"}],
     "SDK": [{"Name": "pinpoint-email"}, {"Name": "sesv2"}]}], "Actions": [
    {"Name": "CreateEmailIdentity", "Resources": [{"Name": "identity"}]},
    {"Name": "ReplicateEmailIdentityDkimSigningKey", "Resources": [{"Name": "identity"}],
     "ActionConditionKeys": ["ses:ReplicaRegion"]}], "Resources": [
    {"Name": "identity", "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:identity/${IdentityName}"]}]}
DEED_PARTITIONS = {"partitions": [{"regions": [{"id": "us-east-1"}, {"id": "us-west-2"}]}]}
# botocore's documentation of DomainSigningAttributesOrigin, its dash the one botocore writes.
DEED_DOCUMENTATION = (
    f"<ul><li><p><code>AWS_SES</code> {chr(0x2013)} Configure DKIM for the identity by using Easy DKIM.</p></li>"
    f"<li><p><code>AWS_SES_&lt;REGION&gt;</code> {chr(0x2013)} Configure DKIM for the identity by replicating the "
    f"signing attributes of a parent identity in another Amazon Web Services Region, using <a>Deterministic "
    f"Easy-DKIM (DEED)</a>. Replace <code>&lt;REGION&gt;</code> with the Amazon Web Services Region of the parent "
    f"identity, in uppercase with each hyphen replaced by an underscore.</p></li></ul>")


def deed_models(enum: list[str] | None = None, documentation: str = DEED_DOCUMENTATION) -> dict:
    """botocore's sesv2 CreateEmailIdentity, naming its identity and the origin of its DKIM signing attributes."""
    return {"sesv2": {"operations": {"CreateEmailIdentity": {"input": {"shape": "CreateEmailIdentityRequest"}}},
                      "shapes": {"CreateEmailIdentityRequest": {"type": "structure", "members": {
                          "EmailIdentity": {"shape": "Identity"},
                          "DkimSigningAttributes": {"shape": "DkimSigningAttributes"}}},
                          "Identity": {"type": "string"},
                          "DkimSigningAttributes": {"type": "structure", "members": {"DomainSigningAttributesOrigin": {
                              "shape": "DkimSigningAttributesOrigin", "documentation": documentation}}},
                          "DkimSigningAttributesOrigin": {"type": "string", "enum": enum or [
                              "AWS_SES", "EXTERNAL", "AWS_SES_US_EAST_1", "AWS_SES_US_WEST_2"]}}}}


def deed_source(**changed) -> dict:
    """The page's sentences as tools/aws/fetch_ses_deed_permissions.py copies them, with what each gives."""
    source = {
        "command": {"client": "sesv2", "operation": "create-email-identity", "options": {
            "--email-identity": "example.com", "--region": "us-west-2",
            "--dkim-signing-attributes": {"DomainSigningAttributesOrigin": "AWS_SES_US_EAST_1"}}},
        "replacements": [
            {"value": "example.com", "role": "parentIdentity", "option": "--email-identity"},
            {"value": "us-west-2", "role": "replicaRegion", "option": "--region"},
            {"value": "AWS_SES_US_EAST_1", "role": "parentRegion", "option": "--dkim-signing-attributes",
             "field": "DomainSigningAttributesOrigin"}],
        "note": {"prefix": "AWS_SES_", "region": "US_EAST_1"},
        "policy": {"document": {"Version": "2012-10-17", "Statement": [{
            "Effect": "Allow", "Action": "ses:ReplicateEmailIdentityDKIMSigningKey",
            "Resource": "arn:aws:ses:us-east-1:123456789124:identity/example.com",
            "Condition": {"ForAllValues:StringEquals": {"ses:ReplicaRegion": ["us-east-1"]}}}]}}}
    source.update(changed)
    return source


def test_a_replica_identity_needs_the_replication_on_its_parent_in_the_region_its_origin_names():
    assert r.ses_deed_companions([SES_IDENTITIES], deed_source(), DEED_PARTITIONS, deed_models()) == {
        "ses": {"CreateEmailIdentity": [{
            "action": "ses:ReplicateEmailIdentityDkimSigningKey",
            "member": "DkimSigningAttributes.DomainSigningAttributesOrigin",
            "regions": {"AWS_SES_US_EAST_1": "us-east-1", "AWS_SES_US_WEST_2": "us-west-2"},
            "types": ["identity"], "keys": {"ses:ReplicaRegion": {"region": True}},
            "callerPolicyWhenChained": False}]}}
    assert r.ses_deed_companions([SES_IDENTITIES], None) == {}
    # A reference of other namespaces only gives the action's none.
    assert r.ses_deed_companions([RDS_DATA], deed_source(), DEED_PARTITIONS, deed_models()) == {}


def test_the_vendored_page_botocore_and_the_partitions_give_a_replica_identity_its_action():
    deed = r.ses_deed_companions([SES_IDENTITIES], r.load_ses_deed_permissions())
    companions = json.loads(r.OUTPUT.read_text())["companions"]["ses"]["CreateEmailIdentity"]
    assert [each for each in companions if "regions" in each] == deed["ses"]["CreateEmailIdentity"]
    assert deed["ses"]["CreateEmailIdentity"][0]["regions"]["AWS_SES_US_GOV_WEST_1"] == "us-gov-west-1"
    assert r._companion_source_holds("ses", deed["ses"]["CreateEmailIdentity"][0])


@pytest.mark.parametrize("documents, source, models, message", [
    ([SES_IDENTITIES], deed_source(policy={"document": {"Statement": []}}), None, "not one statement"),
    ([{**SES_IDENTITIES, "Actions": SES_IDENTITIES["Actions"][:1]}], deed_source(), None, "does not list"),
    ([{**SES_IDENTITIES, "Actions": SES_IDENTITIES["Actions"][:1] + [
        {**SES_IDENTITIES["Actions"][1], "ActionConditionKeys": []}]}], deed_source(), None,
     "but the reference gives it"),
    ([SES_IDENTITIES], deed_source(command={**deed_source()["command"], "operation": "put-email-identity"}), None,
     "names no sesv2 operation"),
    ([SES_IDENTITIES], deed_source(replacements=[
        {"value": "example.com", "role": "parentIdentity", "option": "--identity"},
        *deed_source()["replacements"][1:]]), None, "has no member"),
    ([SES_IDENTITIES], deed_source(), deed_models(documentation="<p>AWS_SES</p>"), "documents"),
    ([SES_IDENTITIES], deed_source(note={"prefix": "AWS_", "region": "SES_US_EAST_1"}), None, "documents"),
    ([SES_IDENTITIES], deed_source(), deed_models(["AWS_SES_MARS_1", "AWS_SES_US_EAST_1"]), "names no Region"),
    ([SES_IDENTITIES], deed_source(policy={"document": {"Statement": [{
        **deed_source()["policy"]["document"]["Statement"][0],
        "Resource": "arn:aws:ses:us-west-2:123456789124:identity/example.com"}]}}), None, "not the parent identity"),
])
def test_a_deed_page_the_reference_or_botocore_no_longer_agrees_with_fails_the_generation(documents, source, models,
                                                                                         message):
    with pytest.raises(ValueError, match=message):
        r.ses_deed_companions(documents, source, DEED_PARTITIONS, models or deed_models())


DYNAMODB_TABLES = {"Name": "dynamodb", "Operations": [
    {"Name": "UpdateTable", "SDK": [{"Name": "dynamodb"}], "AuthorizedActions": [
        {"Service": "dynamodb", "Name": name}
        for name in ("CreateTable", "CreateTableReplica", "DescribeTable", "Query", "UpdateTable")]}],
    "Actions": [{"Name": name, "Resources": [{"Name": "table"}]}
                for name in ("CreateTable", "CreateTableReplica", "DeleteTable", "DeleteTableReplica", "DescribeTable",
                             "Query", "UpdateTable")],
    "Resources": [{"Name": "table",
                   "ARNFormats": ["arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}"]}]}
# botocore's ReplicationGroupUpdate, as it documents what each of its members asks for.
REPLICA_UPDATE_DOCUMENTATION = (
    "<p>Represents one of the following:</p> <ul> <li> <p>A new replica to be added to an existing regional table or "
    "global table. This request invokes the <code>CreateTableReplica</code> action in the destination Region.</p> "
    "</li> <li> <p>New parameters for an existing replica. This request invokes the <code>UpdateTable</code> action "
    "in the destination Region.</p> </li> <li> <p>An existing replica to be deleted. The request invokes the "
    "<code>DeleteTableReplica</code> action in the destination Region, deleting the replica and all if its items in "
    "the destination Region.</p> </li> </ul>")


def replica_models(documentation: str = REPLICA_UPDATE_DOCUMENTATION, region: str = "RegionName") -> dict:
    """botocore's dynamodb UpdateTable, naming its table and the replicas it adds, updates and deletes."""
    def member_action(name: str) -> dict:
        return {"type": "structure", "documentation": f"<p>Represents a replica to be {name}.</p>",
                "members": {region: {"shape": "RegionName"}}}
    return {"dynamodb": {"operations": {"UpdateTable": {"input": {"shape": "UpdateTableInput"}}}, "shapes": {
        "UpdateTableInput": {"type": "structure", "members": {
            "TableName": {"shape": "TableArn"}, "ReplicaUpdates": {"shape": "ReplicationGroupUpdateList"}}},
        "TableArn": {"type": "string"}, "RegionName": {"type": "string"},
        "ReplicationGroupUpdateList": {"type": "list", "member": {"shape": "ReplicationGroupUpdate"}},
        "ReplicationGroupUpdate": {"type": "structure", "documentation": documentation, "members": {
            "Create": {"shape": "CreateReplicationGroupMemberAction"},
            "Update": {"shape": "UpdateReplicationGroupMemberAction"},
            "Delete": {"shape": "DeleteReplicationGroupMemberAction"}}},
        "CreateReplicationGroupMemberAction": member_action("created"),
        "UpdateReplicationGroupMemberAction": member_action("updated"),
        "DeleteReplicationGroupMemberAction": member_action("deleted")}}}


def global_tables_source(*lists: list[str]) -> dict:
    """The pages' requirements as tools/aws/fetch_dynamodb_global_tables_permissions.py copies them, one per list."""
    return {"pages": [{"page": "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables.html",
                       "requirements": [{"section": "Permissions", "text": "You must have the following permissions:",
                                         "code": [], "actions": [f"dynamodb:{name}" for name in names]}
                                        for names in lists]}]}


WITNESS_TEXT = ("When creating a Multi-Region Strong Consistency (MRSC) global table with a witness Region, you must "
                "have the following permission on the table resource in all participating Regions (including both "
                "replica Regions and the witness Region):")


def witness_source(regions: tuple[str, ...] = ("us-east-1", "us-east-2"), action: str = "CreateGlobalTableWitness",
                   text: str = WITNESS_TEXT) -> dict:
    """The pages' requirement of a witness and the policy they give for one in us-west-2, on tables in `regions`."""
    source = global_tables_source(["CreateTableReplica"], [action])
    source["pages"][0]["requirements"][1]["text"] = text
    source["pages"][0]["policies"] = [{
        "section": "Example IAM policies", "text": "The following policy allows you to create a table with replicas in "
        "us-east-1 and us-east-2 and a witness in us-west-2, including creating the required role.",
        "policy": {"Version": "2012-10-17", "Statement": [
            {"Effect": "Allow", "Action": [f"dynamodb:{action}"],
             "Resource": [f"arn:aws:dynamodb:{region}:123456789012:table/users" for region in regions]},
            {"Effect": "Allow", "Action": "iam:CreateServiceLinkedRole", "Resource": "*"}]}}]
    return source


def witness_models(updates: str = "GlobalTableWitnessUpdates") -> dict:
    """`replica_models`, whose UpdateTable also names the witness it adds or removes."""
    models = replica_models()
    shapes = models["dynamodb"]["shapes"]
    shapes["UpdateTableInput"]["members"][updates] = {"shape": "GlobalTableWitnessGroupUpdateList"}
    shapes["GlobalTableWitnessGroupUpdateList"] = {"type": "list", "member": {"shape": "GlobalTableWitnessGroupUpdate"}}
    shapes["GlobalTableWitnessGroupUpdate"] = {"type": "structure", "members": {
        "Create": {"shape": "CreateReplicationGroupMemberAction"},
        "Delete": {"shape": "DeleteReplicationGroupMemberAction"}}}
    return models


def with_witness_actions(listed: bool = True) -> dict:
    """The reference with the actions on a witness, which it lists for UpdateTable."""
    names = ("CreateGlobalTableWitness", "DeleteGlobalTableWitness")
    table = copy.deepcopy(DYNAMODB_TABLES)
    table["Actions"].extend({"Name": name, "Resources": [{"Name": "table"}]} for name in names)
    if listed:
        table["Operations"][0]["AuthorizedActions"].extend({"Service": "dynamodb", "Name": name} for name in names)
    return table


def replica_companion(action: str, member: str) -> dict:
    return {"action": f"dynamodb:{action}", "member": f"ReplicaUpdates.*.{member}.RegionName", "namesRegion": True,
            "types": ["table"], "keys": {}, "callerPolicyWhenChained": False}


def test_a_replica_in_another_region_needs_there_its_invoked_action_and_those_the_pages_list_beside_it():
    source = global_tables_source(["CreateTable", "CreateTableReplica", "Query"], ["UpdateTable", "DescribeTable"],
                                  ["DeleteTable", "DeleteTableReplica"])
    assert r.destination_region_companions([DYNAMODB_TABLES], source, replica_models()) == {
        "dynamodb": {"UpdateTable": [
            replica_companion("CreateTableReplica", "Create"), replica_companion("CreateTable", "Create"),
            replica_companion("Query", "Create"),
            # The operation's own action, which the pages list with what it needs where it is called, joins nothing.
            replica_companion("UpdateTable", "Update"),
            # The reference lists neither for the operation, and the pages do for a replica that is removed.
            replica_companion("DeleteTableReplica", "Delete"), replica_companion("DeleteTable", "Delete")]}}
    # Without the pages, each replica needs the action botocore says its request invokes; one the reference lists
    # for no operation, as DeleteTableReplica, is not checked.
    assert r.destination_region_companions([DYNAMODB_TABLES], None, replica_models()) == {
        "dynamodb": {"UpdateTable": [replica_companion("CreateTableReplica", "Create"),
                                     replica_companion("UpdateTable", "Update")]}}
    assert r.destination_region_companions([RDS_DATA], source, replica_models()) == {}
    assert all(r._companion_source_holds("dynamodb", companion) for companion in r.destination_region_companions(
        [DYNAMODB_TABLES], source, replica_models())["dynamodb"]["UpdateTable"])


DISASSOCIATION_TEXT = ("To disassociate an MREC replica and keep its regional table, you need both "
                       "dynamodb:UpdateTable and dynamodb:DisassociateTableReplica on the replica's table ARN.")


def disassociation_source(text: str = DISASSOCIATION_TEXT, *more: str) -> dict:
    """The pages' requirement of a disassociated replica, its actions in the sentence and not in a list after it."""
    source = global_tables_source([], [])
    source["pages"][0]["requirements"] = [
        {"section": "Disassociating a replica", "text": text, "actions": [],
         "code": ["dynamodb:UpdateTable", "dynamodb:DisassociateTableReplica", *more]},
        {"section": "Disassociating a replica", "text": "Changing disassociation protection requires "
         "dynamodb:UpdateTable.", "code": ["dynamodb:UpdateTable"], "actions": []}]
    # The multi-account page says the same.
    source["pages"].append(copy.deepcopy(source["pages"][0]))
    return source


def disassociation_models(region: str = "RegionName") -> dict:
    """`replica_models`, whose replica updates also disassociate one, which botocore says invokes no action."""
    models = replica_models()
    shapes = models["dynamodb"]["shapes"]
    shapes["ReplicationGroupUpdate"]["members"]["Disassociate"] = {
        "shape": "DisassociateReplicationGroupMemberAction"}
    shapes["DisassociateReplicationGroupMemberAction"] = {"type": "structure", "members": {
        region: {"shape": "RegionName"}, "DisassociationMode": {"shape": "TableArn"}}}
    return models


def with_disassociation_action() -> dict:
    """The reference with the action, which it lists for no operation."""
    table = copy.deepcopy(DYNAMODB_TABLES)
    table["Actions"].append({"Name": "DisassociateTableReplica", "Resources": [{"Name": "table"}]})
    return table


def test_a_disassociated_replica_needs_the_action_the_pages_name_beside_the_operations_own():
    companions = r.destination_region_companions([with_disassociation_action()], disassociation_source(),
                                                 disassociation_models())["dynamodb"]["UpdateTable"]
    assert companions == [replica_companion("CreateTableReplica", "Create"), replica_companion("UpdateTable", "Update"),
                          replica_companion("DisassociateTableReplica", "Disassociate")]
    assert all(r._companion_source_holds("dynamodb", companion) for companion in companions)
    # A sentence that does not place the actions says nothing of the replica.
    assert r.destination_region_companions(
        [with_disassociation_action()], disassociation_source("You need both."), disassociation_models()
    )["dynamodb"]["UpdateTable"] == companions[:2]


@pytest.mark.parametrize("document, source, models, message", [
    (DYNAMODB_TABLES, disassociation_source(), disassociation_models(), "gives none of its types"),
    (with_disassociation_action(), disassociation_source(), replica_models(), "0 members of its request"),
    (with_disassociation_action(), disassociation_source(), disassociation_models("Location"),
     "0 members of its request"),
    (with_disassociation_action(), disassociation_source(DISASSOCIATION_TEXT, "dynamodb:DescribeTable"),
     disassociation_models(), "0 members of its request"),
])
def test_a_disassociation_the_pages_the_reference_or_botocore_no_longer_agree_on_fails_the_generation(
        document, source, models, message):
    with pytest.raises(ValueError, match=message):
        r.destination_region_companions([document], source, models)


def test_a_witness_needs_its_action_where_the_request_is_sent_and_in_the_regions_of_the_replicas_added_with_it():
    member = "GlobalTableWitnessUpdates.*.Create.RegionName"
    companions = r.destination_region_companions([with_witness_actions()], witness_source(), witness_models())
    assert companions["dynamodb"]["UpdateTable"][-2:] == [
        {"action": "dynamodb:CreateGlobalTableWitness", "member": member, "types": ["table"],
         "callerPolicyWhenChained": False},
        {"action": "dynamodb:CreateGlobalTableWitness", "member": member, "namesRegion": True,
         "regionsAt": "ReplicaUpdates.*.Create.RegionName", "types": ["table"], "keys": {},
         "callerPolicyWhenChained": False}]
    assert all(r._companion_source_holds("dynamodb", companion) for companion in companions["dynamodb"]["UpdateTable"])
    # A sentence that does not say where is no such requirement.
    assert r.destination_region_companions(
        [with_witness_actions()], witness_source(text="You must have the following permissions:"), witness_models()
    ) == {"dynamodb": {"UpdateTable": [replica_companion("CreateTableReplica", "Create"),
                                       replica_companion("UpdateTable", "Update")]}}


@pytest.mark.parametrize("document, source, models, message", [
    (with_witness_actions(), witness_source(regions=("us-east-1", "us-east-2", "us-west-2")), witness_models(),
     "now gives it in the witness's Region"),
    (with_witness_actions(listed=False), witness_source(), witness_models(), "which the reference does not list"),
    (with_witness_actions(), witness_source(), witness_models("WitnessRegionUpdates"), "0 members of its request"),
])
def test_a_witness_the_pages_the_reference_or_botocore_no_longer_agree_on_fails_the_generation(document, source, models,
                                                                                               message):
    with pytest.raises(ValueError, match=message):
        r.destination_region_companions([document], source, models)


@pytest.mark.parametrize("change", [
    {"namesRegion": False}, {"member": "RegionName"}, {"types": []}, {"keys": {"dynamodb:Attributes": {}}},
    {"regions": {"eu-west-1": "eu-west-1"}}, {"regionsAt": "RegionName"},
    {"regionsAt": "ReplicaUpdates.*.Create.RegionName"},
])
def test_a_companion_in_the_region_its_member_names_is_refused_unless_its_member_is_a_path_to_the_region(change):
    assert r._companion_source_holds("dynamodb", replica_companion("CreateTableReplica", "Create"))
    assert not r._companion_source_holds("dynamodb", {**replica_companion("CreateTableReplica", "Create"), **change})


@pytest.mark.parametrize("models, message", [
    (replica_models(REPLICA_UPDATE_DOCUMENTATION.replace("CreateTableReplica", "RestoreTableReplica")),
     "by 0 members of its structure"),
    (replica_models(region="Location"), "by its Create, which has 0 members naming a Region"),
])
def test_a_destination_region_botocore_no_longer_places_fails_the_generation(models, message):
    with pytest.raises(ValueError, match=message):
        r.destination_region_companions([DYNAMODB_TABLES], None, models)


def test_the_vendored_pages_and_botocore_give_a_replica_update_its_actions_in_the_replicas_region():
    companions = json.loads(r.OUTPUT.read_text())["companions"]["dynamodb"]["UpdateTable"]
    placed = {(companion["action"], companion["member"]) for companion in companions
              if companion.get("namesRegion") and "regionsAt" not in companion}
    created = {"CreateTable", "CreateTableReplica", "Query", "Scan", "UpdateItem", "PutItem", "GetItem", "DeleteItem",
               "BatchWriteItem"}
    removed = {"DeleteTable", "DeleteTableReplica"}
    assert placed == {(f"dynamodb:{action}", "ReplicaUpdates.*.Create.RegionName") for action in created} | {
        ("dynamodb:UpdateTable", "ReplicaUpdates.*.Update.RegionName"),
        ("dynamodb:DisassociateTableReplica", "ReplicaUpdates.*.Disassociate.RegionName")} | {
        (f"dynamodb:{action}", "ReplicaUpdates.*.Delete.RegionName") for action in removed}
    assert all(r._companion_source_holds("dynamodb", companion) for companion in companions)
    lists = [requirement["actions"] for page in r.load_dynamodb_global_tables_permissions()["pages"]
             for requirement in page["requirements"]]
    for actions in (created, removed):
        assert {f"dynamodb:{action}" for action in actions} in [set(listed) for listed in lists]


def test_the_vendored_pages_give_a_witness_its_action_in_the_replicas_regions_and_not_in_its_own():
    pages = r.load_dynamodb_global_tables_permissions()["pages"]
    companions = json.loads(r.OUTPUT.read_text())["companions"]["dynamodb"]["UpdateTable"]
    for deed in ("Create", "Delete"):
        action = f"dynamodb:{deed}GlobalTableWitness"
        assert [(companion["member"], companion.get("regionsAt")) for companion in companions
                if companion["action"] == action] == [
            (f"GlobalTableWitnessUpdates.*.{deed}.RegionName", None),
            (f"GlobalTableWitnessUpdates.*.{deed}.RegionName", f"ReplicaUpdates.*.{deed}.RegionName")]
        # Each policy naming the tables it is for gives it on those of the two replicas.
        assert {tuple(resource.split(":")[3] for resource in statement["Resource"])
                for page in pages for policy in page["policies"] for statement in policy["policy"]["Statement"]
                if action in statement["Action"] and statement["Resource"] != "*"} == {("us-east-1", "us-east-2")}


HELD_REGIONS_TEXT = ("To update Time to Live settings with the UpdateTimeToLive API, you must have the following "
                     "permission on the table resource in all Regions containing replicas:")


def held_regions_source(text: str = HELD_REGIONS_TEXT, code: tuple[str, ...] = ("UpdateTimeToLive",),
                        action: str = "dynamodb:UpdateTimeToLive") -> dict:
    """The pages' requirement of an action in each Region of a table's replicas."""
    return {"pages": [{"page": "https://docs.aws.amazon.com/", "requirements": [
        {"section": "Updating global tables", "text": text, "code": list(code), "actions": [action]}]}]}


def held_regions_models(replicas: str = "Replicas", region: str = "RegionName") -> dict:
    """botocore's dynamodb DescribeTable, naming the Region of each of its table's replicas and witnesses."""
    listed = {"type": "list", "member": {"shape": "ReplicaDescription"}}
    return {"dynamodb": {"operations": {"DescribeTable": {
        "input": {"shape": "DescribeTableInput"}, "output": {"shape": "DescribeTableOutput"}}}, "shapes": {
        "DescribeTableInput": {"type": "structure", "members": {"TableName": {"shape": "S"}}},
        "DescribeTableOutput": {"type": "structure", "members": {"Table": {"shape": "TableDescription"}}},
        "TableDescription": {"type": "structure", "members": {
            "TableName": {"shape": "S"}, replicas: {"shape": "Listed"}, "GlobalTableWitnesses": {"shape": "Listed"}}},
        "Listed": listed, "S": {"type": "string"},
        "ReplicaDescription": {"type": "structure", "members": {region: {"shape": "S"}, "Status": {"shape": "S"}}}}}}


def held_regions_document(types: tuple[str, ...] = ("table",)) -> dict:
    """The reference's UpdateTimeToLive and DescribeTable, each on a table."""
    return {"Name": "dynamodb", "Operations": [{"Name": name, "SDK": [{"Name": "dynamodb"}]}
                                               for name in ("DescribeTable", "UpdateTimeToLive")],
            "Actions": [{"Name": "UpdateTimeToLive", "Resources": [{"Name": each} for each in types]}]}


def test_an_action_needed_in_all_regions_containing_replicas_is_checked_in_those_the_tables_description_names():
    companion = {"action": "dynamodb:UpdateTimeToLive", "held": "Replicas.RegionName", "namesRegion": True,
                 "types": ["table"], "callerPolicyWhenChained": False}
    source = held_regions_source()
    source["pages"] *= 2
    assert r.held_region_companions([held_regions_document()], source, held_regions_models()) == {
        "dynamodb": {"UpdateTimeToLive": [companion]}}
    # Nothing of another sentence, or of another namespace's action, whose resource the table is not.
    for other in (held_regions_source(text="You must have the following permissions:"),
                  held_regions_source(action="application-autoscaling:PutScalingPolicy"),
                  held_regions_source(code=("UpdateTable",)), None):
        assert r.held_region_companions([held_regions_document()], other, held_regions_models()) == {}
    assert r._companion_source_holds("dynamodb", companion)
    for change in ({"namesRegion": False}, {"types": []}, {"member": "Flag"}, {"regionsAt": "a.b"}, {"keys": {}}):
        assert not r._companion_source_holds("dynamodb", {**companion, **change})
    assert json.loads(r.OUTPUT.read_text())["companions"]["dynamodb"]["UpdateTimeToLive"] == [companion]


@pytest.mark.parametrize("document, source, models, message", [
    (held_regions_document(), held_regions_source(code=("DescribeTable", "UpdateTimeToLive")), held_regions_models(),
     "by 2 operations"),
    (held_regions_document(types=()), held_regions_source(), held_regions_models(), "acts on \\[\\]"),
    (held_regions_document(), held_regions_source(), held_regions_models(replicas="Copies"), "not one member"),
    (held_regions_document(), held_regions_source(), held_regions_models(region="Location"), "not one member"),
])
def test_regions_the_reference_or_botocore_no_longer_place_fail_the_generation(document, source, models, message):
    with pytest.raises(ValueError, match=message):
        r.held_region_companions([document], source, models)


# The MWAA user guide's and the AWS KMS developer guide's pages, as tools/aws/fetch_mwaa_kms_permissions.py copies them.
MWAA_KMS = {
    "caller": {"actions": ["kms:DescribeKey", "kms:ListGrants", "kms:CreateGrant", "kms:ReEncrypt*"]},
    "grants": {"sentence": "When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon "
                           "MWAA attaches the grant policies to your customer-managed KMS key.",
               "grants": [{"Name": "mwaa-grant-environment name", "GranteePrincipal": "airflow.us-east-1.amazonaws.com",
                           "Operations": ["kms:ReEncrypt*", "kms:Decrypt"]}]},
    "viaService": {"viaService": "airflow.AWS_region.amazonaws.com"}}
MWAA_HANDLERS = {"AWS::MWAA::Environment": {"handlers": {"create": ["kms:CreateGrant", "kms:DescribeKey"]}},
                 "AWS::Other::Environment": {"handlers": {"create": ["kms:ListGrants"]}}}
MWAA_MODEL = {
    "metadata": {"endpointPrefix": "airflow"},
    "operations": {name: {"input": {"shape": f"{name}Input"}} for name in ("CreateEnvironment", "UpdateEnvironment")},
    "shapes": {"CreateEnvironmentInput": {"members": {"Name": {"shape": "S"}, "KmsKey": {"shape": "S"}}},
               "UpdateEnvironmentInput": {"members": {"Name": {"shape": "S"}}}, "S": {"type": "string"}}}
MWAA_KMS_MODEL = {
    "operations": APS_KMS_MODEL["operations"],
    "shapes": {"CreateGrantRequest": {"members": {
                   "KeyId": {"shape": "S"}, "Name": {"shape": "S"}, "GranteePrincipal": {"shape": "S"},
                   "Operations": {"shape": "GrantOperationList"}}},
               "GrantOperationList": {"type": "list", "member": {"shape": "GrantOperation"}},
               "GrantOperation": {"type": "string", "enum": ["Decrypt", "ReEncryptFrom", "ReEncryptTo"]},
               "DescribeKeyRequest": {"members": {"KeyId": {"shape": "S"}}}, "S": {"type": "string"}}}
MWAA_REFERENCE = [service("airflow", {"CreateEnvironment": ["airflow:CreateEnvironment"]}), APS_REFERENCE[1]]


def mwaa_forwarded(source=MWAA_KMS, documents=MWAA_REFERENCE, handlers=MWAA_HANDLERS, model=MWAA_MODEL):
    return r.mwaa_forwarded(documents, source, handlers, model, MWAA_KMS_MODEL)


def test_an_environment_naming_a_customer_managed_key_has_mwaa_make_the_requests_its_creation_needs():
    found = mwaa_forwarded()
    # In the policy's order, what the create handler needs too; a grant for each the guide gives.
    assert found == {"airflow": {"CreateEnvironment": [
        {"action": "kms:DescribeKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "airflow"},
        {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "airflow",
         "request": {"Name": "mwaa-grant-<Name>", "GranteePrincipal": "airflow.<Region>.amazonaws.com",
                     "Operations": ["ReEncryptFrom", "ReEncryptTo", "Decrypt"]}}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert mwaa_forwarded(documents=MWAA_REFERENCE[1:]) == {}


def test_the_vendored_mwaa_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_mwaa_kms_permissions(tmp_path / "mwaa-kms-permissions.json")


def _granting(**members):
    return {**MWAA_KMS, "grants": {**MWAA_KMS["grants"], "grants": [{**MWAA_KMS["grants"]["grants"][0], **members}]}}


@pytest.mark.parametrize("changed, message", [
    ({"source": {**MWAA_KMS, "viaService": {"viaService": "mwaa.AWS_region.amazonaws.com"}}},
     "not the airflow endpoint"),
    ({"source": {**MWAA_KMS, "grants": {**MWAA_KMS["grants"], "sentence": "Grants."}}}, "no longer names the key"),
    ({"source": {**MWAA_KMS, "caller": {"actions": ["kms:ListGrants"]}}}, "no AWS KMS action in common"),
    ({"source": {**MWAA_KMS, "caller": {"actions": ["kms:DescribeKey"]}}}, "gives grants no one action"),
    ({"source": _granting(Operations=["kms:Unknown*"])}, "not all grant operations"),
    ({"source": _granting(GranteePrincipal="logs.us-east-1.amazonaws.com")}, "neither MWAA's endpoint"),
    ({"handlers": {}}, "0 CloudFormation types"),
    ({"model": {**MWAA_MODEL, "operations": {}}}, "not one of each"),
    # Another operation taking the key, and one the reference does not list for MWAA.
    ({"model": {**MWAA_MODEL, "shapes": {**MWAA_MODEL["shapes"], "UpdateEnvironmentInput": {
        "members": {"KmsKey": {"shape": "S"}}}}}}, r"\['CreateEnvironment', 'UpdateEnvironment'\] take a KMS key"),
    ({"documents": [service("airflow", {"UpdateEnvironment": []}), MWAA_REFERENCE[1]]}, "CreateEnvironment, for MWAA"),
    ({"documents": [MWAA_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
])
def test_mwaa_pages_the_generator_cannot_read_fail_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        mwaa_forwarded(**changed)


# The X-Ray developer guide's section on a customer managed key, as tools/aws/fetch_xray_kms_permissions.py copies it.
XRAY_KMS = {"configures": {"actions": ["kms:CreateGrant", "kms:DescribeKey"]}, "reads": {"actions": ["kms:Decrypt"]},
            "operation": {"name": "PutEncryptionConfig"}}
XRAY_VIA = {"AWS X-Ray": "xray.AWS_region.amazonaws.com"}
XRAY_REFERENCE = [service("xray", {"PutEncryptionConfig": ["xray:PutEncryptionConfig"]}), APS_REFERENCE[1]]


def test_configuring_a_customer_managed_key_has_xray_make_the_requests_its_guide_names():
    found = r.xray_forwarded(XRAY_REFERENCE, XRAY_KMS, XRAY_VIA)
    # In the guide's order. It says nothing of the grant, whose every member is unknown.
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "xray"}
    assert found == {"xray": {"PutEncryptionConfig": [
        {"action": "kms:CreateGrant", **use, "request": {
            "GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
            "RetiringServicePrincipal": None, "Constraints": None, "Operations": None}},
        {"action": "kms:DescribeKey", **use}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    # A grant that leaves its operations out, where they are not said to be unknown, is refused.
    del found["xray"]["PutEncryptionConfig"][0]["request"]["Operations"]
    assert [each.split(" ", 1)[0] for each in r.validate(document, [])] == ["forwarded"]
    assert r.xray_forwarded(XRAY_REFERENCE[1:], XRAY_KMS, XRAY_VIA) == {}


def test_the_vendored_xray_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_xray_kms_permissions(tmp_path / "xray-kms-permissions.json")


@pytest.mark.parametrize("documents, source, via, message", [
    (XRAY_REFERENCE, XRAY_KMS, {}, "not an endpoint in the Region"),
    (XRAY_REFERENCE, {**XRAY_KMS, "operation": {"name": "PutKey"}}, XRAY_VIA, "PutKey changes the encryption"),
    ([XRAY_REFERENCE[0], {"Name": "kms", "Actions": []}], XRAY_KMS, XRAY_VIA, "key alone"),
])
def test_an_xray_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(documents, source, via, message):
    with pytest.raises(ValueError, match=message):
        r.xray_forwarded(documents, source, via)


# The EventBridge Scheduler user guide's page on a customer managed key, as
# tools/aws/fetch_scheduler_kms_permissions.py copies it.
SCHEDULER_KMS = {
    "caller": {"validates": {"action": "kms:DescribeKey"}, "encrypts": {"action": "kms:GenerateDataKey"},
               "decrypts": {"action": "kms:Decrypt"}},
    "executionRole": {"decrypts": {"action": "kms:Decrypt"}},
    "event": {"name": "Decrypt", "identity": "AssumedRole", "issuer": "Role", "invokedBy": None,
              "encryptionContext": {"key": "aws:scheduler:schedule:arn", "service": "scheduler",
                                    "resource": "schedule"}}}
SCHEDULER_OPERATIONS = ("CreateSchedule", "DeleteSchedule", "GetSchedule", "UpdateSchedule")
SCHEDULER_REFERENCE = [
    service("scheduler", {name: [f"scheduler:{name}"] for name in SCHEDULER_OPERATIONS}),
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
        for name in ("DescribeKey", "GenerateDataKey", "Decrypt")]}]
SCHEDULER_KMS_MODEL = {
    "operations": {name: {"input": {"shape": name}} for name in ("DescribeKey", "GenerateDataKey", "Decrypt")},
    "shapes": {"DescribeKey": {"members": {"KeyId": {}}}, "GenerateDataKey": {"members": {"EncryptionContext": {}}},
               "Decrypt": {"members": {"EncryptionContext": {}}}}}


def scheduler_model(create=("Key", "Name"), update=("Key", "Name"), read=("Key", "Name")):
    def structure(shapes):
        return {"members": {shape: {"shape": shape} for shape in shapes}}
    return {"metadata": {"endpointPrefix": "scheduler"},
            "operations": {"CreateSchedule": {"input": {"shape": "Create"}, "output": {"shape": "Name"}},
                           "UpdateSchedule": {"input": {"shape": "Update"}, "output": {"shape": "Name"}},
                           "GetSchedule": {"input": {"shape": "Name"}, "output": {"shape": "Read"}},
                           "DeleteSchedule": {"input": {"shape": "Name"}}},
            "shapes": {"Create": structure(create), "Update": structure(update), "Read": structure(read),
                       "Key": {"pattern": "arn:aws[a-z-]*:kms:[a-z0-9\\-]+:\\d{12}:(key|alias)\\/[0-9a-zA-Z-_]*"},
                       "Name": {"pattern": "[0-9a-zA-Z-_.]+"}}}


def scheduler_forwarded(documents=SCHEDULER_REFERENCE, source=None, **model):
    return r.scheduler_forwarded(documents, source or SCHEDULER_KMS, scheduler_model(**model), SCHEDULER_KMS_MODEL)


def test_a_schedule_with_a_customer_managed_key_has_scheduler_make_the_requests_its_guide_names():
    found = scheduler_forwarded()
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "scheduler"}
    context = {"context": {"member": "EncryptionContext", "key": "aws:scheduler:schedule:arn", "arn": "resource"}}
    # An operation given the key looks at it and encrypts with it, one giving it back decrypts, any other neither.
    encrypts = [{"action": "kms:DescribeKey", **use}, {"action": "kms:GenerateDataKey", **use, **context}]
    assert found == {"scheduler": {"CreateSchedule": encrypts,
                                   "GetSchedule": [{"action": "kms:Decrypt", **use, **context}],
                                   "UpdateSchedule": encrypts}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert scheduler_forwarded(SCHEDULER_REFERENCE[1:]) == {}


def test_the_pinned_model_of_scheduler_gives_the_vendored_requests():
    assert r.scheduler_forwarded(SCHEDULER_REFERENCE, r.load_scheduler_kms_permissions())["scheduler"] == json.loads(
        r.OUTPUT.read_text())["forwarded"]["scheduler"]


def test_the_vendored_scheduler_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_scheduler_kms_permissions(tmp_path / "scheduler-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"source": {**SCHEDULER_KMS, "executionRole": {"decrypts": {"action": "kms:ReEncryptFrom"}}}}, "not one action"),
    ({"source": {**SCHEDULER_KMS, "event": {**SCHEDULER_KMS["event"], "name": "GenerateDataKey"}}}, "not one action"),
    ({"source": {**SCHEDULER_KMS, "event": {**SCHEDULER_KMS["event"], "invokedBy": "scheduler.amazonaws.com"}}},
     "own session"),
    ({"source": {**SCHEDULER_KMS, "event": {**SCHEDULER_KMS["event"], "encryptionContext": {
        "key": "aws:scheduler:arn", "service": "scheduler", "resource": "schedule-group"}}}}, "not of a schedule"),
    ({"create": ("Name",), "update": ("Name",)}, "requests of \\[\\]"),
    ({"read": ("Name",)}, "answers of \\[\\]"),
    ({"documents": [service("scheduler", {"CreateSchedule": [], "GetSchedule": []}), SCHEDULER_REFERENCE[1]]},
     "UpdateSchedule"),
    ({"documents": [SCHEDULER_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
])
def test_a_scheduler_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        scheduler_forwarded(**changed)


# The AWS AppConfig user guide on a customer managed key and AWS's recorded check of a hosted version's encryption
# context, as tools/aws/fetch_appconfig_kms_permissions.py copies them.
APPCONFIG_KMS = {
    "versionEncrypted": {"operations": ["CreateHostedConfigurationVersion"]},
    "versionDecrypted": {"operations": ["GetHostedConfigurationVersion", "StartDeployment"]},
    "deploymentEncrypted": {"operations": ["StartDeployment"]},
    "callers": {"CreateHostedConfigurationVersion": {"action": "kms:GenerateDataKey"},
                "StartDeployment": {"action": "kms:GenerateDataKey*"},
                "GetLatestConfiguration": {"action": "kms:Decrypt"}},
    "event": {"name": "Decrypt", "invokedBy": "appconfig.amazonaws.com", "encryptionContext": {
        "key": "aws:appconfig:deployment:arn", "service": "appconfig", "resource": "deployment"}},
    "versionContext": {"key": "aws:appconfig:hostedconfigurationversion:arn",
                       "resource": "hostedconfigurationversion"}}
APPCONFIG_OPERATIONS = ("CreateHostedConfigurationVersion", "GetHostedConfigurationVersion", "GetLatestConfiguration",
                        "StartDeployment")
APPCONFIG_REFERENCE = [
    {**service("appconfig", {name: [f"appconfig:{name}"] for name in APPCONFIG_OPERATIONS}),
     "Resources": [{"Name": "deployment"}, {"Name": "hostedconfigurationversion"}]},
    {"Name": "kms", "Actions": [{"Name": name, "Resources": [{"Name": "key"}],
                                 "ActionConditionKeys": ["kms:ViaService"]}
                                for name in ("GenerateDataKey", "Decrypt")]}]


def appconfig_forwarded(documents=APPCONFIG_REFERENCE, via=None, **changed):
    return r.appconfig_forwarded(documents, {**APPCONFIG_KMS, **changed}, via or {})


def test_configuration_data_under_a_customer_managed_key_has_appconfig_make_the_requests_its_guide_names():
    found = appconfig_forwarded()
    use = {"type": "key", "endpoint": "appconfig", "undocumented": ["kms:ViaService"],
           "calledVia": "appconfig.amazonaws.com"}
    version = {"context": {"member": "EncryptionContext", "key": "aws:appconfig:hostedconfigurationversion:arn",
                           "arn": "resource"}}
    deployment = {"context": {"member": "EncryptionContext", "key": "aws:appconfig:deployment:arn", "arn": "resource"}}
    assert found == {"appconfig": {
        "CreateHostedConfigurationVersion": [{"action": "kms:GenerateDataKey", **use, **version}],
        "GetHostedConfigurationVersion": [{"action": "kms:Decrypt", **use, **version}],
        "GetLatestConfiguration": [{"action": "kms:Decrypt", **use, **deployment}],
        "StartDeployment": [{"action": "kms:Decrypt", **use, "source": True, **version},
                            {"action": "kms:GenerateDataKey", **use, **deployment}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert appconfig_forwarded(APPCONFIG_REFERENCE[1:]) == {}


@pytest.mark.parametrize("changed", [{"undocumented": []}, {"undocumented": ["kms:CallerAccount"]},
                                     {"undocumented": "kms:ViaService"}, {"viaService": "kms:ViaService"}])
def test_the_via_service_key_of_the_action_is_undocumented_where_it_has_no_value_and_only_then(changed):
    document = anchored()
    document["forwarded"] = appconfig_forwarded()
    document["forwarded"]["appconfig"]["GetLatestConfiguration"][0].update(changed)
    assert any("forwarded appconfig:GetLatestConfiguration" in problem for problem in r.validate(document, []))


def test_the_vendored_sources_of_appconfig_give_the_vendored_requests():
    assert r.appconfig_forwarded(APPCONFIG_REFERENCE, r.load_appconfig_kms_permissions(), r.load_via_services())[
        "appconfig"] == json.loads(r.OUTPUT.read_text())["forwarded"]["appconfig"]


def test_the_vendored_appconfig_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_appconfig_kms_permissions(tmp_path / "appconfig-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"callers": {**APPCONFIG_KMS["callers"], "GetLatestConfiguration": {"action": "kms:ReEncryptFrom"}}}, "not one"),
    ({"callers": {**APPCONFIG_KMS["callers"], "StartDeployment": {"action": "kms:Encrypt"}}}, "not one"),
    ({"callers": {**APPCONFIG_KMS["callers"], "GetConfiguration": {"action": "kms:Decrypt"}}}, "not one"),
    ({"deploymentEncrypted": {"operations": ["StopDeployment"]}}, "not one"),
    ({"versionContext": {**APPCONFIG_KMS["versionContext"], "resource": "version"}}, "not of two of its own"),
    ({"documents": [service("appconfig", {"StartDeployment": []}) | {"Resources": APPCONFIG_REFERENCE[0]["Resources"]},
                    APPCONFIG_REFERENCE[1]]}, "GetLatestConfiguration"),
    ({"documents": [APPCONFIG_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
    ({"via": {"AWS AppConfig": "appconfig.AWS_region.amazonaws.com"}}, "read the value from the guide's row"),
])
def test_an_appconfig_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        appconfig_forwarded(**changed)


# The CodeArtifact user guide on a domain's customer managed key and the grant AWS's evaluation suite records on it, as
# tools/aws/fetch_codeartifact_kms_permissions.py copies them.
CODEARTIFACT_KMS = {
    "needed": {"operation": "CreateDomain", "actions": ["kms:DescribeKey", "kms:CreateGrant"]},
    "keyPolicy": {"actions": ["kms:CreateGrant", "kms:DescribeKey"],
                  "viaService": "codeartifact.us-west-2.amazonaws.com"},
    "grant": {"granteePrincipal": "codeartifact.<Region>.amazonaws.com",
              "retiringPrincipal": "codeartifact.<Region>.amazonaws.com",
              "operations": ["Decrypt", "Encrypt", "GenerateDataKey", "ReEncryptTo", "RetireGrant"],
              "encryptionContextSubset": {"key": "aws:codeartifact:domain", "resource": "domain"}}}
CODEARTIFACT_VIA = {"AWS CodeArtifact": "codeartifact.AWS_region.amazonaws.com"}
CODEARTIFACT_KEY_REFERENCE = [
    {**service("codeartifact", {"CreateDomain": ["codeartifact:CreateDomain"]}), "Resources": [{"Name": "domain"}]},
    {"Name": "kms", "Actions": [{"Name": name, "Resources": [{"Name": "key"}],
                                 "ActionConditionKeys": ["kms:ViaService"]}
                                for name in ("DescribeKey", "CreateGrant")]}]


def codeartifact_forwarded(documents=CODEARTIFACT_KEY_REFERENCE, via=None, **changed):
    return r.codeartifact_forwarded(documents, {**CODEARTIFACT_KMS, **changed},
                                    CODEARTIFACT_VIA if via is None else via)


def test_a_domain_under_a_customer_managed_key_has_codeartifact_look_at_it_and_grant_it_as_the_caller():
    found = codeartifact_forwarded()
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "codeartifact"}
    assert found == {"codeartifact": {"CreateDomain": [
        {"action": "kms:DescribeKey", **use},
        {"action": "kms:CreateGrant", **use,
         "context": {"member": "Constraints.EncryptionContextSubset", "key": "aws:codeartifact:domain",
                     "arn": "resource"},
         "request": {"GranteePrincipal": "codeartifact.<Region>.amazonaws.com",
                     "RetiringPrincipal": "codeartifact.<Region>.amazonaws.com",
                     "Operations": ["Decrypt", "Encrypt", "GenerateDataKey", "ReEncryptTo", "RetireGrant"]}}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert codeartifact_forwarded(CODEARTIFACT_KEY_REFERENCE[1:]) == {}


def test_the_vendored_sources_of_codeartifact_give_the_vendored_requests():
    assert r.codeartifact_forwarded(CODEARTIFACT_KEY_REFERENCE, r.load_codeartifact_kms_permissions(),
                                    r.load_via_services())["codeartifact"] \
        == json.loads(r.OUTPUT.read_text())["forwarded"]["codeartifact"]


def test_the_vendored_codeartifact_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_codeartifact_kms_permissions(tmp_path / "codeartifact-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not an endpoint in the Region"),
    ({"keyPolicy": {**CODEARTIFACT_KMS["keyPolicy"], "actions": ["kms:CreateGrant"]}}, "key policy allows"),
    ({"keyPolicy": {**CODEARTIFACT_KMS["keyPolicy"], "viaService": "s3.us-west-2.amazonaws.com"}},
     "key policy allows"),
    ({"grant": {**CODEARTIFACT_KMS["grant"], "granteePrincipal": "s3.<Region>.amazonaws.com"}},
     "not CodeArtifact's on a resource of its own"),
    ({"grant": {**CODEARTIFACT_KMS["grant"], "encryptionContextSubset": {"key": "a", "resource": "place"}}},
     "not CodeArtifact's on a resource of its own"),
    ({"needed": {**CODEARTIFACT_KMS["needed"], "operation": "UpdateDomain"}}, "does not list for CodeArtifact"),
    ({"needed": {"operation": "CreateDomain", "actions": ["kms:DescribeKey"]},
      "keyPolicy": {**CODEARTIFACT_KMS["keyPolicy"], "actions": ["kms:DescribeKey"]}}, "without the kms:CreateGrant"),
    ({"documents": [CODEARTIFACT_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
])
def test_a_codeartifact_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        codeartifact_forwarded(**changed)


# The Amazon ECR user guide on a repository's KMS key, as tools/aws/fetch_ecr_kms_permissions.py copies it.
ECR_KMS = {
    "described": {"verb": "creating", "action": "DescribeKey"}, "granted": {"count": "two", "action": "CreateGrant"},
    "retired": {"verb": "deleted", "count": "two", "action": "RetireGrant"},
    "customerManagedKey": {"actions": ["kms:CreateGrant", "kms:RetireGrant", "kms:DescribeKey"]},
    "awsManagedKey": {"actions": ["kms:RetireGrant"]}, "viaService": {"value": "ecr.<region>.amazonaws.com"},
    "grant": {"granteePrincipal": "ecr.<Region>.amazonaws.com", "retiringPrincipal": "ecr.<Region>.amazonaws.com",
              "operations": ["Decrypt", "GenerateDataKey"],
              "encryptionContextSubset": {"key": "aws:ecr:arn", "service": "ecr", "resource": "repository"}}}
ECR_VIA = {"Amazon Elastic Container Registry (Amazon ECR)": "ecr.AWS_region.amazonaws.com"}
RETIRE_KEYS = ["kms:CallerAccount", "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys",
               "kms:GrantConstraintType", "kms:ViaService"]
ECR_KEY_REFERENCE = [
    {**service("ecr", {name: [f"ecr:{name}"] for name in ("CreateRepository", "CreateRepositoryCreationTemplate",
                                                          "DeleteRepository", "DeleteRepositoryPolicy")}),
     "Resources": [{"Name": "repository"}]},
    {"Name": "kms", "Actions": [{"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": keys}
                                for name, keys in (("DescribeKey", ["kms:ViaService"]),
                                                   ("CreateGrant", ["kms:ViaService"]), ("RetireGrant", RETIRE_KEYS))]}]


def ecr_forwarded(documents=ECR_KEY_REFERENCE, via=None, **changed):
    return r.ecr_forwarded(documents, {**ECR_KMS, **changed}, ECR_VIA if via is None else via)


def test_a_repository_under_a_kms_key_has_ecr_grant_it_and_retire_the_grants_as_the_caller():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "ecr"}
    grant = {"action": "kms:CreateGrant", **use,
             "context": {"member": "Constraints.EncryptionContextSubset", "key": "aws:ecr:arn", "arn": "resource"},
             "request": {"GranteePrincipal": "ecr.<Region>.amazonaws.com",
                         "RetiringPrincipal": "ecr.<Region>.amazonaws.com",
                         "Operations": ["Decrypt", "GenerateDataKey"]}}
    retire = {"action": "kms:RetireGrant", **use,
              "undocumented": ["kms:EncryptionContext:*", "kms:EncryptionContextKeys", "kms:GrantConstraintType"]}
    found = ecr_forwarded()
    assert found == {"ecr": {"CreateRepository": [{"action": "kms:DescribeKey", **use}, grant, grant],
                             "DeleteRepository": [retire, retire]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert ecr_forwarded(ECR_KEY_REFERENCE[1:]) == {}


@pytest.mark.parametrize("keys", [
    [], ["kms:GrantConstraintType", "kms:ViaService"], ["kms:GrantConstraintType", "kms:EncryptionContextKeys"],
    ["s3:x-amz-acl"], ["kms:EncryptionContext:${EncryptionContextKey}"], [1]])
def test_a_retirements_undocumented_keys_are_sorted_ones_of_kms_beside_its_via_service(keys):
    document = anchored()
    document["forwarded"] = ecr_forwarded()
    document["forwarded"]["ecr"]["DeleteRepository"][0] = {
        **document["forwarded"]["ecr"]["DeleteRepository"][0], "undocumented": keys}
    assert any("forwarded ecr:DeleteRepository" in problem for problem in r.validate(document, []))


def test_the_vendored_source_of_ecr_gives_the_vendored_requests():
    assert r.ecr_forwarded(ECR_KEY_REFERENCE, r.load_ecr_kms_permissions(), r.load_via_services())["ecr"] \
        == json.loads(r.OUTPUT.read_text())["forwarded"]["ecr"]


def test_the_vendored_ecr_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_ecr_kms_permissions(tmp_path / "ecr-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not an endpoint in the Region"),
    ({"viaService": {"value": "s3.<region>.amazonaws.com"}}, "not its own requests"),
    ({"customerManagedKey": {"actions": ["kms:CreateGrant", "kms:DescribeKey"]}}, "not its own requests"),
    ({"awsManagedKey": {"actions": ["kms:CreateGrant"]}}, "not its own requests"),
    ({"grant": {**ECR_KMS["grant"], "granteePrincipal": "s3.<Region>.amazonaws.com"}}, "on a resource of its own"),
    ({"grant": {**ECR_KMS["grant"], "encryptionContextSubset": {"key": "a", "service": "ecr", "resource": "image"}}},
     "on a resource of its own"),
    ({"granted": {"count": "several", "action": "CreateGrant"}}, "not a number"),
    ({"retired": {**ECR_KMS["retired"], "verb": "emptied"}}, "not one operation"),
    ({"documents": [ECR_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
])
def test_an_ecr_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        ecr_forwarded(**changed)


# The Amazon RDS and Amazon Aurora user guides on a customer managed key, as tools/aws/fetch_rds_kms_permissions.py
# copies them.
RDS_GUIDE = {"creates": {"actions": ["kms:CreateGrant", "kms:DescribeKey"]},
             "viaService": {"value": "rds.<region>.amazonaws.com"}}
RDS_VIA = {"Amazon Relational Database Service (Amazon RDS)": "rds.AWS_region.amazonaws.com"}
RDS_KEY_REFERENCE = [
    service("rds", {name: [f"rds:{name}"] for name in ("CreateDBCluster", "CreateDBInstance", "ModifyDBInstance")}),
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
        for name in ("CreateGrant", "DescribeKey")]}]
RDS_KEY_MODEL = {
    "operations": {name: {"input": {"shape": name}}
                   for name in ("CreateDBCluster", "CreateDBInstance", "ModifyDBInstance", "RestoreDBUnlisted")},
    "shapes": {"CreateDBCluster": {"members": {"KmsKeyId": {}, "MasterUserSecretKmsKeyId": {}}},
               "CreateDBInstance": {"members": {"KmsKeyId": {}}},
               "ModifyDBInstance": {"members": {"MasterUserSecretKmsKeyId": {}}},
               "RestoreDBUnlisted": {"members": {"KmsKeyId": {}}}}}


def rds_forwarded(documents=RDS_KEY_REFERENCE, via=None, model=None, **changed):
    return r.rds_forwarded(documents, {"rds": RDS_GUIDE, "aurora": RDS_GUIDE, **changed},
                           RDS_VIA if via is None else via, model or RDS_KEY_MODEL)


def test_an_rds_request_naming_the_key_of_what_it_makes_has_rds_grant_it_as_the_caller():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "rds"}
    grant = {"action": "kms:CreateGrant", **use, "request": {
        "GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
        "RetiringServicePrincipal": None, "Constraints": None, "Operations": None}}
    uses = [grant, {"action": "kms:DescribeKey", **use}]
    found = rds_forwarded()
    assert found == {"rds": {"CreateDBCluster": uses, "CreateDBInstance": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert rds_forwarded(RDS_KEY_REFERENCE[1:]) == {}


def test_the_vendored_source_of_rds_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["rds"]
    reference = [service("rds", {name: [f"rds:{name}"] for name in vendored}), RDS_KEY_REFERENCE[1]]
    assert r.rds_forwarded(reference, r.load_rds_kms_permissions(), r.load_via_services())["rds"] == vendored


def test_the_vendored_rds_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_rds_kms_permissions(tmp_path / "rds-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not an endpoint in the Region"),
    ({"aurora": {**RDS_GUIDE, "creates": {"actions": ["kms:DescribeKey"]}}}, "not the same actions"),
    ({"via": {name: "rds-data.AWS_region.amazonaws.com" for name in RDS_VIA}}, "not the same actions"),
    ({"documents": [RDS_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
    ({"model": {"operations": {}, "shapes": {}}}, "gives no operation"),
])
def test_an_rds_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        rds_forwarded(**changed)


# The Amazon Neptune user guide on the key of a DB cluster, as tools/aws/fetch_neptune_kms_permissions.py copies it.
NEPTUNE_VIA = {"Amazon Neptune": "rds.AWS_region.amazonaws.com"}
NEPTUNE_KEY_REFERENCE = [
    service("rds", {name: [f"rds:{name}"] for name in ("CreateDBCluster", "CreateDBInstance", "ModifyDBCluster")}),
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantOperations", "kms:ViaService"]},
        {"Name": "Decrypt", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionAlgorithm",
                                 "kms:EncryptionContext:${EncryptionContextKey}", "kms:ViaService"]},
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}]}]
NEPTUNE_KEY_MODEL = {
    "metadata": {"endpointPrefix": "rds"},
    "operations": {name: {"input": {"shape": f"{name}Message"}, "output": {"shape": f"{name}Result"}}
                   for name in ("CreateDBCluster", "CreateDBInstance", "ModifyDBCluster", "RestoreUnlisted")},
    "shapes": {"CreateDBClusterMessage": {"members": {"KmsKeyId": {}}},
               "CreateDBClusterResult": {"members": {"DBCluster": {}}},
               "CreateDBInstanceMessage": {"members": {"KmsKeyId": {}}},
               "CreateDBInstanceResult": {"members": {"DBInstance": {}}},
               "ModifyDBClusterMessage": {"members": {"DBClusterIdentifier": {}}},
               "ModifyDBClusterResult": {"members": {"DBCluster": {}}},
               "RestoreUnlistedMessage": {"members": {"KmsKeyId": {}}},
               "RestoreUnlistedResult": {"members": {"DBCluster": {}}}}}


def neptune_forwarded(documents=NEPTUNE_KEY_REFERENCE, via=None, model=None,
                      actions=("kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey")):
    return r.neptune_forwarded(documents, {"creates": {"actions": list(actions)}},
                               NEPTUNE_VIA if via is None else via, model or NEPTUNE_KEY_MODEL)


def test_a_request_making_a_neptune_cluster_needs_what_the_guide_lists_on_its_key():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "rds"}
    grant = {"action": "kms:CreateGrant", **use, "request": {
        "GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
        "RetiringServicePrincipal": None, "Constraints": None, "Operations": None}}
    found = neptune_forwarded()
    # Not an instance, whose key is its cluster's, nor an operation the Service Reference does not list. The keys of a
    # request the guide says nothing of are named, a map's as every key of it.
    assert found == {"neptune": {"CreateDBCluster": [
        grant, {"action": "kms:Decrypt", **use, "undocumented": ["kms:EncryptionAlgorithm", "kms:EncryptionContext:*"]},
        {"action": "kms:DescribeKey", **use}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert neptune_forwarded(NEPTUNE_KEY_REFERENCE[1:]) == {}


def test_the_vendored_source_of_neptune_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["neptune"]
    keys = {use["action"]: use.get("undocumented", []) for use in vendored["CreateDBCluster"]}
    kms = {"Name": "kms", "Actions": [
        {"Name": action.split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *(key.replace("*", "${Key}") for key in named)]}
        for action, named in keys.items()]}
    reference = [service("rds", {name: [f"rds:{name}"] for name in vendored}), kms]
    assert r.neptune_forwarded(reference, r.load_neptune_kms_permissions(), r.load_via_services())[
        "neptune"] == vendored


def test_the_vendored_neptune_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_neptune_kms_permissions(tmp_path / "neptune-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"Amazon Neptune": "neptune.AWS_region.amazonaws.com"}}, "not the endpoint of its operations"),
    ({"documents": [NEPTUNE_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
    ({"actions": ("kms:DescribeKey", "kms:Unlisted")}, "key alone"),
    ({"model": {**NEPTUNE_KEY_MODEL, "operations": {}}}, "gives no operation"),
])
def test_a_neptune_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        neptune_forwarded(**changed)


# The Amazon EFS user guide on the key of a file system, as tools/aws/fetch_efs_kms_permissions.py copies it.
EFS_VIA = {"Amazon Elastic File System (Amazon EFS)": "elasticfilesystem.AWS_region.amazonaws.com"}
EFS_KEY_SOURCE = {"required": {"actions": ["kms:Decrypt", "kms:GenerateDataKeyWithoutPlaintext", "kms:CreateGrant",
                                           "kms:DescribeKey"]},
                  "context": {"value": "file system ID", "key": "aws:elasticfilesystem:filesystem:id"}}
EFS_KEY_REFERENCE = [
    {**service("elasticfilesystem", {name: [f"elasticfilesystem:{name}"] for name in (
        "CreateFileSystem", "CreateReplicationConfiguration", "UpdateFileSystem")}),
     "Resources": [{"Name": "file-system", "ARNFormats": [
         "arn:${Partition}:elasticfilesystem:${Region}:${Account}:file-system/${FileSystemId}"]}]},
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantOperations", "kms:ViaService"]},
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:RequestAlias", "kms:ViaService"]},
        {"Name": "GenerateDataKeyWithoutPlaintext", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionAlgorithm",
                                 "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys",
                                 "kms:ViaService"]}]}]
EFS_KEY_MODEL = {
    "metadata": {"endpointPrefix": "elasticfilesystem"},
    "operations": {name: {"input": {"shape": name}} for name in (
        "CreateFileSystem", "CreateReplicationConfiguration", "UpdateFileSystem", "CopyUnlisted")},
    "shapes": {"CreateFileSystem": {"type": "structure", "members": {"KmsKeyId": {"shape": "Key"}}},
               "CreateReplicationConfiguration": {"type": "structure", "members": {"Destinations": {"shape": "List"}}},
               "List": {"type": "list", "member": {"shape": "Destination"}},
               "Destination": {"type": "structure", "members": {"KmsKeyId": {"shape": "Key"}}},
               "UpdateFileSystem": {"type": "structure", "members": {"FileSystemId": {"shape": "Key"}}},
               "CopyUnlisted": {"type": "structure", "members": {"KmsKeyId": {"shape": "Key"}}},
               "Key": {"type": "string"}}}
EFS_HANDLERS = {"AWS::EFS::FileSystem": {"handlers": {"create": [
    "elasticfilesystem:CreateFileSystem", "kms:DescribeKey", "kms:GenerateDataKeyWithoutPlaintext",
    "kms:CreateGrant"]}}}


def efs_forwarded(documents=EFS_KEY_REFERENCE, source=EFS_KEY_SOURCE, via=None, model=None, handlers=None):
    return r.efs_forwarded(documents, source, EFS_VIA if via is None else via, model or EFS_KEY_MODEL,
                           handlers=handlers or EFS_HANDLERS)


def test_a_request_making_a_file_system_needs_what_the_create_handler_does_on_its_key():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "elasticfilesystem"}
    uses = [{"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]},
            {"action": "kms:GenerateDataKeyWithoutPlaintext", **use,
             "context": {"member": "EncryptionContext", "pairs": {"aws:elasticfilesystem:filesystem:id": "name"}},
             "undocumented": ["kms:EncryptionAlgorithm"]},
            {"action": "kms:CreateGrant", **use, "request": {
                "GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
                "RetiringServicePrincipal": None, "Constraints": None, "Operations": None}}]
    found = efs_forwarded()
    # Not an operation that names no key, nor one the Service Reference does not list.
    assert found == {"elasticfilesystem": {"CreateFileSystem": uses, "CreateReplicationConfiguration": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert efs_forwarded(EFS_KEY_REFERENCE[1:]) == {}


def test_the_vendored_source_of_efs_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["elasticfilesystem"]
    keys = {use["action"]: use.get("undocumented", []) for use in vendored["CreateFileSystem"]}
    kms = {"Name": "kms", "Actions": [
        {"Name": action.split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *named]} for action, named in keys.items()]}
    reference = [{**EFS_KEY_REFERENCE[0], "Operations": service("elasticfilesystem", {
        name: [f"elasticfilesystem:{name}"] for name in vendored})["Operations"]}, kms]
    assert r.efs_forwarded(reference, r.load_efs_kms_permissions(), r.load_via_services())[
        "elasticfilesystem"] == vendored


def test_the_vendored_efs_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_efs_kms_permissions(tmp_path / "efs-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"Amazon Elastic File System (Amazon EFS)": "efs.AWS_region.amazonaws.com"}}, "not the endpoint of its"),
    ({"source": {**EFS_KEY_SOURCE, "context": {"value": "access point ID", "key": "x"}}}, "no ARN of the Service"),
    ({"source": {**EFS_KEY_SOURCE, "required": {"actions": ["kms:DescribeKey"]}}}, "does not require"),
    ({"documents": [EFS_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "a key alone"),
    ({"handlers": {"AWS::EFS::FileSystem": {"handlers": {"create": ["elasticfilesystem:CreateFileSystem"]}}}},
     "needs no AWS KMS action any more"),
    ({"model": {**EFS_KEY_MODEL, "operations": {}}}, "no operation of EFS names a KmsKeyId"),
])
def test_an_efs_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        efs_forwarded(**changed)


# The Aurora DSQL user guide on the key of a cluster, as tools/aws/fetch_dsql_kms_permissions.py copies it.
DSQL_KEY_SOURCE = {"required": {"actions": ["kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom", "kms:DescribeKey"]},
                   "context": {"key": "aws:dsql:ClusterId", "value": "identifier", "resource": "cluster"}}
DSQL_KEY_REFERENCE = [
    {**service("dsql", {name: [f"dsql:{name}"] for name in ("CreateCluster", "GetCluster", "UpdateCluster")}),
     "Resources": [{"Name": "Cluster", "ARNFormats": [
         "arn:${Partition}:dsql:${Region}:${Account}:cluster/${Identifier}"]}]},
    {"Name": "kms", "Actions": [
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:RequestAlias", "kms:ViaService"]},
        {"Name": "Decrypt", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:EncryptionAlgorithm", "kms:EncryptionContext:${EncryptionContextKey}",
                                 "kms:EncryptionContextKeys", "kms:ViaService"]}]}]
DSQL_KEY_MODEL = {
    "metadata": {"endpointPrefix": "dsql"},
    "operations": {name: {"input": {"shape": name}} for name in (
        "CreateCluster", "GetCluster", "UpdateCluster", "CopyUnlisted")},
    "shapes": {"CreateCluster": {"type": "structure", "members": {"kmsEncryptionKey": {"shape": "Key"}}},
               "GetCluster": {"type": "structure", "members": {"identifier": {"shape": "Key"}}},
               "UpdateCluster": {"type": "structure", "members": {"kmsEncryptionKey": {"shape": "Key"}}},
               "CopyUnlisted": {"type": "structure", "members": {"kmsEncryptionKey": {"shape": "Key"}}},
               "Key": {"type": "string"}}}
DSQL_KMS_MODEL = {
    "operations": {"Decrypt": {"input": {"shape": "Decrypt"}}, "DescribeKey": {"input": {"shape": "DescribeKey"}}},
    "shapes": {"Decrypt": {"type": "structure", "members": {"EncryptionContext": {"shape": "Text"}}},
               "DescribeKey": {"type": "structure", "members": {"KeyId": {"shape": "Text"}}},
               "Text": {"type": "string"}}}


def dsql_handlers(create=("kms:Decrypt", "kms:DescribeKey"), update=("kms:DescribeKey", "kms:Decrypt")):
    return {"AWS::DSQL::Cluster": {"handlers": {"create": ["dsql:CreateCluster", *create], "update": [*update]}}}


def dsql_policies(via="dsql.*.amazonaws.com", context="aws:dsql:ClusterId", describe=("kms:DescribeKey",)):
    """The two statements of AmazonAuroraDSQLFullAccess on AWS KMS."""
    through = {"StringLike": {"kms:ViaService": [via]}}
    return {"AmazonAuroraDSQLFullAccess": {"Statement": [
        {"Effect": "Allow", "Action": ["dsql:CreateCluster"], "Resource": "*"},
        {"Effect": "Allow", "Action": [*describe], "Resource": "*", "Condition": through},
        {"Effect": "Allow", "Action": ["kms:Decrypt"], "Resource": "*",
         "Condition": {**through, "ForAnyValue:StringEquals": {"kms:EncryptionContextKeys": context}}}]}}


def dsql_forwarded(documents=DSQL_KEY_REFERENCE, source=DSQL_KEY_SOURCE, policies=None, model=None, kms_model=None,
                   handlers=None):
    return r.dsql_forwarded(documents, source, dsql_policies() if policies is None else policies,
                            model or DSQL_KEY_MODEL, kms_model or DSQL_KMS_MODEL, handlers or dsql_handlers())


def test_a_request_giving_a_dsql_cluster_its_key_needs_what_both_handlers_do_on_it():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "dsql"}
    uses = [{"action": "kms:Decrypt", **use,
             "context": {"member": "EncryptionContext", "pairs": {"aws:dsql:ClusterId": "name"}},
             "undocumented": ["kms:EncryptionAlgorithm"]},
            {"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]}]
    found = dsql_forwarded()
    # Not an operation that names no key, nor one the Service Reference does not list.
    assert found == {"dsql": {"CreateCluster": uses, "UpdateCluster": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert dsql_forwarded(DSQL_KEY_REFERENCE[1:]) == dsql_forwarded(DSQL_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_dsql_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["dsql"]
    kms = {"Name": "kms", "Actions": [
        {"Name": use["action"].split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *use["undocumented"]]}
        for use in vendored["CreateCluster"]]}
    assert r.dsql_forwarded([DSQL_KEY_REFERENCE[0], kms], r.load_dsql_kms_permissions(),
                            r.load_managed_policy_documents())["dsql"] == vendored


def test_the_vendored_dsql_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_dsql_kms_permissions(tmp_path / "dsql-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"policies": {}}, "does not allow kms:Decrypt through dsql"),
    ({"policies": dsql_policies(via="*")}, "does not allow kms:Decrypt through dsql"),
    ({"policies": dsql_policies(context="aws:dsql:other")}, "under aws:dsql:ClusterId"),
    ({"policies": dsql_policies(describe=())}, "does not allow kms:DescribeKey through dsql"),
    ({"source": {**DSQL_KEY_SOURCE, "context": {**DSQL_KEY_SOURCE["context"], "value": "name"}}},
     "no ARN of the Service"),
    ({"source": {**DSQL_KEY_SOURCE, "context": {**DSQL_KEY_SOURCE["context"], "resource": "stream"}}},
     "no ARN of the Service"),
    ({"source": {**DSQL_KEY_SOURCE, "required": {"actions": ["kms:DescribeKey"]}}}, "does not require"),
    ({"documents": [DSQL_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "a key alone"),
    ({"handlers": dsql_handlers(update=("kms:Decrypt",))}, "not the same"),
    ({"handlers": dsql_handlers((), ())}, "not the same"),
    ({"model": {**DSQL_KEY_MODEL, "operations": {}}}, "no operation of Aurora DSQL names a kmsEncryptionKey"),
])
def test_a_dsql_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        dsql_forwarded(**changed)


# The OpenSearch Service developer guide on the key of a domain, as tools/aws/fetch_opensearch_kms_permissions.py copies
# it.
DOMAIN_KEY_SOURCE = {"required": {"action": "kms:CreateGrant"},
                     "condition": {"endpoint": "es", "keys": ["kms:ViaService", "kms:GrantIsForAWSResource"]}}
DOMAIN_KEY_REFERENCE = [
    {"Name": "es", "Actions": [{"Name": name} for name in ("CreateDomain", "CreateElasticsearchDomain",
                                                           "DescribeDomain")]},
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantIsForAWSResource", "kms:GrantOperations", "kms:ViaService"]}]}]
DOMAIN_VIA = {"Amazon OpenSearch Service": "es.AWS_region.amazonaws.com, aoss.AWS_region.amazonaws.com"}


def domain_model(create, endpoint="es", key="KmsKeyId"):
    """One of botocore's two models of the API, whose create takes a key and whose read doesn't."""
    return {"metadata": {"endpointPrefix": endpoint},
            "operations": {create: {"input": {"shape": "Create"}}, "DescribeDomain": {"input": {"shape": "Describe"}}},
            "shapes": {"Create": {"type": "structure", "members": {"EncryptionAtRestOptions": {"shape": "AtRest"}}},
                       "Describe": {"type": "structure", "members": {"DomainName": {"shape": "Text"}}},
                       "AtRest": {"type": "structure", "members": {"Enabled": {"shape": "Flag"},
                                                                   key: {"shape": "Text"}}},
                       "Flag": {"type": "boolean"}, "Text": {"type": "string"}}}


DOMAIN_MODELS = [domain_model("CreateDomain"), domain_model("CreateElasticsearchDomain")]


def opensearch_forwarded(documents=DOMAIN_KEY_REFERENCE, source=DOMAIN_KEY_SOURCE, via=None, models=None):
    return r.opensearch_forwarded(documents, source, DOMAIN_VIA if via is None else via, models or DOMAIN_MODELS)


def test_a_request_giving_a_domain_its_key_needs_the_grant_the_guide_names():
    uses = [{"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "es",
             "request": dict.fromkeys((*r.UNDOCUMENTED_GRANT, "Operations"))}]
    found = opensearch_forwarded()
    # Not an operation that names no key.
    assert found == {"es": {"CreateDomain": uses, "CreateElasticsearchDomain": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert opensearch_forwarded(DOMAIN_KEY_REFERENCE[1:]) == opensearch_forwarded(DOMAIN_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_opensearch_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["es"]
    assert sorted(vendored) == ["CreateDomain", "CreateElasticsearchDomain", "UpdateDomainConfig",
                                "UpdateElasticsearchDomainConfig"]
    documents = [{"Name": "es", "Actions": [{"Name": name} for name in vendored]}, DOMAIN_KEY_REFERENCE[1]]
    found = r.opensearch_forwarded(documents, r.load_opensearch_kms_permissions(), r.load_via_services())
    assert found["es"] == vendored


def test_the_vendored_opensearch_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_opensearch_kms_permissions(tmp_path / "opensearch-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the same"),
    ({"via": {"Amazon OpenSearch Service": "aoss.AWS_region.amazonaws.com"}}, "not the same"),
    ({"models": [DOMAIN_MODELS[0], domain_model("CreateElasticsearchDomain", endpoint="elasticsearch")]},
     "not the same"),
    ({"source": {**DOMAIN_KEY_SOURCE, "required": {"action": "kms:RetireGrant"}}}, "does not list as a grant's"),
    ({"source": {**DOMAIN_KEY_SOURCE, "condition": {"endpoint": "es", "keys": ["kms:CallerAccount"]}}},
     "does not list as a grant's"),
    ({"documents": [DOMAIN_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "does not list as a grant's"),
    ({"documents": [DOMAIN_KEY_REFERENCE[0], {"Name": "kms", "Actions": [
        {**DOMAIN_KEY_REFERENCE[1]["Actions"][0], "Resources": [{"Name": "alias"}, {"Name": "key"}]}]}]},
     "does not give a key alone"),
    ({"models": [DOMAIN_MODELS[0], domain_model("CreateElasticsearchDomain", key="KeyArn")]}, "not some of each API"),
    ({"models": [DOMAIN_MODELS[0], domain_model("CopyUnlisted")]}, "not some of each API"),
])
def test_an_opensearch_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        opensearch_forwarded(**changed)


# The Amazon Cognito developer guide on the key of a user pool's custom sender triggers, as
# tools/aws/fetch_cognito_kms_permissions.py copies it.
SENDER_KEY_SOURCE = {"grant": {"action": "kms:CreateGrant",
                               "context": {"key": "userpool-id", "holds": "us-west-2_EXAMPLE"}},
                     "viaService": "cognito-idp.us-east-1.amazonaws.com"}
SENDER_KEY_REFERENCE = [
    {**service("cognito-idp", {name: [f"cognito-idp:{name}"] for name in (
        "CreateUserPool", "UpdateUserPool", "DeleteUserPool")}),
     "Resources": [{"Name": "userpool", "ARNFormats": [
         "arn:${Partition}:cognito-idp:${Region}:${Account}:userpool/${UserPoolId}"]}]},
    {"Name": "kms", "Actions": [{"Name": "CreateGrant", "Resources": [{"Name": "key"}], "ActionConditionKeys": [
        "kms:GrantOperations", "kms:ViaService"]}]}]
SENDER_HANDLERS = {"AWS::Cognito::UserPool": {"handlers": {
    "create": ["cognito-idp:CreateUserPool", "kms:CreateGrant"],
    "update": ["cognito-idp:UpdateUserPool", "kms:CreateGrant"]}}}


def sender_model(endpoint="cognito-idp", key="KMSKeyID", pattern=r"[\w-]+_[0-9a-zA-Z]+"):
    pool = {"UserPoolId": {"shape": "UserPoolIdType"}}
    config = {"LambdaConfig": {"shape": "LambdaConfigType"}}
    return {"metadata": {"endpointPrefix": endpoint},
            "operations": {name: {"input": {"shape": name}} for name in (
                "CreateUserPool", "UpdateUserPool", "DeleteUserPool")},
            "shapes": {"CreateUserPool": {"type": "structure", "members": config},
                       "UpdateUserPool": {"type": "structure", "members": {**pool, **config}},
                       "DeleteUserPool": {"type": "structure", "members": pool},
                       "LambdaConfigType": {"type": "structure", "members": {key: {"shape": "ArnType"}}},
                       "ArnType": {"type": "string"}, "UserPoolIdType": {"type": "string", "pattern": pattern}}}


def cognito_forwarded(documents=SENDER_KEY_REFERENCE, source=SENDER_KEY_SOURCE, model=None, handlers=SENDER_HANDLERS):
    return r.cognito_forwarded(documents, source, model or sender_model(), handlers)


def test_whoever_creates_or_updates_a_user_pool_creates_the_grant_on_its_custom_senders_key():
    use = {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "cognito-idp",
           "context": {"member": "Constraints.EncryptionContextSubset", "pairs": {"userpool-id": "name"}},
           "undocumented": ["kms:GrantConstraintSourceArn", "kms:GrantConstraintType"],
           "request": dict.fromkeys(("GranteePrincipal", "GranteeServicePrincipal", "RetiringPrincipal",
                                     "RetiringServicePrincipal", "Operations"))}
    # Not an operation that names no key.
    assert cognito_forwarded() == {"cognito-idp": {"CreateUserPool": [use], "UpdateUserPool": [use]}}
    assert r._forwarded_context_holds(use["context"])
    assert cognito_forwarded(SENDER_KEY_REFERENCE[1:]) == {}
    assert cognito_forwarded(SENDER_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_cognito_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["cognito-idp"]
    assert r.cognito_forwarded(SENDER_KEY_REFERENCE, r.load_cognito_kms_permissions())["cognito-idp"] == vendored


def test_the_vendored_custom_sender_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_cognito_kms_permissions(tmp_path / "cognito-kms-permissions.json")


def sender_source(action="kms:CreateGrant", key="userpool-id", holds="us-west-2_EXAMPLE",
                  via="cognito-idp.us-east-1.amazonaws.com"):
    return {"grant": {"action": action, "context": {"key": key, "holds": holds}}, "viaService": via}


@pytest.mark.parametrize("changed, message", [
    ({"source": sender_source(via="cognito-sync.us-east-1.amazonaws.com")}, "not through cognito-idp"),
    ({"model": sender_model(endpoint="cognito-sync")}, "not through cognito-sync"),
    ({"source": sender_source(key="pool-id")}, "not a user pool's ID"),
    ({"source": sender_source(holds="arn:aws:cognito-idp:us-west-2:111122223333:userpool/us-west-2_EXAMPLE")},
     "not a user pool's ID"),
    ({"source": sender_source(action="kms:Encrypt")}, "not a grant's creation"),
    ({"handlers": {"AWS::Cognito::UserPool": {"handlers": {"create": ["kms:CreateGrant"], "update": []}}}},
     r"the handlers \['update'\]"),
    ({"model": sender_model(key="KeyId")}, "name a KMSKeyID are \\[\\]"),
    ({"documents": [{**SENDER_KEY_REFERENCE[0], "Operations": []}, SENDER_KEY_REFERENCE[1]]},
     "not some the Service Reference lists"),
    ({"documents": [SENDER_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
])
def test_a_cognito_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        cognito_forwarded(**changed)


# The Amazon Cognito developer guide on the key a user pool is encrypted at rest with, as
# tools/aws/fetch_cognito_kms_permissions.py copies it.
POOL_PAIR = "aws:cognito-idp:userpool-arn"


def pool_key_source(using=("kms:Encrypt", "kms:ReEncrypt*", "kms:GenerateDataKeyWithoutPlainText"),
                    holds="arn:aws:cognito-idp:us-east-1:111122223333:userpool/us-east-1_EXAMPLE",
                    principals=("cognito-idp.amazonaws.com", "identitystore.amazonaws.com"),
                    via="cognito-idp.us-east-1.amazonaws.com"):
    return {"viaService": via, "atRest": {"principals": [*principals], "describing": ["kms:DescribeKey"],
                                          "using": [*using], "context": {"key": POOL_PAIR, "holds": holds}}}


POOL_KEY_ACTIONS = ["DescribeKey", "Encrypt", "ReEncryptFrom", "ReEncryptTo", "GenerateDataKeyWithoutPlaintext"]
POOL_KEY_REFERENCE = [SENDER_KEY_REFERENCE[0], {"Name": "kms", "Actions": [
    {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": [
        "kms:RequestAlias", "kms:ViaService", *([] if name == "DescribeKey" else [
            "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys"])]}
    for name in (*POOL_KEY_ACTIONS, "GenerateDataKey")]}]
POOL_KEY_KMS_MODEL = {
    "operations": {name: {"input": {"shape": name}} for name in (
        "DescribeKey", "Encrypt", "ReEncrypt", "GenerateDataKeyWithoutPlaintext")},
    "shapes": {"DescribeKey": {"type": "structure", "members": {"KeyId": {"shape": "KeyId"}}},
               **{name: {"type": "structure", "members": {"EncryptionContext": {"shape": "Context"}}}
                  for name in ("Encrypt", "GenerateDataKeyWithoutPlaintext")},
               "ReEncrypt": {"type": "structure", "members": {
                   "SourceEncryptionContext": {"shape": "Context"}, "DestinationEncryptionContext": {
                       "shape": "Context"}}}, "Context": {"type": "map"}, "KeyId": {"type": "string"}}}
POOL_KEY_HANDLERS = {"AWS::Cognito::UserPool": {"handlers": dict.fromkeys(
    ("create", "update"), [f"kms:{name}" for name in (*POOL_KEY_ACTIONS, "CreateGrant")])}}


def pool_key_model(member="KeyConfiguration", endpoint="cognito-idp"):
    model = sender_model(endpoint)
    for name in ("CreateUserPool", "UpdateUserPool"):
        model["shapes"][name]["members"] = {**model["shapes"][name]["members"], member: {"shape": "ArnType"}}
    return model


def cognito_at_rest_keys(documents=POOL_KEY_REFERENCE, source=None, model=None, handlers=POOL_KEY_HANDLERS):
    return r.cognito_at_rest_keys(documents, source or pool_key_source(), model or pool_key_model(), POOL_KEY_KMS_MODEL,
                                  handlers)


def test_whoever_names_the_key_of_a_user_pool_uses_it_as_the_guides_key_policy_allows():
    def use(action, member="EncryptionContext"):
        return {"action": f"kms:{action}", "type": "key", "viaService": "kms:ViaService", "endpoint": "cognito-idp",
                "context": {"member": member, "pairs": {POOL_PAIR: "arn"}}, "undocumented": ["kms:RequestAlias"]}
    described = use("DescribeKey")
    del described["context"]
    # A pattern is every action it fits, and one in another case is the reference's.
    uses = [described, use("Encrypt"), use("ReEncryptFrom", "SourceEncryptionContext"),
            use("ReEncryptTo", "DestinationEncryptionContext"), use("GenerateDataKeyWithoutPlaintext")]
    found = cognito_at_rest_keys()
    assert found == {"cognito-idp": {"CreateUserPool": uses, "UpdateUserPool": uses}}
    assert [each for each in r._section_problems({"atRestKeys": found}, {}) if each.startswith("atRestKeys")] == []
    assert cognito_at_rest_keys(POOL_KEY_REFERENCE[1:]) == {}
    assert cognito_at_rest_keys(POOL_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_cognito_gives_the_vendored_requests_on_a_user_pools_key():
    vendored = json.loads(r.OUTPUT.read_text())["atRestKeys"]["cognito-idp"]
    assert sorted(vendored) == ["CreateUserPool", "UpdateUserPool"]
    assert vendored["CreateUserPool"] == vendored["UpdateUserPool"]
    assert [each["action"] for each in vendored["CreateUserPool"]] == [
        "kms:DescribeKey", "kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo",
        "kms:GenerateDataKeyWithoutPlaintext"]
    assert {json.dumps(each.get("context", {}).get("pairs")) for each in vendored["CreateUserPool"]} == {
        "null", json.dumps({POOL_PAIR: "arn"})}


@pytest.mark.parametrize("changed, message", [
    ({"source": pool_key_source(via="cognito-sync.us-east-1.amazonaws.com")}, "through cognito-idp"),
    ({"source": pool_key_source(principals=["identitystore.amazonaws.com"])}, "not to cognito-idp"),
    ({"model": pool_key_model(endpoint="cognito-sync")}, "through cognito-sync"),
    ({"source": pool_key_source(holds="us-east-1_EXAMPLE")}, "which is no ARN"),
    ({"source": pool_key_source(using=["kms:Sign*"])}, "is no action the Service Reference gives AWS KMS"),
    ({"source": pool_key_source(using=["kms:GenerateDataKey"])}, r"do not need .*kms:GenerateDataKey"),
    ({"model": pool_key_model(member="Key")}, r"name a KeyConfiguration are \[\]"),
    ({"documents": [{**POOL_KEY_REFERENCE[0], "Operations": []}, POOL_KEY_REFERENCE[1]]},
     "not some the Service Reference lists"),
    ({"documents": [POOL_KEY_REFERENCE[0], {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "alias"}]} for name in POOL_KEY_ACTIONS]}]}, "key alone"),
])
def test_a_guide_on_a_user_pools_key_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        cognito_at_rest_keys(**changed)


# The Amazon S3 user guide on the service principal that maintains the tables of S3 Tables, as
# tools/aws/fetch_s3tables_kms_permissions.py copies it.
def tables_key_source(principal="maintenance.s3tables.amazonaws.com", holds="<table-or-table-bucket-arn>/*",
                      operation="createTable", actions=("kms:GenerateDataKey", "kms:Decrypt")):
    return {"maintenance": {"principal": principal, "actions": [*actions]}, "create": {"operation": operation},
            "context": {"key": "aws:s3:arn", "holds": holds}}


TABLES_KEY_OPERATIONS = ("CreateTableBucket", "PutTableBucketEncryption", "CreateTable")
TABLES_KEY_REFERENCE = [
    {"Name": "s3tables", "Operations": [{"Name": name} for name in (*TABLES_KEY_OPERATIONS, "GetTableBucket",
                                                                   "GetTableBucketEncryption")]},
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": [
            "kms:RequestAlias", "kms:ViaService", *([] if name == "DescribeKey" else [
                "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys"])]}
        for name in ("DescribeKey", "GenerateDataKey", "Decrypt")]}]
TABLES_KEY_KMS_MODEL = {
    "operations": {name: {"input": {"shape": name}} for name in ("DescribeKey", "GenerateDataKey", "Decrypt")},
    "shapes": {"DescribeKey": {"type": "structure", "members": {"KeyId": {"shape": "KeyId"}}},
               **{name: {"type": "structure", "members": {"EncryptionContext": {"shape": "Context"}}}
                  for name in ("GenerateDataKey", "Decrypt")}, "Context": {"type": "map"}, "KeyId": {"type": "string"}}}


def tables_key_model(member="encryptionConfiguration"):
    return {"metadata": {"endpointPrefix": "s3tables"},
            "operations": {**{name: {"input": {"shape": "Encrypted"}} for name in TABLES_KEY_OPERATIONS},
                           "GetTableBucket": {"input": {"shape": "Named"}},
                           # An answer that holds the member names no key.
                           "GetTableBucketEncryption": {"input": {"shape": "Named"}, "output": {"shape": "Encrypted"}}},
            "shapes": {"Named": {"type": "structure", "members": {"tableBucketARN": {"shape": "Arn"}}},
                       "Encrypted": {"type": "structure", "members": {member: {"shape": "Arn"}}},
                       "Arn": {"type": "string"}}}


def tables_key_handlers(create=("kms:DescribeKey",), update=("kms:DescribeKey",)):
    return {"AWS::S3Tables::TableBucket": {"handlers": {
        "create": ["s3tables:CreateTableBucket", "s3tables:GetTableBucketEncryption", *create],
        "update": ["s3tables:PutTableBucketEncryption", "s3tables:GetTableBucket", *update]}}}


def s3tables_forwarded(documents=TABLES_KEY_REFERENCE, model=None, handlers=None):
    return r.s3tables_forwarded(documents, model or tables_key_model(), TABLES_KEY_KMS_MODEL,
                                handlers or tables_key_handlers())


def s3tables_principal_keys(documents=TABLES_KEY_REFERENCE, source=None, model=None):
    return r.s3tables_principal_keys(documents, source or tables_key_source(), model or tables_key_model(),
                                     TABLES_KEY_KMS_MODEL)


def test_whoever_names_the_key_of_a_table_bucket_describes_it_as_the_handlers_do():
    use = {"action": "kms:DescribeKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "s3tables",
           "undocumented": ["kms:RequestAlias"]}
    # Not CreateTable, which the handlers of a table bucket don't call, nor an operation that only answers with the key.
    assert s3tables_forwarded() == {"s3tables": {"CreateTableBucket": [use], "PutTableBucketEncryption": [use]}}
    assert s3tables_forwarded(TABLES_KEY_REFERENCE[1:]) == {}
    assert s3tables_forwarded(TABLES_KEY_REFERENCE[:1]) == {}


def test_a_new_table_has_the_maintenance_principal_checked_on_its_key():
    uses = [{"action": action, "type": "key", "viaService": "kms:ViaService", "endpoint": "s3tables",
             "context": {"member": "EncryptionContext", "pairs": {"aws:s3:arn": "arn"}},
             "undocumented": ["kms:RequestAlias"]} for action in ("kms:GenerateDataKey", "kms:Decrypt")]
    found = s3tables_principal_keys()
    assert found == {"maintenance.s3tables": {"CreateTable": uses}}
    assert [each for each in r._section_problems({"principalKeys": found}, {})
            if each.startswith("principalKeys")] == []
    assert s3tables_principal_keys(TABLES_KEY_REFERENCE[1:]) == {}
    assert s3tables_principal_keys(TABLES_KEY_REFERENCE[:1]) == {}


def test_the_vendored_sources_of_s3_tables_give_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())
    assert {name: [each["action"] for each in uses] for name, uses in vendored["forwarded"]["s3tables"].items()} == {
        "CreateTableBucket": ["kms:DescribeKey"], "PutTableBucketEncryption": ["kms:DescribeKey"]}
    assert {principal: {name: [each["action"] for each in uses] for name, uses in operations.items()}
            for principal, operations in vendored["principalKeys"].items() if principal != "events"} == {
        "maintenance.s3tables": {"CreateTable": r.load_s3tables_kms_permissions()["maintenance"]["actions"]}}


def test_the_vendored_s3_tables_sources_are_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_s3tables_kms_permissions(tmp_path / "s3tables-kms-permissions.json")
    with pytest.raises(FileNotFoundError):
        r.load_s3tables_data_actions(tmp_path / "s3tables-data-actions.json")
    with pytest.raises(FileNotFoundError):
        r.load_athena_s3tables_permissions(tmp_path / "athena-s3tables-permissions.json")
    with pytest.raises(FileNotFoundError):
        r.load_glue_s3tables_permissions(tmp_path / "glue-s3tables-permissions.json")
    with pytest.raises(FileNotFoundError):
        r.load_lakeformation_permissions(tmp_path / "lakeformation-permissions.json")


TABLES_DATA = {"s3tables:GetTableData": ["GetObject", "ListParts"],
               "s3tables:PutTableData": ["PutObject", "UploadPart"]}
TABLES_DATA_REFERENCE = [
    {"Name": "s3tables", "Actions": [{"Name": name} for name in ("GetTableData", "PutTableData")]},
    {"Name": "s3", "Actions": [{"Name": name} for name in ("GetObject", "GetObjectVersion", "PutObject",
                                                          "ListMultipartUploadParts", "DeleteObject")]}]


def held_data_actions(actions=None, documents=TABLES_DATA_REFERENCE, authorized=None):
    return r.held_data_actions(
        documents, {"actions": actions or TABLES_DATA},
        {"s3": authorized or {"ListParts": "s3:ListMultipartUploadParts", "UploadPart": "s3:PutObject"}},
        {"s3": {"GetObject": {"parameter": "versionId", "without": "s3:GetObject", "with": "s3:GetObjectVersion"}}})


def test_a_tables_data_needs_the_action_of_s3_tables_the_guide_gives_the_s3_api():
    found = held_data_actions()
    assert found == {"s3tables": {
        "s3:GetObject": "s3tables:GetTableData", "s3:GetObjectVersion": "s3tables:GetTableData",
        "s3:ListMultipartUploadParts": "s3tables:GetTableData", "s3:PutObject": "s3tables:PutTableData"}}
    assert r._section_problems({"heldDataActions": found}, {}) == r._section_problems({}, {})
    assert held_data_actions(documents=TABLES_DATA_REFERENCE[:1]) == {}
    assert held_data_actions(documents=TABLES_DATA_REFERENCE[1:]) == {}
    vendored = json.loads(r.OUTPUT.read_text())["heldDataActions"]
    assert list(vendored) == ["s3tables"]
    assert set(vendored["s3tables"].values()) == set(r.load_s3tables_data_actions()["actions"])


@pytest.mark.parametrize("changed, message", [
    ({"actions": {"s3tables:GetTableRows": ["GetObject"]}}, "does not list them all"),
    ({"actions": {"s3tables:GetTableData": ["ReadObject"]}}, "does not list them all"),
    ({"actions": {"s3tables:GetTableData": ["UploadPart"], "s3tables:PutTableData": ["PutObject"]}},
     "need both s3tables:GetTableData and s3tables:PutTableData"),
])
def test_an_api_of_a_tables_data_the_generator_cannot_place_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        held_data_actions(**changed)


@pytest.mark.parametrize("held", [{"s3tables:GetObject": "s3tables:GetTableData"}, {"s3:GetObject": "s3:GetObject"},
                                  {"GetObject": "s3tables:GetTableData"}])
def test_a_held_data_action_of_the_wrong_service_is_a_problem(held):
    assert [each for each in r._section_problems({"heldDataActions": {"s3tables": held}}, {})
            if each.startswith("heldDataActions")] != []


TABLES_CATALOG_TYPES = {"CreateTable": "TableBucket", "GetTable": "Table", "GetTableData": "Table",
                        "GetTableMetadataLocation": "Table", "ListTables": "TableBucket", "PutTableData": "Table",
                        "RenameTable": "Table", "RevealTable": "Table"}
TABLES_CATALOG_LIST = ("CreateTable", "GetTable", "GetTableData", "ListTables", "PutTableData")
GLUE_CATALOG_TYPES = {name: ("catalog", "database", "rootcatalog", "table")
                      for name in ("CreateTable", "GetTable", "GetTables")}
# Where a request of Glue's Iceberg REST endpoint names its database and its table, by the Glue operation it is.
GLUE_DATABASE = {"CatalogId": "{catalog}", "DatabaseName": "{namespace}"}
GLUE_TABLE = {**GLUE_DATABASE, "Name": "{table}"}


def catalog_actions(listed=TABLES_CATALOG_LIST, namespace="s3tables", types=None, routes=True, model=None,
                    companions=("s3tables:GetTableData",), glue_types=None, glue_routes=None,
                    registered=("lakeformation:GetDataAccess",), resources="*"):
    """`r.catalog_actions` on a list of the Athena guide, the operations of both Iceberg REST endpoints, the S3 guide's
    of S3 Tables and the Glue guide's of Glue, and the statement on Lake Formation of a client of Glue's."""
    documents = [{"Name": name, "Actions": [
        {"Name": action, "Resources": [{"Name": each} for each in ([kind] if isinstance(kind, str) else kind)]}
        for action, kind in kinds.items()]}
        for name, kinds in (("s3tables", {**TABLES_CATALOG_TYPES, **(types or {})}),
                            ("glue", {**GLUE_CATALOG_TYPES, **(glue_types or {})}),
                            ("lakeformation", {"GetDataAccess": (), "GrantPermissions": "catalog"}))]
    below = "/iceberg/v1/{prefix}/namespaces/{namespace}/tables"
    operations = {"GetTableMetadataLocation": {"method": "GET", "requestUri": below + "/{table}",
                                               "companions": [{"action": action} for action in companions]},
                  "CreateTable": {"method": "POST", "requestUri": below,
                                  "companions": [{"action": "s3tables:PutTableData"}]},
                  "GetTable": {"method": "HEAD", "requestUri": below + "/{table}"},
                  "ListTables": {"method": "GET", "requestUri": below},
                  "RenameTable": {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/tables/rename"}}
    below = "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}/tables"
    glue = {"CreateTable": {"method": "POST", "requestUri": below,
                            "located": {**GLUE_DATABASE, "TableInput.Name": "body.name"}},
            "GetTable": {"method": "GET", "requestUri": below + "/{table}", "located": GLUE_TABLE, "alternatives": [
                {"method": "HEAD", "requestUri": below + "/{table}", "located": GLUE_TABLE}]},
            "GetTables": {"method": "GET", "requestUri": below, "located": GLUE_DATABASE}, **(glue_routes or {})}
    answers = {"GetTable": ("metadataLocation", "versionToken", "name"), "ListTables": ("tables",),
               "GetTableMetadataLocation": ("metadataLocation", "versionToken"),
               "RevealTable": ("metadataLocation", "versionToken"), "CreateTable": ("versionToken",)}
    return r.catalog_actions(
        documents, {"s3tables-iceberg-rest": {"operations": operations},
                    "glue-iceberg-rest": {"operations": glue}} if routes else {},
        {"namespace": namespace, "actions": [f"s3tables:{name}" for name in listed]},
        {"registered": {"actions": list(registered), "resources": resources}},
        model or {"operations": {**{name: {"output": {"shape": name}} for name in answers}, "RenameTable": {}},
                  "shapes": {name: {"members": dict.fromkeys(members)} for name, members in answers.items()}})


def test_what_athena_asks_of_an_s3_tables_catalog_needs_the_actions_of_both_guides():
    found = catalog_actions()
    # The Athena guide lists no action for a table's metadata location, which GetTable answers too, and no rename.
    in_glue = [{"action": "glue:GetTable", "type": "database"}, {"action": "glue:GetTable", "type": "table"}]
    assert found["athena"] == {
        "CreateTable": [{"action": "s3tables:CreateTable", "type": "TableBucket"},
                        {"action": "s3tables:PutTableData", "type": "Table"},
                        {"action": "glue:CreateTable", "type": "database"},
                        {"action": "glue:CreateTable", "type": "table"}],
        "GetTable": [{"action": "s3tables:GetTable", "type": "Table"}, *in_glue],
        "GetTableMetadataLocation": [{"action": "s3tables:GetTable", "type": "Table"},
                                     {"action": "s3tables:GetTableData", "type": "Table"}, *in_glue],
        "ListTables": [{"action": "s3tables:ListTables", "type": "TableBucket"},
                       {"action": "glue:GetTables", "type": "database"}]}
    # Glue's own endpoint has no rename. A request signed for it has Glue's action already.
    assert found["glue"] == {
        "CreateTable": [{"action": "s3tables:CreateTable", "type": "TableBucket"},
                        {"action": "s3tables:PutTableData", "type": "Table"}],
        "GetTable": [{"action": "s3tables:GetTable", "type": "Table"}],
        "GetTableMetadataLocation": [{"action": "s3tables:GetTableMetadataLocation", "type": "Table"},
                                     {"action": "s3tables:GetTableData", "type": "Table"}],
        "ListTables": [{"action": "s3tables:ListTables", "type": "TableBucket"}]}
    assert found["lakeformation"] == dict.fromkeys(
        found["glue"], [{"action": "lakeformation:GetDataAccess", "type": "*"}])
    assert r._section_problems({"catalogActions": found}, {}) == r._section_problems({}, {})
    assert catalog_actions((*TABLES_CATALOG_LIST, "GetTableMetadataLocation"))["athena"]["GetTableMetadataLocation"][0] \
        == {"action": "s3tables:GetTableMetadataLocation", "type": "Table"}
    assert catalog_actions(routes=False) == {}
    assert r.catalog_actions([], {"s3tables-iceberg-rest": {"operations": {}},
                                  "glue-iceberg-rest": {"operations": {}}}, {}, {}) == {}
    vendored = json.loads(r.OUTPUT.read_text())["catalogActions"]
    assert list(vendored) == ["athena", "glue", "lakeformation"]
    assert set(vendored["glue"]) == set(vendored["lakeformation"]) == set(vendored["athena"])
    assert {each["action"] for needed in vendored["athena"].values() for each in needed
            if each["action"].startswith("s3tables:")} == set(r.load_athena_s3tables_permissions()["actions"])
    # A request that names the catalog alone needs nothing of Glue: the guides don't agree on the catalog's ARN.
    assert {operation for operation, needed in vendored["athena"].items()
            if not any(each["action"].startswith("glue:") for each in needed)} == {"GetTableBucket", "ListNamespaces"}


@pytest.mark.parametrize("changed, message", [
    ({"namespace": "glue"}, "lists permissions of glue, not of s3tables"),
    ({"types": {"CreateTable": ["TableBucket", "Table"]}}, "not one"),
    ({"types": {"CreateTable": []}}, "not one"),
    ({"listed": (*TABLES_CATALOG_LIST, "RevealTable")}, "lacks s3tables:GetTableMetadataLocation, and"),
    ({"companions": ("s3tables:GetTableData", "s3tables:RenameTable")}, "list doesn't hold them all"),
    ({"glue_routes": {"GetTables": {"method": "GET", "requestUri": "/iceberg/v1/catalogs/{catalog}/tables"}}},
     "no route for ListTables of S3 Tables"),
    ({"registered": ("lakeformation:GrantPermissions",)}, "lists on no resource"),
    ({"registered": ("lakeformation:GetAccess",)}, "lists on no resource"),
    ({"resources": "arn:aws:glue:us-east-1:111122223333:catalog"}, "lists on no resource"),
    ({"glue_types": {"GetTables": ["catalog", "table"]}}, r"glue:GetTables names \['database'\]"),
    ({"glue_routes": {"GetTables": {
        "method": "GET", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}/tables",
        "located": {**GLUE_DATABASE, "Expression": "?pattern"}}}}, r"names \['\?pattern', 'database'\]"),
])
def test_a_permission_of_athenas_the_generator_cannot_place_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        catalog_actions(**changed)


@pytest.mark.parametrize("needed", [[], {}, [{"action": "s3tables:DeleteTable"}],
                                    [{"action": "DeleteTable", "type": "Table"}],
                                    [{"action": "s3tables:DeleteTable", "type": ""}]])
def test_a_catalog_action_without_an_action_on_a_type_is_a_problem(needed):
    assert [each for each in r._section_problems({"catalogActions": {"athena": {"DeleteTable": needed}}}, {})
            if each.startswith("catalogActions")] != []


LAKE_FORMATION_REFERENCE = (("CREATE_TABLE", "DATABASE", "glue:CreateTable"), ("DROP", "DATABASE", "glue:DeleteDatabase"),
                            ("DROP", "TABLE", "glue:DeleteTable"), ("DROP", "LF-Tag", "glue:DeleteTable"),
                            ("CREATE_DATABASE", "Data Catalog", "glue:CreateDatabase"))


def catalog_grants(reference=LAKE_FORMATION_REFERENCE):
    """`r.catalog_grants` on the operations of both Iceberg REST endpoints and rows of the Lake Formation guide."""
    below = "/{prefix}/namespaces/{namespace}"
    operations = {"CreateNamespace": {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/namespaces"},
                  "CreateTable": {"method": "POST", "requestUri": f"/iceberg/v1{below}/tables"},
                  "DeleteNamespace": {"method": "DELETE", "requestUri": f"/iceberg/v1{below}"},
                  "DeleteTable": {"method": "DELETE", "requestUri": f"/iceberg/v1{below}/tables/{{table}}"},
                  "ListTables": {"method": "GET", "requestUri": f"/iceberg/v1{below}/tables"},
                  "RenameTable": {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/tables/rename"}}
    below = "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}"
    glue = {"CreateDatabase": {"method": "POST", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces",
                               "located": {"CatalogId": "{catalog}", "DatabaseInput.Name": "body.namespace"}},
            "CreateTable": {"method": "POST", "requestUri": below + "/tables",
                            "located": {**GLUE_DATABASE, "TableInput.Name": "body.name"}},
            "DeleteDatabase": {"method": "DELETE", "requestUri": below, "located": GLUE_DATABASE},
            "DeleteTable": {"method": "DELETE", "requestUri": below + "/tables/{table}", "located": GLUE_TABLE},
            "GetTables": {"method": "GET", "requestUri": below + "/tables", "located": GLUE_DATABASE}}
    return r.catalog_grants([{"Name": "s3tables"}],
                            {"s3tables-iceberg-rest": {"operations": operations},
                             "glue-iceberg-rest": {"operations": glue}},
                            {"permissions": [{"permission": permission, "resource": resource, "needs": [action]}
                                             for permission, resource, action in reference]})


def test_a_request_to_a_catalog_needs_the_permission_of_lake_formation_that_stands_beside_glues_action():
    found = catalog_grants()
    assert found == {"CreateNamespace": {"permission": "CREATE_DATABASE", "on": "catalog"},
                     "CreateTable": {"permission": "CREATE_TABLE", "on": "database"},
                     "DeleteNamespace": {"permission": "DROP", "on": "database"},
                     "DeleteTable": {"permission": "DROP", "on": "table"}}
    assert r._section_problems({"catalogGrants": found}, {}) == r._section_problems({}, {})
    assert r.catalog_grants([{"Name": "s3tables"}], {}, {}) == {}
    vendored = json.loads(r.OUTPUT.read_text())["catalogGrants"]
    assert found.items() <= vendored.items()
    assert vendored["GetTableMetadataLocation"] == vendored["GetTable"] == {"permission": "DESCRIBE", "on": "table"}
    assert vendored["UpdateTableMetadataLocation"] == {"permission": "ALTER", "on": "table"}
    # The reference has no permission beside a list or the catalog's configuration.
    assert set(json.loads(r.OUTPUT.read_text())["catalogActions"]["glue"]) - set(vendored) == {
        "GetTableBucket", "ListNamespaces", "ListTables"}


@pytest.mark.parametrize("reference, message", [
    ((*LAKE_FORMATION_REFERENCE, ("DELETE", "TABLE", "glue:DeleteTable")), "not one permission"),
    ((("SELECT", "TABLE", "glue:GetPartitions"),), "no permission stand beside"),
])
def test_a_permission_of_lake_formation_the_generator_cannot_place_fails_rather_than_dropping_a_check(
        reference, message):
    with pytest.raises(ValueError, match=message):
        catalog_grants(reference)


@pytest.mark.parametrize("granted", [{}, "DROP", {"permission": "DROP"}, {"permission": "drop", "on": "table"},
                                     {"permission": "DROP", "on": "view"}])
def test_a_catalog_grant_without_a_permission_on_a_resource_is_a_problem(granted):
    assert [each for each in r._section_problems({"catalogGrants": {"DeleteTable": granted}}, {})
            if each.startswith("catalogGrants")] != []


@pytest.mark.parametrize("changed, message", [
    ({"handlers": tables_key_handlers(update=())}, "not the same for the key of a new"),
    ({"handlers": tables_key_handlers(create=(), update=())}, "not the same for the key of a new"),
    ({"handlers": tables_key_handlers(update=("kms:DescribeKey", "kms:Decrypt"))}, "not the same for the key of a new"),
    ({"model": tables_key_model("encryption")}, "names a encryptionConfiguration any more"),
    ({"documents": [{"Name": "s3tables", "Operations": []}, TABLES_KEY_REFERENCE[1]]},
     "names a encryptionConfiguration any more"),
    ({"handlers": tables_key_handlers(("kms:ListKeys",), ("kms:ListKeys",))}, "key alone"),
])
def test_handlers_of_a_table_bucket_the_generator_cannot_read_fail_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        s3tables_forwarded(**changed)


@pytest.mark.parametrize("changed, message", [
    ({"source": tables_key_source(principal="metadata.s3.amazonaws.com")}, "not a principal of s3tables"),
    ({"source": tables_key_source(holds="<table-bucket-name>")}, "not a principal of s3tables with"),
    ({"source": tables_key_source(operation="makeTable")}, r"of that name are \[\]"),
    ({"model": tables_key_model("encryption")}, "not one whose request holds a encryptionConfiguration"),
    ({"source": tables_key_source(actions=["kms:ListKeys"])}, "key alone"),
])
def test_a_guide_on_a_tables_key_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        s3tables_principal_keys(**changed)


# The Verified Permissions user guide on the key of a policy store, as
# tools/aws/fetch_verifiedpermissions_kms_permissions.py copies it.
STORE_PAIR = "aws:verifiedpermissions:policy-store-arn"
STORE_KEY_SOURCE = {
    "service": {"actions": ["kms:Encrypt", "kms:ReEncryptTo", "kms:DescribeKey", "kms:Decrypt"]},
    "creator": {"actions": ["kms:Decrypt", "kms:Encrypt", "kms:ReEncryptTo", "kms:DescribeKey"]},
    "resources": {"actions": ["kms:Decrypt"]},
    "context": {"key": STORE_PAIR, "holds": "arn:aws:verifiedpermissions::111122223333:policy-store/PSt123456789012"},
    "viaService": "verifiedpermissions.us-east-1.amazonaws.com"}
STORE_OPERATIONS = ("CreatePolicyStore", "UpdatePolicyStore", "DeletePolicyStore", "CreatePolicyStoreAlias",
                    "ListPolicyStoreAliases", "GetPolicy", "PutSchema", "IsAuthorized")
STORE_KEY_REFERENCE = [
    {"Name": "verifiedpermissions", "Operations": [{"Name": name} for name in STORE_OPERATIONS],
     "Resources": [{"Name": "policy-store",
                    "ARNFormats": ["arn:${Partition}:verifiedpermissions::${Account}:policy-store/${PolicyStoreId}"]}]},
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": [
            "kms:CallerAccount", "kms:ViaService", "kms:RequestAlias",
            *([] if name == "DescribeKey" else ["kms:EncryptionContext:${EncryptionContextKey}",
                                                "kms:EncryptionContextKeys"])]}
        for name in ("Encrypt", "ReEncryptTo", "DescribeKey", "Decrypt")]}]
STORE_HANDLERS = {"AWS::VerifiedPermissions::PolicyStore": {"handlers": {
    "create": ["verifiedpermissions:CreatePolicyStore", *sorted(STORE_KEY_SOURCE["creator"]["actions"])],
    "update": ["verifiedpermissions:UpdatePolicyStore", "kms:Decrypt"]}}}
STORE_KMS_MODEL = {
    "operations": {name: {"input": {"shape": name}} for name in ("Encrypt", "ReEncrypt", "DescribeKey", "Decrypt")},
    "shapes": {"Encrypt": {"members": {"EncryptionContext": {}}}, "Decrypt": {"members": {"EncryptionContext": {}}},
               "ReEncrypt": {"members": {"DestinationEncryptionContext": {}}}, "DescribeKey": {"members": {}}}}


def store_model(operations=STORE_OPERATIONS, endpoint="verifiedpermissions", settings="kmsEncryptionSettings"):
    shapes = {"Settings": {"members": {settings: {"shape": "String"}}}, "String": {}}
    for name in operations:
        named = {"policyStoreId": {"shape": "String"}}
        created = {"encryptionSettings": {"shape": "Settings"}}
        shapes[name] = {"members": created if name == "CreatePolicyStore" else named,
                        "required": [] if name in ("CreatePolicyStore", "ListPolicyStoreAliases") else [*named]}
    return {"metadata": {"endpointPrefix": endpoint},
            "operations": {name: {"input": {"shape": name}} for name in operations}, "shapes": shapes}


def verifiedpermissions_forwarded(documents=STORE_KEY_REFERENCE, source=STORE_KEY_SOURCE, model=None,
                                  kms_model=STORE_KMS_MODEL, handlers=STORE_HANDLERS):
    return r.verifiedpermissions_forwarded(documents, source, model or store_model(), kms_model, handlers)


def test_a_policy_store_and_what_is_inside_it_need_the_requests_the_guide_gives():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "verifiedpermissions"}

    def sending(action, member="EncryptionContext"):
        return {"action": action, **use, "context": {"member": member, "pairs": {STORE_PAIR: "arn"}, "provided": True},
                "undocumented": ["kms:RequestAlias"]}
    found = verifiedpermissions_forwarded()
    # Not the store's own delete, its aliases' operations or a decision.
    assert found == {"verifiedpermissions": {
        "CreatePolicyStore": [sending("kms:Decrypt"), sending("kms:Encrypt"),
                              sending("kms:ReEncryptTo", "DestinationEncryptionContext"),
                              {"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]}],
        "GetPolicy": [sending("kms:Decrypt")], "PutSchema": [sending("kms:Decrypt")],
        "UpdatePolicyStore": [sending("kms:Decrypt")]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert verifiedpermissions_forwarded(STORE_KEY_REFERENCE[1:]) == {}
    assert verifiedpermissions_forwarded(STORE_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_verified_permissions_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["verifiedpermissions"]
    assert {name for name, uses in vendored.items() if len(uses) > 1} == {"CreatePolicyStore"}
    actions = r.load_verifiedpermissions_kms_permissions()
    assert [use["action"] for use in vendored["CreatePolicyStore"]] == actions["creator"]["actions"]
    assert all([use["action"] for use in uses] == actions["resources"]["actions"]
               for name, uses in vendored.items() if name != "CreatePolicyStore")
    assert not {"GetPolicyStore", "DeletePolicyStore", "ListPolicyStoreAliases", "IsAuthorized"} & set(vendored)


def test_the_vendored_policy_store_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_verifiedpermissions_kms_permissions(tmp_path / "verifiedpermissions-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"source": {**STORE_KEY_SOURCE, "viaService": "cognito-idp.us-east-1.amazonaws.com"}},
     "not through verifiedpermissions"),
    ({"model": store_model(endpoint="avp")}, "not through avp"),
    ({"source": {**STORE_KEY_SOURCE, "context": {"key": STORE_PAIR, "holds": "PSt123456789012"}}}, "which is no ARN"),
    ({"source": {**STORE_KEY_SOURCE, "service": {"actions": ["kms:Decrypt"]}}}, "and the handlers of"),
    ({"source": {**STORE_KEY_SOURCE, "resources": {"actions": ["kms:Encrypt"]}}}, "and the handlers of"),
    ({"handlers": {"AWS::VerifiedPermissions::PolicyStore": {"handlers": {
        "create": ["kms:Decrypt"], "update": ["kms:Decrypt"]}}}}, "and the handlers of"),
    ({"documents": [STORE_KEY_REFERENCE[0], {"Name": "kms", "Actions": [
        *STORE_KEY_REFERENCE[1]["Actions"][:3], {"Name": "Decrypt", "Resources": [{"Name": "alias"}]}]}]},
     "does not give a key alone"),
    ({"documents": [{**STORE_KEY_REFERENCE[0], "Operations": [{"Name": "CreatePolicyStore"}]},
                    STORE_KEY_REFERENCE[1]]}, "does not list"),
    ({"model": store_model(settings="keySettings")}, "that encrypt a policy store are"),
    ({"model": store_model(("CreatePolicyStore", "UpdatePolicyStore"))}, "that encrypt a policy store are"),
    ({"model": store_model(("CreatePolicyStore", "GetPolicy", "PutSchema"))}, "that encrypt a policy store are"),
])
def test_a_verified_permissions_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        verifiedpermissions_forwarded(**changed)


# The AgentCore developer guide on the key of a memory, as tools/aws/fetch_agentcore_kms_permissions.py copies it.
AGENTCORE_KEY_SOURCE = {"memory": {"actions": ["kms:CreateGrant", "kms:ReEncrypt*"],
                                   "viaService": "bedrock-agentcore.us-east-1.amazonaws.com"}}
AGENTCORE_KEY_REFERENCE = [
    {"Name": "bedrock-agentcore", "Actions": [{"Name": "CreateMemory"}, {"Name": "GetMemory"}]},
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantOperations", "kms:ViaService"]},
        {"Name": "ReEncryptTo", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:ReEncryptOnSameKey", "kms:ViaService"]}]}]
AGENTCORE_HANDLERS = {"AWS::BedrockAgentCore::Memory": {"handlers": {"create": [
    "bedrock-agentcore:CreateMemory", "bedrock-agentcore:GetMemory", "kms:ReEncryptTo", "kms:CreateGrant"]}}}
AGENTCORE_MODEL = {
    "metadata": {"endpointPrefix": "bedrock-agentcore-control", "signingName": "bedrock-agentcore"},
    "operations": {name: {"input": {"shape": name}} for name in ("CreateMemory", "GetMemory", "CreatePolicyEngine")},
    "shapes": {"CreateMemory": {"type": "structure", "members": {"encryptionKeyArn": {"shape": "Text"}}},
               "GetMemory": {"type": "structure", "members": {"memoryId": {"shape": "Text"}}},
               "CreatePolicyEngine": {"type": "structure", "members": {"encryptionKeyArn": {"shape": "Text"}}},
               "Text": {"type": "string"}}}


def agentcore_forwarded(documents=AGENTCORE_KEY_REFERENCE, source=AGENTCORE_KEY_SOURCE, model=AGENTCORE_MODEL,
                        handlers=AGENTCORE_HANDLERS):
    return r.agentcore_forwarded(documents, source, model, handlers)


def test_creating_a_memory_with_a_key_needs_what_the_guide_and_the_handler_list():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "bedrock-agentcore"}
    found = agentcore_forwarded()
    # Not the policy engine, which the memory's handler doesn't make and the memory's page says nothing of.
    assert found == {"bedrock-agentcore": {"CreateMemory": [
        {"action": "kms:CreateGrant", **use, "request": dict.fromkeys((*r.UNDOCUMENTED_GRANT, "Operations"))},
        {"action": "kms:ReEncryptTo", **use, "undocumented": ["kms:ReEncryptOnSameKey"]}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert agentcore_forwarded(AGENTCORE_KEY_REFERENCE[1:]) == agentcore_forwarded(AGENTCORE_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_agentcore_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["bedrock-agentcore"]
    assert {name: [use["action"] for use in uses] for name, uses in vendored.items()} == {"CreateMemory": [
        "kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey", "kms:GenerateDataKey",
        "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncryptFrom", "kms:ReEncryptTo"]}


def test_the_vendored_agentcore_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_agentcore_kms_permissions(tmp_path / "agentcore-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"source": {"memory": {**AGENTCORE_KEY_SOURCE["memory"], "viaService": "bedrock.us-east-1.amazonaws.com"}}},
     "not through the service botocore signs"),
    ({"source": {"memory": {**AGENTCORE_KEY_SOURCE["memory"], "viaService": "bedrock-agentcore.*.amazonaws.com"}}},
     "not through the service botocore signs"),
    ({"source": {"memory": {**AGENTCORE_KEY_SOURCE["memory"], "actions": ["kms:CreateGrant"]}}}, "and the create handler"),
    ({"source": {"memory": {**AGENTCORE_KEY_SOURCE["memory"], "actions": ["kms:Unlisted"]}}}, "does not list"),
    ({"handlers": {"AWS::BedrockAgentCore::Memory": {"handlers": {"create": [
        "bedrock-agentcore:CreateMemory", "kms:CreateGrant"]}}}}, "and the create handler"),
    ({"handlers": {"AWS::BedrockAgentCore::Memory": {"handlers": {"create": [
        "bedrock-agentcore:GetMemory", "kms:ReEncryptTo", "kms:CreateGrant"]}}}}, "no operation of the create handler"),
    ({"documents": [AGENTCORE_KEY_REFERENCE[0], {"Name": "kms", "Actions": [
        AGENTCORE_KEY_REFERENCE[1]["Actions"][0], {"Name": "ReEncryptTo", "Resources": [{"Name": "alias"}]}]}]},
     "does not give a key alone"),
])
def test_an_agentcore_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        agentcore_forwarded(**changed)


# The AgentCore developer guide on the key of a gateway, as tools/aws/fetch_agentcore_kms_permissions.py copies it.
GATEWAY_VIA = {"viaService": "bedrock-agentcore.us-east-1.amazonaws.com"}
GATEWAY_CONTEXT = {"context": {"key": "aws:bedrock-agentcore-gateway:arn", "service": "bedrock-agentcore",
                               "resource": "gateway"}}
GATEWAY_GRANT = {"grant": {"constraint": "EncryptionContextSubset", "operations": ["Decrypt"]}}
GATEWAY_STATEMENTS = [{"actions": ["kms:DescribeKey"], **GATEWAY_VIA},
                      {"actions": ["kms:CreateGrant"], **GATEWAY_VIA, **GATEWAY_CONTEXT, **GATEWAY_GRANT},
                      {"actions": ["kms:GenerateDataKey"], **GATEWAY_VIA, **GATEWAY_CONTEXT}]
GATEWAY_REFERENCE = [
    {"Name": "bedrock-agentcore", "Resources": [{"Name": "gateway"}, {"Name": "memory"}]},
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *keys]}
        for name, keys in {
            "DescribeKey": ["kms:RequestAlias"],
            "GenerateDataKey": ["kms:EncryptionAlgorithm", "kms:EncryptionContext:${EncryptionContextKey}",
                                "kms:EncryptionContextKeys"],
            "CreateGrant": ["kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys",
                            "kms:GrantConstraintSourceArn", "kms:GrantConstraintType", "kms:GrantIsForAWSResource",
                            "kms:GrantOperations", "kms:GranteePrincipal", "kms:GranteeServicePrincipal",
                            "kms:RetiringPrincipal", "kms:RetiringServicePrincipal"]}.items()]}]


def gateway_keys(documents=GATEWAY_REFERENCE, statements=GATEWAY_STATEMENTS, actions=None, handled=None):
    needed = ["kms:CreateGrant", "kms:DescribeKey", "kms:GenerateDataKey"]
    return r.agentcore_role_keys(
        documents, {"gateway": {"actions": actions or needed, "statements": statements}}, AGENTCORE_MODEL,
        {"AWS::BedrockAgentCore::Gateway": {"handlers": {"create": [
            "bedrock-agentcore:CreateGateway", *(handled or needed)]}}})


def test_the_role_of_a_gateway_needs_what_the_guide_has_its_key_allow():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "bedrock-agentcore"}
    pairs = {"aws:bedrock-agentcore-gateway:arn": "arn"}
    found = gateway_keys()
    assert found == {"bedrock-agentcore": {"gateway": [
        {"action": "kms:GenerateDataKey", **use, "context": {"member": "EncryptionContext", "pairs": pairs},
         "undocumented": ["kms:EncryptionAlgorithm"]},
        {"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]},
        {"action": "kms:CreateGrant", **use,
         "context": {"member": "Constraints.EncryptionContextSubset", "pairs": pairs},
         "undocumented": ["kms:GrantConstraintSourceArn"],
         "request": {"GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
                     "RetiringServicePrincipal": None, "Operations": ["Decrypt"]}}]}}
    document = anchored()
    document["roleKeys"] = found
    assert r.validate(document, []) == []
    assert gateway_keys(GATEWAY_REFERENCE[1:]) == gateway_keys(GATEWAY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_agentcore_gives_the_vendored_requests_of_a_gateway():
    vendored = json.loads(r.OUTPUT.read_text())["roleKeys"]["bedrock-agentcore"]["gateway"]
    assert [use["action"] for use in vendored] == ["kms:GenerateDataKey", "kms:DescribeKey", "kms:Decrypt",
                                                   "kms:CreateGrant"]
    assert {use["action"] for use in vendored if "context" not in use} == {"kms:DescribeKey"}
    assert vendored[-1]["request"]["Operations"] == ["Decrypt", "GenerateDataKey"]


@pytest.mark.parametrize("changed, message", [
    ({"handled": ["kms:DescribeKey", "kms:GenerateDataKey"]}, "and the create handler"),
    ({"actions": ["kms:DescribeKey"], "handled": ["kms:DescribeKey"]}, "and the create handler"),
    ({"documents": [{"Name": "bedrock-agentcore", "Resources": [{"Name": "memory"}]}, GATEWAY_REFERENCE[1]]},
     "no resource type gateway"),
    ({"statements": [{"actions": ["kms:DescribeKey"], "viaService": "bedrock.us-east-1.amazonaws.com"}]},
     "not through bedrock-agentcore"),
    ({"statements": [{"actions": ["kms:GenerateDataKey"], **GATEWAY_VIA, "context": {
        **GATEWAY_CONTEXT["context"], "resource": "memory"}}]}, "with a gateway's ARN"),
    ({"statements": [{"actions": ["kms:DescribeKey"], **GATEWAY_VIA, **GATEWAY_CONTEXT}]}, "the condition keys"),
    ({"statements": [{"actions": ["kms:CreateGrant"], **GATEWAY_VIA, **GATEWAY_CONTEXT}]}, "a gateway requires"),
    ({"statements": [{"actions": ["kms:Unlisted"], **GATEWAY_VIA}]}, "does not give a key alone"),
])
def test_a_gateways_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        gateway_keys(**changed)


# The Lambda developer guide on the key of a web function revision, as tools/aws/fetch_lambda_web_kms_permissions.py
# copies it.
WEB_REVISIONS = "arn:aws:lambda:us-east-1:111122223333:web-function/my-function/revision/*"
WEB_VIA = "lambda.us-east-1.amazonaws.com"
WEB_CONTEXT = {"key": "aws:lambda:WebFunctionRevisionArn", "holds": WEB_REVISIONS}
WEB_KEY_SOURCE = {"required": {"actions": ["kms:DescribeKey", "kms:Decrypt"]},
                  "creator": [{"actions": ["kms:Decrypt"], "viaService": WEB_VIA, "context": WEB_CONTEXT},
                              {"actions": ["kms:DescribeKey"], "viaService": WEB_VIA}],
                  "reader": {"operation": "GetWebFunctionRevision", "action": "kms:Decrypt"}}
WEB_OPERATIONS = ("CreateWebFunction", "CreateWebFunctionRevision", "GetWebFunctionRevision", "GetWebFunction")
WEB_KEY_REFERENCE = [
    {**service("lambda", {name: [f"lambda:{name}"] for name in WEB_OPERATIONS}),
     "Resources": [{"Name": "webFunctionRevision", "ARNFormats": [
         "arn:${Partition}:lambda:${Region}:${Account}:web-function/${FunctionName}/revision/${RevisionId}"]}]},
    DSQL_KEY_REFERENCE[1]]
WEB_KEY_MODEL = {
    "metadata": {"endpointPrefix": "lambda"},
    "operations": {name: {"input": {"shape": name}, "output": {"shape": f"{name}Answer"}}
                   for name in (*WEB_OPERATIONS, "CopyUnlisted")},
    "shapes": {"GetWebFunctionRevisionAnswer": {"type": "structure",
                                                "members": {"serviceConfig": {"shape": "Service"}}},
               "Service": {"type": "structure", "members": {"environmentVariables": {"shape": "Key"}}},
               "CreateWebFunction": {"type": "structure", "members": {"revisionConfig": {"shape": "Revision"}}},
               "CreateWebFunctionRevision": {"type": "structure", "members": {"kmsKeyArn": {"shape": "Key"}}},
               "GetWebFunction": {"type": "structure", "members": {"functionName": {"shape": "Key"}}},
               "GetWebFunctionRevision": {"type": "structure", "members": {"revisionId": {"shape": "Key"}}},
               "CopyUnlisted": {"type": "structure", "members": {"kmsKeyArn": {"shape": "Key"}}},
               "Revision": {"type": "structure", "members": {"kmsKeyArn": {"shape": "Key"}}},
               "Key": {"type": "string"}}}


def web_forwarded(documents=WEB_KEY_REFERENCE, source=WEB_KEY_SOURCE, model=None):
    return r.lambda_web_forwarded(documents, source, model or WEB_KEY_MODEL, DSQL_KMS_MODEL)


def test_creating_a_web_function_revision_with_a_key_needs_what_the_guide_lists():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "lambda", "calledVia": "lambda.amazonaws.com"}
    uses = [{"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]},
            {"action": "kms:Decrypt", **use,
             "context": {"member": "EncryptionContext", "pairs": {"aws:lambda:WebFunctionRevisionArn": "arn"}},
             "undocumented": ["kms:EncryptionAlgorithm"]}]
    found = web_forwarded()
    # Not an operation that names no key, nor one the Service Reference does not list.
    assert found == {"lambda": {"CreateWebFunction": uses, "CreateWebFunctionRevision": uses,
                                "GetWebFunctionRevision": uses[1:]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert web_forwarded(WEB_KEY_REFERENCE[1:]) == web_forwarded(WEB_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_web_functions_gives_the_vendored_requests_and_what_lambda_does_itself():
    vendored = json.loads(r.OUTPUT.read_text())
    uses = vendored["forwarded"]["lambda"]["CreateWebFunction"]
    kms = {"Name": "kms", "Actions": [
        {"Name": use["action"].split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *use["undocumented"]]} for use in uses]}
    found = r.lambda_web_forwarded([WEB_KEY_REFERENCE[0], kms], r.load_lambda_web_kms_permissions())["lambda"]
    assert found == {name: vendored["forwarded"]["lambda"][name] for name in WEB_OPERATIONS[:3]}
    assert set(vendored["serviceGrants"]["lambda"]["kms"]) <= {use["action"] for use in uses}


def test_the_vendored_web_function_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_lambda_web_kms_permissions(tmp_path / "lambda-web-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"source": {**WEB_KEY_SOURCE, "required": {"actions": ["kms:DescribeKey"]}}}, "allows other actions"),
    ({"source": {**WEB_KEY_SOURCE, "creator": [{**statement, "viaService": "s3.us-east-1.amazonaws.com"}
                                               for statement in WEB_KEY_SOURCE["creator"]]}}, "not through lambda"),
    ({"source": {**WEB_KEY_SOURCE, "creator": [{**statement, "context": WEB_CONTEXT}
                                               for statement in WEB_KEY_SOURCE["creator"]]}}, "allows kms:DescribeKey"),
    ({"source": {**WEB_KEY_SOURCE, "creator": [{"actions": ["kms:DescribeKey", "kms:Decrypt"], "viaService": WEB_VIA}]}},
     "allows kms:Decrypt"),
    ({"source": {**WEB_KEY_SOURCE, "creator": [
        {**WEB_KEY_SOURCE["creator"][0], "context": {**WEB_CONTEXT, "holds": WEB_REVISIONS.replace("revision", "x")}},
        WEB_KEY_SOURCE["creator"][1]]}}, "no ARN the Service Reference gives"),
    ({"documents": [WEB_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "a key alone"),
    ({"model": {**WEB_KEY_MODEL, "operations": {}}}, "no operation of Lambda names a kmsKeyArn"),
    ({"source": {**WEB_KEY_SOURCE, "reader": {"operation": "GetWebFunction", "action": "kms:Decrypt"}}},
     "no operation of Lambda that answers them"),
    ({"source": {**WEB_KEY_SOURCE, "reader": {"operation": "Unlisted", "action": "kms:Decrypt"}}},
     "no operation of Lambda that answers them"),
    ({"source": {**WEB_KEY_SOURCE, "reader": {"operation": "GetWebFunctionRevision", "action": "kms:Encrypt"}}},
     "no action of the revision's creator"),
])
def test_a_web_function_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        web_forwarded(**changed)


def test_an_operation_two_pages_give_requests_for_fails():
    with pytest.raises(ValueError, match="two pages give the requests"):
        r._of_one_namespace({"lambda": {"Invoke": []}}, {"lambda": {"Invoke": []}})


def key_action(name, *conditions, resources=("key",)):
    return {"Name": name, "Resources": [{"Name": each} for each in resources],
            "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *conditions]}


DMS_REFERENCE = [
    {"Name": "dms", "Operations": [{"Name": name} for name in ("CreateEndpoint", "ImportCertificate",
                                                               "DeleteEndpoint")]},
    {"Name": "kms", "Actions": [
        key_action("CreateGrant", "kms:GrantIsForAWSResource", "kms:GrantOperations"),
        key_action("DescribeKey", "kms:RequestAlias"), key_action("Encrypt", "kms:EncryptionContextKeys"),
        key_action("ReEncryptFrom", "kms:ReEncryptOnSameKey"), key_action("ReEncryptTo", "kms:ReEncryptOnSameKey"),
        key_action("ListAliases", resources=()), key_action("Decrypt")]}]
DMS_SOURCE = {"required": {"actions": ["kms:ListAliases", "kms:DescribeKey", "kms:CreateGrant", "kms:Encrypt",
                                       "kms:ReEncrypt*"]}}
DMS_VIA = {"AWS Database Migration Service (AWS DMS)": "dms.AWS_region.amazonaws.com"}
DMS_NEEDS = ("kms:DescribeKey", "kms:CreateGrant", "kms:Encrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo")


def dms_model(endpoint="dms", key="KmsKeyId", error="KMSKeyNotAccessibleFault"):
    """botocore's model of DMS, whose endpoint holds a key in its settings alone."""
    errors = [{"shape": error}]
    return {"metadata": {"endpointPrefix": endpoint},
            "operations": {"CreateEndpoint": {"input": {"shape": "Endpoint"}, "errors": errors},
                           "ImportCertificate": {"input": {"shape": "Keyed"}, "errors": errors}, "DeleteEndpoint": {}},
            "shapes": {"Endpoint": {"type": "structure", "members": {"DocDbSettings": {"shape": "Keyed"}}},
                       "Keyed": {"type": "structure", "members": {key: {"shape": "Text"}}},
                       "Text": {"type": "string"}}}


def dms_handlers(create=DMS_NEEDS, update=DMS_NEEDS):
    return {"AWS::DMS::Endpoint": {"handlers": {"create": list(create), "update": ["kms:Decrypt", *update]}}}


def dms_forwarded(documents=DMS_REFERENCE, source=DMS_SOURCE, via=None, model=None, handlers=None):
    return r.dms_forwarded(documents, source, DMS_VIA if via is None else via, model or dms_model(),
                           handlers or dms_handlers())


def test_a_request_giving_dms_a_key_needs_what_the_guide_grants_its_user():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "dms"}
    uses = [{"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]},
            {"action": "kms:CreateGrant", **use, "request": dict.fromkeys((*r.UNDOCUMENTED_GRANT, "Operations"))},
            {"action": "kms:Encrypt", **use, "undocumented": ["kms:EncryptionContextKeys"]},
            {"action": "kms:ReEncryptFrom", **use, "undocumented": ["kms:ReEncryptOnSameKey"]},
            {"action": "kms:ReEncryptTo", **use, "undocumented": ["kms:ReEncryptOnSameKey"]}]
    found = dms_forwarded()
    # Not the listing of the account's aliases, and not an operation that names no key.
    assert found == {"dms": {"CreateEndpoint": uses, "ImportCertificate": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert dms_forwarded(DMS_REFERENCE[1:]) == dms_forwarded(DMS_REFERENCE[:1]) == {}


def test_the_vendored_source_of_dms_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["dms"]
    assert sorted(vendored) == ["CreateEndpoint", "CreateReplicationConfig", "CreateReplicationInstance",
                                "ImportCertificate", "ModifyEndpoint", "ModifyReplicationConfig"]
    assert {tuple(use["action"] for use in uses) for uses in vendored.values()} == {DMS_NEEDS}


def test_the_vendored_dms_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_dms_kms_permissions(tmp_path / "dms-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"model": dms_model(endpoint="dms-data")}, "not the endpoint of its operations"),
    ({"source": {"required": {"actions": ["kms:Wrap"]}}}, "does not list"),
    ({"source": {"required": {"actions": ["kms:Wrap*"]}}}, "does not list"),
    ({"source": {"required": {"actions": ["kms:ListAliases"]}}}, "don't both need"),
    ({"handlers": dms_handlers(create=DMS_NEEDS[1:])}, "don't both need"),
    ({"handlers": dms_handlers(update=())}, "don't both need"),
    ({"documents": [DMS_REFERENCE[0], {"Name": "kms", "Actions": [
        *DMS_REFERENCE[1]["Actions"][1:], key_action("CreateGrant", resources=("alias", "key"))]}]},
     "does not give a key alone"),
    ({"model": dms_model(key="KeyArn")}, "are \\[\\]"),
    ({"model": dms_model(error="AccessDeniedFault")}, "of which \\[\\] answer"),
])
def test_a_dms_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        dms_forwarded(**changed)


REDSHIFT_KEY_REFERENCE = [
    {"Name": "redshift", "Resources": [{"Name": "cluster", "ARNFormats": [
        "arn:${Partition}:redshift:${Region}:${Account}:cluster:${ClusterName}"]}]},
    {"Name": "redshift-serverless", "Operations": []},
    {"Name": "kms", "Actions": [key_action("CreateGrant", "kms:GrantOperations"),
                                key_action("Decrypt", "kms:EncryptionContext:${EncryptionContextKey}",
                                           "kms:EncryptionContextKeys"),
                                key_action("DescribeKey", "kms:RequestAlias")]}]
REDSHIFT_KEY_ACTIONS = ["kms:CreateGrant", "kms:DescribeKey", "kms:Decrypt"]
REDSHIFT_CONTEXT = {"aws:redshift:arn": "arn:aws:redshift:region:account_ID:cluster:cluster_name",
                    "aws:redshift:createtime": "20150206T1832Z"}
REDSHIFT_KEY_VIA = {"Amazon Redshift": "redshift.AWS_region.amazonaws.com",
                    "Amazon Redshift Serverless": "redshift-serverless.AWS_region.amazonaws.com"}


def redshift_models(endpoint="redshift", asked=("CreateCluster", "ModifyCluster", "CreateSnapshotCopyGrant"),
                    joining=("CreateIntegration",), naming=("CreateNamespace", "UpdateNamespace"),
                    serverless="redshift-serverless"):
    shapes = {"Key": {"members": {"KmsKeyId": {"shape": "String"}}}, "Join": {"members": {"KMSKeyId": {
        "shape": "String"}}}, "Name": {"members": {"kmsKeyId": {"shape": "String"}}}, "Other": {"members": {}},
        "String": {}, "Context": {"members": {"EncryptionContext": {"shape": "String"}}}}

    def model(names):
        return {"metadata": {"endpointPrefix": endpoint},
                "operations": {name: {"input": {"shape": shape}} for name, shape in names.items()}, "shapes": shapes}

    return {"redshift": model({**dict.fromkeys(("CreateCluster", "ModifyCluster", "CreateIntegration",
                                                "DescribeClusters"), "Other"), **dict.fromkeys(asked, "Key"),
                               **dict.fromkeys(joining, "Join")}),
            "redshift-serverless": {**model({**dict.fromkeys(("CreateNamespace", "GetNamespace"), "Other"),
                                             **dict.fromkeys(naming, "Name")}),
                                    "metadata": {"endpointPrefix": serverless}},
            "kms": model({"Decrypt": "Context", "CreateGrant": "Other", "DescribeKey": "Other"})}.__getitem__


def redshift_handlers(create=REDSHIFT_KEY_ACTIONS, update=REDSHIFT_KEY_ACTIONS, join=REDSHIFT_KEY_ACTIONS[:2],
                      name=(*REDSHIFT_KEY_ACTIONS, "kms:ScheduleKeyDeletion")):
    return {"AWS::Redshift::Cluster": {"handlers": {
                "create": ["redshift:CreateCluster", "redshift:DescribeClusters", *create],
                "update": ["redshift:ModifyCluster", "redshift:DescribeClusters", *update]}},
            "AWS::Redshift::Integration": {"handlers": {"create": ["redshift:CreateIntegration", *join]}},
            "AWS::RedshiftServerless::Namespace": {"handlers": {
                "create": ["redshift-serverless:CreateNamespace", "redshift-serverless:GetNamespace", *name],
                "update": ["redshift-serverless:UpdateNamespace", *name]}}}


def redshift_forwarded(documents=REDSHIFT_KEY_REFERENCE, context=None, via=None, models=None, handlers=None):
    return r.redshift_forwarded(documents, {"context": {"example": context or REDSHIFT_CONTEXT}},
                                REDSHIFT_KEY_VIA if via is None else via, models or redshift_models(),
                                handlers or redshift_handlers())


def test_what_redshift_encrypts_needs_what_its_handlers_need_on_the_key():
    found = redshift_forwarded()
    grant = {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "redshift",
             "request": dict.fromkeys([*r.UNDOCUMENTED_GRANT, "Operations"])}
    describe = {"action": "kms:DescribeKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "redshift",
                "undocumented": ["kms:RequestAlias"]}
    decrypt = {"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "redshift",
               "context": {"member": "EncryptionContext", "pairs": {"aws:redshift:arn": "arn",
                                                                    "aws:redshift:createtime": "undocumented"}},
               "undocumented": ["kms:EncryptionContext:aws:redshift:createtime"]}
    # CreateSnapshotCopyGrant names a key too, and no handler that needs anything of AWS KMS calls it.
    assert found["redshift"] == {"CreateCluster": [grant, describe, decrypt], "CreateIntegration": [grant, describe],
                                 "ModifyCluster": [grant, describe, decrypt]}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []


def test_a_serverless_namespaces_requests_come_through_its_own_endpoint_with_no_context_a_page_gives():
    found = redshift_forwarded()["redshift-serverless"]
    assert set(found) == {"CreateNamespace", "UpdateNamespace"}
    assert found["CreateNamespace"] == found["UpdateNamespace"]
    assert {use["action"]: use.get("undocumented") for use in found["CreateNamespace"]} == {
        "kms:CreateGrant": None, "kms:DescribeKey": ["kms:RequestAlias"],
        "kms:Decrypt": ["kms:EncryptionContext:*", "kms:EncryptionContextKeys"]}
    assert {(use["viaService"], use["endpoint"], "context" in use) for use in found["CreateNamespace"]} == {
        ("kms:ViaService", "redshift-serverless", False)}
    assert set(redshift_forwarded([REDSHIFT_KEY_REFERENCE[0], REDSHIFT_KEY_REFERENCE[2]])) == {"redshift"}
    assert redshift_forwarded(REDSHIFT_KEY_REFERENCE[:2]) == redshift_forwarded(REDSHIFT_KEY_REFERENCE[1:]) == {}


def test_a_context_whose_every_value_is_known_leaves_none_of_it_unknown():
    decrypt = redshift_forwarded(context={"aws:redshift:arn": REDSHIFT_CONTEXT["aws:redshift:arn"]})[
        "redshift"]["CreateCluster"][2]
    assert decrypt["context"]["pairs"] == {"aws:redshift:arn": "arn"} and "undocumented" not in decrypt


def test_the_vendored_table_holds_what_a_redshift_key_needs():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["forwarded"]
    cluster = ["GenerateDataKey", "CreateGrant", "DescribeKey", "Encrypt", "Decrypt"]
    assert {name: [use["action"].removeprefix("kms:") for use in uses]
            for namespace in ("redshift", "redshift-serverless") for name, uses in vendored[namespace].items()} == {
        "CreateCluster": cluster, "ModifyCluster": cluster, "RestoreFromClusterSnapshot": cluster,
        "CreateIntegration": ["CreateGrant", "DescribeKey"], "CreateNamespace": cluster, "UpdateNamespace": cluster}
    assert {namespace: {use["endpoint"] for uses in vendored[namespace].values() for use in uses}
            for namespace in ("redshift", "redshift-serverless")} == {
        "redshift": {"redshift"}, "redshift-serverless": {"redshift-serverless"}}


def test_the_vendored_redshift_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_redshift_kms_permissions(tmp_path / "redshift-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"Amazon Redshift": REDSHIFT_KEY_VIA["Amazon Redshift"]}},
     "gives Amazon Redshift Serverless the ViaService value None"),
    ({"models": redshift_models(endpoint="warehouse")}, "not the endpoint of its operations"),
    ({"models": redshift_models(serverless="warehouse")}, "not the endpoint of its operations in the Region, warehouse"),
    ({"context": {"aws:redshift:arn": "arn:aws:redshift:region:account_ID:snapshot:name"}},
     "holds no ARN of a cluster"),
    ({"context": {"aws:redshift:arn": "arn:aws:redshift:region:account_ID:cluster:name:more"}},
     "holds no ARN of a cluster"),
    ({"models": redshift_models(asked=())}, "AWS::Redshift::Cluster call names a KmsKeyId"),
    ({"models": redshift_models(joining=())}, "AWS::Redshift::Integration call names a KMSKeyId"),
    ({"models": redshift_models(naming=())}, "AWS::RedshiftServerless::Namespace call names a kmsKeyId"),
    ({"handlers": redshift_handlers(create=(), update=())}, "not the same"),
    ({"handlers": redshift_handlers(update=REDSHIFT_KEY_ACTIONS[1:])}, "not the same"),
    ({"handlers": redshift_handlers(join=())}, "needs nothing of AWS KMS any more"),
    ({"handlers": redshift_handlers(name=("kms:ScheduleKeyDeletion",))}, "share nothing of AWS KMS"),
    ({"documents": [*REDSHIFT_KEY_REFERENCE[:2],
                    {"Name": "kms", "Actions": REDSHIFT_KEY_REFERENCE[2]["Actions"][1:]}]}, "CreateGrant"),
])
def test_a_redshift_source_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        redshift_forwarded(**changed)


SAGEMAKER_KEY_REFERENCE = [
    {"Name": "sagemaker", "Operations": [], "Actions": [
        {"Name": "CreateTrainingJob", "Resources": [{"Name": "training-job"}, {"Name": "training-plan"}]}]},
    {"Name": "kms", "Actions": [key_action("CreateGrant", "kms:GrantOperations"),
                                key_action("GenerateDataKeyWithoutPlaintext", "kms:EncryptionContextKeys")]}]
SAGEMAKER_KEY_NEEDS = {"CreateDomain": ["kms:CreateGrant", "kms:GenerateDataKeyWithoutPlainText"],
                       "CreateEndpoint": ["kms:CreateGrant"], "CreateTrainingJob": ["kms:CreateGrant"]}
SAGEMAKER_VOLUME_GRANT = {"operation": "CreateTrainingJob", "action": "kms:CreateGrant",
                          "allows": ["Encrypt", "CreateGrant"]}
SAGEMAKER_KEY_POLICY = ("<p>The key.</p> <p>The KMS key policy must grant permission to the IAM role that you specify "
                        "in your <code>CreateEndpoint</code>, <code>UpdateEndpoint</code> requests. More.</p>")


def sagemaker_model(signing="sagemaker", documentation=SAGEMAKER_KEY_POLICY,
                    operations=("CreateDomain", "CreateEndpoint", "CreateTrainingJob", "UpdateEndpoint")):
    return {"sagemaker": {"metadata": {"endpointPrefix": "api.sagemaker", "signingName": signing},
                          "operations": {"CreateEndpointConfig": {"input": {"shape": "Config"}},
                                         **{name: {} for name in operations}},
                          "shapes": {"Config": {"members": {"KmsKeyId": {"documentation": documentation}}}}},
            "kms": {"shapes": {"GrantOperation": {"enum": ["Decrypt", "Encrypt", "CreateGrant"]}}}}.__getitem__


def sagemaker_source(needs=None, grant=None, roles=("CreateTrainingJob",)):
    return {"operations": {name: {"actions": actions, "orRole": name in roles}
                           for name, actions in (SAGEMAKER_KEY_NEEDS if needs is None else needs).items()},
            "volumeGrant": {**SAGEMAKER_VOLUME_GRANT, **(grant or {})}}


def sagemaker_forwarded(documents=SAGEMAKER_KEY_REFERENCE, needs=None, via=None, models=None):
    return r.sagemaker_forwarded(
        documents, sagemaker_source(needs),
        {"Amazon SageMaker AI": "sagemaker.AWS_region.amazonaws.com"} if via is None else via,
        models or sagemaker_model())


def sagemaker_role_keys(documents=SAGEMAKER_KEY_REFERENCE, **source):
    return r.sagemaker_role_keys(documents, sagemaker_source(**source), sagemaker_model())


def test_what_sagemaker_encrypts_needs_what_its_reference_lists_on_the_key():
    found = sagemaker_forwarded()
    grant = {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "sagemaker",
             "request": dict.fromkeys([*r.UNDOCUMENTED_GRANT, "Operations"])}
    # The Service Reference's spelling, and the update of an endpoint as botocore's words on the key name it.
    assert found == {"sagemaker": {"CreateDomain": [grant, {
        "action": "kms:GenerateDataKeyWithoutPlaintext", "type": "key", "viaService": "kms:ViaService",
        "endpoint": "sagemaker", "undocumented": ["kms:EncryptionContextKeys"]}],
        "CreateEndpoint": [grant], "UpdateEndpoint": [grant],
        "CreateTrainingJob": [{**grant, "request": {**grant["request"], "Operations": ["Encrypt", "CreateGrant"]}}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert sagemaker_forwarded(SAGEMAKER_KEY_REFERENCE[:1]) == sagemaker_forwarded(SAGEMAKER_KEY_REFERENCE[1:]) == {}


def test_the_vendored_table_holds_what_a_sagemaker_key_needs():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["forwarded"]["sagemaker"]
    source = r.load_sagemaker_kms_permissions()["operations"]
    assert set(vendored) == {*source, "UpdateEndpoint"}
    assert {name: [use["action"].lower() for use in vendored[name]] for name in source} == {
        name: [action.lower() for action in row["actions"]] for name, row in source.items()}


def test_the_role_of_a_training_job_makes_the_grant_for_its_volume_through_no_service():
    found = sagemaker_role_keys()
    assert found == {"sagemaker": {"training-job": [{
        "action": "kms:CreateGrant", "type": "key", "endpoint": "sagemaker",
        "request": {**dict.fromkeys(r.UNDOCUMENTED_GRANT), "Operations": ["Encrypt", "CreateGrant"]}}]}}
    document = anchored()
    document["roleKeys"] = found
    assert r.validate(document, []) == []
    assert sagemaker_role_keys(SAGEMAKER_KEY_REFERENCE[:1]) == sagemaker_role_keys(SAGEMAKER_KEY_REFERENCE[1:]) == {}
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    use, = vendored["roleKeys"]["sagemaker"]["training-job"]
    caller, = vendored["forwarded"]["sagemaker"]["CreateTrainingJob"]
    assert use["request"]["Operations"] == r.load_sagemaker_kms_permissions()["volumeGrant"]["allows"]
    assert caller == {**use, "viaService": "kms:ViaService"}


@pytest.mark.parametrize("changed, message", [
    ({"roles": ()}, "not a grant its operation needs"),
    ({"grant": {"action": "kms:RetireGrant"}}, "not a grant its operation needs"),
    ({"grant": {"allows": ["Encrypt", "Undo"]}}, "not a grant its operation needs"),
    ({"grant": {"operation": "CreateStudio"}}, "not a grant its operation needs"),
    ({"needs": {**SAGEMAKER_KEY_NEEDS, "CreateTrainingJob": ["kms:CreateGrant", "kms:Decrypt"]}},
     "not a grant its operation needs"),
    ({"documents": [{"Name": "sagemaker", "Operations": []}, SAGEMAKER_KEY_REFERENCE[1]]}, "the resource types"),
])
def test_a_grant_for_a_volume_that_its_operation_does_not_need_fails(changed, message):
    with pytest.raises(ValueError, match=message):
        sagemaker_role_keys(**changed)


def test_the_vendored_sagemaker_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_sagemaker_kms_permissions(tmp_path / "sagemaker-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not one of sagemaker"),
    ({"models": sagemaker_model(signing="studio")}, "not one of studio"),
    ({"needs": {}}, "not each an operation"),
    ({"needs": {**SAGEMAKER_KEY_NEEDS, "CreateStudio": ["kms:CreateGrant"]}}, "not each an operation"),
    ({"needs": {"CreateDomain": ["kms:CreateGrant"]}}, "not one of the operations the guide lists"),
    ({"models": sagemaker_model(documentation="<p>The key.</p>")}, "not one of the operations the guide lists"),
    ({"models": sagemaker_model(operations=("CreateDomain", "CreateEndpoint", "CreateTrainingJob"))},
     "not one of the operations the guide lists"),
    ({"needs": {**SAGEMAKER_KEY_NEEDS, "CreateTrainingJob": ["kms:GenerateDataKeyWithoutPlainText"]}},
     "not a grant its operation needs"),
    ({"needs": {**SAGEMAKER_KEY_NEEDS, "CreateDomain": ["kms:Sign"]}}, "kms:Sign"),
])
def test_a_sagemaker_source_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        sagemaker_forwarded(**changed)


BEDROCK_KEY_REFERENCE = [
    {"Name": "bedrock", "Operations": []},
    {"Name": "kms", "Actions": [key_action("CreateGrant", "kms:GrantOperations"),
                                key_action("Decrypt", "kms:EncryptionContext:${EncryptionContextKey}"),
                                key_action("DescribeKey", "kms:RequestAlias")]}]
BEDROCK_CREATORS, BEDROCK_USERS = ["kms:Decrypt", "kms:DescribeKey", "kms:CreateGrant"], ["kms:Decrypt"]
BEDROCK_KEY_SOURCE = {"creators": {"actions": BEDROCK_CREATORS}, "users": {"actions": BEDROCK_USERS}}
BEDROCK_VIA = {"Amazon Bedrock Model Copy": "bedrock.AWS_region.amazonaws.com"}


def bedrock_model(endpoint="bedrock", asked=("CreateGuardrail", "UpdateGuardrail", "CreateAutomatedReasoningPolicy"),
                  told=("GetGuardrail",)):
    names = {*asked, *told, "CreateGuardrail", "UpdateGuardrail", "GetGuardrail", "CreateGuardrailVersion",
             "ListTagsForResource"}
    return {"metadata": {"endpointPrefix": endpoint},
            "operations": {name: {"input": {"shape": "Key" if name in asked else "Other"},
                                  "output": {"shape": "KeyArn" if name in told else "Other"}} for name in names},
            "shapes": {"Key": {"members": {"kmsKeyId": {"shape": "String"}}}, "Other": {"members": {}}, "String": {},
                       "KeyArn": {"members": {"kmsKeyArn": {"shape": "String"}}}}}


def guardrail_runtime(applying=("ApplyGuardrail",)):
    names = {"guardrailIdentifier": {"shape": "String"}}
    return {"operations": {name: {"input": {"shape": "Named" if name in applying else "Naming"}}
                           for name in (*applying, "Converse")},
            "shapes": {"Named": {"required": ["guardrailIdentifier"], "members": names}, "Naming": {"members": names},
                       "String": {}}}


def bedrock_handlers(create=BEDROCK_CREATORS, update=BEDROCK_CREATORS, read=BEDROCK_USERS,
                     version=("bedrock:CreateGuardrailVersion", "kms:CreateGrant")):
    return {"AWS::Bedrock::Guardrail": {"handlers": {
                "create": ["bedrock:CreateGuardrail", "bedrock:GetGuardrail", *create],
                "update": ["bedrock:UpdateGuardrail", "bedrock:GetGuardrail", *update],
                "read": ["bedrock:GetGuardrail", "bedrock:ListTagsForResource", *read]}},
            "AWS::Bedrock::GuardrailVersion": {"handlers": {"create": ["bedrock:GetGuardrail", *version]}}}


def bedrock_forwarded(documents=BEDROCK_KEY_REFERENCE, source=BEDROCK_KEY_SOURCE, via=None, model=None, runtime=None,
                      handlers=None):
    return r.bedrock_forwarded(documents, source, BEDROCK_VIA if via is None else via, model or bedrock_model(),
                               runtime or guardrail_runtime(), handlers or bedrock_handlers())


def test_a_guardrail_operation_needs_what_the_guide_and_its_handler_have_it_need_on_the_key():
    found = bedrock_forwarded()["bedrock"]
    assert {name: [use["action"] for use in uses] for name, uses in found.items()} == {
        "ApplyGuardrail": BEDROCK_USERS, "CreateGuardrail": BEDROCK_CREATORS, "CreateGuardrailVersion":
        ["kms:CreateGrant"], "GetGuardrail": BEDROCK_USERS, "UpdateGuardrail": BEDROCK_CREATORS}
    assert found["GetGuardrail"] == [{"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService",
                                      "endpoint": "bedrock", "undocumented": ["kms:EncryptionContext:*"]}]
    assert found["CreateGuardrail"][2] == {"action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService",
                                           "endpoint": "bedrock", "request": dict.fromkeys(
                                               [*r.UNDOCUMENTED_GRANT, "Operations"])}
    # No source says which endpoint the runtime's request comes through.
    assert found["ApplyGuardrail"] == [{"action": "kms:Decrypt", "type": "key", "endpoint": "bedrock",
                                        "undocumented": ["kms:EncryptionContext:*", "kms:ViaService"]}]
    document = anchored()
    document["forwarded"] = {"bedrock": found}
    assert r.validate(document, []) == []
    assert bedrock_forwarded(BEDROCK_KEY_REFERENCE[1:]) == bedrock_forwarded(BEDROCK_KEY_REFERENCE[:1]) == {}


def test_the_vendored_table_holds_what_a_guardrail_operation_needs_on_the_key():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))["forwarded"]["bedrock"]
    assert {name: [use["action"].removeprefix("kms:") for use in uses] for name, uses in vendored.items()} == {
        "ApplyGuardrail": ["Decrypt"], "CreateGuardrail": ["Decrypt", "DescribeKey", "GenerateDataKey", "CreateGrant"],
        "CreateGuardrailVersion": ["CreateGrant", "Decrypt"], "GetGuardrail": ["Decrypt"],
        "UpdateGuardrail": ["Decrypt", "DescribeKey", "GenerateDataKey", "CreateGrant"]}
    assert {name for name, uses in vendored.items() for use in uses if "viaService" not in use} == {"ApplyGuardrail"}


def test_the_vendored_guardrail_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_bedrock_kms_permissions(tmp_path / "bedrock-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "gives no service the ViaService value of bedrock"),
    ({"model": bedrock_model(endpoint="models")}, "gives no service the ViaService value of models"),
    ({"model": bedrock_model(asked=("CreateGuardrail",))}, "not an operation each"),
    ({"model": bedrock_model(told=())}, "not an operation each"),
    ({"runtime": guardrail_runtime(applying=())}, "not an operation each"),
    ({"runtime": guardrail_runtime(applying=("ApplyGuardrail", "InvokeGuardrailChecks"))}, "not an operation each"),
    ({"handlers": bedrock_handlers(version=("kms:CreateGrant",))}, "not an operation each"),
    ({"handlers": bedrock_handlers(create=BEDROCK_CREATORS[1:])}, "need something else"),
    ({"handlers": bedrock_handlers(update=[*BEDROCK_CREATORS, "kms:Encrypt"])}, "need something else"),
    ({"handlers": bedrock_handlers(read=())}, "need something else"),
    ({"handlers": bedrock_handlers(version=("bedrock:CreateGuardrailVersion",))}, "need something else"),
    ({"handlers": bedrock_handlers(version=("bedrock:CreateGuardrailVersion", "kms:Encrypt"))}, "need something else"),
    ({"source": {**BEDROCK_KEY_SOURCE, "users": {"actions": ["kms:Encrypt"]}}}, "need something else"),
    ({"documents": [BEDROCK_KEY_REFERENCE[0], {"Name": "kms", "Actions": BEDROCK_KEY_REFERENCE[1]["Actions"][1:]}]},
     "does not give a key alone"),
])
def test_a_guardrails_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        bedrock_forwarded(**changed)


MSK_REFERENCE = [
    {"Name": "kafka", "Operations": [{"Name": name} for name in ("CreateCluster", "CreateClusterV2",
                                                                 "DescribeCluster")]},
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantIsForAWSResource", "kms:GrantOperations", "kms:ViaService"]},
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:RequestAlias", "kms:ViaService"]}]}]
MSK_VIA = {"Amazon Managed Streaming for Apache Kafka (Amazon MSK)": "kafka.AWS_region.amazonaws.com"}
# botocore's model of MSK, whose second create holds the key a level deeper.
MSK_KEY_MODEL = {"metadata": {"endpointPrefix": "kafka"},
             "operations": {"CreateCluster": {"input": {"shape": "Provisioned"}},
                            "CreateClusterV2": {"input": {"shape": "V2"}}, "DescribeCluster": {}},
             "shapes": {"V2": {"type": "structure", "members": {"Provisioned": {"shape": "Provisioned"}}},
                        "Provisioned": {"type": "structure", "members": {"EncryptionInfo": {"shape": "AtRest"}}},
                        "AtRest": {"type": "structure", "members": {"DataVolumeKMSKeyId": {"shape": "Text"}}},
                        "Text": {"type": "string"}}}


def msk_handlers(create=("kafka:CreateClusterV2", "kms:CreateGrant", "kms:DescribeKey"),
                 update=("kms:DescribeKey", "kms:CreateGrant")):
    return {"AWS::MSK::Cluster": {"handlers": {"create": list(create), "update": list(update)}}}


def msk_policy(actions=("kms:DescribeKey", "kms:CreateGrant"), **changed):
    return {"AmazonMSKFullAccess": {"Statement": [
        {"Effect": "Allow", "Action": list(actions), "Resource": "*", **changed}]}}


def handler_keys_forwarded(documents=MSK_REFERENCE, via=None, policies=None, handlers=None, model=None):
    return r.handler_keys_forwarded(documents, MSK_VIA if via is None else via,
                                    msk_policy() if policies is None else policies, {}, handlers or msk_handlers(),
                                    lambda name: {"kafka": model or MSK_KEY_MODEL}[name])


CACHE_KEY_REFERENCE = [
    {"Name": "elasticache", "Operations": [{"Name": name} for name in ("CreateServerlessCache", "CreateUser")]},
    MSK_REFERENCE[1]]
CACHE_VIA = {"Amazon ElastiCache": r.BOTH_VIA_SERVICES
             + "elasticache.AWS_region.amazonaws.com dax.AWS_region.amazonaws.com"}
CACHE_GUIDE = {"grants": {"cache": "Encrypting an ElastiCache cache using KMS key requires one grant per cache."},
               "viaService": {"endpoints": ["elasticache", "dax"]}}
CACHE_MODEL = {"metadata": {"endpointPrefix": "elasticache"},
               "operations": {"CreateServerlessCache": {"input": {"shape": "Create"}}, "CreateUser": {}},
               "shapes": {"Create": {"type": "structure", "members": {"KmsKeyId": {"shape": "Text"}}},
                          "Text": {"type": "string"}}}


def cache_handlers(group=("kms:Decrypt", "kms:CreateGrant", "kms:DescribeKey"), cache=("kms:DescribeKey",
                                                                                       "kms:CreateGrant")):
    """AWS's create handlers of ElastiCache's types, of which the one of a replication group needs more."""
    kinds = r.HANDLER_KEYS["elasticache"]["types"]
    return {kind: {"handlers": {"create": list(cache if at else group)}} for at, kind in enumerate(kinds)}


def cache_keys_forwarded(via=CACHE_VIA, guide=None, handlers=None, policies=None):
    policies = policies or {"AmazonElastiCacheFullAccess": msk_policy(("kms:DescribeKey",))["AmazonMSKFullAccess"]}
    return r.handler_keys_forwarded(CACHE_KEY_REFERENCE, via, policies,
                                    {"elasticache": CACHE_GUIDE if guide is None else guide},
                                    handlers or cache_handlers(), {"elasticache": CACHE_MODEL}.__getitem__)


def test_a_cache_needs_what_every_handler_does_for_a_key_through_either_endpoint():
    found = cache_keys_forwarded()
    assert list(found["elasticache"]) == ["CreateServerlessCache"]
    uses = found["elasticache"]["CreateServerlessCache"]
    # Not what the handler of a replication group alone needs.
    assert [(use["action"], use["endpoint"]) for use in uses] == [
        ("kms:CreateGrant", "elasticache"), ("kms:DescribeKey", "elasticache"),
        ("kms:CreateGrant", "dax"), ("kms:DescribeKey", "dax")]
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"Amazon ElastiCache": "elasticache.AWS_region.amazonaws.com"}}, "or its own guide another"),
    ({"via": {"Amazon ElastiCache": CACHE_VIA["Amazon ElastiCache"].replace("both", "one of the")}},
     "not the endpoint of its operations"),
    ({"guide": {**CACHE_GUIDE, "viaService": {"endpoints": ["elasticache"]}}}, "or its own guide another"),
    ({"guide": {"viaService": CACHE_GUIDE["viaService"]}}, r"need \['kms:CreateGrant'\]"),
    ({"handlers": cache_handlers(cache=("kms:Encrypt",))}, "don't share what a key needs"),
    ({"policies": msk_policy()}, r"need \['kms:DescribeKey'\]"),
])
def test_a_guide_of_elasticache_that_does_not_bear_out_its_handlers_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        cache_keys_forwarded(**changed)


def test_the_vendored_elasticache_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_elasticache_kms_permissions(tmp_path / "elasticache-kms-permissions.json")


def test_a_request_giving_an_msk_cluster_its_key_needs_what_the_handlers_do():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "kafka"}
    uses = [{"action": "kms:CreateGrant", **use, "request": dict.fromkeys((*r.UNDOCUMENTED_GRANT, "Operations"))},
            {"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]}]
    found = handler_keys_forwarded()
    # Not an operation that names no key.
    assert found == {"kafka": {"CreateCluster": uses, "CreateClusterV2": uses}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert handler_keys_forwarded(MSK_REFERENCE[1:]) == handler_keys_forwarded(MSK_REFERENCE[:1]) == {}


def test_the_vendored_handlers_and_policies_give_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]
    for namespace in r.HANDLER_KEYS:
        uses = next(iter(vendored[namespace].values()))
        kms = {"Name": "kms", "Actions": [
            {"Name": use["action"].split(":")[1], "Resources": [{"Name": "key"}],
             "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *use.get("undocumented", [])]}
            for use in uses]}
        reference = {"Name": namespace, "Operations": [
            {"Name": name} for name in r._botocore_model(namespace)["operations"]]}
        found = r.handler_keys_forwarded([reference, kms], r.load_via_services(), r.load_managed_policy_documents(),
                                         {"elasticache": r.load_elasticache_kms_permissions()})
        assert found == {namespace: vendored[namespace]}


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {next(iter(MSK_VIA)): "msk.AWS_region.amazonaws.com"}}, "not the endpoint of its operations"),
    ({"handlers": msk_handlers(update=("kms:DescribeKey",))}, "don't share what a key needs"),
    ({"handlers": msk_handlers(("kafka:CreateCluster",), ())}, "don't share what a key needs"),
    ({"policies": {}}, "does not allow on any key"),
    ({"policies": msk_policy(("kms:DescribeKey",))}, r"need \['kms:CreateGrant'\]"),
    ({"policies": msk_policy(Effect="Deny")}, "does not allow on any key"),
    ({"policies": msk_policy(Resource="arn:aws:kms:*:*:key/one")}, "does not allow on any key"),
    ({"policies": msk_policy(Condition={"Bool": {"kms:GrantIsForAWSResource": "true"}})}, "does not allow on any key"),
    ({"documents": [MSK_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "does not give a key alone"),
    ({"model": {**MSK_KEY_MODEL, "operations": {}}}, "no operation of kafka names a DataVolumeKMSKeyId"),
])
def test_handlers_the_generator_cannot_read_fail_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        handler_keys_forwarded(**changed)


# The EventBridge user guide on the key of a pipe, as tools/aws/fetch_pipes_kms_permissions.py copies it.
PIPES_KEY_SOURCE = {"required": {"actions": ["kms:DescribeKey", "kms:Decrypt"]}, "role": "pipe-execution-role",
                    "context": {"key": "aws:pipe:arn", "service": "pipes", "resource": "pipe",
                                "actions": ["kms:Decrypt"]}}
PIPES_KEY_REFERENCE = [
    {**service("pipes", {"CreatePipe": ["pipes:CreatePipe"]}), "Resources": [{"Name": "pipe", "ARNFormats": [
        "arn:${Partition}:pipes:${Region}:${Account}:pipe/${Name}"]}]}, DSQL_KEY_REFERENCE[1]]


def role_keys(documents=PIPES_KEY_REFERENCE, source=PIPES_KEY_SOURCE):
    return r.role_keys(documents, source, {"metadata": {"endpointPrefix": "pipes"}})


def test_the_role_of_a_pipe_needs_what_the_guide_requires_on_its_key():
    found = role_keys()
    assert found == {"pipes": {"pipe": [
        {"action": "kms:DescribeKey", "type": "key", "endpoint": "pipes",
         "undocumented": ["kms:RequestAlias", "kms:ViaService"]},
        {"action": "kms:Decrypt", "type": "key", "endpoint": "pipes",
         "context": {"member": "EncryptionContext", "pairs": {"aws:pipe:arn": "arn"}},
         "undocumented": ["kms:EncryptionAlgorithm", "kms:ViaService"]}]}}
    document = anchored()
    document["roleKeys"] = found
    assert r.validate(document, []) == []
    del found["pipes"]["pipe"][0]["type"]
    assert r.validate(document, []) != []
    assert role_keys(PIPES_KEY_REFERENCE[1:]) == role_keys(PIPES_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_pipes_gives_the_vendored_requests():
    vendored = {"pipes": json.loads(r.OUTPUT.read_text())["roleKeys"]["pipes"]}
    context = ["kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys"]
    kms = {"Name": "kms", "Actions": [
        {"Name": use["action"].split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", *context * ("context" in use), *use["undocumented"]]}
        for use in vendored["pipes"]["pipe"]]}
    assert r.role_keys([PIPES_KEY_REFERENCE[0], kms], r.load_pipes_kms_permissions()) == vendored


def test_the_vendored_pipes_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_pipes_kms_permissions(tmp_path / "pipes-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"source": {**PIPES_KEY_SOURCE, "context": {**PIPES_KEY_SOURCE["context"], "service": "events"}}},
     "no resource the Service Reference gives Pipes"),
    ({"source": {**PIPES_KEY_SOURCE, "context": {**PIPES_KEY_SOURCE["context"], "resource": "rule"}}},
     "no resource the Service Reference gives Pipes"),
    ({"source": {**PIPES_KEY_SOURCE, "context": {**PIPES_KEY_SOURCE["context"], "actions": ["kms:DescribeKey"]}}},
     "gives no condition key on the encryption context"),
    ({"documents": [PIPES_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "does not give a key alone"),
])
def test_a_pipes_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        role_keys(**changed)


# The AWS Backup developer guide on the key of a vault, as tools/aws/fetch_backup_kms_permissions.py copies it.
BACKUP_VIA = {"AWS Backup": "backup.AWS_region.amazonaws.com"}
BACKUP_KEY_SOURCE = {
    "vault": {"operation": "CreateBackupVault",
              "actions": ["backup:CreateBackupVault", "backup-storage:MountCapsule", "kms:CreateGrant", "kms:Decrypt",
                          "kms:RetireGrant"]},
    "airGapped": {"actions": ["kms:DescribeKey"], "viaService": "backup.*.amazonaws.com"},
    "grant": {"condition": {"ForAnyValue:StringEquals": {"kms:EncryptionContextKeys": "aws:backup:backup-vault"}}}}
BACKUP_POLICIES = {"AWSBackupFullAccess": {"Statement": [
    {"Action": ["kms:DescribeKey"]},
    {"Action": ["kms:CreateGrant"], "Condition": BACKUP_KEY_SOURCE["grant"]["condition"]}]}}
BACKUP_KEY_REFERENCE = [
    service("backup", {name: [f"backup:{name}"] for name in (
        "CreateBackupVault", "CreateLogicallyAirGappedBackupVault", "CreateBackupPlan")}),
    {"Name": "kms", "Actions": [
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantOperations", "kms:ViaService"]},
        {"Name": "Decrypt", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionAlgorithm", "kms:ViaService"]},
        {"Name": "DescribeKey", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:RequestAlias", "kms:ViaService"]}]}]
BACKUP_KEY_MODEL = {
    "metadata": {"endpointPrefix": "backup"},
    "operations": {name: {"input": {"shape": name}} for name in (
        "CreateBackupVault", "CreateLogicallyAirGappedBackupVault", "CreateBackupPlan")},
    "shapes": {"CreateBackupVault": {"type": "structure", "members": {"EncryptionKeyArn": {"shape": "Key"}}},
               "CreateLogicallyAirGappedBackupVault": {"type": "structure", "members": {
                   "EncryptionKeyArn": {"shape": "Key"}}},
               "CreateBackupPlan": {"type": "structure", "members": {"BackupPlanName": {"shape": "Key"}}},
               "Key": {"type": "string"}}}


def backup_forwarded(documents=BACKUP_KEY_REFERENCE, source=BACKUP_KEY_SOURCE, via=None, policies=None, model=None):
    return r.backup_forwarded(documents, source, BACKUP_VIA if via is None else via,
                              BACKUP_POLICIES if policies is None else policies, model or BACKUP_KEY_MODEL)


def test_a_request_making_a_backup_vault_needs_what_the_guide_lists_on_its_key():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "backup"}
    found = backup_forwarded()
    # Not the actions of the row that are no AWS KMS action, nor the one that retires a grant, nor an operation that
    # names no key. The grant's context has the key both policies name, and what it holds is no page's.
    assert found == {"backup": {
        "CreateBackupVault": [
            {"action": "kms:CreateGrant", **use, "context": {
                "member": "Constraints.EncryptionContextSubset", "pairs": {"aws:backup:backup-vault": "undocumented"}},
             "undocumented": ["kms:EncryptionContext:*", "kms:GrantConstraintSourceArn", "kms:GrantConstraintType"],
             "request": {"GranteePrincipal": None, "GranteeServicePrincipal": None, "RetiringPrincipal": None,
                         "RetiringServicePrincipal": None, "Operations": None}},
            {"action": "kms:Decrypt", **use, "undocumented": ["kms:EncryptionAlgorithm"]}],
        "CreateLogicallyAirGappedBackupVault": [
            {"action": "kms:DescribeKey", **use, "undocumented": ["kms:RequestAlias"]}]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert backup_forwarded(BACKUP_KEY_REFERENCE[1:]) == {}


BACKUP_VAULT_SOURCE = {"_source": {"pages": ["the guide's page"]}, **BACKUP_KEY_SOURCE}
BACKUP_STORAGE = service("backup-storage", {}, ["MountCapsule", "Mount"])


def test_a_backup_vault_needs_the_other_action_the_guide_lists_for_it():
    documents = [*BACKUP_KEY_REFERENCE, BACKUP_STORAGE]
    needed = {"always": True, "anyResource": True, "keys": {}, "callerPolicyWhenChained": False}
    found = r.backup_vault_companions(documents, BACKUP_VAULT_SOURCE)
    # Not the row's own action, nor those on the key, which are asked as the caller's requests to AWS KMS.
    assert found == {"backup": {"CreateBackupVault": [{"action": "backup-storage:MountCapsule", **needed}]}}
    document = anchored()
    document["companions"] = found
    assert r.validate(document, []) == []
    assert r.companions(documents, None, None, vaults=BACKUP_VAULT_SOURCE)["backup"] == found["backup"]
    assert r.backup_vault_companions(documents, None) == r.backup_vault_companions([BACKUP_STORAGE],
                                                                                   BACKUP_VAULT_SOURCE) == {}

    both = {"operation": "CreateBackupVault",
            "actions": [*BACKUP_KEY_SOURCE["vault"]["actions"], "backup-storage:Mount"]}
    assert [each["action"] for each in r.backup_vault_companions(
        documents, {**BACKUP_VAULT_SOURCE, "vault": both})["backup"]["CreateBackupVault"]] == [
        "backup-storage:Mount", "backup-storage:MountCapsule"]


def test_the_vendored_guide_gives_a_backup_vaults_vendored_companions():
    assert r.backup_vault_companions([BACKUP_KEY_REFERENCE[0], BACKUP_STORAGE], r.load_backup_kms_permissions()) == {
        "backup": json.loads(r.OUTPUT.read_text())["companions"]["backup"]}


@pytest.mark.parametrize("actions, storage, message", [
    (["backup:CreateBackupVault", "kms:Decrypt"], BACKUP_STORAGE, "not its own action and one of what"),
    (["backup-storage:MountCapsule"], BACKUP_STORAGE, "not its own action and one of what"),
    (["backup:CreateBackupVault", "backup:TagResource", "backup-storage:MountCapsule"], BACKUP_STORAGE,
     "not its own action and one of what"),
    (["backup:CreateBackupVault", "backup-storage:Other"], BACKUP_STORAGE, "does not list"),
    (["backup:CreateBackupVault", "backup-storage:MountCapsule"], service("backup-gateway", {}), "does not list"),
    (["backup:CreateBackupVault", "backup-storage:MountCapsule"],
     {"Name": "backup-storage", "Actions": [{"Name": "MountCapsule", "Resources": [{"Name": "capsule"}]}]},
     "a resource type or a condition key"),
    (["backup:CreateBackupVault", "backup-storage:MountCapsule"],
     {"Name": "backup-storage", "Actions": [{"Name": "MountCapsule", "ActionConditionKeys": ["backup-storage:Kind"]}]},
     "a resource type or a condition key"),
])
def test_a_backup_vault_whose_other_action_cannot_be_read_fails_the_generation(actions, storage, message):
    source = {**BACKUP_VAULT_SOURCE, "vault": {"operation": "CreateBackupVault", "actions": actions}}
    with pytest.raises(ValueError, match=message):
        r.backup_vault_companions([BACKUP_KEY_REFERENCE[0], storage], source)


def test_the_vendored_source_of_backup_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["backup"]
    keys = {use["action"]: use.get("undocumented", []) for uses in vendored.values() for use in uses}
    kms = {"Name": "kms", "Actions": [
        {"Name": action.split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", *(key.replace("*", "${Key}") for key in named)]}
        for action, named in keys.items()]}
    reference = [service("backup", {name: [f"backup:{name}"] for name in vendored}), kms]
    assert r.backup_forwarded(reference, r.load_backup_kms_permissions(), r.load_via_services(),
                              r.load_managed_policy_documents())["backup"] == vendored


def test_the_vendored_backup_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_backup_kms_permissions(tmp_path / "backup-kms-permissions.json")


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"AWS Backup": "backup-storage.AWS_region.amazonaws.com"}}, "not the endpoint of its operations"),
    ({"source": {**BACKUP_KEY_SOURCE, "airGapped": {"actions": ["kms:DescribeKey"], "viaService": "x"}}}, "another, x"),
    ({"source": {**BACKUP_KEY_SOURCE, "airGapped": {**BACKUP_KEY_SOURCE["airGapped"], "actions": []}}},
     "asks nothing for one"),
    ({"source": {**BACKUP_KEY_SOURCE, "vault": {"operation": "CreateBackupPlan", "actions": ["kms:Decrypt"]}}},
     "'CreateBackupPlan'"),
    ({"documents": [BACKUP_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "key alone"),
    ({"documents": [service("backup", {"CreateBackupVault": ["backup:CreateBackupVault"]}), BACKUP_KEY_REFERENCE[1]]},
     "'CreateLogicallyAirGappedBackupVault'"),
    ({"model": {**BACKUP_KEY_MODEL, "operations": {}}}, "gives .* no EncryptionKeyArn"),
    ({"policies": {}}, "not both with one key"),
    ({"policies": {"AWSBackupFullAccess": {"Statement": [{"Action": ["kms:CreateGrant"]}]}}}, "not both with one key"),
    ({"source": {**BACKUP_KEY_SOURCE, "grant": {"condition": {}}}}, "not both with one key"),
])
def test_a_backup_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        backup_forwarded(**changed)


# The S3 user guide on the key of a vector bucket or index, as tools/aws/fetch_s3vectors_kms_permissions.py copies it.
VECTORS_CONTEXT = ["aws:s3vectors:arn", "aws:s3vectors:resource-id"]
VECTORS_PRINCIPAL = "indexing.s3vectors.amazonaws.com"
VECTORS_KEY_SOURCE = {
    "indexing": {"action": "kms:Decrypt", "principal": VECTORS_PRINCIPAL},
    "vectors": {"action": "kms:Decrypt", "operations": ["PutVectors", "ListVectors"]},
    "bucket": {"action": "kms:GenerateDataKey"},
    "service": {"principal": VECTORS_PRINCIPAL, "actions": ["kms:Decrypt"], "contextKeys": VECTORS_CONTEXT},
    "application": {"actions": ["kms:Decrypt", "kms:GenerateDataKey"], "contextKeys": VECTORS_CONTEXT,
                    "viaService": "s3vectors.aws-region.amazonaws.com"}}
VECTORS_KEY_REFERENCE = [
    service("s3vectors", {name: [f"s3vectors:{name}"] for name in (
        "CreateIndex", "CreateVectorBucket", "GetIndex", "ListVectors", "PutVectors")}),
    {"Name": "kms", "Actions": [
        {"Name": name, "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionAlgorithm",
                                 "kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys",
                                 "kms:ViaService"]} for name in ("Decrypt", "GenerateDataKey")]}]
VECTORS_KEY_MODEL = {
    "metadata": {"endpointPrefix": "s3vectors"},
    "operations": {name: {"input": {"shape": name}} for name in (
        "CreateIndex", "CreateVectorBucket", "GetIndex", "ListVectors", "PutVectors")},
    "shapes": {**{name: {"type": "structure", "members": {"encryptionConfiguration": {"shape": "Encryption"}}}
                  for name in ("CreateIndex", "CreateVectorBucket")},
               **{name: {"type": "structure", "members": {"indexName": {"shape": "Key"}}}
                  for name in ("GetIndex", "ListVectors", "PutVectors")},
               "Encryption": {"type": "structure", "members": {"kmsKeyArn": {"shape": "Key"}}},
               "Key": {"type": "string"}}}
VECTORS_HANDLERS = {
    "AWS::S3Vectors::Index": {"handlers": {"create": [
        "s3vectors:CreateIndex", "s3vectors:GetIndex", "kms:GenerateDataKey", "kms:Decrypt"]}},
    "AWS::S3Vectors::VectorBucket": {"handlers": {"create": ["s3vectors:CreateVectorBucket", "kms:GenerateDataKey"]}},
    "AWS::S3Vectors::VectorBucketPolicy": {"handlers": {"create": ["s3vectors:PutVectorBucketPolicy"]}},
    "AWS::S3::Bucket": {"handlers": {"create": ["s3:CreateBucket", "kms:Encrypt"]}}}


def s3vectors_forwarded(documents=VECTORS_KEY_REFERENCE, source=VECTORS_KEY_SOURCE, model=None, handlers=None):
    return r.s3vectors_forwarded(documents, source, model or VECTORS_KEY_MODEL, handlers or VECTORS_HANDLERS)


def test_vectors_and_what_makes_a_bucket_or_an_index_need_what_the_s3_guide_and_the_create_handlers_give():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "s3vectors",
           "context": {"member": "EncryptionContext", "pairs": dict.fromkeys(VECTORS_CONTEXT, "undocumented")},
           "undocumented": ["kms:EncryptionAlgorithm", "kms:EncryptionContext:*"]}
    decrypt, generate = {"action": "kms:Decrypt", **use}, {"action": "kms:GenerateDataKey", **use}
    found = s3vectors_forwarded()
    # Not an operation the guide's list doesn't name that names no key either.
    assert found == {"s3vectors": {"CreateIndex": [generate, decrypt], "CreateVectorBucket": [generate],
                                   "ListVectors": [decrypt], "PutVectors": [decrypt]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert s3vectors_forwarded(VECTORS_KEY_REFERENCE[1:]) == s3vectors_forwarded(VECTORS_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_s3_vectors_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["s3vectors"]
    keys = {use["action"]: use.get("undocumented", []) for uses in vendored.values() for use in uses}
    kms = {"Name": "kms", "Actions": [
        {"Name": action.split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService", "kms:EncryptionContextKeys",
                                 *(key.replace("*", "${Key}") for key in named)]} for action, named in keys.items()]}
    reference = [service("s3vectors", {name: [f"s3vectors:{name}"] for name in vendored}), kms]
    assert r.s3vectors_forwarded(reference, r.load_s3vectors_kms_permissions())["s3vectors"] == vendored


def test_the_vendored_s3_vectors_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_s3vectors_kms_permissions(tmp_path / "s3vectors-kms-permissions.json")


def vectors_source(name, **changed):
    return {"source": {**VECTORS_KEY_SOURCE, name: {**VECTORS_KEY_SOURCE[name], **changed}}}


@pytest.mark.parametrize("changed, message", [
    (vectors_source("application", viaService="s3.aws-region.amazonaws.com"), "not its endpoint in the Region"),
    (vectors_source("application", contextKeys=["aws:s3:arn"]), "does not allow"),
    (vectors_source("application", actions=["kms:Decrypt"]), "does not allow"),
    (vectors_source("service", principal="s3vectors.amazonaws.com"), "does not allow"),
    (vectors_source("service", actions=["kms:DescribeKey"]), "does not allow"),
    (vectors_source("vectors", operations=["PutVectors", "ExportVectors"]), "not listed"),
    ({"documents": [service("s3vectors", {"PutVectors": [], "ListVectors": []}), VECTORS_KEY_REFERENCE[1]]},
     "one is not made by a handler"),
    ({"documents": [VECTORS_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "a key alone"),
    ({"handlers": {**VECTORS_HANDLERS, "AWS::S3Vectors::Index": {"handlers": {"create": ["s3vectors:CreateIndex"]}}}},
     "AWS::S3Vectors::Index does not need kms:GenerateDataKey"),
    ({"handlers": {"AWS::S3Vectors::Index": VECTORS_HANDLERS["AWS::S3Vectors::Index"]}}, "not made by a handler"),
])
def test_an_s3_guide_on_vectors_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        s3vectors_forwarded(**changed)


# The Firehose developer guide on the key of a delivery stream, as tools/aws/fetch_firehose_kms_permissions.py copies
# it.
FIREHOSE_KEY_SOURCE = {
    "records": {"actions": ["kms:GenerateDataKey", "kms:Decrypt"], "operations": ["PutRecord", "PutRecordBatch"]},
    "encryption": {"actions": ["kms:CreateGrant"],
                   "operations": ["CreateDeliveryStream", "StartDeliveryStreamEncryption"]}}
FIREHOSE_VIA = {"Amazon Data Firehose": "firehose.AWS_region.amazonaws.com"}
FIREHOSE_OPERATIONS = ("CreateDeliveryStream", "DescribeDeliveryStream", "PutRecord", "PutRecordBatch",
                       "StartDeliveryStreamEncryption")
FIREHOSE_KEY_REFERENCE = [
    service("firehose", {name: [f"firehose:{name}"] for name in FIREHOSE_OPERATIONS}),
    {"Name": "kms", "Actions": [
        *({"Name": name, "Resources": [{"Name": "key"}],
           "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionContext:${EncryptionContextKey}",
                                   "kms:EncryptionContextKeys", "kms:ViaService"]}
          for name in ("Decrypt", "GenerateDataKey")),
        {"Name": "CreateGrant", "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:GrantOperations", "kms:ViaService"]}]}]
FIREHOSE_KEY_MODEL = {
    "metadata": {"endpointPrefix": "firehose"},
    "operations": {name: {"input": {"shape": "Encrypting" if name in FIREHOSE_KEY_SOURCE["encryption"]["operations"]
                                    else "Named"},
                          "errors": [] if name == "DescribeDeliveryStream" else [
                              {"shape": "InvalidArgumentException"}, {"shape": "InvalidKMSResourceException"}]}
                   for name in FIREHOSE_OPERATIONS},
    "shapes": {"Encrypting": {"type": "structure", "members": {"Name": {"shape": "Text"},
                                                               "Input": {"shape": "EncryptionInput"}}},
               "Named": {"type": "structure", "members": {"Name": {"shape": "Text"}}},
               "EncryptionInput": {"type": "structure", "members": {"KeyARN": {"shape": "Text"}}},
               "Text": {"type": "string"}}}


def firehose_forwarded(documents=FIREHOSE_KEY_REFERENCE, source=FIREHOSE_KEY_SOURCE, via=None, model=None):
    return r.firehose_forwarded(documents, source, FIREHOSE_VIA if via is None else via, model or FIREHOSE_KEY_MODEL)


def test_records_and_the_encryption_of_a_stream_need_what_the_firehose_guide_gives_them():
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "firehose"}
    unsaid = {"undocumented": ["kms:EncryptionContext:*", "kms:EncryptionContextKeys"]}
    records = [{"action": action, **use, **unsaid} for action in ("kms:GenerateDataKey", "kms:Decrypt")]
    grant = [{"action": "kms:CreateGrant", **use, "request": dict.fromkeys(
        ("GranteePrincipal", "GranteeServicePrincipal", "RetiringPrincipal", "RetiringServicePrincipal", "Constraints",
         "Operations"))}]
    found = firehose_forwarded()
    assert found == {"firehose": {"CreateDeliveryStream": grant, "PutRecord": records, "PutRecordBatch": records,
                                  "StartDeliveryStreamEncryption": grant}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert firehose_forwarded(FIREHOSE_KEY_REFERENCE[1:]) == firehose_forwarded(FIREHOSE_KEY_REFERENCE[:1]) == {}


def test_the_vendored_source_of_firehose_gives_the_vendored_requests():
    vendored = json.loads(r.OUTPUT.read_text())["forwarded"]["firehose"]
    keys = {use["action"]: use.get("undocumented", []) for uses in vendored.values() for use in uses}
    kms = {"Name": "kms", "Actions": [
        {"Name": action.split(":")[1], "Resources": [{"Name": "key"}],
         "ActionConditionKeys": ["kms:CallerAccount", "kms:ViaService",
                                 *(key.replace("*", "${Key}") for key in named)]} for action, named in keys.items()]}
    reference = [service("firehose", {name: [f"firehose:{name}"] for name in vendored}), kms]
    assert r.firehose_forwarded(reference, r.load_firehose_kms_permissions(),
                                r.load_via_services())["firehose"] == vendored


def test_the_vendored_firehose_key_source_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_firehose_kms_permissions(tmp_path / "firehose-kms-permissions.json")


def firehose_source(name, **changed):
    return {"source": {**FIREHOSE_KEY_SOURCE, name: {**FIREHOSE_KEY_SOURCE[name], **changed}}}


@pytest.mark.parametrize("changed, message", [
    ({"via": {}}, "not the endpoint of its operations"),
    ({"via": {"Amazon Data Firehose": "kinesis.AWS_region.amazonaws.com"}}, "not the endpoint of its operations"),
    (firehose_source("encryption", operations=["StartDeliveryStreamEncryption"]), "naming a KeyARN"),
    (firehose_source("records", operations=["PutRecord", "PutRecords"]), "answering InvalidKMSResourceException"),
    (firehose_source("records", operations=["PutRecord", "DescribeDeliveryStream"]),
     "answering InvalidKMSResourceException"),
    ({"documents": [service("firehose", {"PutRecord": [], "PutRecordBatch": []}), FIREHOSE_KEY_REFERENCE[1]]},
     "naming a KeyARN"),
    ({"documents": [FIREHOSE_KEY_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "a key alone"),
])
def test_a_firehose_guide_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        firehose_forwarded(**changed)


# What botocore's model of AWS Glue says of the key of connection passwords, and the operations it says it of.
GLUE_PASSWORD_KEY = (
    "<p>An KMS key that is used to encrypt the connection password. </p> <p>If connection password protection is "
    "enabled, the caller of <code>CreateConnection</code> and <code>UpdateConnection</code> needs at least "
    "<code>kms:Encrypt</code> permission on the specified KMS key, to encrypt passwords before storing them in the "
    "Data Catalog. </p>")
GLUE_VIA = {"AWS Glue": "glue.AWS_region.amazonaws.com"}
GLUE_REFERENCE = [
    service("glue", {"CreateConnection": ["glue:CreateConnection"], "UpdateConnection": ["glue:UpdateConnection"]}),
    {"Name": "kms", "Actions": [
        {"Name": "Encrypt", "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}]}]


def glue_model(documentation=GLUE_PASSWORD_KEY, **changed):
    return {"metadata": {"endpointPrefix": "glue"},
            "operations": {"CreateConnection": {}, "UpdateConnection": {}},
            "shapes": {"ConnectionPasswordEncryption": {"members": {
                "ReturnConnectionPasswordEncrypted": {"shape": "Boolean"},
                "AwsKmsKeyId": {"shape": "NameString", "documentation": documentation}}},
                "NameString": {"type": "string"}}, **changed}


def test_a_connection_with_a_password_has_glue_encrypt_it_as_the_caller():
    found = r.glue_forwarded(GLUE_REFERENCE, GLUE_VIA, glue_model())
    use = {"action": "kms:Encrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "glue"}
    assert found == {"glue": {"CreateConnection": [use], "UpdateConnection": [use]}}
    document = anchored()
    document["forwarded"] = found
    assert r.validate(document, []) == []
    assert r.glue_forwarded(GLUE_REFERENCE[1:], GLUE_VIA, glue_model()) == {}


def test_the_pinned_model_of_glue_gives_the_vendored_requests():
    assert r.glue_forwarded(GLUE_REFERENCE, r.load_via_services())["glue"] == json.loads(
        r.OUTPUT.read_text())["forwarded"]["glue"]


@pytest.mark.parametrize("documents, via, model, message", [
    (GLUE_REFERENCE, {}, glue_model(), "not the glue endpoint"),
    (GLUE_REFERENCE, GLUE_VIA, glue_model("<p>The key of the connection password.</p>"), "of 0 members"),
    (GLUE_REFERENCE, GLUE_VIA, glue_model(shapes={name: {"members": {"Key": {
        "shape": "S", "documentation": GLUE_PASSWORD_KEY}}} for name in ("A", "B")}), "of 2 members"),
    (GLUE_REFERENCE, GLUE_VIA, glue_model(operations={"CreateConnection": {}}), "UpdateConnection"),
    ([service("glue", {"CreateConnection": []}), GLUE_REFERENCE[1]], GLUE_VIA, glue_model(), "UpdateConnection"),
    ([GLUE_REFERENCE[0], {"Name": "kms", "Actions": []}], GLUE_VIA, glue_model(), "key alone"),
])
def test_a_glue_model_the_generator_cannot_read_fails_rather_than_dropping_a_check(documents, via, model, message):
    with pytest.raises(ValueError, match=message):
        r.glue_forwarded(documents, via, model)


# What the EMR Serverless user guide says a job run's user needs of the keys the run names, as
# tools/aws/fetch_emr_serverless_kms_permissions.py copies it.
EMR_SERVERLESS_VIA = {"kms:ViaService": "emr-serverless.region.amazonaws.com", "kms:EncryptionContext:key": "value"}
EMR_SERVERLESS_LOGS = {
    "configurations": [{"configuration": "s3MonitoringConfiguration", "key": "encryptionKeyArn"}],
    "submitter": {"actions": ["kms:GenerateDataKey", "kms:Decrypt"], "conditions": []}}
EMR_SERVERLESS_DISKS = {
    "configurations": [{"configuration": "diskEncryptionConfiguration", "key": "encryptionKeyArn",
                        "context": "encryptionContext"}],
    "submitter": {"actions": ["kms:DescribeKey", "kms:Decrypt"],
                  "conditions": [{"actions": ["kms:Decrypt"], "keys": EMR_SERVERLESS_VIA}]}}
EMR_SERVERLESS_REFERENCE = [service("emr-serverless", {"StartJobRun": ["emr-serverless:StartJobRun"]}),
                            APS_REFERENCE[1]]


def emr_serverless_model(prefix="emr-serverless", operation="StartJobRun",
                         disk=("encryptionKeyArn", "encryptionContext")):
    def structure(**members):
        return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}
    return {"metadata": {"endpointPrefix": prefix},
            "operations": {operation: {"input": {"shape": "Run"}}, "GetJobRun": {"input": {"shape": "S"}},
                           "StartApplication": {"input": {"shape": "S"}}},
            "shapes": {"Run": structure(configurationOverrides="Overrides", name="S"),
                       "Overrides": structure(monitoringConfiguration="Monitoring", diskEncryptionConfiguration="Disk"),
                       "Monitoring": structure(s3MonitoringConfiguration="S3"),
                       "S3": structure(encryptionKeyArn="S"), "Disk": structure(**dict.fromkeys(disk, "S")),
                       "S": {"type": "string"}}}


def job_run_keys(*pages, documents=EMR_SERVERLESS_REFERENCE, model=None):
    return r.job_run_keys(documents, {"pages": list(pages) or [EMR_SERVERLESS_LOGS, EMR_SERVERLESS_DISKS]},
                          model or emr_serverless_model())


def test_a_job_runs_user_needs_what_the_page_of_each_configuration_naming_a_key_says():
    found = job_run_keys()
    use = {"type": "key", "viaService": "kms:ViaService", "endpoint": "emr-serverless"}
    assert found == {"emr-serverless": {
        # The one the key policy limits by the encryption context sends the configuration's own.
        "diskEncryptionConfiguration": [{"action": "kms:DescribeKey", **use}, {
            "action": "kms:Decrypt", **use, "context": {"member": "EncryptionContext", "provided": True}}],
        "s3MonitoringConfiguration": [{"action": "kms:GenerateDataKey", **use}, {"action": "kms:Decrypt", **use}]}}
    assert job_run_keys(documents=EMR_SERVERLESS_REFERENCE[1:]) == {}

    document = {**anchored(), "jobRunKeys": found}
    assert r.validate(document, []) == []
    # No other section's request may leave its context to the operation's caller.
    document["forwarded"] = {"emr-serverless": {"StartJobRun": found["emr-serverless"]["diskEncryptionConfiguration"]}}
    assert [each.split(" ", 1)[0] for each in r.validate(document, [])] == ["forwarded"]


def test_the_pinned_model_of_emr_serverless_gives_the_vendored_job_run_keys():
    documents = [EMR_SERVERLESS_REFERENCE[0], APS_REFERENCE[1]]
    found = r.job_run_keys(documents, r.load_emr_serverless_kms_permissions())
    assert found == json.loads(r.OUTPUT.read_text())["jobRunKeys"]


@pytest.mark.parametrize("pages, changed, message", [
    ([], {"model": emr_serverless_model(prefix="emr")}, "not by the emr endpoint"),
    ([], {"model": emr_serverless_model(operation="SubmitJobRun")}, r"submits a job run with \[\]"),
    ([], {"documents": [service("emr-serverless", {"GetJobRun": []}), APS_REFERENCE[1]]},
     "the Service Reference lists"),
    ([], {"documents": [EMR_SERVERLESS_REFERENCE[0], {"Name": "kms", "Actions": []}]}, "does not give a key alone"),
    ([], {"model": emr_serverless_model(disk=("encryptionKeyArn",))}, "StartJobRun does not take"),
    # A context no key policy limits an action by, and a limit where the configuration gives no context.
    ([{**EMR_SERVERLESS_DISKS, "submitter": EMR_SERVERLESS_LOGS["submitter"]}], {}, "does not limit alike"),
    ([{**EMR_SERVERLESS_LOGS, "submitter": EMR_SERVERLESS_DISKS["submitter"]}], {}, "does not limit alike"),
    ([{**EMR_SERVERLESS_DISKS, "submitter": {"actions": ["kms:Decrypt"], "conditions": [
        {"actions": ["kms:Decrypt"], "keys": {**EMR_SERVERLESS_VIA, "aws:SourceArn": "arn"}}]}}], {},
     "limits a submitting"),
])
def test_emr_serverless_pages_the_generator_cannot_read_fail_rather_than_dropping_a_check(pages, changed, message):
    with pytest.raises(ValueError, match=message):
        job_run_keys(*pages, **changed)


S3EXPRESS_PAGES = {
    "table": [{"operation": "PutObject", "endpoint": "Zonal", "action": "s3express:CreateSession",
               "crossAccount": True}],
    "permissions": [
        {"operation": "PutObject", "client": "s3", "action": "s3express:CreateSession", "says": "..."},
        {"operation": "CreateBucket", "client": "s3", "action": "s3express:CreateBucket", "says": "..."},
        {"operation": "CreateBucket", "client": "s3", "action": "s3express:TagResource", "element": "Tags",
         "says": "..."},
        {"operation": "DeleteBucketEncryption", "client": "s3", "action": "s3express:PutEncryptionConfiguration",
         "says": "..."}],
    "sameName": "When you use an action in a policy, you usually allow or deny access to the API operation with the "
                "same name.",
    "namesakes": {"s3express:CreateAccessPoint": ["s3control"]},
}
S3EXPRESS = service("s3express", {}, ["CreateSession", "CreateBucket", "TagResource", "PutEncryptionConfiguration",
                                      "CreateAccessPoint"])


def _vendored(document, pages, tmp_path):
    written = tmp_path / "s3express-permissions.json"
    written.write_text(json.dumps(pages), encoding="utf-8")
    return r.with_vendored_operations([document], {"s3express": written})


def test_a_namespace_listing_no_operation_takes_those_its_vendored_pages_pair_its_actions_with(tmp_path):
    [document] = _vendored(S3EXPRESS, S3EXPRESS_PAGES, tmp_path)

    listed = {operation["Name"]: ([each["Name"] for each in operation["AuthorizedActions"]],
                                  [sdk["Name"] for sdk in operation["SDK"]]) for operation in document["Operations"]}
    assert listed == {
        "CreateAccessPoint": (["CreateAccessPoint"], ["s3control"]),
        "CreateBucket": (["CreateBucket", "TagResource"], ["s3"]),
        "DeleteBucketEncryption": (["PutEncryptionConfiguration"], ["s3"]),
        "PutObject": (["CreateSession"], ["s3"]),
    }
    # Read as any namespace's: an operation authorized by one action of another name is that action.
    assert r.authorized_actions_from([document])["s3express"] == {
        "DeleteBucketEncryption": "s3express:PutEncryptionConfiguration", "PutObject": "s3express:CreateSession"}


@pytest.mark.parametrize("document, pages, message", [
    ({**S3EXPRESS, "Operations": [{"Name": "PutObject", "AuthorizedActions": []}]}, S3EXPRESS_PAGES,
     "now lists operations for s3express"),
    (S3EXPRESS, {**S3EXPRESS_PAGES, "namesakes": {"s3express:CreateAccessPoint": ["s3", "s3control"]}},
     "the operations pages of \\['s3', 's3control'\\]"),
    (S3EXPRESS, {**S3EXPRESS_PAGES, "sameName": None}, "no longer say an action is the operation of its name"),
    (S3EXPRESS, {**S3EXPRESS_PAGES, "table": [{**S3EXPRESS_PAGES["table"][0], "operation": "HeadBucket"}]},
     "the table gives HeadBucket s3express:CreateSession, which the pages pair with no client"),
    (service("s3express", {}, ["CreateSession"]), S3EXPRESS_PAGES, "which the namespace does not publish"),
])
def test_vendored_operations_the_generator_cannot_pair_fail_rather_than_dropping_a_check(document, pages, message,
                                                                                       tmp_path):
    with pytest.raises(ValueError, match=message):
        _vendored(document, pages, tmp_path)


API = "https://docs.aws.amazon.com/AmazonS3/latest/API/"
OBJECT_LAMBDA_PAGES = {
    "through": [{"sentence": "Making requests through Amazon S3 Object Lambda Access Points works the same as making "
                             "requests through other access points."}],
    "links": {"s3-object-lambda:GetObject": API + "API_GetObject.html",
              "s3-object-lambda:GetObjectVersion": API + "API_GetObject.html",
              "s3-object-lambda:ListBucketVersions": API + "API_ListObjectVersions.html",
              "s3-object-lambda:WriteGetObjectResponse": API + "API_WriteGetObjectResponse.html"},
}
OBJECT_LAMBDA = service("s3-object-lambda", {}, ["GetObject", "GetObjectVersion", "ListBucketVersions",
                                                 "WriteGetObjectResponse"])


def object_lambda_s3(**operations) -> dict:
    """An `s3` reference document whose operations list the actions given, each of the s3 client."""
    listed = operations or {"GetObject": ["s3:GetObject", "s3-object-lambda:GetObject"],
                            "HeadObject": ["s3:GetObject", "s3-object-lambda:GetObject"],
                            "ListObjectVersions": ["s3:ListBucketVersions"],
                            "WriteGetObjectResponse": []}
    document = service("s3", listed, ["GetObject", "ListBucketVersions"])
    for operation in document["Operations"]:
        operation["SDK"] = [{"Name": "s3", "Method": operation["Name"], "Package": "Boto3"}]
    return document


def _listed(documents, pages, tmp_path):
    written = tmp_path / "s3-object-lambda.json"
    written.write_text(json.dumps(pages), encoding="utf-8")
    return r.with_listed_operations(documents, {"s3-object-lambda": written})


def test_a_namespace_whose_requests_are_another_services_operations_takes_those_listed_and_linked(tmp_path):
    _, document = _listed([object_lambda_s3(), OBJECT_LAMBDA], OBJECT_LAMBDA_PAGES, tmp_path)

    listed = {operation["Name"]: ([each["Name"] for each in operation["AuthorizedActions"]],
                                  [sdk["Name"] for sdk in operation["SDK"]]) for operation in document["Operations"]}
    # The s3 document's listing first; a link adds an operation no listing pairs, and one to the page of an
    # operation the listing pairs with another action (GetObjectVersion's) is left out.
    assert listed == {"GetObject": (["GetObject"], ["s3"]), "HeadObject": (["GetObject"], ["s3"]),
                      "ListObjectVersions": (["ListBucketVersions"], ["s3"]),
                      "WriteGetObjectResponse": (["WriteGetObjectResponse"], ["s3"])}
    assert r.authorized_actions_from([document])["s3-object-lambda"] == {
        "HeadObject": "s3-object-lambda:GetObject", "ListObjectVersions": "s3-object-lambda:ListBucketVersions"}


@pytest.mark.parametrize("documents, pages, message", [
    ([object_lambda_s3(), {**OBJECT_LAMBDA, "Operations": [{"Name": "GetObject", "AuthorizedActions": []}]}],
     OBJECT_LAMBDA_PAGES, "now lists operations for s3-object-lambda"),
    ([object_lambda_s3(), OBJECT_LAMBDA], {**OBJECT_LAMBDA_PAGES, "through": []},
     "no longer say its requests are made through it"),
    ([object_lambda_s3(GetObject=["s3-object-lambda:GetObject", "s3-object-lambda:GetObjectVersion"]), OBJECT_LAMBDA],
     OBJECT_LAMBDA_PAGES, "lists GetObject as authorized by .*, not one action the namespace publishes"),
    ([object_lambda_s3(GetObject=["s3-object-lambda:GetObjects"]), OBJECT_LAMBDA], OBJECT_LAMBDA_PAGES,
     "not one action the namespace publishes"),
    ([object_lambda_s3(), OBJECT_LAMBDA],
     {**OBJECT_LAMBDA_PAGES, "links": {"s3-object-lambda:GetObject": API + "RESTObjectGET.html"}},
     "links s3-object-lambda:GetObject to .*, not a published action to the page of an operation"),
])
def test_listed_operations_the_generator_cannot_pair_fail_rather_than_dropping_a_check(documents, pages, message,
                                                                                     tmp_path):
    with pytest.raises(ValueError, match=message):
        _listed(documents, pages, tmp_path)


def test_listed_operations_of_several_clients_give_a_linked_one_no_client_and_are_refused(tmp_path):
    s3 = object_lambda_s3()
    s3["Operations"][1]["SDK"] = [{"Name": "s3control", "Package": "Boto3"}]
    with pytest.raises(ValueError, match="of the clients \\['s3', 's3control'\\], not one"):
        _listed([s3, OBJECT_LAMBDA], OBJECT_LAMBDA_PAGES, tmp_path)


def test_a_copy_whose_vendored_page_names_an_action_on_its_source_reads_it_whatever_version_it_copies(tmp_path):
    pages = {**S3EXPRESS_PAGES, "permissions": [
        *S3EXPRESS_PAGES["permissions"],
        {"operation": "CopyObject", "client": "s3", "action": "s3express:CreateSession", "says": "..."},
        {"operation": "CopyObject", "client": "s3", "action": "s3express:CreateSession", "copy": "source",
         "says": "..."},
        {"operation": "CopyObject", "client": "s3", "action": "s3express:CreateSession", "copy": "target",
         "says": "..."}]}
    documents = _vendored(S3EXPRESS, pages, tmp_path)

    assert r.copy_source(documents, None, {"s3express": pages}) == {
        "s3express": {"CopyObject": {"without": "s3express:CreateSession", "with": "s3express:CreateSession"}}}
    unlisted = {**pages, "permissions": [entry for entry in pages["permissions"] if "copy" in entry]}
    with pytest.raises(ValueError, match="not one action of an operation its document lists"):
        r.copy_source(documents, None, {"s3express": {**unlisted, "permissions": [
            {**unlisted["permissions"][0], "operation": "UploadPartCopy"}]}})


# How AWS's emulator of DynamoDB decides the caller's use of a table's KMS key, as
# tools/aws/fetch_dynamodb_request_keys.py copies it, and the models and reference documents it is read against.
KEY_USE = {
    "of": "table", "operation": "Decrypt", "throughService": True,
    "keyManager": {"field": "key_manager", "value": "CUSTOMER"},
    "context": {"function": "table_encryption_context",
                "pairs": [{"key": "aws:dynamodb:tableName", "holds": {"field": "name", "member": "TableName"}},
                          {"key": "aws:dynamodb:subscriberId", "holds": "account"}]},
    "record": "TableDescription", "held": "SSEDescription.KMSMasterKeyArn", "operations": ["Query", "GetItem"]}
KEY_USE_MODEL = {
    "metadata": {"endpointPrefix": "dynamodb"},
    "operations": {"GetItem": {}, "Query": {}, "DescribeTable": {}, "UpdateContributorInsights": {}},
    "shapes": {"TableDescription": {"type": "structure", "members": {
                   "TableName": {"shape": "S"}, "SSEDescription": {"shape": "SSEDescription"}}},
               "SSEDescription": {"type": "structure", "members": {"KMSMasterKeyArn": {"shape": "S"}}},
               "S": {"type": "string"}}}
KEY_USE_KMS_MODEL = {
    "metadata": {"endpointPrefix": "kms"},
    "operations": {"Decrypt": {"input": {"shape": "DecryptRequest"}}},
    "shapes": {"DecryptRequest": {"type": "structure", "members": {
                   "KeyId": {"shape": "S"}, "EncryptionContext": {"shape": "M"}}},
               "KeyMetadata": {"type": "structure", "members": {"KeyManager": {"shape": "KeyManagerType"}}},
               "KeyManagerType": {"type": "string", "enum": ["AWS", "CUSTOMER"]},
               "M": {"type": "map"}, "S": {"type": "string"}}}
KEY_USE_REFERENCE = [
    {"Name": "dynamodb", "Operations": [], "Actions": [], "Resources": [
        {"Name": "table", "ARNFormats": ["arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}"]},
        {"Name": "index", "ARNFormats": [
            "arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}/index/${IndexName}"]}]},
    {"Name": "kms", "Operations": [], "Actions": [
        {"Name": "Decrypt", "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}]}]
HELD_DECRYPT = {"action": "kms:Decrypt", "type": "key", "viaService": "kms:ViaService", "endpoint": "dynamodb",
                "of": "table", "held": "SSEDescription.KMSMasterKeyArn",
                "keyManager": {"member": "KeyManager", "value": "CUSTOMER"},
                "context": {"member": "EncryptionContext",
                            "pairs": {"aws:dynamodb:tableName": "TableName", "aws:dynamodb:subscriberId": "Account"}}}


KEY_USE_LEAD = ("For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update "
                "Contributor Insights.")
KEY_USE_LED = [
    {"heading": "Example: Enable or disable", "lead": [{"text": "The following IAM policy grants permissions to enable "
                                                                "or disable CloudWatch Contributor Insights.",
                                                        "code": []}],
     "statements": [{"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"], "resources": ["*"],
                     "condition": {}}]},
    {"heading": "Example: Enable or disable", "lead": [{"text": KEY_USE_LEAD, "code": []}],
     "statements": [{"effect": "Allow", "actions": ["iam:CreateServiceLinkedRole"], "resources": ["*"],
                     "condition": {}},
                    {"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"], "resources": ["*"],
                     "condition": {}},
                    {"effect": "Allow", "actions": ["kms:Decrypt"], "resources": ["*"], "condition": {}}]}]


def held_forwarded(source=KEY_USE, documents=KEY_USE_REFERENCE, model=KEY_USE_MODEL, kms_model=KEY_USE_KMS_MODEL,
                   led=None):
    return r.dynamodb_held_forwarded(documents, source, model, kms_model, led=led)


def test_a_call_on_a_tables_items_has_dynamodb_use_the_customer_managed_key_its_description_names():
    found = held_forwarded()
    assert found == {"dynamodb": {"GetItem": [HELD_DECRYPT], "Query": [HELD_DECRYPT]}}
    document = anchored()
    document["heldForwarded"] = found
    assert r.validate(document, []) == []
    assert held_forwarded(documents=KEY_USE_REFERENCE[1:]) == {}
    assert held_forwarded(documents=KEY_USE_REFERENCE[:1]) == {}


def _kinesis_model():
    """A Kinesis model whose reads and writes answer AWS KMS's errors, SubscribeToShard among its events."""
    errors = [{"shape": "KMSAccessDeniedException"}, {"shape": "KMSDisabledException"}]
    return {
        "metadata": {"endpointPrefix": "kinesis"},
        "operations": {"PutRecord": {"errors": errors}, "GetRecords": {"errors": errors}, "DescribeStream": {},
                       "ReceiveQueueRecords": {"errors": errors}, "StartStreamEncryption": {"errors": errors},
                       "SubscribeToShard": {"output": {"shape": "SubscribeOut"}}},
        "shapes": {"StreamDescription": {"type": "structure", "members": {
                       "StreamARN": {"shape": "S"}, "KeyId": {"shape": "S"}}},
                   "SubscribeOut": {"type": "structure", "members": {"EventStream": {"shape": "Events"}}},
                   "Events": {"type": "structure", "eventstream": True, "members": {
                       "KMSAccessDeniedException": {"shape": "KMSAccessDeniedException"}}},
                   "S": {"type": "string"}}}


def _kinesis_kms_model():
    model = json.loads(json.dumps(KEY_USE_KMS_MODEL))
    model["operations"]["Decrypt"]["errors"] = [{"shape": "DisabledException"}, {"shape": "NotFoundException"}]
    model["operations"]["GenerateDataKey"] = model["operations"]["Decrypt"]
    return model


def _kinesis_reference():
    keyed = {"Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    return [{"Name": "kinesis", "Resources": [{"Name": "stream"}, {"Name": "consumer"}]},
            {"Name": "kms", "Actions": [{"Name": "Decrypt", **keyed}, {"Name": "GenerateDataKey", **keyed}]}]


def _kinesis_source():
    return {
        "callers": [{"callers": "producers", "action": "kms:GenerateDataKey", "actions": ["kinesis:PutRecord"]},
                    {"callers": "consumers", "action": "kms:Decrypt",
                     "actions": ["kinesis:GetRecords", "kinesis:DescribeStream"]}],
        "consumptionPaths": [{"path": "Enhanced fan-out stream consumers", "actions": ["kinesis:SubscribeToShard"]}],
        "queueConsumers": {"operations": ["ReceiveQueueRecords"], "action": "kms:Decrypt"},
        "context": {"key": "aws:kinesis:arn", "arnOf": "stream"},
        "keys": {"default": "AWS", "own": "customer"}}


def test_a_read_or_write_of_an_encrypted_stream_has_kinesis_use_the_key_its_description_names():
    found = r.kinesis_held_forwarded(_kinesis_reference(), _kinesis_source(), _kinesis_model(), _kinesis_kms_model())
    denied = {"AccessDeniedException": "KMSAccessDeniedException"}
    # DescribeStream answers no AWS KMS error, and the guide names StartStreamEncryption for no caller of a stream.
    assert {name: (uses[0]["action"], uses[0]["refusals"]) for name, uses in found["kinesis"].items()} == {
        "GetRecords": ("kms:Decrypt", {**denied, "DisabledException": "KMSDisabledException"}),
        "PutRecord": ("kms:GenerateDataKey", {**denied, "DisabledException": "KMSDisabledException"}),
        "ReceiveQueueRecords": ("kms:Decrypt", {**denied, "DisabledException": "KMSDisabledException"}),
        "SubscribeToShard": ("kms:Decrypt", denied)}
    assert {key: value for key, value in found["kinesis"]["PutRecord"][0].items() if key != "refusals"} == {
        "action": "kms:GenerateDataKey", "type": "key", "viaService": "kms:ViaService", "endpoint": "kinesis",
        "of": "stream", "held": "KeyId", "keyManager": {"member": "KeyManager", "value": "CUSTOMER"},
        "context": {"member": "EncryptionContext", "pairs": {"aws:kinesis:arn": "Arn"}}}
    document = anchored()
    document["heldForwarded"] = found
    assert r.validate(document, []) == []
    found["kinesis"]["PutRecord"][0]["refusals"] = {"DisabledException": "KMSDisabledException"}
    assert any("heldForwarded kinesis:PutRecord" in problem for problem in r.validate(document, []))
    assert r.kinesis_held_forwarded(_kinesis_reference()[:1], _kinesis_source(), _kinesis_model(),
                                    _kinesis_kms_model()) == {}


@pytest.mark.parametrize("change,problem", [
    (lambda s, m, d: s["context"].update(arnOf="shard"), "no resource type"),
    (lambda s, m, d: s["keys"].update(own="user"), "the values of no one member"),
    (lambda s, m, d: m["shapes"]["StreamDescription"]["members"].pop("KeyId"), "not one"),
    (lambda s, m, d: m["operations"].pop("SubscribeToShard"), "botocore does not have"),
    (lambda s, m, d: s["callers"][0]["actions"].append("kinesis:GetRecords"), "gives another"),
    (lambda s, m, d: d[1]["Actions"][0].update(Resources=[]), "a key alone"),
    (lambda s, m, d: d[1]["Actions"][0].update(ActionConditionKeys=[]), "no kms:ViaService"),
    (lambda s, m, d: m["operations"]["PutRecord"].pop("errors"), "no operation of a kind of caller"),
])
def test_a_kinesis_guide_or_model_saying_something_else_is_refused(change, problem):
    source, model, documents = _kinesis_source(), _kinesis_model(), _kinesis_reference()
    change(source, model, documents)
    with pytest.raises(ValueError, match=problem):
        r.kinesis_held_forwarded(documents, source, model, _kinesis_kms_model())


def test_the_kinesis_guides_vendored_file_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_kinesis_kms_permissions(tmp_path / "kinesis-kms-permissions.json")


def test_the_vendored_file_has_each_call_on_a_tables_items_use_its_key():
    vendored = json.loads(r.OUTPUT.read_text())["heldForwarded"]["dynamodb"]
    assert vendored["GetItem"] == [HELD_DECRYPT]
    assert {"StartBulkPutItems", "TransactWriteItems", "ExecuteStatement"} <= set(vendored)
    assert "DescribeTable" not in vendored


def test_the_vendored_key_use_is_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_dynamodb_key_use(tmp_path / "dynamodb-request-keys.json")


def test_an_update_of_contributor_insights_uses_the_key_as_the_guide_says_it_needs_decrypt():
    assert held_forwarded(led=KEY_USE_LED) == {"dynamodb": {
        "GetItem": [HELD_DECRYPT], "Query": [HELD_DECRYPT], "UpdateContributorInsights": [HELD_DECRYPT]}}
    assert held_forwarded(led=KEY_USE_LED[:1]) == held_forwarded()
    lead = {"text": "The user needs kms:Decrypt* permissions or kms:DecryptAll permissions.", "code": []}
    assert held_forwarded(led=[{**KEY_USE_LED[1], "lead": [lead]}]) == held_forwarded()


def test_the_vendored_file_has_an_update_of_contributor_insights_use_its_tables_key():
    assert "UpdateContributorInsights" in r._led_operations(r.load_dynamodb_led_policies(), "kms:Decrypt", "dynamodb",
                                                            r._botocore_model("dynamodb"))
    vendored = json.loads(r.OUTPUT.read_text())["heldForwarded"]["dynamodb"]
    assert vendored["UpdateContributorInsights"] == vendored["GetItem"]
    assert "DescribeContributorInsights" not in vendored


def test_the_vendored_led_policies_are_required(tmp_path):
    with pytest.raises(FileNotFoundError):
        r.load_dynamodb_led_policies(tmp_path / "dynamodb-permissions.json")


ROLE_PRINCIPAL = "contributorinsights.dynamodb.amazonaws.com"
ROLE_NAME = "AWSServiceRoleForDynamoDBCloudWatchContributorInsights"
ROLE_STATEMENT = {"effect": "Allow", "actions": ["iam:CreateServiceLinkedRole"],
                  "resources": [f"arn:aws:iam::*:role/aws-service-role/{ROLE_PRINCIPAL}/{ROLE_NAME}"],
                  "condition": {"StringLike": {"iam:AWSServiceName": [ROLE_PRINCIPAL]}}}
ROLE_UPDATE = {"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"],
               "resources": ["arn:aws:dynamodb:*:*:table/*"], "condition": {}}
ROLE_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html"
ROLE_CREATED = ("When you enable Contributor Insights in the AWS Management Console, the AWS CLI, or the AWS API, "
                "CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you.")
ROLE_CREATION = {"heading": "Creating a service-linked role for CloudWatch Contributor Insights for DynamoDB",
                 "sentences": [{"text": "You don't need to manually create a service-linked role.", "code": []},
                               {"text": ROLE_CREATED, "code": []},
                               {"text": "When you enable Contributor Insights, CloudWatch Contributor Insights for "
                                        "DynamoDB creates the service-linked role for you again.", "code": []}]}
ROLE_EXAMPLE = {"heading": "Example: Enable or disable", "lead": [{"text": "The following IAM policy grants "
                                                                           "permissions to enable or disable.",
                                                                   "code": []}],
                "statements": [ROLE_STATEMENT, ROLE_UPDATE]}
ROLE_LED = [{"page": ROLE_PAGE, "examples": [ROLE_EXAMPLE], "roleCreation": ROLE_CREATION}]
ROLE_MODEL = {
    **KEY_USE_MODEL,
    "operations": {**KEY_USE_MODEL["operations"],
                   "UpdateContributorInsights": {"input": {"shape": "UpdateContributorInsightsInput"}},
                   "EnableKinesisStreamingDestination": {"input": {"shape": "KinesisStreamingDestinationInput"}}},
    "shapes": {**KEY_USE_MODEL["shapes"],
               "UpdateContributorInsightsInput": {"type": "structure", "members": {
                   "TableName": {"shape": "S"}, "ContributorInsightsAction": {"shape": "ContributorInsightsAction"}}},
               "ContributorInsightsAction": {"type": "string", "enum": ["ENABLE", "DISABLE"]},
               "KinesisStreamingDestinationInput": {"type": "structure", "members": {
                   "TableName": {"shape": "S"}, "StreamArn": {"shape": "S"}}}}}
ROLE_IAM_MODEL = {
    "metadata": {"endpointPrefix": "iam"},
    "operations": {"CreateServiceLinkedRole": {"input": {"shape": "CreateServiceLinkedRoleRequest"}}},
    "shapes": {"CreateServiceLinkedRoleRequest": {"type": "structure", "members": {
                   "AWSServiceName": {"shape": "S"}, "Description": {"shape": "S"}}},
               "S": {"type": "string"}}}
ROLE_REFERENCE = KEY_USE_REFERENCE + [{"Name": "iam", "Operations": [], "Actions": [
    {"Name": "CreateServiceLinkedRole", "Resources": [{"Name": "role"}], "ActionConditionKeys": ["iam:AWSServiceName"]},
    {"Name": "PassRole", "Resources": [{"Name": "role"}], "ActionConditionKeys": ["iam:PassedToService"]}]}]
CREATED_ROLE = {"action": "iam:CreateServiceLinkedRole", "type": "role", "principal": ROLE_PRINCIPAL,
                "role": ROLE_NAME, "request": {"AWSServiceName": ROLE_PRINCIPAL},
                "when": {"ContributorInsightsAction": "ENABLE"}, "endpoint": "dynamodb"}


def created_roles(led=None, documents=ROLE_REFERENCE, model=ROLE_MODEL, iam_model=ROLE_IAM_MODEL):
    return r.created_roles(documents, ROLE_LED if led is None else led, model, {"iam": iam_model})


def _role_led(*statements, creation=ROLE_CREATION):
    page = {**ROLE_LED[0], "examples": [{**ROLE_EXAMPLE, "statements": list(statements)}]}
    if creation is None:
        del page["roleCreation"]
    else:
        page["roleCreation"] = creation
    return [page]


def _creation(*sentences):
    return {**ROLE_CREATION, "sentences": [{"text": each, "code": []} for each in sentences]}


def test_an_operation_an_example_allows_beside_creating_a_service_linked_role_has_its_service_create_it():
    found = created_roles()
    assert found == {"dynamodb": {"UpdateContributorInsights": [CREATED_ROLE]}}
    document = anchored()
    document["createdRoles"] = found
    assert r.validate(document, []) == []
    assert created_roles(led=ROLE_LED + ROLE_LED) == found
    assert created_roles(documents=ROLE_REFERENCE[1:]) == {}
    assert created_roles(documents=ROLE_REFERENCE[:-1]) == {}
    # A role creation allowed on any role, under no condition naming its service, names no role an operation creates.
    assert created_roles(led=[{"page": ROLE_PAGE, "examples": KEY_USE_LED}]) == {}
    assert created_roles(led=_role_led({**ROLE_STATEMENT, "condition": {}}, ROLE_UPDATE)) == {}



STACK_REFERENCE = [service("dynamodb", {}, ["GetItem"])]
STACK_MODEL = {"operations": {"EnableKinesisStreamingDestination": {}, "DisableKinesisStreamingDestination": {}}}
STACK_HANDLERS = {"AWS::DynamoDB::Table": {"handlers": {
    "create": ["dynamodb:CreateTable", "dynamodb:EnableKinesisStreamingDestination"],
    "update": ["dynamodb:DisableKinesisStreamingDestination"]}}}
STACK_EVIDENCE = "recorded against AWS at https://github.com/aws/aws-emulator-evaluation-suite/blob/main/check.py"


def _stack_properties(monkeypatch, action="dynamodb:EnableKinesisStreamingDestination", evidence=STACK_EVIDENCE,
                      documents=STACK_REFERENCE, handlers=STACK_HANDLERS):
    monkeypatch.setattr(r, "MEASURED_STACK_PROPERTIES", {
        ("AWS::DynamoDB::Table", "KinesisStreamSpecification"): (action, evidence)})
    return r.stack_properties(documents, handlers, {"dynamodb": STACK_MODEL})


def test_a_stack_property_puts_into_force_what_its_measured_operation_does(monkeypatch):
    assert _stack_properties(monkeypatch) == {
        "AWS::DynamoDB::Table": {"KinesisStreamSpecification": "dynamodb:EnableKinesisStreamingDestination"}}
    # A reference without the action's namespace reads nothing.
    assert _stack_properties(monkeypatch, documents=[service("s3", {}, ["GetObject"])]) == {}


@pytest.mark.parametrize("change, refusal", [
    ({"evidence": "recorded against AWS"}, "no link to its evidence"),
    ({"action": "dynamodb:EnableKinesisStreaming"}, "botocore's dynamodb model has no operation"),
    ({"action": "dynamodb:DisableKinesisStreamingDestination"}, "does not give its create handler"),
    ({"handlers": {}}, "does not give its create handler"),
])
def test_a_measured_stack_property_the_sources_do_not_bear_out_fails(monkeypatch, change, refusal):
    with pytest.raises(ValueError, match=refusal):
        _stack_properties(monkeypatch, **change)


def test_a_stack_property_that_is_no_action_of_a_resource_type_fails_validation():
    document = anchored()
    assert not [problem for problem in r.validate({**document, "stackProperties": {"AWS::DynamoDB::Table": {
        "KinesisStreamSpecification": "dynamodb:EnableKinesisStreamingDestination"}}}, [])
                if "stackProperties" in problem]
    for properties in ({"AWS::DynamoDB::Table": {"KinesisStreamSpecification": "EnableKinesisStreamingDestination"}},
                       {"AWS::DynamoDB::Table": {}}, {"DynamoDB::Table": {"KinesisStreamSpecification": "dynamodb:X"}},
                       {"AWS::DynamoDB::Table": {"kinesisStreamSpecification": "dynamodb:X"}}):
        assert any(problem.startswith("stackProperties ")
                   for problem in r.validate({**document, "stackProperties": properties}, [])), properties


def test_the_vendored_file_has_a_stack_table_declaring_kinesis_streaming_enable_it():
    vendored = json.loads(r.OUTPUT.read_text())["stackProperties"]
    assert vendored["AWS::DynamoDB::Table"]["KinesisStreamSpecification"] == \
        "dynamodb:EnableKinesisStreamingDestination"


def test_the_measured_stack_properties_hold_on_the_vendored_handler_permissions():
    assert r.stack_properties(STACK_REFERENCE, None, {"dynamodb": STACK_MODEL}) == {
        "AWS::DynamoDB::Table": {"KinesisStreamSpecification": "dynamodb:EnableKinesisStreamingDestination"}}


def test_an_operation_named_for_the_deed_creating_the_role_creates_it_whatever_its_request_holds():
    enabling = {**ROLE_UPDATE, "actions": ["dynamodb:EnableKinesisStreamingDestination"]}
    assert created_roles(led=_role_led(ROLE_STATEMENT, enabling)) == {
        "dynamodb": {"EnableKinesisStreamingDestination": [{**CREATED_ROLE, "when": {}}]}}


@pytest.mark.parametrize("statements, refusal", [
    ([{**ROLE_STATEMENT, "resources": [f"arn:aws:iam::*:role/aws-service-role/{ROLE_PRINCIPAL}/AWSServiceRole*"]},
      ROLE_UPDATE], "named whole"),
    ([{**ROLE_STATEMENT, "resources": [f"arn:aws:sts::*:role/aws-service-role/{ROLE_PRINCIPAL}/{ROLE_NAME}"]},
      ROLE_UPDATE], "named whole"),
    ([{**ROLE_STATEMENT, "resources": ROLE_STATEMENT["resources"] + ["*"]}, ROLE_UPDATE], "named whole"),
    ([ROLE_STATEMENT, ROLE_UPDATE, {**ROLE_UPDATE, "actions": ["dynamodb:GetItem"]}], "not the action of one"),
    ([ROLE_STATEMENT, {**ROLE_UPDATE, "actions": ["dynamodb:CreateTableReplica"]}], "not the action of one"),
    ([ROLE_STATEMENT], "not the action of one"),
    ([{**ROLE_STATEMENT, "condition": {"StringLike": {"iam:AWSServiceName": [ROLE_PRINCIPAL, "dax.amazonaws.com"]}}},
      ROLE_UPDATE], "holding contributorinsights.dynamodb.amazonaws.com alone"),
    ([{**ROLE_STATEMENT, "condition": {"StringLike": {"iam:PassedToService": [ROLE_PRINCIPAL]}}}, ROLE_UPDATE],
     "a key the Service Reference gives it"),
    ([{**ROLE_STATEMENT, "actions": ["iam:PassRole"]}, ROLE_UPDATE], "botocore's iam model has no operation for"),
    ([{**ROLE_STATEMENT, "actions": ["iam:CreateRole"]}, ROLE_UPDATE], "does not give it alone"),
])
def test_an_example_creating_a_role_the_reading_cannot_name_fails(statements, refusal):
    with pytest.raises(ValueError, match=refusal):
        created_roles(led=_role_led(*statements))


@pytest.mark.parametrize("creation, refusal", [
    (None, "not one deed"),
    (_creation("You don't need to manually create a service-linked role."), "not one deed"),
    (_creation(ROLE_CREATED, "When you create a table, DynamoDB creates the service-linked role for you."),
     "not one deed"),
    (_creation("When you create a table, DynamoDB creates the service-linked role for you."),
     "not in one member of botocore's request"),
])
def test_a_page_not_saying_one_deed_its_operation_gives_creating_its_role_fails(creation, refusal):
    with pytest.raises(ValueError, match=refusal):
        created_roles(led=_role_led(ROLE_STATEMENT, ROLE_UPDATE, creation=creation))


def test_a_created_role_naming_no_principal_or_request_fails_validation():
    document = anchored()
    for role in ({**CREATED_ROLE, "request": {}}, {**CREATED_ROLE, "action": "dynamodb:CreateServiceLinkedRole"},
                 {key: value for key, value in CREATED_ROLE.items() if key != "when"},
                 {key: value for key, value in CREATED_ROLE.items() if key != "endpoint"},
                 {**CREATED_ROLE, "when": {"ContributorInsightsAction": "enable"}}):
        document["createdRoles"] = {"dynamodb": {"UpdateContributorInsights": [role]}}
        assert any("createdRoles dynamodb:UpdateContributorInsights" in problem
                   for problem in r.validate(document, [])), role


def test_the_vendored_file_has_enabling_contributor_insights_and_kinesis_streaming_create_their_roles():
    vendored = json.loads(r.OUTPUT.read_text())["createdRoles"]["dynamodb"]
    assert sorted(vendored) == ["EnableKinesisStreamingDestination", "UpdateContributorInsights", "UpdateTable"]
    assert [(role["principal"], role["role"]) for role in vendored["UpdateContributorInsights"]] == [
        (ROLE_PRINCIPAL, ROLE_NAME)]
    assert [(role["principal"], role["role"]) for role in vendored["EnableKinesisStreamingDestination"]] == [
        ("kinesisreplication.dynamodb.amazonaws.com", "AWSServiceRoleForDynamoDBKinesisDataStreamsReplication")]
    assert [role["when"] for role in vendored["UpdateContributorInsights"]] == [{"ContributorInsightsAction": "ENABLE"}]
    assert [role["when"] for role in vendored["EnableKinesisStreamingDestination"]] == [{}]


REPLICATION_PRINCIPAL = "replication.dynamodb.amazonaws.com"
REPLICATION_ROLE = "AWSServiceRoleForDynamoDBReplication"
REPLICATION_LEAD = ("Global tables require cross-Region replication, which DynamoDB manages through the "
                    "AWSServiceRoleForDynamoDBReplication service-linked role (SLR).")
REPLICATION_CREATED = {"action": "iam:CreateServiceLinkedRole", "type": "role", "principal": REPLICATION_PRINCIPAL,
                       "role": REPLICATION_ROLE, "request": {"AWSServiceName": REPLICATION_PRINCIPAL}, "when": {},
                       "member": "ReplicaUpdates.*.Create.RegionName", "endpoint": "dynamodb"}
# botocore's iam CreateServiceLinkedRole, documenting its one required member as the service principal.
REPLICATION_IAM_MODEL = {
    "operations": {"CreateServiceLinkedRole": {"input": {"shape": "CreateServiceLinkedRoleRequest"}}},
    "shapes": {"CreateServiceLinkedRoleRequest": {"type": "structure", "required": ["AWSServiceName"], "members": {
                   "AWSServiceName": {"shape": "S", "documentation": "<p>The service principal for the Amazon Web "
                                                                     "Services service to which this role is "
                                                                     "attached.</p>"},
                   "Description": {"shape": "S", "documentation": "<p>The description of the role.</p>"}}},
               "S": {"type": "string"}}}


def replication_source(lead=(REPLICATION_LEAD,), beside=("CreateTable", "CreateTableReplica", "Query")) -> dict:
    """The global tables page's section on creating one, as tools/aws/fetch_dynamodb_global_tables_permissions.py
    copies it: the role's paragraph ending with iam:CreateServiceLinkedRole, then the actions in the replicas'
    Regions."""
    role = {"section": "Permissions for creating global tables",
            "text": "The following permission allows DynamoDB to create this role automatically when you create a "
                    "global table for the first time:", "code": [], "actions": ["iam:CreateServiceLinkedRole"],
            **({"lead": list(lead)} if lead else {})}
    replicas = {"section": "Permissions for creating global tables",
                "text": "You must have the following permissions on the table resource in the Regions for the replicas "
                        "to be added:", "code": [], "actions": [f"dynamodb:{name}" for name in beside]}
    return {"pages": [{"page": "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/"
                               "globaltables-security.html", "requirements": [role, replicas]}]}


def replication_roles(source=None, roles=None, iam_model=REPLICATION_IAM_MODEL, documentation=None):
    models = replica_models(**({"documentation": documentation} if documentation else {}))
    models = {"dynamodb": {**models["dynamodb"], "metadata": {"endpointPrefix": "dynamodb"}}, "iam": iam_model}
    return r.replica_created_roles([DYNAMODB_TABLES, ROLE_REFERENCE[-1]],
                                   replication_source() if source is None else source,
                                   {REPLICATION_ROLE: [REPLICATION_PRINCIPAL]} if roles is None else roles, models)


def test_a_role_the_pages_say_a_replica_to_be_added_has_created_is_created_by_the_operation_adding_it():
    found = replication_roles()
    assert found == {"dynamodb": {"UpdateTable": [REPLICATION_CREATED]}}
    document = anchored()
    document["createdRoles"] = found
    assert r.validate(document, []) == []
    # A section without the action on a role alone, or without the pages, creates nothing.
    assert replication_roles(source=global_tables_source(["CreateTable", "CreateTableReplica"])) == {}
    assert r.replica_created_roles([DYNAMODB_TABLES, ROLE_REFERENCE[-1]], None, {}) == {}
    assert r._with_roles(created_roles(), found, found) == {
        "dynamodb": {"UpdateContributorInsights": [CREATED_ROLE], "UpdateTable": [REPLICATION_CREATED]}}


@pytest.mark.parametrize("change, message", [
    ({"source": replication_source(lead=())}, r"naming \[\], not the one role"),
    ({"source": replication_source(lead=(REPLICATION_LEAD, "It also uses AWSServiceRoleForDynamoDBSettings."))},
     "not the one role it creates"),
    ({"roles": {}}, "gives 0 principals"),
    ({"roles": {REPLICATION_ROLE: [REPLICATION_PRINCIPAL, "other.dynamodb.amazonaws.com"]}}, "gives 2 principals"),
    ({"iam_model": {**REPLICATION_IAM_MODEL, "shapes": {**REPLICATION_IAM_MODEL["shapes"],
                                                         "CreateServiceLinkedRoleRequest": {
                                                             **REPLICATION_IAM_MODEL["shapes"][
                                                                 "CreateServiceLinkedRoleRequest"],
                                                             "required": []}}}},
     "member holding a service principal"),
    ({"source": replication_source(beside=("DescribeTable",))}, "beside no action"),
    ({"documentation": REPLICA_UPDATE_DOCUMENTATION.replace("invokes the <code>CreateTableReplica</code>",
                                                             "adds a replica with")}, "beside no action"),
])
def test_a_replica_role_the_pages_or_botocore_no_longer_tie_to_one_principal_and_member_fails_the_generation(
        change, message):
    with pytest.raises(ValueError, match=message):
        replication_roles(**change)


def test_a_created_role_with_a_member_that_is_no_path_fails_validation():
    document = anchored()
    for member in ("", "ReplicaUpdates..Create", "Replica Updates", 3):
        document["createdRoles"] = {"dynamodb": {"UpdateTable": [{**REPLICATION_CREATED, "member": member}]}}
        assert any("createdRoles dynamodb:UpdateTable" in problem for problem in r.validate(document, [])), member


def test_the_service_linked_role_table_gives_each_role_its_principals(tmp_path):
    table = tmp_path / "service-linked-roles.tsv"
    table.write_text("# Columns: principal, role name, suffix support, source, policies.\n"
                     f"{REPLICATION_PRINCIPAL}\t{REPLICATION_ROLE}\tunknown\tdocs\t-\n"
                     "elasticbeanstalk.amazonaws.com\tAWSServiceRoleForElasticBeanstalk\tunknown\tdocs\t-\n")
    assert r.load_service_linked_roles(table) == {REPLICATION_ROLE: [REPLICATION_PRINCIPAL],
                                                  "AWSServiceRoleForElasticBeanstalk":
                                                      ["elasticbeanstalk.amazonaws.com"]}
    assert r.load_service_linked_roles()[REPLICATION_ROLE] == [REPLICATION_PRINCIPAL]
    with pytest.raises(FileNotFoundError):
        r.load_service_linked_roles(tmp_path / "absent.tsv")


def test_the_vendored_file_has_an_update_of_a_table_adding_a_replica_create_the_replication_role():
    vendored = json.loads(r.OUTPUT.read_text())["createdRoles"]["dynamodb"]
    assert vendored["UpdateTable"] == [REPLICATION_CREATED]


ACCESS_PAGE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html"
ACCESS_MODEL = {"metadata": {"endpointPrefix": "dynamodb"}, "operations": {
    "ImportTable": {"documentation": "<p>Imports table data from an S3 bucket.</p>"},
    "DescribeImport": {"documentation": "<p>Represents the properties of the import.</p>"},
    "ListImports": {"documentation": "<p>Lists completed imports within the past 90 days.</p>"},
    "ExportTableToPointInTime": {"documentation": "<p>Exports table data to an S3 bucket. The table must have point in "
                                                  "time recovery enabled.</p>"}}}
ACCESS_SERVICES = {
    "s3": {"metadata": {"serviceId": "S3", "serviceAbbreviation": "Amazon S3",
                        "serviceFullName": "Amazon Simple Storage Service"}},
    "logs": {"metadata": {"serviceId": "CloudWatch Logs", "serviceFullName": "Amazon CloudWatch Logs"}}}
ACCESS_BUCKET = "arn:${Partition}:s3:::${BucketName}"
ACCESS_OBJECT = "arn:${Partition}:s3:::${BucketName}/${ObjectName}"
ACCESS_LOG_GROUP = "arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}"
ACCESS_REFERENCE = [
    {"Name": "dynamodb", "Actions": [{"Name": operation, "Resources": [{"Name": "table"}]} for operation in (
        "ImportTable", "DescribeImport", "ExportTableToPointInTime")] + [{"Name": "ListImports"}],
     "Resources": [{"Name": "table",
                    "ARNFormats": ["arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}"]}]},
    {"Name": "s3", "Actions": [{"Name": "GetObject", "Resources": [{"Name": "object"}]},
                               {"Name": "ListBucket", "Resources": [{"Name": "bucket"}]},
                               {"Name": "PutObject", "Resources": [{"Name": "object"}]}],
     "Resources": [{"Name": "bucket", "ARNFormats": [ACCESS_BUCKET]},
                   {"Name": "object", "ARNFormats": [ACCESS_OBJECT]}]},
    {"Name": "logs", "Actions": [{"Name": "CreateLogGroup", "Resources": [{"Name": "log-group"}]},
                                 {"Name": "DescribeLogGroups"}],
     "Resources": [{"Name": "log-group", "ARNFormats": [ACCESS_LOG_GROUP]}]}]


def _allowing(*actions, effect="Allow"):
    return {"effect": effect, "actions": list(actions), "resources": ["*"], "condition": {}}


IMPORTING = [_allowing("dynamodb:ImportTable", "dynamodb:DescribeImport"), _allowing("s3:GetObject", "s3:ListBucket"),
             _allowing("logs:CreateLogGroup"), _allowing("logs:DescribeLogGroups"), _allowing("dynamodb:ListImports")]
BUCKET_OWNERS = [{"principal": {"AWS": "arn:aws:iam::123456789012:user/Dave"}, **_allowing("s3:GetObject")}]
EXPORTING = [_allowing("dynamodb:ExportTableToPointInTime"), _allowing("s3:PutObject")]
ACCESS_REQUESTS = {"dynamodb": {
    "ImportTable": {"s3": [{"action": "s3:GetObject", "arnFormats": [ACCESS_OBJECT], "endpoint": "dynamodb"},
                           {"action": "s3:ListBucket", "arnFormats": [ACCESS_BUCKET], "endpoint": "dynamodb"}],
                    "logs": [{"action": "logs:CreateLogGroup", "arnFormats": [ACCESS_LOG_GROUP],
                              "endpoint": "dynamodb"},
                             {"action": "logs:DescribeLogGroups", "arnFormats": [], "endpoint": "dynamodb"}]},
    "ExportTableToPointInTime": {"s3": [{"action": "s3:PutObject", "arnFormats": [ACCESS_OBJECT],
                                         "endpoint": "dynamodb"}]}}}


def _access_pages(*examples):
    return [{"page": ACCESS_PAGE, "examples": [{"heading": "Setting up IAM permissions", "lead": [],
                                                "statements": list(statements)} for statements in examples]}]


def caller_requests(pages=None, documents=ACCESS_REFERENCE, model=ACCESS_MODEL):
    return r.caller_requests(documents, _access_pages(IMPORTING, BUCKET_OWNERS, EXPORTING) if pages is None else pages,
                             model, ACCESS_SERVICES.__getitem__)


def test_an_import_s_and_an_export_s_example_policies_give_the_requests_their_operation_makes_as_the_caller():
    found = caller_requests()
    assert found == ACCESS_REQUESTS
    document = anchored()
    document["callerRequests"] = found
    assert r.validate(document, []) == []
    assert caller_requests(documents=ACCESS_REFERENCE[1:]) == {}
    assert caller_requests(documents=ACCESS_REFERENCE[:1]) == {}
    assert caller_requests(documents=ACCESS_REFERENCE[:2]) == {"dynamodb": {
        "ImportTable": {"s3": ACCESS_REQUESTS["dynamodb"]["ImportTable"]["s3"]},
        "ExportTableToPointInTime": ACCESS_REQUESTS["dynamodb"]["ExportTableToPointInTime"]}}
    assert caller_requests(pages=_access_pages(BUCKET_OWNERS)) == {}


def test_an_operation_documented_with_a_word_holding_the_service_s_name_is_not_tied_to_it():
    model = {**ACCESS_MODEL, "operations": {**ACCESS_MODEL["operations"], "DescribeImport": {
        "documentation": "<p>Represents the properties of the import, its S3BucketSource included.</p>"}}}
    assert caller_requests(pages=_access_pages(IMPORTING), model=model) == {
        "dynamodb": {"ImportTable": ACCESS_REQUESTS["dynamodb"]["ImportTable"]}}


@pytest.mark.parametrize("pages, refusal", [
    (_access_pages([_allowing("dynamodb:DescribeImport"), _allowing("s3:GetObject")]), "not one operation"),
    (_access_pages([_allowing("dynamodb:ImportTable", "dynamodb:ExportTableToPointInTime"),
                    _allowing("s3:GetObject")]), "not one operation"),
    (_access_pages([_allowing("dynamodb:ImportTables"), _allowing("s3:GetObject")]), "no operation for"),
    (_access_pages([_allowing("dynamodb:ImportTable"), _allowing("s3:GetObjectThing")]), "does not give"),
    (_access_pages([_allowing("dynamodb:ImportTable"), _allowing("s3:GetObject", effect="Deny")]), "not an Allow"),
    (_access_pages(IMPORTING, IMPORTING), "twice"),
])
def test_an_example_the_generator_cannot_tie_to_one_operation_fails_rather_than_dropping_a_check(pages, refusal):
    with pytest.raises(ValueError, match=refusal):
        caller_requests(pages=pages)


def test_malformed_caller_requests_are_rejected():
    document = anchored()
    read = {"action": "s3:GetObject", "arnFormats": [ACCESS_OBJECT], "endpoint": "dynamodb"}
    for requests in ({"dynamodb": {"ImportTable": {"s3": [{"action": "s3:GetObject", "arnFormats": [ACCESS_OBJECT]}]}}},
                     {"dynamodb": {"ImportTable": {"s3": [{**read, "endpoint": "dynamodb.amazonaws.com"}]}}},
                     {"dynamodb": {"ImportTable": {"dynamodb": [{"action": "dynamodb:Scan", "arnFormats": []}]}}},
                     {"dynamodb": {"ImportTable": {"s3": [{"action": "logs:CreateLogGroup", "arnFormats": []}]}}},
                     {"dynamodb": {"ImportTable": {"s3": [{"action": "s3:GetObject"}]}}},
                     {"dynamodb": {"ImportTable": {"s3": [read, read]}}},
                     {"dynamodb": {"ImportTable": {"s3": []}}},
                     {"dynamodb": {"importTable": {"s3": [read]}}},
                     {"dynamodb": {"ImportTable": {"s3": [{**read, "arnFormats": ["*"]}]}}},
                     {"dynamodb": {}}):
        document["callerRequests"] = requests
        assert any(problem.startswith("callerRequests") for problem in r.validate(document, [])), requests


def test_the_vendored_file_has_an_import_read_and_an_export_write_amazon_s3_as_the_caller():
    vendored = json.loads(r.OUTPUT.read_text())["callerRequests"]["dynamodb"]
    assert sorted(vendored) == ["ExportTableToPointInTime", "ImportTable"]
    assert [entry["action"] for entry in vendored["ImportTable"]["s3"]] == ["s3:GetObject", "s3:ListBucket"]
    assert [entry["action"] for entry in vendored["ExportTableToPointInTime"]["s3"]] == [
        "s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl"]
    assert {"logs:CreateLogGroup", "logs:PutLogEvents"} <= {
        entry["action"] for entry in vendored["ImportTable"]["logs"]}


def _led(statements):
    return [{**KEY_USE_LED[1], "statements": statements}]


@pytest.mark.parametrize("led", [
    _led([{"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"], "resources": ["*"], "condition": {}}]),
    _led([{"effect": "Deny", "actions": ["kms:Decrypt"], "resources": ["*"], "condition": {}},
          {"effect": "Allow", "actions": ["dynamodb:UpdateContributorInsights"], "resources": ["*"], "condition": {}}]),
    _led([{"effect": "Allow", "actions": ["kms:Decrypt", "iam:CreateServiceLinkedRole"], "resources": ["*"],
           "condition": {}}]),
    _led([{"effect": "Allow", "actions": ["kms:Decrypt", "dynamodb:UpdateInsights"], "resources": ["*"],
           "condition": {}}]),
])
def test_a_policy_led_by_the_decrypt_that_allows_no_operation_with_it_fails_rather_than_dropping_a_check(led):
    with pytest.raises(ValueError, match="is led by a sentence naming kms:Decrypt"):
        held_forwarded(led=led)


def _kms_reference(**action):
    return [KEY_USE_REFERENCE[0], {"Name": "kms", "Operations": [], "Actions": [{"Name": "Decrypt", **action}]}]


@pytest.mark.parametrize("changed, message", [
    ({"source": {**KEY_USE, "operation": "Unwrap"}}, "botocore's AWS KMS model does not have"),
    ({"source": {**KEY_USE, "throughService": False}}, "or not through the service"),
    ({"documents": _kms_reference(Resources=[{"Name": "alias"}], ActionConditionKeys=["kms:ViaService"])},
     "key alone"),
    ({"documents": _kms_reference(Resources=[{"Name": "key"}])}, "gives no kms:ViaService"),
    ({"source": {**KEY_USE, "of": "global-table"}}, "no one ARN format"),
    ({"source": {**KEY_USE, "keyManager": {"field": "key_owner", "value": "CUSTOMER"}}}, "no value of one member"),
    ({"source": {**KEY_USE, "keyManager": {"field": "key_manager", "value": "PARTNER"}}}, "no value of one member"),
    ({"source": {**KEY_USE, "context": {**KEY_USE["context"], "function": "table_grant"}}}, "names no one member"),
    ({"source": {**KEY_USE, "context": {**KEY_USE["context"], "pairs": [
        {"key": "aws:dynamodb:tableArn", "holds": {"field": "arn", "member": "TableArn"}}]}}}, "has no variable for"),
    ({"source": {**KEY_USE, "held": "SSEDescription.KeyArn"}}, "no member SSEDescription.KeyArn"),
    ({"source": {**KEY_USE, "operations": ["GetItem", "ScanAll"]}}, "operations botocore does not have"),
])
def test_a_key_use_the_generator_cannot_read_fails_rather_than_dropping_a_check(changed, message):
    with pytest.raises(ValueError, match=message):
        held_forwarded(**changed)


@pytest.mark.parametrize("use", [
    {**HELD_DECRYPT, "action": "dynamodb:Decrypt"},
    {**HELD_DECRYPT, "viaService": "dynamodb:ViaService"},
    {key: value for key, value in HELD_DECRYPT.items() if key != "held"},
    {**HELD_DECRYPT, "held": "sse_description.kms_master_key_arn"},
    {**HELD_DECRYPT, "keyManager": {"member": "KeyManager"}},
    {**HELD_DECRYPT, "keyManager": {"member": "KeyManager", "value": "customer"}},
    {**HELD_DECRYPT, "context": {"member": "EncryptionContext", "pairs": {}}},
    {**HELD_DECRYPT, "context": {"member": "EncryptionContext", "pairs": {"tableName": "TableName"}}},
    {**HELD_DECRYPT, "context": {"member": "EncryptionContext", "pairs": {"aws:dynamodb:tableName": "${TableName}"}}},
    {**HELD_DECRYPT, "request": {"KeyId": "x"}},
])
def test_a_malformed_held_forwarded_request_is_refused(use):
    document = anchored()
    document["heldForwarded"] = {"dynamodb": {"GetItem": [use]}}
    assert any("heldForwarded dynamodb:GetItem" in problem for problem in r.validate(document, []))


# A caller's request DynamoDB makes on the key a member names, as the table writes it: the forms its check reads.
DYNAMODB_DESCRIBE = {"action": "kms:DescribeKey", "type": "key", "viaService": "kms:ViaService",
                     "endpoint": "dynamodb"}
DYNAMODB_CUSTOMER_MANAGED = {"keyManager": {"member": "KeyManager", "value": "CUSTOMER"}}
DYNAMODB_GRANT = {
    "action": "kms:CreateGrant", "type": "key", "viaService": "kms:ViaService", "endpoint": "dynamodb",
    "request": {"RetiringPrincipal": "${ServicePrincipal}",
                "Constraints": {"EncryptionContextSubset": {"aws:dynamodb:tableName": "${TableName}",
                                                            "aws:dynamodb:subscriberId": "${Account}"}},
                "GranteePrincipal": "${ServicePrincipal}", "Operations": ["DescribeKey", "GenerateDataKey", "Decrypt"]}}


@pytest.mark.parametrize("use", [
    {**DYNAMODB_GRANT, "named": "SSESpecification.KMSMasterKeyId"},
    {**DYNAMODB_GRANT, "of": "table"},
    {**DYNAMODB_GRANT, "named": "SSESpecification..KMSMasterKeyId", "of": "table"},
    {**DYNAMODB_GRANT, "named": "SSESpecification.KMSMasterKeyId", "of": "a table"},
    {**DYNAMODB_GRANT, "request": {"Constraints": {"EncryptionContextSubset": {}}}},
    {**DYNAMODB_GRANT, "request": {"Constraints": {"EncryptionContextSubset": {"aws:dynamodb:tableName": ""}}}},
    {**DYNAMODB_GRANT, "request": {"Constraints": {"EncryptionContextSubset": ["aws:dynamodb:tableName"]}}},
    {**DYNAMODB_DESCRIBE, **DYNAMODB_CUSTOMER_MANAGED},
    {**DYNAMODB_DESCRIBE, "named": "SSESpecification.KMSMasterKeyId", "of": "table",
     "keyManager": {"member": "KeyManager", "value": "customer"}},
    {**DYNAMODB_GRANT, "unnamed": {"when": "SSESpecification.Enabled", "resource": "alias/aws/dynamodb"}},
    {**DYNAMODB_GRANT, "named": "SSESpecification.KMSMasterKeyId", "of": "table",
     "unnamed": {"when": "SSESpecification.Enabled", "resource": "aws/dynamodb"}},
    {**DYNAMODB_GRANT, "named": "SSESpecification.KMSMasterKeyId", "of": "table",
     "unnamed": {"when": "SSESpecification.Enabled"}},
])
def test_a_malformed_dynamodb_forwarded_request_is_refused(use):
    document = anchored()
    document["forwarded"] = {"dynamodb": {"CreateTable": [use]}}
    assert any("forwarded dynamodb:CreateTable" in problem for problem in r.validate(document, []))


def kind_document(sentence: str, members: dict | None = None) -> tuple[dict, dict]:
    """CloudWatch Logs' reference listing DescribeAccountPolicies as authorized by its own action alone, and botocore's
    model of its request, whose documentation says `sentence`."""
    document = {"Name": "logs", "Operations": [{"Name": "DescribeAccountPolicies", "SDK": [{"Name": "logs"}],
                                                "AuthorizedActions": [{"Service": "logs",
                                                                       "Name": "DescribeAccountPolicies"}]}],
                "Actions": [{"Name": "DescribeAccountPolicies"}]}
    model = {"operations": {"DescribeAccountPolicies": {
        "input": {"shape": "In"}, "documentation": f"<p>Lists them.</p> <ul> <li> <p>{sentence}</p> </li> </ul>"}},
        "shapes": {"String": {"type": "string"},
                   "PolicyType": {"type": "string", "enum": ["DATA_PROTECTION_POLICY", "FIELD_INDEX_POLICY"]},
                   "In": {"type": "structure", "members": members or {
                       "policyType": {"shape": "PolicyType"}, "policyName": {"shape": "String"}}}}}
    return document, {"logs": model}


SEES = ("To see {}, you must have the <code>logs:GetDataProtectionPolicy</code> and "
        "<code>logs:DescribeAccountPolicies</code> permissions.")


@pytest.mark.parametrize("words", ["data protection policies", "a data protection policy"])
def test_the_action_a_kind_needs_is_needed_where_the_request_names_the_kind(words):
    document, models = kind_document(SEES.format(words))
    assert r.kind_companions([document], models) == {"logs": {"DescribeAccountPolicies": [
        {"action": "logs:GetDataProtectionPolicy", "member": "policyType", "values": ["DATA_PROTECTION_POLICY"],
         "callerPolicyWhenChained": False}]}}
    assert r.kind_companions([document], models, {"logs": {"DescribeAccountPolicies": [
        {"action": "logs:GetDataProtectionPolicy"}]}}) == {}


@pytest.mark.parametrize("sentence", [
    SEES.format("facets for field index policies"),
    SEES.format("data protection policies").replace("logs:DescribeAccountPolicies", "logs:GetLogEvents"),
    SEES.format("data protection policies").replace("logs:GetData", "iam:GetData"),
    "To see data protection policies, you must have the <code>logs:DescribeAccountPolicies</code> permission."])
def test_a_sentence_naming_no_kind_or_no_second_action_of_the_service_is_left_unread(sentence):
    document, models = kind_document(sentence)
    assert r.kind_companions([document], models) == {}


def option_document(sentence: str, types: tuple[str, ...] = ("Index",)) -> tuple[dict, dict]:
    """S3 Vectors' reference, listing QueryVectors as authorized by nothing, and botocore's model of its request, whose
    documentation says `sentence`."""
    document = {"Name": "s3vectors", "Operations": [{"Name": "QueryVectors", "SDK": [{"Name": "s3vectors"}]}],
                "Actions": [{"Name": "QueryVectors", "Resources": [{"Name": "Index"}]},
                            {"Name": "GetVectors", "Resources": [{"Name": name} for name in types]}]}
    model = {"operations": {"QueryVectors": {
        "input": {"shape": "In"}, "documentation": f"<p>Queries them.</p> <ul> <li> <p>{sentence}</p> </li> </ul>"}},
        "shapes": {"Any": {"type": "structure"},
                   "In": {"type": "structure", "members": {name: {"shape": "Any"} for name in (
                       "queryTexts", "filter", "returnMetadata", "returnDistance")}}}}
    return document, {"s3vectors": model}


BOTH = ("you must have both the <code>s3vectors:QueryVectors</code> and <code>s3vectors:GetVectors</code> "
        "permissions. If you use any of these options without it, it answers an error.")
USES = ("To use <code>queryTexts</code>, a metadata filter, or <code>returnMetadata</code> set to <code>true</code> "
        "with this operation, " + BOTH)


def option_companion(member: str, flag: bool = False) -> dict:
    return {"action": "s3vectors:GetVectors", "member": member, **({"values": ["true"]} if flag else {}),
            "types": ["Index"], "callerPolicyWhenChained": False}


def test_each_option_a_sentence_lists_needs_its_second_action():
    document, models = option_document(USES)
    assert r.option_companions([document], models) == {"s3vectors": {"QueryVectors": [
        option_companion("filter"), option_companion("queryTexts"), option_companion("returnMetadata", True)]}}
    assert r.option_companions([document], models, {"s3vectors": {"QueryVectors": [
        {"action": "s3vectors:GetVectors"}]}}) == {}


def test_the_options_a_sentence_says_are_set_to_true_need_it_only_then():
    document, models = option_document("If you set <code>returnDistance</code> or <code>returnMetadata</code> to true, "
                                       + BOTH.replace("both the", "both"))
    assert r.option_companions([document], models) == {"s3vectors": {"QueryVectors": [
        option_companion("returnDistance", True), option_companion("returnMetadata", True)]}}


@pytest.mark.parametrize("sentence", [
    USES.replace("s3vectors:QueryVectors", "s3vectors:ListVectors"), USES.replace("s3vectors:GetVectors", "s3:GetObject"),
    "You must have the <code>s3vectors:QueryVectors</code> permission to use this operation."])
def test_a_sentence_on_options_giving_no_second_action_of_the_service_is_left_unread(sentence):
    document, models = option_document(sentence)
    assert r.option_companions([document], models) == {}


@pytest.mark.parametrize("sentence, types, message", [
    (USES.replace("a metadata filter", "a query plan"), ("Index",), "'query plan', which names none"),
    (USES.replace("a metadata filter", "2 filters"), ("Index",), "names no option as it did"),
    (USES, (), "none of the operation's resource types")])
def test_an_option_the_generator_cannot_place_fails_rather_than_dropping_the_check(sentence, types, message):
    document, models = option_document(sentence, types)
    with pytest.raises(ValueError, match=message):
        r.option_companions([document], models)


def test_a_kind_two_members_name_fails_the_generation():
    document, models = kind_document(SEES.format("data protection policies"),
                                     {"policyType": {"shape": "PolicyType"}, "otherType": {"shape": "PolicyType"}})
    with pytest.raises(ValueError, match="more than one value of its request names"):
        r.kind_companions([document], models)


# resource_policy_actions, broker_actions, published_flag_companions: what a resource's policy may allow and what a
# message broker checks


def policy_reference(name: str, actions: dict[str, list[str]], formats: dict[str, str],
                     operations: dict[str, str] | None = None) -> dict:
    return {"Name": name,
            "Actions": [{"Name": action, "Resources": [{"Name": each} for each in types]}
                        for action, types in actions.items()],
            "Resources": [{"Name": each, "ARNFormats": [each_format]} for each, each_format in formats.items()],
            "Operations": [{"Name": operation, "SDK": [{"Name": client, "Method": operation, "Package": "Boto3"}]}
                           for operation, client in (operations or {}).items()]}


GUARDRAILS = {"policies": [{"type": "guardrail", "actions": ["bedrock:ApplyGuardrail", "bedrock:GetGuardrail"]},
                           {"type": "guardrail-profile", "actions": ["bedrock:ApplyGuardrail"]}]}
BEDROCK_REFERENCE = policy_reference("bedrock", {"ApplyGuardrail": ["guardrail", "guardrail-profile"],
                                          "GetGuardrail": ["guardrail"]}, {})
SIGNER_REFERENCE = policy_reference("signer", {"AddProfilePermission": ["signing-profile"], "SignPayload": ["signing-profile"],
                                        "RevokeSignature": ["signing-job"]}, {}, {"AddProfilePermission": "signer"})


def signer_model(*listed: str) -> dict:
    said = ("<p>Grant one or more actions.</p> <p>You can designate the following actions to an account.</p> <ul> "
            + " ".join(f"<li> <p> <code>{each}</code>. For details, see <a>It</a>.</p> </li>" for each in listed)
            + " </ul><p>Not <code>signer:Other</code>.</p>")
    return {"signer": {"operations": {"AddProfilePermission": {"input": {"shape": "In"}}},
                       "shapes": {"In": {"type": "structure", "members": {
                           "action": {"shape": "String", "documentation": said}, "name": {"shape": "String"}}},
                           "String": {"type": "string"}}}}


def test_the_actions_a_resources_policy_may_allow_are_the_guides_and_botocores():
    found = r.resource_policy_actions([SIGNER_REFERENCE, BEDROCK_REFERENCE], GUARDRAILS,
                                      signer_model("signer:SignPayload", "signer:RevokeSignature"))
    assert found == {"bedrock": {"guardrail": ["bedrock:ApplyGuardrail", "bedrock:GetGuardrail"],
                                 "guardrail-profile": ["bedrock:ApplyGuardrail"]},
                     "signer": {"signing-profile": ["signer:SignPayload", "signer:RevokeSignature"]}}
    assert r._resource_policy_actions_hold(found)
    assert r.resource_policy_actions([], GUARDRAILS, {}) == {}


@pytest.mark.parametrize("documents, source, models, message", [
    ([BEDROCK_REFERENCE], {"policies": [{"type": "guardrail-profile", "actions": ["bedrock:GetGuardrail"]}]}, {},
     "does not check on one"),
    ([BEDROCK_REFERENCE], {"policies": [{"type": "guardrail", "actions": ["bedrock:Gone"]}]}, {}, "does not hold"),
    ([SIGNER_REFERENCE], {"policies": []}, signer_model("signer:Gone"), "does not hold"),
    ([SIGNER_REFERENCE], {"policies": []}, signer_model(), "not each once"),
    ([SIGNER_REFERENCE], {"policies": []}, signer_model("signer:SignPayload", "signer:SignPayload"), "not each once")])
def test_a_policy_action_the_reference_does_not_give_the_type_fails(documents, source, models, message):
    with pytest.raises(ValueError, match=message):
        r.resource_policy_actions(documents, source, models)


BROKER = {"actions": [{"action": "iot:Publish", "request": "PUBLISH"}, {"action": "iot:Receive", "delivery": True},
                      {"action": "iot:RetainPublish", "flag": "RETAIN"}]}
IOT_FORMATS = {"topic": "arn:${Partition}:iot:${Region}:${Account}:topic/${TopicName}"}
IOT_REFERENCE = policy_reference("iot", {"Publish": ["topic"], "Receive": ["topic"], "RetainPublish": ["topic"]}, IOT_FORMATS,
                          {"Publish": "iot-data"})


def publish_model(**members: dict) -> dict:
    return {"iot-data": {"operations": {"Publish": {"input": {"shape": "In"}}}, "shapes": {
        "In": {"type": "structure", "members": {"topic": {"shape": "String"}, **members}},
        "String": {"type": "string"}, "Boolean": {"type": "boolean"}}}}


RETAIN = {"shape": "Boolean", "location": "querystring", "locationName": "retain",
          "documentation": "<p>Determines whether to set the RETAIN flag when the message is published.</p>"}


def test_what_a_broker_checks_is_an_action_on_the_one_variable_of_its_type():
    topic = "topic/${TopicName}"
    found = r.broker_actions([IOT_REFERENCE], BROKER)
    assert found == {"iot": {"PUBLISH": {"action": "iot:Publish", "resource": topic},
                             "RETAIN": {"action": "iot:RetainPublish", "resource": topic},
                             "delivery": {"action": "iot:Receive", "resource": topic}}}
    assert r._broker_actions_hold(found)
    assert not r._broker_actions_hold({"iot": {"PUBLISH": {"action": "iot:Publish", "resource": "*"}}})
    assert r.broker_actions([], BROKER) == {}
    for broken in (policy_reference("iot", {"Publish": []}, {}), policy_reference("iot", {"Publish": ["topic"]}, {"topic": "*"})):
        with pytest.raises(ValueError, match="not one named by one variable"):
            r.broker_actions([broken], BROKER)


def test_a_graphql_query_is_checked_for_one_action_on_an_api_or_its_fields():
    api = "arn:${Partition}:appsync:${Region}:${Account}:apis/${GraphQLAPIId}"
    types = {"graphqlapi": api, "field": api + "/types/${TypeName}/fields/${FieldName}"}
    reference = policy_reference("appsync", {"GraphQL": list(types)}, types)
    guide = "arn:aws:appsync:us-west-2:123456789012:apis/YourApi"

    def source(*resources: str, action: str = "appsync:GraphQL") -> dict:
        return {"policies": [{"actions": [action], "resources": [each]} for each in resources]}

    policies = source(guide + "/*", guide + "/types/Query/fields/<Field-1>", guide + "/types/Mutation/fields/add",
                      guide + "/types/Query/fields/posts")
    found = r.graphql_invocation([reference], policies)
    assert found == {"action": "appsync:GraphQL"}
    assert r._graphql_invocation_holds(found) and r._graphql_invocation_holds({})
    assert not r._graphql_invocation_holds({"action": "GraphQL"})
    assert r.graphql_invocation([], policies) == {}
    for resources in ([guide + "/*"], [guide + "/types/Query/fields/posts"],
                      [guide + "/*", guide + "/types/Query/fields/posts", guide + "/types/Query"]):
        with pytest.raises(ValueError, match="not each a GraphQL API's everything or a field of it"):
            r.graphql_invocation([reference], source(*resources))
    with pytest.raises(ValueError, match="not one"):
        r.graphql_invocation([reference], {"policies": policies["policies"]
                                           + source(guide + "/*", action="appsync:Other")["policies"]})
    with pytest.raises(ValueError, match="not on a GraphQL API and its fields"):
        r.graphql_invocation([policy_reference("appsync", {"GraphQL": ["field"]}, types)], policies)


def test_a_client_of_a_resource_is_checked_for_the_one_action_no_operation_needs():
    actions = {"InvokeEndpoint": ["endpoint"], "GetEndpoint": ["endpoint"], "Connect": ["cluster"],
               "Interrupt": ["cluster"], "ListThings": []}
    reference = {"Name": "svc", "Actions": [{"Name": name, "Resources": [{"Name": kind} for kind in kinds]}
                                            for name, kinds in actions.items()],
                 "Operations": [{"Name": "GetEndpoint",
                                 "AuthorizedActions": [{"Service": "svc", "Name": "GetEndpoint"}]}]}

    found = r.client_actions([reference, {"Name": "none", "Actions": reference["Actions"]}])

    assert found == {"svc": {"endpoint": "svc:InvokeEndpoint"}}
    assert r._client_actions_hold(found) and r._client_actions_hold({})
    assert not r._client_actions_hold({"svc": {"endpoint": "other:InvokeEndpoint"}})
    assert not r._client_actions_hold({"svc": {}})
    document = anchored()
    del document["clientActions"]
    assert any(problem.startswith("clientActions") for problem in r.validate(document, []))
    elsewhere = {"Name": "caller", "Operations": [
        {"Name": "Call", "AuthorizedActions": [{"Service": "svc", "Name": "InvokeEndpoint"}]}]}
    assert r.client_actions([reference, elsewhere]) == {}


def test_a_request_setting_the_flag_a_broker_checks_needs_its_action():
    assert r.published_flag_companions([IOT_REFERENCE], BROKER, publish_model(retain=RETAIN)) == {
        "iot": {"Publish": [{"action": "iot:RetainPublish", "member": "?retain", "values": ["true"],
                             "callerPolicyWhenChained": False}]}}
    assert r.published_flag_companions([IOT_REFERENCE], None, {}) == {}
    with pytest.raises(ValueError, match="lists no operation iot:Publish, whose request sets the flags .'RETAIN'."):
        r.published_flag_companions([{**IOT_REFERENCE, "Operations": []}], BROKER, publish_model(retain=RETAIN))
    for members in ({}, {"retain": {**RETAIN, "location": "header"}}, {"retain": RETAIN, "again": {
            **RETAIN, "locationName": "again"}}):
        with pytest.raises(ValueError, match="for the RETAIN flag"):
            r.published_flag_companions([IOT_REFERENCE], BROKER, publish_model(**members))


def _replication_reference() -> dict:
    """A Service Reference document of the operations of cross-account replication, as the vendored steps name them."""
    def operation(name: str, *actions: str) -> dict:
        return {"Name": name, "AuthorizedActions": [{"Service": "secretsmanager", "Name": action}
                                                    for action in (name, *actions)],
                "SDK": [{"Name": "secretsmanager"}]}

    def action(name: str, *keys: str) -> dict:
        return {"Name": name, "Resources": [{"Name": "Secret"}], "ActionConditionKeys": list(keys)}

    policy_name = "secretsmanager:PolicyName"
    return {"Name": "secretsmanager", "Operations": [
        operation("CreateSecret", "PutResourcePolicy"), operation("StopReplicationToReplica", "DeleteResourcePolicy"),
        operation("AssociateCrossAccountReplica", "GetSecretValue"), operation("DisassociateCrossAccountReplica")],
        "Actions": [action("PutResourcePolicy", policy_name), action("DeleteResourcePolicy", policy_name),
                    action("GetSecretValue"), action("AcceptCrossAccountReplication", "secretsmanager:SecretId",
                                                     "secretsmanager:CrossAccountReplicaARN",
                                                     "secretsmanager:ReplicaRestriction",
                                                     "secretsmanager:ReplicationRoleARN")],
        "Resources": [{"Name": "Secret", "ARNFormats": [SECRET_FORMAT]}]}


KMS_REFERENCE = {"Name": "kms", "Operations": [], "Actions": [
    {"Name": name, "Resources": [{"Name": "key"}], "ActionConditionKeys": ["kms:ViaService"]}
    for name in ("Decrypt", "Encrypt")], "Resources": [
        {"Name": "key", "ARNFormats": ["arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}"]}]}


def test_cross_account_replication_is_read_from_the_guides_steps():
    source = r.load_secretsmanager_cross_account()
    companions, section = r.cross_account_replication([_replication_reference(), KMS_REFERENCE], source)
    named = {"secretsmanager:PolicyName": {"value": "cross-account-replication"}}
    assert companions == {"secretsmanager": {
        "CreateSecret": [{"action": "secretsmanager:PutResourcePolicy", "member": "CrossAccountPrimaryARN",
                          "keys": named, "callerPolicyWhenChained": False}],
        "StopReplicationToReplica": [{"action": "secretsmanager:DeleteResourcePolicy", "held": "CrossAccountPrimary",
                                      "keys": named, "callerPolicyWhenChained": False}],
        "AssociateCrossAccountReplica": [{"action": "secretsmanager:GetSecretValue", "always": True,
                                          "callerPolicyWhenChained": False}]}}
    replication = section["secretsmanager"]
    assert replication["accept"] == {
        "action": "secretsmanager:AcceptCrossAccountReplication", "type": "Secret", "endpoint": "secretsmanager",
        "on": "CrossAccountReplicaARN", "keys": {
            "aws:InvokedBy": {"value": "secretsmanager.amazonaws.com"},
            "secretsmanager:CrossAccountPrimaryARN": {"member": "SecretId"},
            "secretsmanager:CrossAccountReplicaARN": {"member": "CrossAccountReplicaARN"},
            "secretsmanager:ReplicaRestriction": {"member": "ReplicaRestriction"},
            "secretsmanager:ReplicationRoleARN": {"member": "ReplicationRoleARN"}}}
    assert [(use["action"], use["of"], use["context"]["key"]) for use in replication["keyUses"]] == [
        ("kms:Decrypt", "SecretId", "SecretARN"), ("kms:Encrypt", "CrossAccountReplicaARN", "SecretARN")]
    statement = replication["policy"]["document"]["Statement"][0]
    assert statement["Principal"] == {"AWS": "arn:${Partition}:iam::${PrimaryAccount}:root"}
    assert statement["Condition"]["ArnEquals"] == {"secretsmanager:CrossAccountPrimaryARN": "${PrimaryArn}"}
    assert r._cross_account_replication_holds(section)
    assert not r._cross_account_replication_holds({"secretsmanager": {**replication, "keyUses": []}})


def test_a_step_the_reference_does_not_list_or_a_policy_of_another_primary_is_refused():
    documents = [_replication_reference(), KMS_REFERENCE]
    source = r.load_secretsmanager_cross_account()
    unlisted = json.loads(json.dumps(documents))
    unlisted[0]["Operations"].pop()
    with pytest.raises(ValueError, match="names no operation"):
        r.cross_account_replication(unlisted, source)
    other_root = json.loads(json.dumps(source).replace("iam::111122223333:root", "iam::444455556666:root"))
    with pytest.raises(ValueError, match="does not name the primary secret"):
        r.cross_account_replication(documents, other_root)
    # A document of other operations of the service asks for nothing.
    assert r.cross_account_replication([SECRETS_OPERATIONS], source) == ({}, {})


def _web_acl_source(*types: tuple[str, list[list[tuple[str, str]]]]) -> dict:
    return {"operations": {"AssociateWebACL": [
        {"type": name, "settings": [{"statements": [{"actions": [action], "resources": [resource]}
                                                    for action, resource in setting]} for setting in settings]}
        for name, settings in types]},
        "association": {"actions": ["amplify:AssociateWebACL", "wafv2:AssociateWebACL", "wafv2:PutPermissionPolicy"]}}


WEB_ACL_ARN = "arn:aws:wafv2:{{region}}:{{account-id}}:regional/webacl/*/*"
GRAPHQL = ("AWS AppSync GraphQL API", [
    [("wafv2:AssociateWebACL", WEB_ACL_ARN), ("appsync:SetWebACL", "arn:aws:appsync:*:{{account-id}}:apis/*")],
    [("wafv2:AssociateWebACL", WEB_ACL_ARN), ("appsync:AssociateWebACL", "arn:aws:appsync:*:{{account-id}}:apis/*")]])
PROXY = ("Elastic Load Balancing for Envoy proxy", [[("elasticloadbalancing:CreateProxyWafAssociation", "*")]])


def _web_acl_documents() -> list[dict]:
    def arn(service: str, resource: str) -> str:
        return f"arn:${{Partition}}:{service}:${{Region}}:${{Account}}:{resource}"
    return [
        {"Name": "wafv2", "Actions": [{"Name": "AssociateWebACL"}, {"Name": "PutPermissionPolicy"}], "Resources": [
            {"Name": "amplify-app", "ARNFormats": [arn("amplify", "apps/${AppId}")]},
            {"Name": "appsync", "ARNFormats": [arn("appsync", "apis/${GraphQLAPIId}")]},
            {"Name": "elb-proxy", "ARNFormats": [arn("elasticloadbalancing", "proxy/${ProxyName}")]},
            {"Name": "webacl", "ARNFormats": [arn("wafv2", "${Scope}/webacl/${Name}/${Id}")]}]},
        {"Name": "amplify", "Actions": [{"Name": "AssociateWebACL"}], "Resources": [
            {"Name": "apps", "ARNFormats": [arn("amplify", "apps/${AppId}")]},
            {"Name": "branches", "ARNFormats": [arn("amplify", "apps/${AppId}/branches/${BranchName}")]}]},
        {"Name": "appsync", "Actions": [{"Name": "AssociateWebACL"}, {"Name": "SetWebACL"}], "Resources": [
            {"Name": "graphqlapi", "ARNFormats": [arn("appsync", "apis/${GraphQLAPIId}")]}]},
        {"Name": "elasticloadbalancing", "Actions": [{"Name": "CreateProxyWafAssociation"}], "Resources": []}]


def _web_acl_companions(source: dict) -> dict:
    return r.web_acl_companions(_web_acl_documents(), source, formatted={
        "amplify": frozenset({"apps", "branches"}), "appsync": frozenset({"graphqlapi"})})


def test_a_web_acl_needs_what_the_guides_say_for_the_type_of_its_resource():
    assert _web_acl_companions(_web_acl_source(GRAPHQL, PROXY)) == {"wafv2": {"AssociateWebACL": [
        {"action": "appsync:AssociateWebACL", "member": "ResourceArn", "on": ["ResourceArn"], "types": ["graphqlapi"],
         "or": ["appsync:SetWebACL"], "callerPolicyWhenChained": False},
        {"action": "elasticloadbalancing:CreateProxyWafAssociation", "member": "ResourceArn",
         "memberTypes": ["elb-proxy"], "anyResource": True, "keys": {}, "callerPolicyWhenChained": False},
        {"action": "amplify:AssociateWebACL", "member": "ResourceArn", "on": ["ResourceArn"], "types": ["apps"],
         "callerPolicyWhenChained": False},
        {"action": "wafv2:PutPermissionPolicy", "member": "ResourceArn", "memberTypes": ["amplify-app"],
         "on": ["WebACLArn"], "types": ["webacl"], "callerPolicyWhenChained": False}]}}


def test_an_old_setting_naming_no_action_of_the_service_leaves_none_needed():
    name, (old, new) = GRAPHQL
    companions = _web_acl_companions(_web_acl_source((name, [old[:1], new]), PROXY))["wafv2"]["AssociateWebACL"]
    assert not any(companion["action"].startswith("appsync:") for companion in companions)


@pytest.mark.parametrize("types, message", [
    ([("AWS AppSync GraphQL API", [[("appsync:Unknown", "*")]])], "does not list"),
    ([("AWS AppSync GraphQL API", [[("appsync:SetWebACL", "arn:aws:appsync:*:1:domains/*")]])], "not one type"),
    ([("Something new", [[("wafv2:AssociateWebACL", WEB_ACL_ARN)]])], "no action of its service"),
    ([("Something new", [[("appsync:SetWebACL", "arn:aws:appsync:*:1:apis/*")]])], None)])
def test_a_web_acl_guide_that_does_not_fit_the_reference_fails(types, message):
    if message is None:
        assert _web_acl_companions(_web_acl_source(*types, PROXY))
        return
    with pytest.raises(ValueError, match=message):
        _web_acl_companions(_web_acl_source(*types, PROXY))
