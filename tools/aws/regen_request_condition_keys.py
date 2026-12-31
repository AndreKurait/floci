#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/request-condition-keys.json from AWS's Service Reference and botocore.

Some service condition keys take their value from the request, or from the resource the request acts on before
it. Two readings say which, and where:

- By name, for every namespace the request resources table reads the requests of (its `namespaces`, each with the
  SDK clients it is read from): a key an action takes of its own namespace, not a tag's, is read from the one member
  of the action's request named as the key is after its namespace, letter case aside, at any depth
  (`eks:endpointPublicAccess`, CreateCluster's `resourcesVpcConfig.endpointPublicAccess`; `cloudformation:RoleArn`,
  CreateStack's `RoleARN`), and so is a key of another prefix the namespace's own reference defines (the IoT Jobs
  data plane's `iot:JobId`, DescribeJobExecution's `jobId`; the AWS Marketplace Catalog's `catalog:ChangeType`, the
  `ChangeType` of each of StartChangeSet's changes, as its developer guide limits the action "to one or multiple
  change types"); a key another service defines is that service's to fill. The member must carry a value or a list of
  values where the request reader reads it: in the body, or at the top level of the query string; in a flat form only
  at the top level, a list there as its numbered values (`sts:TransitiveTagKeys`, AssumeRole's
  `TransitiveTagKeys.member.1` and on). A list botocore documents as one of two members of which the request gives
  one ("You must specify either subnets or subnet mappings") gives the key as the other does, by the field of each of
  its structures that is of the shape of the other's values: `elasticloadbalancing:Subnet`, from each of
  CreateLoadBalancer's `Subnets` or the `SubnetId` of each of its `SubnetMappings` (`alternate_members`), whose request
  is read for the members its own API has (`apis_carrying`). In a namespace
  `PATH_KEY_NAMESPACES` grants, a key naming a path of members is read from the request's top level, step by step
  (`codebuild:vpcConfig.vpcId`, CreateProject's `vpcConfig.vpcId`), and a key holding a variable once for each entry
  of the map or element of the list it names, the variable being the entry's key or the element's member of the
  variable's name (`kms:EncryptionContext:${EncryptionContextKey}`, `kms:EncryptionContext:AppName` for an
  encryption context pair `AppName`). A member in a header is read from it where it holds one value
  (`sagemaker:TargetModel`, InvokeEndpoint's `X-Amzn-SageMaker-Target-Model`). A key the reference types as a boolean
  is read only from a boolean member. A key named as the ARN of a resource type of its namespace, where no member is
  named as the key, is read from the member giving that resource's name alone (`iot:thingArn`, the ARN of a thing,
  AttachThingPrincipal's `thingName`), or from those the request resources table fills that type from for the action
  (`servicediscovery:ServiceArn`, RegisterInstance's `ServiceId`), and holds the ARN of the resource they give
  (`arnKeyResources`). A key several members are named as, none is, one is in the URI, or one is in a
  map of headers a prefix names, is not read this way, nor one IAM's or DynamoDB's own condition key table gives for
  the action (`regen_iam_condition_keys.py`, `regen_dynamodb_condition_keys.py`). An operation botocore does not
  model is read from the parameters a vendored source gives its request (`PARAMETER_SOURCES`): EC2 Instance Connect's
  OpenTunnel, a WebSocket upgrade to a URL whose query string the AWS CLI builds from `remotePort`, `privateIpAddress`
  and `maxTunnelDuration`; and Amazon MWAA's CheckAuthorization, which its web server calls for each request of a user
  signed in to Apache Airflow with IAM Identity Center and which is authorized as AccessAirflowResource, from the
  members the MWAA user guide's CloudTrail records show (`airflow:ResourceType`, its `ResourceType`).
- From a vendored page (`CONDITION_SOURCES`), where AWS's documentation says what a key holds and the key's name is
  not its member's:
  - `eks`: a CreateAccessEntry request is checked with its principal, type, Kubernetes groups and username, and an
    AssociateAccessPolicy request with its policy and each namespace of its scope; `eks:accessScope`, a structure the
    page does not say which value of holds the key, and a member the request carries in its path are not read.
  - `lambda`: a Lambda Web Functions request is checked with the endpoint's authType as
    `lambda:Request/WebFunctionAuthType`, the one the request names, and `lambda:Resource/WebFunctionAuthType`, the
    one the endpoint has before the request, read from the stored endpoint. A CreateFunctionUrlConfig or
    UpdateFunctionUrlConfig request is checked with the `AuthType` it sets as `lambda:FunctionUrlAuthType`, which
    AddPermission's request, named so, carries by name (`page_reads`), and a GetFunctionUrlConfig or
    DeleteFunctionUrlConfig request, which sets none, with the one the URL has, read from the stored function or alias
    (`recordKeys`). An action on an event source mapping is checked with the ARN of the function associated with it as
    `lambda:FunctionArn`: the one a CreateEventSourceMapping or UpdateEventSourceMapping names in its `FunctionName`,
    by a name, a partial ARN or an ARN, and the one the mapping has before the request, read from the stored mapping.
    An action on a function URL's configuration is checked with the function it is on (`associatedKeys`).
  - `route53`: a ChangeResourceRecordSets request is checked with every change's action, record type and record name
    as `route53:ChangeResourceRecordSetsActions`, `...RecordTypes` and `...NormalizedRecordNames`. The names are read
    as `DNSName` members, which Route 53 spells as AWS normalizes them for the key, through the spelling the service
    registers for that shape. The six VPC association operations are checked with the VPC they name as
    `route53:VPCs`, `VPCId=<vpc-id>,VPCRegion=<region>`, read from the body or, for ListHostedZonesByVPC, the query
    string.
  - `events`: a PutRule request is checked with the literal strings its event pattern gives the event's `source`,
    `detail-type`, `detail.service`, `detail.eventTypeCode` and `detail.userIdentity.principalId` fields, and a
    PutTargets request with the ARN of each target it adds as `events:TargetArn`; a pattern leaving a field out names
    nothing.
  - `sts`: an AssumeRole request is checked with the source identity it passes as `sts:SourceIdentity`, a
    GetWebIdentityToken request with each audience as `sts:IdentityTokenAudience`, each of the values its `Scope`
    separates by a space as `sts:IdentityTokenScope`, and `AWSIdentity` as `sts:SubjectMode` where it gives neither a
    SubjectMode nor the `TokenType` JWT_SVID (`defaultExceptions`), and an AssumeRoot request with the ARN of the
    policy it names as `sts:TaskPolicyArn`.
  - `s3tables`: a table operation's request is checked with the name of the table it names as `s3tables:tableName`,
    read from its path where it carries it there (`PATH_MEMBER_NAMESPACES`).
  - `bedrock`: an InvokeModel, InvokeModelWithResponseStream, Converse or ConverseStream request is checked with the
    guardrail it applies as `bedrock:GuardrailIdentifier`: its `guardrailIdentifier`, followed by `:` and its
    `guardrailVersion` for a numeric version, and alone for the DRAFT version, from the headers of the first two and
    the `guardrailConfig` of the others. Converse and ConverseStream, which AWS authorizes as InvokeModel and
    InvokeModelWithResponseStream, carry it apart, so the table gives their members under their own names. A
    `guardrailIdentifier` giving the guardrail by its ID gives its place the guardrail's ARN: the page gives the key
    the resource type whose ARN the guide's DRAFT example is (`resources`), and the place holding its ID
    (`arnKeyResources`). A PutAccountDataRetention, CreateProject or UpdateProject request is checked with the data
    retention mode it sets as `bedrock:DataRetentionMode`, its `mode` or `dataRetention.mode`; a request storing a
    trusted access program enrollment with the preference it stores as `bedrock:TrustedAccessProgramOptIn`, its
    `optIn`; and an InvokeInlineAgent request with the name of the agent it invokes as `bedrock:InlineAgentName`, its
    own `agentName`, not a collaborator's: each page gives the member by its path from the request's top level
    (`path`).
  - `sagemaker`: a request is checked with the instance types, subnets, security groups, images, models and lifecycle
    configurations it names, wherever it holds one, as `sagemaker:InstanceTypes`, `sagemaker:VpcSubnets` and the like,
    with its network isolation and traffic encryption, and with the KMS keys of its volumes and its output as
    `sagemaker:VolumeKmsKeyArn` and `sagemaker:OutputKmsKeyArn`: the page's words for a key are those of its members,
    which are given by name (`anywhere`) and found at every depth of a request (`Everywhere`). A model or a notebook
    lifecycle configuration, named by its name, gives its key the ARN, as a KMS key does (`arnKeyResources`).
  - `kms`: a request is checked with the caller's account as `kms:CallerAccount`, where the action takes it, and with
    the key of each encryption context pair as `kms:EncryptionContextKeys`, read where
    `kms:EncryptionContext:${EncryptionContextKey}` is (`EncryptionContext.*()`), each pair's key in place of its
    value. A CreateGrant, whose request has no `EncryptionContext`, is checked with both keys from the encryption
    contexts of the grant's constraints (`shaped_members`). `callerAccountKeys` names the keys holding the caller's
    account. The KMS developer guide names the parameter of the keys not named as it (`KeyPairSpec` for
    `kms:DataKeyPairSpec`), and gives three readings of its own: `kms:RequestAlias` holds the alias name a `KeyId` gives as a name or an ARN (`namePrefixes`),
    `kms:GrantConstraintType` the names of the encryption context constraints a grant has (`memberNames`), and
    `kms:EncryptionAlgorithm` and `kms:PolicyName` the value a request giving none takes (`memberDefaults`). The
    guide's page on creating multi-Region primary keys gives `kms:MultiRegionKeyType` on CreateKey the value its
    sample answers for the key created, PRIMARY, where the request's MultiRegion is True (`memberValues`).
    ReEncrypt, which the request resources table checks as `kms:ReEncryptFrom` and `kms:ReEncryptTo`, is read in
    those parts, each from the source or the destination member of its own (`SourceEncryptionAlgorithm`,
    `SourceEncryptionContext.*()`), and each holds `kms:ReEncryptOnSameKey`, whether the two are checked on the same
    key (`sameResourceKeys`). The guide's pages on attested platforms give each `kms:RecipientAttestation` key as a
    register, or what KMS computes, of the attestation document a request's `Recipient` holds, a blob KMS decodes
    (`Recipient.AttestationDocument#pcrs.0`). The guide gives `kms:TrailingDaysWithoutKeyUsage` as the number of whole days since a
    date the key's record holds, rounded down, by three formulas, each naming the member of that record it counts from
    and the keys it is for: those used since tracking started, and those not, created on or after, or before, the
    date tracking started (`elapsedKeys`, the formulas as the guide gives them). The record is the output of the one
    operation of botocore's model holding every member the formulas name as a timestamp (GetKeyLastUsage), whose
    member botocore documents as absent where the key "has not been used since" is the one the formula for a used key
    counts from, and whose member it documents as the date and time the key "was created" is the creation the others
    compare (`created`). The guide's page on a key's last usage lists the operations whose use the record holds,
    which must be the values of an enumeration of the record, and says ReEncrypt records its use for both of the two
    keys it uses: each operation records the keys its output names in the shape the record's request names its key
    in, one for each operation but ReEncrypt's two (`recordedBy`).
  - `emr-containers`: a StartJobRun request is checked with the ARN of the job template it starts the run from as
    `emr-containers:JobTemplateArn`, read from its `jobTemplateId`, which gives the template by its ID: the page gives
    the key's resource type (`resources`), whose ARN the key holds (`arnKeyResources`).
  - `glue`: a request that defines a job or a session is checked with the VPC, the subnets and the security groups of
    the connections it names as `glue:VpcIds`, `glue:SubnetIds` and `glue:SecurityGroupIds`: the guide says a job's VPC
    setting is "inferred from the job "connections" field", so they are read from the stored connections
    (`namedRecordKeys`). One that defines a connection is checked with its `INSTANCE_URL` and `URL` property as
    `glue:InstanceUrl` and with its `CREDENTIAL_VENDING_MODE` one as `glue:CredentialVendingMode`.
  - `batch`: a RegisterJobDefinition request is checked with the image, the user and the privileges of each container it
    defines, in `containerProperties`, a node range or a task, as `batch:Image`, `batch:User` and `batch:Privileged`,
    with its log driver and awslogs options as `batch:LogDriver` and `batch:AWSLogsGroup` and the like, and with those
    of a pod of an Amazon EKS job as `batch:EKSImage`, `batch:EKSNamespace` and the like: the API reference gives the
    data types whose member holds each key (`types`), which are found at every depth of a request (`Everywhere`). Each
    container is checked on its own (`nestedEntries`). A SubmitJob or SubmitServiceJob request is checked with its
    `shareIdentifier` as `batch:ShareIdentifier`. The reference lists `batch:EKSImage` and `batch:EKSNamespace` on the
    job a SubmitJob makes too, whose job definition gives what the request does not override, so they are not read there.
  - `elasticache`: a request is checked with what it creates or changes a cache to: its node type, engine, version,
    replicas, snapshots kept, serverless limits and the like, as `elasticache:CacheNodeType`, `elasticache:EngineType`
    and so on. The node groups a request configures are counted (`NodeGroupConfiguration.count()`) where it does not
    give their number, and whether transit encryption, cluster mode, several zones or a token are on is what several
    members say together (`memberCases`).
  - `ram`: a request that makes a resource share, or changes what it shares and with whom, is checked with its
    `principals`, `resourceArns` and `permissionArns` as `ram:RequestedPrincipals`, `ram:RequestedResourceArns` and
    `ram:RequestedPermissionArns`, and CreateResourceShare and UpdateResourceShare with `allowExternalPrincipals` as
    `ram:RequestedAllowsExternalPrincipals`: the user guide says what each key tests and on which actions, the API
    reference which operations take the parameter.
  - `bedrock-agentcore`: a request writing memory records is checked with each record's `namespaces` as
    `bedrock-agentcore:namespace` and its `sourceNamespaces` as `bedrock-agentcore:sourceNamespace`; one reading them by
    their strategy with its `memoryStrategyId` as `bedrock-agentcore:strategyId`; and one storing an event with each of
    its `extractionConfig.namespaceVariables` as `bedrock-agentcore:namespaceVariable/` and the variable's name.
  - `ses`: a CreateIngressPoint or UpdateIngressPoint request is checked with the ARNs of the traffic policy and the
    rule set it attaches as `ses:MailManagerTrafficPolicyArn` and `ses:MailManagerRuleSetArn`, read from its
    `TrafficPolicyId` and `RuleSetId`, which give them by their IDs, and a CreateIngressPoint request with the type it
    selects as `ses:MailManagerIngressPointType`, read from its `Type`: the developer guide pairs each key with the
    words of what it restricts, the API reference gives the member of those words, and the Service Reference the
    resource type whose ARN ends in it (`resources`, `arnKeyResources`). A v2 SendEmail or SendBulkEmail request is
    checked with the multi-region endpoint it sends through as `ses:MultiRegionEndpointId`, read from its
    `EndpointId`: the guide's table of sending keys gives the key as what endpoint ID is used, and its page on global
    endpoints the parameter of those APIs taking the endpoint ID, which botocore spells as that member.
  - `ecs`: a request naming the Cloud Map namespace of its Service Connect configuration, or the one whose services it
    lists, is checked with that namespace's ARN as `ecs:namespace`, read from the member botocore names as the key
    is, which gives the namespace by its name or its ARN: the page gives the key a resource type of another service
    (`resources`, with that service's prefix), whose ARN the key holds as that service finds it by the name
    (`arnKeyResources`). A service or daemon request is checked with its `enableECSManagedTags` as
    `ecs:enable-ecs-managed-tags`, which the key's row names; a CreateCluster or UpdateCluster with its
    `fargateEphemeralStorageKmsKeyId` as `ecs:fargate-ephemeral-storage-kms-key`, which the developer guide's page on
    Fargate ephemeral storage keys names as the condition key; and a RunTask, StartTask, CreateService or
    UpdateService with its `enableExecuteCommand` as `ecs:enable-execute-command`, the member the AWS CLI spells as the
    `--enable-execute-command` flag the ECS Exec page turns ECS Exec on with on those commands (`flag`), `false` on a
    RunTask, StartTask or CreateService leaving it out, whose member botocore does not box, and none on an
    UpdateService leaving it out, which keeps the service's value.
  - `s3`: a PutObject, CopyObject or CreateMultipartUpload request naming the KMS key it encrypts with is checked with
    that key's ARN as `s3:x-amz-server-side-encryption-aws-kms-key-id`, read from the header botocore names as the key
    is, which gives the key by its ID, an alias or an ARN: the page gives the key KMS's `key` type (`resources`, with
    KMS's prefix), whose ARN the key holds as KMS finds the key by what the header gives (`arnKeyResources`).
  - `s3express`: a CreateSession request naming the KMS key the session encrypts with is checked with that key's ARN
    as `s3express:x-amz-server-side-encryption-aws-kms-key-id`, read from the header the page names (`header`), whose
    absence its policy's Null condition on the key holds on; and a PutBucketInventoryConfiguration request with its
    `OptionalFields` as `s3express:InventoryAccessibleOptionalFields`, the key the page says directory buckets use in
    place of `s3:InventoryAccessibleOptionalFields`, read from the member the page names for that key.
  - `secretsmanager`: a CreateSecret or UpdateSecret request naming the secret's KMS key is checked with its `KmsKeyId`
    as `secretsmanager:KmsKeyId`, as it gives it, and with that key's ARN, as KMS finds the key by it, as
    `secretsmanager:KmsKeyArn` (`resources`), not with the key of a replica Region CreateSecret adds; one replicating
    a secret with each `Region` of its `AddReplicaRegions` as `secretsmanager:AddReplicaRegions`; and a RotateSecret
    request with whether it has `RotationRules` as `secretsmanager:ModifyRotationRules` (`presentMembers`).
- From the vendored sentences of a service's guide equating a key of the service with a global key
  (`EQUATED_KEY_FETCHERS`): an action listing the key takes it, holding the value the global key holds on the
  request (`equatedKeys`). `ec2:Region`, which the reference lists on every EC2 action, is `aws:RequestedRegion`, the
  Region the request is made in: "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition
  keys".
- From the vendored tables of the operations a namespace's `Request/` keys are available during
  (`AVAILABLE_KEY_FETCHERS`), where the reference lists those keys on the resource types the namespace's actions act on
  and not on the actions: `apigateway`, whose actions are HTTP methods. A key is read by its name after `Request/`, as
  any key is by its own, in each operation its row names, where the reference lists it on the action AWS authorizes
  the operation as or on a type that action acts on: CreateRestApi's `disableExecuteApiEndpoint` as
  `apigateway:Request/DisableExecuteApiEndpoint`, PutMethod's and v2 CreateRoute's `apiKeyRequired` as
  `apigateway:Request/ApiKeyRequired`, under the operation's own name. A JSON body is read under the names botocore
  sends its members by (v2's `ApiKeyRequired`, sent as `apiKeyRequired`). On an operation both of API Gateway's
  clients have, a member every client's request sends under one name, each page naming the operation for the key, is
  read in either API's request (CreateDeployment's `stageName`); one only some clients' requests carry, or only some
  pages name the operation for, is read in a request of those clients' APIs alone (`memberApis`, v2's
  `authorizerType` on CreateAuthorizer, and v1's `type`). A key no member of an operation's request is named as is
  read from the one `AVAILABLE_KEY_MEMBERS` gives it (`apigateway:Request/ApiName`, CreateRestApi's `name`), and a v1
  update from the value its patch operations leave at that member's path (`patchOperations[path=/name].value`).

- `transfer`: a CreateServer or UpdateServer request is checked with its `SecurityPolicyName`, `EndpointType` and
  `Protocols` as `transfer:RequestSecurityPolicyName`, `transfer:RequestServerEndpointType` and
  `transfer:RequestServerProtocols`, and a CreateServer one with its `Domain` as `transfer:RequestServerDomain`, each
  "passed in the request": a member left out gives its key no value.
- `cloudformation`: a CreateStackInstances, UpdateStackInstances, DeleteStackInstances or UpdateStackSet request is
  checked with its `Regions` as `cloudformation:TargetRegion`, and a CreateChangeSet one with the `ResourceType` of each
  of its `ResourcesToImport` as `cloudformation:ImportResourceTypes`.
- `account`, `ecr`, `iam`, `logs`, `servicequotas`, `wafv2` and `xray`: a request on an alternate contact or a Region of
  an account, on a registry's account setting, on a role, a login profile or an identity provider, on a delivery source
  or destination, on a service's quota, on a web ACL's logging or on a resource policy gives its key the member
  fetch_named_member_conditions.py names, whose docstring lists each.
- `cloudwatch`: a PutInsightRule request is checked with the log groups its rule names, read from the document in
  `RuleDefinition` (`cloudwatch:requestInsightRuleLogGroups` from `RuleDefinition#LogGroupNames.*`), as
  fetch_cloudwatch_insight_rule_conditions.py reads the CloudWatch user guide, and a request on managed rules with the
  resource each is for.
- `organizations`: a request on a policy is checked with the policy's type (`organizations:PolicyType`), which it says
  itself (the `Type` of a CreatePolicy, the `Filter` of a ListPolicies) or which the policy it names has
  (`namedRecordKeys`), as fetch_organizations_conditions.py reads the Organizations user guide.
- `redshift-data`: a request on a statement or a session is checked with the `aws:userid` of whoever submitted the one
  or opened the other (`redshift-data:statement-owner-iam-userid`, `redshift-data:session-owner-iam-userid`): that of
  the one it names (`namedRecordKeys`), and the caller's own on a request for the caller's (`callerUserKeys`), as
  fetch_redshift_data_conditions.py reads the Redshift management guide.
- `identitystore`: a request is checked with the primary Region of the identity store it names
  (`identitystore:PrimaryRegion`), and one on a user or a group with the issuers of the external identifiers that one
  has (`identitystore:UserExternalIdIssuers`, `identitystore:GroupExternalIdIssuers`; `namedRecordKeys`), as
  fetch_identitystore_conditions.py reads the Service Authorization Reference and AWS's managed policy.
- `connect`: a request within an instance is checked with the instance's ID (`connect:InstanceId`), read from its
  `InstanceId`, in the path for most (`PATH_MEMBER_NAMESPACES`), which may be the instance's ARN (`addressForms`), and one
  on a storage configuration with its `ResourceType` (`connect:StorageResourceType`), as fetch_connect_conditions.py
  reads the Amazon Connect administrator guide.
- `codebuild`: a request on a project or a fleet is checked with its arguments, and one that starts a build with the
  settings of its project that it overrides (`codebuild:source.buildspec` from `buildspecOverride.given()`), as
  fetch_codebuild_conditions.py reads the CodeBuild user guide. A key the reference types as a boolean, on an argument
  that is none, holds whether the request gives it (`given()`).
- `ssm`: the four resource data sync operations read `ssm:SyncType` from `SyncType`.
- `swf`: a request is checked with the parameters the SWF developer guide's API summary says can be constrained on its
  action: the task list it polls, counts or starts with (`swf:taskList.name`), the workflow or activity type it names,
  the name, version and default task list one registers, the type or the tag it filters executions by, and each of the
  first five tags of an execution it starts (`swf:tagList.member.0` from `tagList.at(0)`). The decisions a
  RespondDecisionTaskCompleted holds, which the guide lists as a pseudo API, are actions of their own (`pseudoActions`).

The table comes from two sources:

- AWS's Service Reference for each namespace, which gives each action's condition keys, for the action and
  for each resource type it acts on:

      https://servicereference.us-east-1.amazonaws.com/v1/<namespace>/<namespace>.json

- botocore's model of each SDK client a namespace is read from (Apache-2.0, https://github.com/boto/botocore, the
  pinned release), which gives where each request carries the value, and the vendored sources above.

`actions` holds every action that takes a key a namespace reads, with the ones it takes, and every operation a
vendored page names for a key that AWS authorizes under another action's name, under its own (`bedrock:Converse`),
whose request the reader reads apart from the action's own operation's. `members` holds, for
every action and key read from the request, the paths of the request members that carry it, as the request carries
them: dotted for a nested one, `*` for each element of a list or map in a JSON body, and in an XML
body the elements botocore names, a list's own by the name of its member (`ChangeBatch.Changes.Change.Action`). A
member of the query string is `?` and the parameter's name (`?remotePort`). A body a request names a member as the
whole of (`payload`) is that member, so its members are the body's (S3 CreateBucket's `LocationConstraint`). A
string member holding a JSON document is followed by `#` and the path inside the document
(`EventPattern#source.*`, each literal string of the pattern's `source`).
A Query request is read as a flat form, so a member found by its name must be top-level, one a vendored source gives
by its path is read there, and a list is each of the parameters botocore numbers its values as, the `*` standing for
the number (`TransitiveTagKeys.member.*`, `Destinations.member.*.Destination.ToAddresses.member.*`); an XML request is
read from its body, so its member must not be in the URI, nor reached through a map or a flattened list. A member in
a header, in any protocol, is `^` and the header's name (`^X-Amzn-SageMaker-Target-Model`), and holds one value.
A key read from the stored resource has no member. An operation botocore marks as served without credentials
(`authtype: none`, Smithy's `noAuth`), as STS's AssumeRoleWithSAML and AssumeRoleWithWebIdentity are, is read for no
key: the table gives what the caller's identity-based policy is checked with, and no identity-based policy is
evaluated for a call nobody signs.
`memberShapes` gives each member's botocore shape, which a service may spell its own way (Route 53's `DNSName`),
`memberTypes` its botocore type, so a boolean is read as the handler reads one. `inputMembers` maps a wire member
whose name differs to its SDK input path, retaining model names for headers, query parameters, path labels, XML
lists and payload wrappers, for a backend call whose input is a JSON object of SDK members. `omittedPlaces`, for a key read as a
format, the values of a member that leave its place, and the separator before it, out of the format (`DRAFT`, of a
guardrail's version), and `protocols` the protocol each action's request is read in, that of the SDK client whose
model gives its members; an action two clients' models give members of in two protocols (SES's SendEmail, v1's Query
form and v2's JSON body), or a member only one of its APIs has (`apis_carrying`), reads each member in a request of
its own API alone (`memberApis`). `addressForms` gives a
key a vendored source reads as an address how each value is read: its bare address (`addrSpec`) or the display name
in front of it (`displayName`), and one whose member takes an ARN in place of an ID as that ID (`arnId`); `memberHeaders` gives, for an action whose key a vendored source reads from the
header lines of a raw message where its members hold no value, the member carrying the message, the lines, and
whether the first instance of a line is read, as one mailbox, or every one, each an address list (SES's SendRawEmail,
its `From`, `To`, `Cc`, `Bcc` and `Return-Path`). `keyValues` gives the values a key supports, where the source of its
operation's parameters lists them (`airflow:ResourceType`'s `DAG`, `Connection` and on) or its row names the member of a
request that takes them (`rds:DatabaseEngine`, "refer to the engine parameter in CreateDBInstance API"), and `operationActions` the
action such a source says its operation is authorized as. `pseudoActions` gives an action whose request holds entries
that are actions of their own, each checked with a policy as a request is (SWF's decisions), the list they are in
(`entries`), each with the member of its attributes that gives each of its keys a value (`actions`), and the global keys
the source says are not available for one (`notCarried`), as it spells them. `keyTypes` gives each key the types
the reference gives it, so a key holding an ARN is given no value of another form. A member that takes a name as well
as an ARN (ECS's `cluster`, Secrets Manager's `SecretId`) gives such a key the ARN of the resource the name names
instead, the one `arnKeyResources` gives in the request resources table's spelling, which the request is checked on
as that table reads it: the type of the action's namespace whose ARN ends in the variable the member fills in the
action's own resources, or in all of its namespace's for an action whose own fill none from it
(`arn_key_resources`). A key whose member is a format of members, where a vendored page gives its type, gives the
format's first place the ARN of the resource of the ID it holds (Bedrock's guardrail, ahead of its version). A key
named as the ARN of a type, read from the member giving that resource's name, holds the ARN of the name, whatever the
name looks like (`name`: IoT's `thingName`, whose names may hold colons and start with `arn:`).
`associatedKeys` gives, for each action taking a key that holds the ARN of what a resource is associated with, the
`type` of what the ARN is of and where the action has it beside a member of its request: the resource the action is
checked on (`own`, CreateFunctionUrlConfig's function), or a member of the record of the resource it is checked on
(`record`, the `FunctionArn` of UpdateEventSourceMapping's `eventSourceMapping`); neither for an action that has it from
its request alone (`associated_reading`).
`recordKeys` gives, for each action on what a vendored page's key describes whose request sets no value for it, or whose
resource a vendored table says the key describes before the call, the ARN format of the resource the action is checked
on and the member of its record holding the key's value (`record_keys`, `held_keys`).
`namedRecordKeys` gives, for each action whose request names resources that hold a key's value, the member naming them
(`names`), their type and the member of their record that is read, and whether the key holds the VPC of the subnet
there (`vpc`): `glue:SubnetIds`, the `SubnetId` of each connection a CreateJob names (`named_record_keys`). A `refused`
one is of a service that refuses a request naming none it has.
`callerUserKeys` gives, for each action on what its caller owns, the keys holding the caller's `aws:userid`, with the
boolean member that has the request cover every session of the caller's role unless it is false (`roleLevel`).
`sourceMembers` gives, for an action whose request takes a key's value from what it names where it carries none of the
key's members, as a vendored page gives botocore's words for it (RDS's "Default: The same as source"), the member of
that resource's record the key holds, the value it holds where the record holds none of it, and each resource the
request may name it by, in the request resources table's spelling (`source_members`).
`keyResourceTypes` gives, for each action, the keys of `actions` the reference lists on some of the resource types
the action acts on, neither on all of them nor on the action itself, with those types: such a key is in the context
of a check on a resource of those types alone ("Pay close attention to whether the key is in the same row as a
specific resource type"), so ModifyInstanceAttribute's `ec2:Attribute/InstanceType` is not in the context of the
security groups it names (`key_resource_types`). `actionResourceTypes` gives each such action's rows: a resource of a
type the action has no row for is one the reference does not tell the keys of, so its check keeps them (PUT's rows
name no Method, though PutMethod puts one) (`action_resource_types`).

The two gates split along the sources:

- `--check` is offline and needs the pinned botocore: `members`, `memberShapes`, `memberTypes` and `protocols` must be
  exactly what botocore and the vendored sources give for `actions`, `keyTypes` must give each key of `actions`, and
  `keyResourceTypes` must be there, each of its keys taken by its action or by an operation authorized as it, and
  `actionResourceTypes` must give each of its actions rows holding its keys' types.
- `--verify` is online and needs the pinned botocore too, since the name reading decides which keys an action's
  request carries: `actions`, `keyTypes`, `keyResourceTypes` and `actionResourceTypes` must be exactly what the
  reference gives, and each
  vendored source must still say what its page does.

Run from anywhere in the repo:
    python3 tools/aws/regen_request_condition_keys.py           # rewrite the vendored file in place
    python3 tools/aws/regen_request_condition_keys.py --check   # offline: members match botocore
    python3 tools/aws/regen_request_condition_keys.py --verify  # online: actions match AWS
    python3 tools/aws/regen_request_condition_keys.py --source-dir <dir>  # read saved <namespace>.json files
"""
from __future__ import annotations

import argparse
import fnmatch
import functools
import importlib
import json
import re
import sys
from collections.abc import Callable, Iterable
from pathlib import Path
from typing import NamedTuple

import fetch_acm_conditions
import fetch_apigateway_conditions
import fetch_autoscaling_conditions
import fetch_autoscaling_group_conditions
import fetch_autoscaling_subnet_conditions
import fetch_autoscaling_traffic_conditions
import fetch_batch_conditions
import fetch_bedrock_agentcore_conditions
import fetch_bedrock_conditions
import fetch_bedrock_guardrail_conditions
import fetch_bedrock_inline_agent_conditions
import fetch_cloudwatch_insight_rule_conditions
import fetch_codebuild_conditions
import fetch_connect_conditions
import fetch_ec2_attribute_key
import fetch_ec2_equated_condition_keys
import fetch_ecs_conditions
import fetch_elasticbeanstalk_conditions
import fetch_elasticloadbalancing_conditions
import fetch_eic_tunnel_parameters
import fetch_eks_conditions
import fetch_elasticache_conditions
import fetch_emr_containers_conditions
import fetch_eventbridge_conditions
import fetch_glue_connection_conditions
import fetch_identitystore_conditions
import fetch_kms_attestation
import fetch_kms_conditions
import fetch_lambda_conditions
import fetch_lambda_function_url_permissions
import fetch_lambda_permissions
import fetch_lambda_vpc_conditions
import fetch_memorydb_conditions
import fetch_mwaa_airflow_access
import fetch_named_member_conditions
import fetch_organizations_conditions
import fetch_payment_cryptography_conditions
import fetch_ram_request_conditions
import fetch_rds_conditions
import fetch_redshift_data_conditions
import fetch_route53_conditions
import fetch_s3_conditions
import fetch_s3express_conditions
import fetch_s3tables_conditions
import fetch_sagemaker_conditions
import fetch_secretsmanager_conditions
import fetch_securityhub_conditions
import fetch_ses_address_conditions
import fetch_ses_api_versions
import fetch_ses_endpoint_conditions
import fetch_ses_mail_manager_conditions
import fetch_ses_sending_conditions
import fetch_stepfunctions_version_permissions
import fetch_swf_conditions
import fetch_sts_conditions
import fetch_sts_source_identity
import http_fetch
from regen_dynamodb_condition_keys import member_paths
from regen_iam_no_auth_operations import served_unsigned
from regen_iam_request_resources import CREATING_RE, USED_TO_RE, _filling, _lead, stem
from regen_iam_tag_on_create import _condition_keys, _resource_keys
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model
from served_namespaces import served_namespaces

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/request-condition-keys.json"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/"
SERVICE_NAMESPACES = REPO_ROOT / "src/main/resources/aws/iam-service-namespaces.json"
FLAT_PROTOCOLS = ("query", "ec2")
# The protocols whose requests are told apart by their path, which names the resource.
REST_PROTOCOLS = ("rest-json", "rest-xml")
# The last step of a path that holds how many a list of a flat form has, in place of the `*` standing for each of them:
# its structures (`NodeGroupConfiguration.count()`), or its different values (`PreferredAvailabilityZones.distinct()`).
COUNT_STEPS = {"count()": "structure", "distinct()": "scalar"}
# The last step of a path in a JSON or CBOR body that holds whether the request gives what is there
# (`buildspecOverride.given()`).
GIVEN_STEP = "." + fetch_codebuild_conditions.GIVEN
# A step of a member's path to the one element of a list at a place in it, counted from none (`tagList.at(0)`).
ELEMENT_STEP_RE = fetch_elasticache_conditions.ELEMENT_STEP_RE
# A `<Member>=<value>` part of a key's format, and a member's place in the format the table writes.
FORMAT_VALUE_RE = re.compile(r"(?P<member>[A-Za-z]+)=<[a-z-]+>")
FORMAT_PLACE_RE = re.compile(r"\{(?P<member>[A-Za-z]+)}")
# A place of a key's member that is a format of members, as the table writes it: the member whose value it holds, as
# the resolver reads it (a path, or a header after ^).
MEMBER_PLACE_RE = re.compile(r"\{(?P<member>[^}]+)}")
# botocore's sentence on two members of a request, of which it gives one (`alternate_members`).
EITHER_RE = re.compile(r"\bYou must specify either (?P<one>[a-z ]+?) or (?P<other>[a-z ]+?)(?:, but not both)?\.")

# CONDITION_SOURCES: the namespaces whose documentation says which request member carries a key, where neither
# botocore nor the Service Reference says it, with their botocore model and the vendored page that says so. Granted
# for EventBridge: its user guide's table of condition keys gives `events:source`, `events:detail-type` and the
# `events:detail.*` keys as "the literal string for the <field> field of the event", which a rule's "event pattern"
# gives ("EventPattern is a mandatory argument to PutRule"), and `events:TargetArn` as "the ARN of the target for the
# rule"; tools/aws/fetch_eventbridge_conditions.py vendors that page and `vendored_service` reads it. And granted for
# EKS: the Service Authorization Reference's table of the keys EKS defines gives `eks:principalArn`,
# `eks:kubernetesGroups`, `eks:policyArn` and `eks:namespaces` as "the <member> present in the access entry requests"
# or in "the associate / disassociate access policy requests", and `eks:accessEntryType` and `eks:username` as "the
# access entry type" and "the Kubernetes username" present in them, read from the member the last word names where
# botocore's documentation of it has the words before it ("The type of the new access entry", "The username to
# authenticate to Kubernetes with"); tools/aws/fetch_eks_conditions.py vendors that page and `vendored_service` reads
# it. And granted for Route 53: its developer guide's table of condition keys gives
# `route53:VPCs` as "a list of VPCs in the request of" the six VPC association operations, "in the format of
# VPCId=<vpc-id>,VPCRegion=<region>"; tools/aws/fetch_route53_conditions.py vendors that page and `vendored_service`
# reads it, and as "a list of DNS record names", "DNS record types" and "actions" "in the request of
# ChangeResourceRecordSets", which that script reads as the request's `name`, `type` and `action`. And granted for
# Lambda: the Service Authorization Reference's table of the keys Lambda defines gives
# `lambda:Request/WebFunctionAuthType` as "the auth type specified in the request" of three operations, and
# `lambda:Resource/WebFunctionAuthType` as "the auth type configured on the web function endpoint resource";
# tools/aws/fetch_lambda_conditions.py vendors that page and `vendored_service` reads it, the first from the request's
# `authType`, the second from the stored endpoint; and its developer guide's page on function URL access control lists
# "lambda:CreateFunctionUrlConfig – Create a function URL and set its AuthType" and "lambda:UpdateFunctionUrlConfig –
# Update a function URL configuration and its AuthType" among the actions configuring a URL, and
# "lambda:FunctionUrlAuthType – Defines an enum value describing the auth type that your function URL uses" among its
# keys; tools/aws/fetch_lambda_function_url_permissions.py vendors that page and `vendored_service` reads the key from
# the two requests' `AuthType`, in botocore's `lambda` model, as Lambda Web Functions' keys are read in its
# `lambda-web` model; and its page on fine-tuning policies says "Event source mappings are always associated with a
# function. You can also use the lambda:FunctionArn condition to restrict actions by associated function";
# tools/aws/fetch_lambda_permissions.py vendors that page and `vendored_service` reads the key as the ARN of the
# function associated with the mapping an action is on (`associated`, `associated_reading`). And granted for STS: the IAM user guide's page on source identity says "to pass source identity while
# assuming a role, use the -–source-identity AWS CLI option or the SourceIdentity AWS API parameter", and "when an
# identity sets a source identity, the sts:SourceIdentity key is present in the request";
# tools/aws/fetch_sts_source_identity.py vendors that page and `vendored_service` reads it. Its page on the condition
# keys gives the keys of a web identity token's audiences, scopes and subject mode and of AssumeRoot's policy, and
# tools/aws/fetch_sts_conditions.py vendors what it and the AWS STS API reference say each is read from. And granted
# for S3 Tables:
# the Service Authorization Reference's table of the keys S3 Tables defines gives `s3tables:tableName` as "the name of
# the tables in the table bucket", which botocore's table operations name as their `name` ("The name of the table.");
# tools/aws/fetch_s3tables_conditions.py vendors that page and `vendored_service` reads it. And granted for Bedrock:
# the Service Authorization Reference's table of the keys Bedrock defines gives `bedrock:GuardrailIdentifier` as "the
# GuardrailIdentifier containing the GuardrailArn or the GuardrailArn:NumericVersion", InvokeModel's API reference
# page gives `guardrailVersion` as "the version number for the guardrail. The value can also be DRAFT", and the user
# guide's page on enforcing guardrails names the inference APIs the key applies to and shows a numeric version's value
# as the ARN followed by `:1` and the DRAFT version's as the ARN alone, which the reference's table of the resource
# types Bedrock defines gives as the ARN of a `guardrail`; tools/aws/fetch_bedrock_guardrail_conditions.py vendors the
# three pages and `vendored_service` reads them. And granted for Bedrock's control plane: the reference's table gives
# `bedrock:DataRetentionMode` as "the specified Data Retention Mode", the user guide's page on data retention says
# "The bedrock-mantle:DataRetentionMode and bedrock:DataRetentionMode condition keys control which mode can be set"
# and names the operations setting one in its example policy, and its page on trusted access programs says "The
# bedrock:TrustedAccessProgramOptIn condition key contains the requested value, which is enabled, disabled, or
# inherit" and names the operations taking it in its table; the API reference's page of each operation gives the
# member of those words (PutAccountDataRetention's `mode`, "The data retention mode to set for the account") or of
# those valid values (`optIn`); tools/aws/fetch_bedrock_conditions.py vendors those pages and `vendored_service`
# reads them, in botocore's `bedrock` model. And granted for Bedrock's agents: the reference's table gives
# `bedrock:InlineAgentName` as "the Inline Agent Names, this will be used in InvokeInlineAgent API names", and the
# API reference's page on that operation says it "Invokes an inline Amazon Bedrock agent" and gives its request's
# `agentName` as "The name for the agent."; tools/aws/fetch_bedrock_inline_agent_conditions.py vendors both pages and
# `vendored_service` reads them, in botocore's `bedrock-agent-runtime` model.
# And granted for SageMaker: the reference's table of the keys SageMaker defines gives each as what is "associated with
# the resource in the request" in the words of the members holding it ("the list of all instance types", an
# `InstanceType`; "the network isolation", `EnableNetworkIsolation`), and three operations' API reference pages say
# their own `KmsKeyId` encrypts their storage volumes, which `sagemaker:VolumeKmsKeyArn` is the ARN of the key of;
# tools/aws/fetch_sagemaker_conditions.py vendors them, with the ARN of KMS's `key` and of the two SageMaker types a
# request names by name, and `vendored_service` reads them (`anywhere`).
# And granted for KMS: the Service Authorization Reference's
# table of the keys KMS defines gives `kms:CallerAccount` as "based on the AWS account ID of the caller", and
# `kms:EncryptionContextKeys` as evaluating "only the key in each key-value encryption context pair", where
# `kms:EncryptionContext:${EncryptionContextKey}` "evaluates the key and value in each key-value encryption context
# pair"; and the KMS developer guide's section of each key names the parameter it reads where none is named as it,
# what a request without one gives ("If the request doesn't include the PolicyName parameter, the value of the
# condition key is default"), and the resources one compares ("whether the request specifies a destination KMS key
# that is the same one used for the original encryption"); tools/aws/fetch_kms_conditions.py vendors both pages and
# `vendored_service` reads them. And granted for EMR on EKS: the Service Authorization Reference's table of the keys
# EMR on EKS defines gives `emr-containers:JobTemplateArn` as "the job template arn present in the request", its table
# of resource types gives `jobTemplate` the ARN ending in `${JobTemplateId}`, and StartJobRun's API reference page
# gives `jobTemplateId` as "The job template ID to be used to start the job run";
# tools/aws/fetch_emr_containers_conditions.py vendors both pages and `vendored_service` reads them. And granted for
# AWS Batch: the Service Authorization Reference's table of the keys AWS Batch defines gives what each holds, "the image
# used to start a container" and the same "for an Amazon EKS job", the API reference's pages on the data types of a job
# definition the member named as each key is, and the user guide's page on the awslogs log driver the options the
# `AWSLogs` keys are named for; tools/aws/fetch_batch_conditions.py vendors them and `vendored_service` reads them
# (`types`). And granted for
# RAM: the user guide's list of condition keys gives `ram:RequestedAllowsExternalPrincipals` as "whether the service
# request includes the allowExternalPrincipals parameter and whether its argument matches", and
# `ram:RequestedPrincipals`, `ram:RequestedResourceArns` and `ram:RequestedPermissionArns` as the principals, resources
# and permissions "in the request", and the API reference gives the operations that take the parameter;
# tools/aws/fetch_ram_request_conditions.py vendors them and `vendored_service` reads them. And granted for
# ECS: the Service Authorization Reference's table of the keys ECS defines gives `ecs:namespace` as "the ARN of AWS
# Cloud Map namespace", its list of services gives "AWS Cloud Map (servicediscovery)", and that service's table of
# resource types gives `namespace` its ARN; the same table names `enableECSManagedTags` in the row of
# `ecs:enable-ecs-managed-tags`, the developer guide's page on Fargate ephemeral storage keys names
# `fargateEphemeralStorageKmsKeyId` as the condition key of its policies, and its ECS Exec page turns ECS Exec on with
# the AWS CLI flag spelled as `ecs:enable-execute-command` beside a policy of the key; tools/aws/fetch_ecs_conditions.py
# vendors the five pages and `vendored_service` reads them. And granted for S3: the S3 user guide's page on SSE-KMS
# says a policy gives
# `s3:x-amz-server-side-encryption-aws-kms-key-id` as "a key Amazon Resource Name (ARN) that is in the
# arn:aws:kms:region:acct-id:key/key-id format" and that "the AWS KMS key ID that Amazon S3 uses for object encryption
# must match the AWS KMS key ID in the policy", the Service Authorization Reference's list of services gives "AWS Key
# Management Service (kms)", and that service's table of resource types gives `key` that ARN;
# tools/aws/fetch_s3_conditions.py vendors the four pages and `vendored_service` reads them, and the user guide's page
# on S3 and IAM, which `same_name` reads. And granted for S3 Express: the S3 user guide's page on SSE-KMS in directory
# buckets says a bucket policy with a Null condition on `s3express:x-amz-server-side-encryption-aws-kms-key-id` denies
# s3express:CreateSession "if the CreateSession request doesn't include an x-amz-server-side-encryption-aws-kms-key-id
# header", and gives the key the format of a KMS key's ARN as the S3 page does; its page of example bucket policies
# says "For directory buckets, use the s3express:InventoryAccessibleOptionalFields condition key instead of
# s3:InventoryAccessibleOptionalFields", whose member its passage names; tools/aws/fetch_s3express_conditions.py vendors
# them and `vendored_service` reads them (`header`). And granted for Secrets
# Manager: the Service Authorization Reference's table of the keys Secrets Manager defines gives
# `secretsmanager:KmsKeyArn` as "the key ARN of the KMS key in the request", `secretsmanager:KmsKeyId` as its "key
# identifier", `secretsmanager:AddReplicaRegions` as "the list of Regions in which to replicate the secret" and
# `secretsmanager:ModifyRotationRules` as "whether the rotation rules of the secret are to be modified", and the API
# reference's page on each operation gives the member holding it, `KmsKeyId` ("The ARN, key ID, or alias of the AWS KMS
# key that Secrets Manager uses to encrypt the secret value in the secret"), the `Region` of each of
# `AddReplicaRegions` and `RotationRules`; tools/aws/fetch_secretsmanager_conditions.py vendors them, with the ARN of
# KMS's `key`, and `vendored_service` reads them. And granted for Security Hub: the reference's table gives
# `securityhub:TargetAccount` as "the AwsAccountId field that is specified in the request", which each finding of a
# BatchImportFindings has, and `securityhub:ASFFSyntaxPath/${ASFFSyntaxPath}` as "the specified fields and values in the
# request", and the user guide's page on BatchUpdateFindings lists the fields a request updates and names the key of a
# specific one (`securityhub:ASFFSyntaxPath/Workflow.Status`), "rather than a parent-level field";
# tools/aws/fetch_securityhub_conditions.py vendors them, a key for each specific field, which the reference's key with
# the variable lists on the action (`_listed_in`), and `vendored_service` reads them (`path`). And granted for Step
# Functions: the developer guide's page on authorizing versions and aliases says "A qualifier refers to a version number
# or an alias name", shows a state machine ARN that "uses an alias named PROD as the qualifier", names
# `states:StateMachineQualifier` as the key scoping a version or an alias down, and lists the actions taking it; AWS's
# evaluation suite records that CreateStateMachineAlias and UpdateStateMachineAlias "must list BOTH the alias name being
# written AND every version in its routingConfiguration"; tools/aws/fetch_stepfunctions_version_permissions.py vendors
# both and `vendored_service` reads them (`qualifiers`). And granted for SES: AWS's emulator of SES authorizes a send
# under `ses:FromAddress`, `ses:FromDisplayName`, `ses:Recipients` and `ses:FeedbackAddress`, "the ones the IAM Service
# Authorization Reference lists for this service's email-sending actions", each taken from the request's From value,
# recipients and Return-Path, which each of its handlers passes from the members of its request, and from the header
# lines of a raw message where they hold none; AWS's evaluation suite records `ses:FromAddress` read from a SendEmail's
# `Source` on real AWS; tools/aws/fetch_ses_sending_conditions.py vendors both and `vendored_service` reads them
# (`forms`, `headers`). SES's developer guide pairs its Mail Manager keys with the words of what each restricts,
# which the Mail Manager API reference gives a member of, read in the `mailmanager` client's model;
# tools/aws/fetch_ses_mail_manager_conditions.py vendors them (`resources`). Its table of sending keys gives
# `ses:MultiRegionEndpointId` as what endpoint ID a send uses, and its page on global endpoints the parameter of those
# APIs taking the endpoint ID, read in the `sesv2` client's model as the member botocore spells as it;
# tools/aws/fetch_ses_endpoint_conditions.py vendors both. Its page on controlling access gives `ses:ApiVersion` the
# value `2` in a policy allowing "the SES actions of API version 2", and names version 1 by "the aws ses CLI commands";
# its page on configuration sets names "the Amazon SES API v2" by "the aws sesv2 create-configuration-set command";
# a measurement on AWS, published with the calls it made, has a SendEmail through the `sesv2` client pass that policy
# and one through `ses` refused; AWS's data perimeter examples restrict v1's sends by a statement on `1` over actions
# all of which botocore's `ses` model has and some of which its `sesv2` model lacks; tools/aws/fetch_ses_api_versions.py
# vendors them and `vendored_service` reads the value each version's client takes (`apiValues`). Its table of sending
# keys gives its address keys on SendEmail and SendBounce too, which AWS's emulator reads on v1's sends alone: each
# version's API reference gives the member of an API's request that is the address a row names, and the guide's page
# on transactional email and AWS's data perimeter examples name the member of v2's SendEmail `ses:FromAddress` and
# `ses:Recipients` restrict; tools/aws/fetch_ses_address_conditions.py vendors them, each read in the model of the
# client whose API it is read on (`client`). And granted for Elastic Beanstalk: its developer guide's list of condition
# keys gives `elasticbeanstalk:FromApplicationVersion` and `elasticbeanstalk:FromConfigurationTemplate` as "a
# dependency or a constraint on an input parameter", their examples saying each "constrains the VersionLabel parameter"
# and "the TemplateName parameter" of the UpdateEnvironment they allow, and AWS's evaluation suite grants
# CreateConfigurationTemplate under `elasticbeanstalk:FromSolutionStack` the ARN of the solution stack its
# `SolutionStackName` names, which AWS's emulator of Elastic Beanstalk gives CreateEnvironment's condition context from
# the same member; tools/aws/fetch_elasticbeanstalk_conditions.py vendors them with each key's resource type and its ARN
# from the Service Reference, and `vendored_service` reads them (`resources`). And for MemoryDB: the Service
# Authorization Reference's row of `memorydb:TLSEnabled` gives "the TLSEnabled parameter present in the request or
# defaults to true value if parameter is not present", read at that member where a request has it and true on the other
# operations listing the key (`operationValues`), and that of `memorydb:UserAuthenticationMode` "the
# UserAuthenticationMode.Type parameter", read at the field of the member holding every value its developer guide's
# policies give the key; tools/aws/fetch_memorydb_conditions.py vendors both. And for ElastiCache: the reference's rows
# name the parameters each key is, and what it holds without them; where a row leaves open how several parameters go
# together, the ElastiCache guide's example policies, botocore's documentation of them and the CloudFormation template
# reference say it, each sentence vendored beside its row; tools/aws/fetch_elasticache_conditions.py vendors both, with
# the value by what the members hold (`cases`). And for AWS Payment Cryptography: the
# Service Authorization Reference's rows give each key a request carries as the member of its name "specified in the
# request", read wherever the request holds a member of that name (`payment-cryptography:WrappingKeyIdentifier`, in
# each member of the request's key material that holds one), or as "the type of key material being imported" followed
# by a bracketed list of names, read as the name of each of those members the request gives (`names`), each on the
# operations its row names, or as "whether the request is to" do something, read as true where the request has the
# member of the key's name the user guide's sample of doing it carries (`names`, with `given` and `value`);
# tools/aws/fetch_payment_cryptography_conditions.py vendors them.
# Each file is written by its own script from the page, unchanged, and nothing about an operation is stated here.
CONDITION_SOURCES: dict[str, list[dict]] = {
    "acm": [{"model": "acm", "source": fetch_acm_conditions.OUTPUT, "fetcher": fetch_acm_conditions}],
    "elasticloadbalancing": [{"model": "elbv2", "source": fetch_elasticloadbalancing_conditions.OUTPUT,
                              "fetcher": fetch_elasticloadbalancing_conditions}],
    "eks": [{"model": "eks", "source": REPO_ROOT / "tools/aws/sources/eks-condition-keys.json",
             "fetcher": fetch_eks_conditions}],
    "events": [{"model": "events", "source": REPO_ROOT / "tools/aws/sources/eventbridge-condition-keys.json",
                "fetcher": fetch_eventbridge_conditions}],
    "lambda": [{"model": "lambda-web", "source": REPO_ROOT / "tools/aws/sources/lambda-condition-keys.json",
                "fetcher": fetch_lambda_conditions},
               {"model": "lambda", "source": REPO_ROOT / "tools/aws/sources/lambda-function-url-permissions.json",
                "fetcher": fetch_lambda_function_url_permissions},
               {"model": "lambda", "source": REPO_ROOT / "tools/aws/sources/lambda-permissions.json",
                "fetcher": fetch_lambda_permissions},
               {"model": "lambda", "source": REPO_ROOT / "tools/aws/sources/lambda-vpc-condition-keys.json",
                "fetcher": fetch_lambda_vpc_conditions}],
    "route53": [{"model": "route53", "source": REPO_ROOT / "tools/aws/sources/route53-condition-keys.json",
                 "fetcher": fetch_route53_conditions}],
    "sts": [{"model": "sts", "source": REPO_ROOT / "tools/aws/sources/sts-source-identity.json",
             "fetcher": fetch_sts_source_identity},
            {"model": "sts", "source": fetch_sts_conditions.OUTPUT, "fetcher": fetch_sts_conditions}],
    "s3tables": [{"model": "s3tables", "source": REPO_ROOT / "tools/aws/sources/s3tables-condition-keys.json",
                  "fetcher": fetch_s3tables_conditions}],
    "batch": [{"model": "batch", "source": fetch_batch_conditions.OUTPUT, "fetcher": fetch_batch_conditions}],
    "bedrock": [{"model": "bedrock-runtime",
                 "source": REPO_ROOT / "tools/aws/sources/bedrock-guardrail-condition-keys.json",
                 "fetcher": fetch_bedrock_guardrail_conditions},
                {"model": "bedrock", "source": REPO_ROOT / "tools/aws/sources/bedrock-condition-keys.json",
                 "fetcher": fetch_bedrock_conditions},
                {"model": "bedrock-agent-runtime",
                 "source": REPO_ROOT / "tools/aws/sources/bedrock-inline-agent-condition-keys.json",
                 "fetcher": fetch_bedrock_inline_agent_conditions}],
    "sagemaker": [{"model": "sagemaker", "source": REPO_ROOT / "tools/aws/sources/sagemaker-condition-keys.json",
                   "fetcher": fetch_sagemaker_conditions}],
    "kms": [{"model": "kms", "source": REPO_ROOT / "tools/aws/sources/kms-condition-keys.json",
             "fetcher": fetch_kms_conditions},
            {"model": "kms", "source": REPO_ROOT / "tools/aws/sources/kms-attestation.json",
             "fetcher": fetch_kms_attestation}],
    "ecs": [{"model": "ecs", "source": REPO_ROOT / "tools/aws/sources/ecs-condition-keys.json",
             "fetcher": fetch_ecs_conditions}],
    "elasticbeanstalk": [{"model": "elasticbeanstalk", "source": fetch_elasticbeanstalk_conditions.OUTPUT,
                          "fetcher": fetch_elasticbeanstalk_conditions}],
    "s3": [{"model": "s3", "source": REPO_ROOT / "tools/aws/sources/s3-condition-keys.json",
            "fetcher": fetch_s3_conditions}],
    "s3express": [{"model": "s3", "source": REPO_ROOT / "tools/aws/sources/s3express-condition-keys.json",
                   "fetcher": fetch_s3express_conditions}],
    "rds": [{"model": "rds", "source": REPO_ROOT / "tools/aws/sources/rds-condition-keys.json",
             "fetcher": fetch_rds_conditions}],
    "secretsmanager": [{"model": "secretsmanager",
                        "source": REPO_ROOT / "tools/aws/sources/secretsmanager-condition-keys.json",
                        "fetcher": fetch_secretsmanager_conditions}],
    "securityhub": [{"model": "securityhub", "source": REPO_ROOT / "tools/aws/sources/securityhub-condition-keys.json",
                     "fetcher": fetch_securityhub_conditions}],
    "autoscaling": [{"model": "autoscaling",
                     "source": REPO_ROOT / "tools/aws/sources/autoscaling-condition-keys.json",
                     "fetcher": fetch_autoscaling_conditions},
                    {"model": "autoscaling",
                     "source": REPO_ROOT / "tools/aws/sources/autoscaling-traffic-condition-keys.json",
                     "fetcher": fetch_autoscaling_traffic_conditions},
                    {"model": "autoscaling",
                     "source": REPO_ROOT / "tools/aws/sources/autoscaling-subnet-condition-keys.json",
                     "fetcher": fetch_autoscaling_subnet_conditions},
                    {"model": "autoscaling", "source": fetch_autoscaling_group_conditions.OUTPUT,
                     "fetcher": fetch_autoscaling_group_conditions}],
    "elasticache": [{"model": "elasticache", "source": fetch_elasticache_conditions.OUTPUT,
                     "fetcher": fetch_elasticache_conditions}],
    "memorydb": [{"model": "memorydb", "source": fetch_memorydb_conditions.OUTPUT,
                  "fetcher": fetch_memorydb_conditions}],
    "payment-cryptography": [{"model": "payment-cryptography", "source": fetch_payment_cryptography_conditions.OUTPUT,
                              "fetcher": fetch_payment_cryptography_conditions}],
    "bedrock-agentcore": [{"model": "bedrock-agentcore",
                           "source": REPO_ROOT / "tools/aws/sources/bedrock-agentcore-condition-keys.json",
                           "fetcher": fetch_bedrock_agentcore_conditions}],
    "emr-containers": [{"model": "emr-containers",
                        "source": REPO_ROOT / "tools/aws/sources/emr-containers-condition-keys.json",
                        "fetcher": fetch_emr_containers_conditions}],
    "glue": [{"model": "glue", "source": fetch_glue_connection_conditions.OUTPUT,
              "fetcher": fetch_glue_connection_conditions}],
    **{fetcher.namespace: [{"model": fetcher.model, "source": fetcher.OUTPUT, "fetcher": fetcher}]
       for fetcher in fetch_named_member_conditions.FETCHERS},
    "ram": [{"model": "ram", "source": REPO_ROOT / "tools/aws/sources/ram-request-condition-keys.json",
             "fetcher": fetch_ram_request_conditions}],
    "states": [{"model": "stepfunctions",
                "source": REPO_ROOT / "tools/aws/sources/stepfunctions-version-permissions.json",
                "fetcher": fetch_stepfunctions_version_permissions}],
    "cloudwatch": [{"model": "cloudwatch", "source": fetch_cloudwatch_insight_rule_conditions.OUTPUT,
                    "fetcher": fetch_cloudwatch_insight_rule_conditions}],
    "organizations": [{"model": "organizations", "source": fetch_organizations_conditions.OUTPUT,
                       "fetcher": fetch_organizations_conditions}],
    "identitystore": [{"model": "identitystore", "source": fetch_identitystore_conditions.OUTPUT,
                       "fetcher": fetch_identitystore_conditions}],
    "redshift-data": [{"model": "redshift-data", "source": fetch_redshift_data_conditions.OUTPUT,
                       "fetcher": fetch_redshift_data_conditions}],
    "connect": [{"model": "connect", "source": fetch_connect_conditions.OUTPUT, "fetcher": fetch_connect_conditions}],
    "codebuild": [{"model": "codebuild", "source": fetch_codebuild_conditions.OUTPUT,
                   "fetcher": fetch_codebuild_conditions}],
    "swf": [{"model": "swf", "source": fetch_swf_conditions.OUTPUT, "fetcher": fetch_swf_conditions}],
    "ses": [{"model": "ses", "source": REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json",
             "fetcher": fetch_ses_sending_conditions},
            {"model": "mailmanager", "source": REPO_ROOT / "tools/aws/sources/ses-mail-manager-condition-keys.json",
             "fetcher": fetch_ses_mail_manager_conditions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-endpoint-condition-keys.json",
             "fetcher": fetch_ses_endpoint_conditions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-api-versions.json",
             "fetcher": fetch_ses_api_versions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-address-condition-keys.json",
             "fetcher": fetch_ses_address_conditions}],
}

# PARAMETER_SOURCES: the namespaces with an operation botocore does not model, with the vendored source of the
# parameters its request carries, read by name as botocore's members are (`parameter_model`), and of the keys that are
# of what the request asks for (`parameter_candidates`). Granted for EC2 Instance Connect: OpenTunnel is a WebSocket
# upgrade to a URL the AWS CLI presigns, and its EC2 Instance Connect customization builds the URL's query string from
# `instanceConnectEndpointId`, `remotePort`, `privateIpAddress` and `maxTunnelDuration`; the EC2 user guide's page on
# the endpoint's permissions gives `ec2-instance-connect:remotePort`, `...privateIpAddress` and `...maxTunnelDuration`
# as "the port on the instance that can be used to establish a TCP connection", its destination private IP address
# and its maximum duration, of the connection the OpenTunnel action "grants permission to establish";
# tools/aws/fetch_eic_tunnel_parameters.py vendors both. Granted for Amazon MWAA: its web server calls CheckAuthorization
# for a user signed in to Apache Airflow with IAM Identity Center, and the MWAA user guide shows CloudTrail records of
# it, one refused as airflow:AccessAirflowResource, whose requestParameters are the members named as that action's
# condition keys; tools/aws/fetch_mwaa_airflow_access.py vendors them with the guide's table of those keys.
PARAMETER_SOURCES: dict[str, dict] = {
    "ec2-instance-connect": {"source": REPO_ROOT / "tools/aws/sources/ec2-instance-connect-tunnel-parameters.json",
                             "fetcher": fetch_eic_tunnel_parameters},
    "airflow": {"source": REPO_ROOT / "tools/aws/sources/mwaa-airflow-access.json",
                "fetcher": fetch_mwaa_airflow_access},
}


@functools.cache
def same_name() -> dict[str, dict]:
    """Each namespace a vendored page (`CONDITION_SOURCES`) says every key of is given by the request member of the
    key's own name (`sameName`), with what the page says: the S3 user guide's page on S3 and IAM, "Each Amazon S3
    condition key maps to the same name request header allowed by the API on which the condition can be set", with its
    example, "the condition key s3:VersionId used to grant conditional permission for the s3:GetObjectVersion
    permission defines behavior of the versionId query parameter that you set in a GET Object request"."""
    found = {}
    for granted in (each for sources in CONDITION_SOURCES.values() for each in sources):
        page = json.loads(granted["source"].read_text(encoding="utf-8")).get("sameName")
        if page is not None:
            if page["namespace"] in found:
                raise ValueError(f"two vendored pages say what gives each key of {page['namespace']}")
            found[page["namespace"]] = page
    return found


@functools.cache
def versioned() -> dict[str, dict]:
    """Each operation AWS authorizes as another action when its request names a version, by namespace: the action
    without the version, the one with it, and the parameter naming it (`s3:GetObjectVersion`, a GetObject naming a
    `versionId`), from the generated authorized actions table."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["versioned"]


def same_name_locations(namespace: str, models: dict[str, dict]) -> frozenset[str]:
    """Where botocore sends a member a key of `namespace` is read from under the key's own name, its `locationName`,
    letter case aside, as a vendored page says (`same_name`): the location the page names, a header, and the location
    of the parameter its example names in the requests of the operations AWS authorizes as the example's action when
    they name it (`versioned`), the query string of GetObject's `versionId`. Empty for a namespace no page says it of,
    whose keys are read under their members' own names alone."""
    page = same_name().get(namespace)
    if page is None:
        return frozenset()
    example = page["example"]
    operations = {operation for operation, entry in versioned().get(namespace, {}).items()
                  if entry["with"] == example["action"] and entry["parameter"] == example["parameter"]}
    found = {member.get("location") for model in models.values() for name, operation in model["operations"].items()
             if name in operations and "input" in operation
             for member in model["shapes"][operation["input"]["shape"]]["members"].values()
             if member.get("locationName") == example["parameter"]}
    if len(found) != 1:
        raise ValueError(f"{namespace}'s page names {example['action']}'s {example['parameter']}, which botocore sends "
                         f"in {sorted(map(str, found))}, not in one place: the page or the versioned table changed")
    return frozenset({page["location"], *found})


class Everywhere(NamedTuple):
    """The members a vendored page gives a key's values by their names (`anywhere`), read wherever the request of an
    operation holds one: the name alone, or after that of the structure holding it (`ServerlessConfig.MaxConcurrency`),
    `*` standing for any letters of either (`*Output*.KmsKeyId`); the members of one operation's request alone, by
    their paths from its top level (`own`); and the member of each data type a page gives (`types`, AWS Batch's
    `image` of a `ContainerProperties`), read in every structure of that type a request holds, or, where the page names
    an entry of that member, a map (`entry`), that entry of it (`options.awslogs-group`)."""
    names: tuple[str, ...]
    own: dict[str, list[str]]
    types: dict[str, str] = {}
    entry: str | None = None

    def paths(self, model: dict | None, operation: str) -> tuple[str, ...]:
        """The path of each such member of the operation's request, from its top level; none for an operation botocore
        has no request of."""
        spec = (model or {}).get("operations", {}).get(operation, {})
        if "input" not in spec:
            return ()
        shape = spec["input"]["shape"]
        found = set(self.own.get(operation, ()))
        for name in self.names:
            holder, _, member = name.rpartition(".")
            for path in member_paths(model, shape, {member}):
                within = [step for step in path.split(".")[:-1] if step != "*"]
                if not holder or within and fnmatch.fnmatchcase(within[-1], holder):
                    found.add(path)
        for path in typed_member_paths(model, shape, self.types) if self.types else ():
            found.add(path if self.entry is None else f"{path}.{self.entry}")
        return tuple(sorted(found))


def typed_member_paths(model: dict, shape: str, types: dict[str, str], prefix: str = "",
                       seen: frozenset[str] = frozenset()) -> list[str]:
    """The path of the member `types` gives a data type in each structure of that type a request holds, from its top
    level. A type the request holds that has no such member is refused."""
    if shape in seen:
        return []
    spec = model["shapes"][shape]
    found = []
    if shape in types:
        if types[shape] not in spec.get("members", {}):
            raise ValueError(f"a vendored page gives {shape} the member {types[shape]}, which botocore does not")
        found.append(prefix + types[shape])
    for name, member in spec.get("members", {}).items():
        found += typed_member_paths(model, member["shape"], types, f"{prefix}{name}.", seen | {shape})
    for field in ("member", "value"):
        if field in spec:
            found += typed_member_paths(model, spec[field]["shape"], types, f"{prefix}*.", seen | {shape})
    return sorted(found)


def vendored_service(namespace: str) -> dict:
    """What a vendored page (`CONDITION_SOURCES`) says a namespace's keys are read from: each key read from the member
    the page says carries it, a field of a JSON document after `#`, or the members its format composes, each in braces
    in the format's place of its value (`VPCId={VPCId},VPCRegion={VPCRegion}`), in the operations the page names for it
    where it names them (`operations`); and each key read from the stored resource the page names (`stored`). A key
    the page gives as a member followed by a separator and the member holding a version (`version`) is that format,
    whose version's place, and the separator before it, a version the page names (`unversioned`) leaves out (`omitted`):
    `{guardrailIdentifier}:{guardrailVersion}`, the identifier alone for `DRAFT`. The page gives what a request carries,
    so a key is read from an action's request only where the reference lists it on that action, not only on a resource
    type, whose key is the stored resource's value (`vendored`), or where the page names the action's operation for it:
    SES's guide gives CreateIngressPoint the type it selects, a key the reference lists on the ingress point. A key the
    page gives the caller's account, on the operations it names for it where it names them (EventBridge's
    `events:creatorAccount`, the account creating the rule, on PutRule), is read from no member (`caller`), nor is one
    it gives the key of each pair another key holds the key and value of (`keysOf`),
    which is read from that key's members, its variable's name in place of its value. A key the page gives the name of
    each of some members the request has (`names`) is read from the structure holding them, and one the page gives a
    value where the request has one of them (`given` and `value`) takes that value there; one holding a name a member
    gives by name or by ARN takes the start of the name (`prefixes`); and one the page gives a value when the request
    has no value for it, or on the operations that always use it (`defaults`), takes that value there; one the page
    gives a value where its member holds another (`values`, the member's `given` value and the key's `value`) takes it
    there, and nothing for any other value of the member. A key the page names the member of in words, the last of them
    its name (`of`, the words before it), is read from that member where botocore's documentation of it has those
    words too. A key the page gives as the AWS CLI flag a request carries it in (`flag`, ECS's
    `--enable-execute-command`) is read from the member of the request's top level the AWS CLI spells as the flag, and
    is `false` on a request leaving it out where botocore's member is a boolean that is not boxed. A
    key the page gives whether the resources an operation names
    are the same one (`same`, by key, with the operations the page names) is read from no member: it holds whether the
    parts of the operation the request resources table checks are each checked on the same resource. A key the page gives the time since a date of the resource's record (`since`, by
    key, with the formulas it gives the date by) is read from no member either. A key the page gives as the ARN of a
    resource type the member gives by its ID (`resources`, the type and its ARN) is read from that member, as the ARN
    of the resource of that ID (`arn_key_resources`), or, where its member is a format of members, in place of the
    format's first place, the ID it holds; one it gives as the ARN of another service's resource type
    (`resources`, with that service's `namespace`) is read from the member botocore names as the key is, or the one
    the page gives the path of, as the ARN of the resource that service finds by what the member gives. A key the page
    gives whether the request has a member (`present`, by key, the member and the operations the page names) is read
    from no member's value. A namespace may have several pages,
    each read in the botocore model of its own SDK client (`models`, by key); a key two pages give is refused unless
    each reads it from members (`clients`, below). A key's
    member is given by the operation it is read from (`request`, by key, None for every operation taking it): a page
    may give one key another member on each operation it names (EventBridge's `events:source`, PutRule's event pattern
    and each of PutEvents' entries), but not two on one. A page gives a member by its name, read wherever the request
    holds a member of that name, or by its path from the request's top level (`path`, Bedrock's
    `dataRetention.mode`), read there alone (`paths`): InvokeInlineAgent's `agentName`, the agent's name, and not
    the `agentName` of each collaborator it names. A key it gives by the names of several members (`anywhere`), each
    holding one of its values, is read from every one a request has (`Everywhere`), on each action the reference lists
    it on whose request has one, and so is one it gives by the data types whose member holds it (`types`), or an entry
    of that member (`entry`). A key the page gives as the qualifier of a resource's ARN
    (`qualifiers`, with the example ARN and the qualifier it names, and the operations writing a name of the qualified
    resource the evidence it cites names) is read from what each operation it names names (`qualifier_members`). A key
    the page gives a value on each of some operations (`operation_values`) is read from no member: it holds that
    value on each, S3's `s3:ObjectCreationOperation` `false` on the multipart operations the page on enforcing
    conditional writes exempts and `true` on the creations it says must carry a conditional header. A key the page gives
    a value on each request of one SDK client's API (`api_values`, by key and client) is read from no member either: it
    holds that value on each action AWS authorizes a request of that API as, SES's `ses:ApiVersion` `1` on a request of
    the `ses` client's and `2` on one of the `sesv2` client's. A key is read in the botocore model of the client its
    entry names (`client`), else of the page's (`clients`, by key, and `byClient`, each client's members and header
    lines by key and operation): several pages may give one key, each reading it from members, in one form, and none
    giving it two readings for one client's operation, SES's `ses:FromAddress` from the `Source` of a v1 send, which
    AWS's emulator reads, and from the `FromEmailAddress` of a v2 one, which the developer guide gives. A key the page
    says restricts the actions on a resource by what that resource is associated with (`associated`, by key, the
    resource and what it is associated with) holds the ARN of the latter, on each action the reference lists it on
    (`associated_reading`). A key the page says describes what a resource has (`described`, by key, the resource),
    beside the operations setting it, is read from the resource's record on an action that sets none (`record_keys`).
    A key the page says is read from the stored resource on some operations (`recorded`, by key, the type of the resource,
    the member of its record and the operations), whatever it holds on others, is read there on those (`record_keys`).
    What an operation leaving a key's member out takes from what its request names (`sources`, by key, each with the
    operation, the member of the record holding it and the members naming it) is given apart (`source_members`).
    A key a page gives by what several members of a request hold together (`cases`, by key and operation) takes the
    value of the first case that holds (`member_cases`). A key the page gives as the `aws:userid` of the caller
    (`caller_users`, by key and operation, with the member asking for all of the caller's role) is read from no member
    (`caller_user_keys`)."""
    request, operations, stored, omitted, models, caller, keys_of = {}, {}, [], {}, {}, [], {}
    names, prefixes, defaults, same, since, values, resources, paths = {}, {}, {}, {}, {}, {}, {}, set()
    qualifiers, present, operation_values, forms, headers, api_values, associated = {}, {}, {}, {}, {}, {}, {}
    described: dict[str, str] = {}
    recorded: dict[str, dict] = {}
    cases: dict[str, dict[str, list[dict]]] = {}
    vpc_of: dict[str, dict] = {}
    named_records: dict[str, dict] = {}
    caller_users: dict[str, dict[str, str | None]] = {}
    stored_members: dict[str, dict] = {}
    of: dict[str, str] = {}
    flags: dict[str, frozenset[str]] = {}
    sources: dict[str, list[dict]] = {}
    clients: dict[str, set[str]] = {}
    by_client: dict[str, dict[str, dict]] = {}
    given_by: dict[str, list[str]] = {}
    from_members: dict[str, bool] = {}
    for granted in CONDITION_SOURCES[namespace]:
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        for entry in document["keys"]:
            from_members[entry["key"]] = from_members.get(entry["key"], True) and "request" in entry
        for key in {entry["key"] for entry in document["keys"]}:
            given_by.setdefault(key, []).append(granted["source"].name)
            models.setdefault(key, granted["model"])
        _vendored_entries(document, request, operations, stored, omitted, caller, keys_of,
                          {"names": names, "prefixes": prefixes, "defaults": defaults, "same": same,
                           "since": since, "values": values, "resources": resources, "paths": paths,
                           "qualifiers": qualifiers, "present": present, "operationValues": operation_values,
                           "forms": forms, "headers": headers, "apiValues": api_values, "associated": associated,
                           "described": described, "clients": clients, "byClient": by_client,
                           "vpcOf": vpc_of, "namedRecords": named_records, "callerUsers": caller_users,
                           "storedMembers": stored_members,
                           "of": of, "flags": flags, "sources": sources,
                            "cases": cases, "recorded": recorded},
                          granted["model"])
        for entry in document.get("sourceKeys", []):
            # What an operation whose request has no member of the key takes for it from what it names.
            sources.setdefault(entry["key"], []).extend(entry["sources"])
    for key, pages in sorted(given_by.items()):
        if len(pages) > 1 and not from_members[key]:
            raise ValueError(f"{key} is given by two vendored pages ({', '.join(pages)}), not each reading it from "
                             f"members")
    return {"models": models, "request": request, "stored": tuple(stored), "operations": operations,
            "omitted": omitted, "vendored": frozenset(models), "caller": tuple(caller), "keysOf": keys_of,
            "names": names, "prefixes": prefixes, "defaults": defaults, "same": same, "since": since,
            "values": values, "resources": resources, "paths": frozenset(paths), "qualifiers": qualifiers,
            "present": present, "operationValues": operation_values, "forms": forms, "headers": headers,
            "apiValues": api_values, "associated": associated, "described": described,
            "clients": {key: tuple(sorted(named)) for key, named in clients.items()}, "byClient": by_client,
            "vpcOf": vpc_of, "namedRecords": named_records, "callerUsers": caller_users,
            "storedMembers": stored_members, "of": of,
            "flags": flags, "sources": sources, "cases": cases, "recorded": recorded}


def _client_reading(readings: dict, client: str, key: str, operation: str | None, member) -> None:
    """Records that `client`'s request of `operation` carries `key` at `member` (`byClient`, `clients`), and adds it to
    what the namespace's requests carry (`request`): one client's operation is given one reading of a key."""
    own = readings["byClient"].setdefault(client, {"request": {}, "headers": {}})["request"].setdefault(key, {})
    if operation in own or own and (None in own) != (operation is None):
        raise ValueError(f"{key} is given two readings for {client}'s {operation or 'every operation'}")
    own[operation] = member
    readings["clients"].setdefault(key, set()).add(client)


def _vendored_entries(document: dict, request: dict, operations: dict, stored: list, omitted: dict,
                      caller: list, keys_of: dict, readings: dict, model: str) -> None:
    """Adds what one vendored page gives (`vendored_service`) to what a namespace's pages give; `readings` holds its
    `names`, `prefixes`, `defaults`, `same`, `since`, `values`, `resources`, `paths`, `qualifiers`, `present`,
    `operationValues`, `forms`, `headers`, `apiValues`, `associated`, `described`, `clients` and `byClient`. An entry
    is read in the model of the client it names (`client`), else in `model`, the page's."""
    for entry in document["keys"]:
        client = entry.get("client", model)
        if "request" in entry:
            # A source giving, for each operation it names, the members of the request holding the key's value
            # (`paths`, from the top level), several of them one value, the header lines of a raw message the request
            # carries holding it where they hold none (`headers`), and how the value is read (`form`), one form
            # whichever client's request carries it.
            # A key a plain value of the request holds has no form to read it as (`form` absent), an address one does.
            if "form" in entry and readings["forms"].setdefault(entry["key"], entry["form"]) != entry["form"]:
                raise ValueError(f"{entry['key']} is read as {readings['forms'][entry['key']]} and as {entry['form']}")
            given = request.setdefault(entry["key"], {})
            for operation, read in entry["request"].items():
                _client_reading(readings, client, entry["key"], operation, tuple(read.get("paths", ())))
                given[operation] = given.get(operation, ()) + tuple(read.get("paths", ()))
                readings["paths"].update((entry["key"], path) for path in read.get("paths", ()))
                if "cases" in read:
                    readings["cases"].setdefault(entry["key"], {})[operation] = read["cases"]
                if "headers" in read:
                    readings["byClient"][client]["headers"].setdefault(entry["key"], {})[operation] = read["headers"]
                    readings["headers"].setdefault(entry["key"], {})[operation] = read["headers"]
            operations[entry["key"]] = operations.get(entry["key"], frozenset()) | frozenset(entry["request"])
            if "default" in entry:
                readings["defaults"][entry["key"]] = {"value": entry["default"], "always": [], "alwaysValue": None,
                                                      "operations": list(entry["request"]),
                                                      "defaultOperations": entry.get("defaultOperations"),
                                                      "unless": entry.get("defaultUnless")}
            continue
        if "form" in entry:
            # A key read by its own name, whose member's value is read in a form.
            readings["forms"][entry["key"]] = entry["form"]
            continue
        if "qualifier" in entry:
            readings["qualifiers"][entry["key"]] = {
                "example": entry["qualifier"]["example"], "qualifier": entry["qualifier"]["exampleQualifier"],
                "written": frozenset(entry["written"]["operations"]), "versionsIn": entry["written"]["versionsIn"]}
            operations[entry["key"]] = frozenset(entry["operations"])
            continue
        if "associated" in entry:
            readings["associated"][entry["key"]] = {"resource": entry["resource"], "with": entry["associated"]}
            continue
        if "types" in entry:
            if entry["key"] in request:
                raise ValueError(f"{entry['key']} is given by the data types holding it and in another way")
            read = Everywhere((), {}, dict(entry["types"]), entry.get("entry"))
            request[entry["key"]] = {None: read}
            _client_reading(readings, client, entry["key"], None, read)
            continue
        if "anywhere" in entry:
            if "type" in entry:
                readings["resources"][entry["key"]] = {part: entry[part] for part in ("type", "arn", "namespace")
                                                       if part in entry}
            read = Everywhere(tuple(entry["anywhere"]), entry.get("paths", {}))
            if entry["key"] in request:
                raise ValueError(f"{entry['key']} is given by the names of its members and in another way")
            request[entry["key"]] = {None: read}
            _client_reading(readings, client, entry["key"], None, read)
            continue
        if entry.get("callerAccount"):
            caller.append(entry["key"])
            if "operations" in entry:
                operations[entry["key"]] = frozenset(entry["operations"])
            continue
        if "since" in entry:
            readings["since"][entry["key"]] = {"since": entry["since"], "unit": entry["unit"],
                                               "rounding": entry["rounding"],
                                               "operations": frozenset(entry["operations"]),
                                               "tracked": entry["tracked"]}
            continue
        if "operationValues" in entry:
            readings["operationValues"][entry["key"]] = dict(entry["operationValues"])
            if "recorded" in entry:
                readings["recorded"][entry["key"]] = {**entry["recorded"],
                                                      "operations": frozenset(entry["recorded"]["operations"])}
            continue
        if "apiValue" in entry:
            readings["apiValues"].setdefault(entry["key"], {})[client] = entry["apiValue"]
            continue
        if entry.get("same"):
            readings["same"][entry["key"]] = frozenset(entry["operations"])
            continue
        if "vpcOf" in entry:
            # A key the page gives as the VPC of the subnets a request names, and as the stored function's VPC where the
            # request names no VPC configuration, on the operations the page's tip names (`stored`).
            readings["vpcOf"][entry["key"]] = {"subnets": entry["vpcOf"]["subnets"],
                                               "absent": entry["vpcOf"]["absent"],
                                               "stored": frozenset(entry["vpcOf"]["stored"])}
            operations[entry["key"]] = frozenset(entry["operations"])
            continue
        if "namedRecord" in entry:
            # A key the page gives as what the resources each operation's request names are configured with.
            readings["namedRecords"][entry["key"]] = entry["namedRecord"]
            continue
        if "callerUser" in entry:
            # A key the page gives as whoever makes the request, on each operation on what is the caller's own.
            readings["callerUsers"][entry["key"]] = dict(entry["callerUser"])
            continue
        if "present" in entry:
            readings["present"][entry["key"]] = {"member": entry["present"],
                                                 "operations": frozenset(entry["operations"])}
            continue
        if "keysOf" in entry:
            keys_of[entry["key"]] = entry["keysOf"]
            continue
        if "names" in entry:
            readings["names"][entry["key"]] = list(entry["names"])
            operations[entry["key"]] = frozenset(entry["operations"])
            if "given" in entry:
                # The value the key takes where the request has the member of the name the page gives, and none for
                # another: a Bool key of whether the request does what that member asks, true where it has it.
                if entry["given"] not in entry["names"]:
                    raise ValueError(f"a vendored page gives {entry['key']} a value for {entry['given']}, which is "
                                     f"not one of the names it reads it from")
                readings["values"][entry["key"]] = {"given": entry["given"], "value": entry["value"]}
            continue
        if "prefix" in entry:
            readings["prefixes"][entry["key"]] = entry["prefix"]
        if "default" in entry or "always" in entry:
            readings["defaults"][entry["key"]] = {"value": entry.get("default"), "operations": entry["operations"],
                                                  "always": entry.get("always", []),
                                                  "alwaysValue": entry.get("alwaysValue"),
                                                  "unless": entry.get("defaultUnless"),
                                                   "defaultOperations": entry.get("defaultOperations")}
        if "describes" in entry:
            readings["described"][entry["key"]] = entry["describes"]
        if "given" in entry:
            readings["values"][entry["key"]] = {"given": entry["given"], "value": entry["value"]}
        if "of" in entry:
            # A member the page names in words, the last of them its name, read where botocore's documentation of the
            # member has the words before it too (`_located`).
            readings["of"][entry["key"]] = entry["of"]
        if "sources" in entry:
            # What a request leaving the key's member out takes from what it names, on each operation the page gives.
            readings["sources"].setdefault(entry["key"], []).extend(entry["sources"])
        if "type" in entry:
            readings["resources"][entry["key"]] = {"type": entry["type"], "arn": entry["arn"]}
            if "namespace" in entry:
                # Another service's resource, the key read from the member botocore names as it is where the page
                # gives no path.
                readings["resources"][entry["key"]]["namespace"] = entry["namespace"]
                if "path" not in entry:
                    continue
        if "stored" in entry:
            stored.append(entry["key"])
            readings["storedMembers"][entry["key"]] = {"resource": entry["stored"], "member": entry["member"]}
            continue
        if "version" in entry:
            member = f"{{{entry['member']}}}{entry['separator']}{{{entry['version']}}}"
            omitted[entry["key"]] = {entry["version"]: list(entry["unversioned"])}
        elif "format" in entry:
            member = FORMAT_VALUE_RE.sub(lambda part: f"{part.group('member')}={{{part.group('member')}}}",
                                         entry["format"])
        elif "path" in entry:
            member = entry["path"]
            readings["paths"].add((entry["key"], member))
        elif "header" in entry:
            # The request header the page names, read from the member botocore sends in it (`_located`).
            member = "^" + entry["header"]
        elif "flag" in entry:
            # The AWS CLI flag the page names, read from the member of the request's top level the AWS CLI spells as
            # it (`_flagged`), on the operations of its commands (`flags`).
            member = "--" + entry["flag"]
            readings["flags"][entry["key"]] = frozenset(entry["operations"])
        else:
            member = entry["member"] + (f"#{entry['field']}.*" if "field" in entry else "")
        named = entry.get("operations") or ([entry["operation"]] if "operation" in entry else [None])
        given = request.setdefault(entry["key"], {})
        for operation in named:
            if operation in given or given and (None in given) != (operation is None):
                raise ValueError(f"{entry['key']} is given two members for {operation or 'every operation'}")
            given[operation] = member
            _client_reading(readings, client, entry["key"], operation, member)
        if "operation" in entry or "operations" in entry:
            # An operation always giving the key a value carries no member of it.
            operations[entry["key"]] = operations.get(entry["key"], frozenset()) | frozenset(named) \
                | frozenset(entry.get("always", ()))


# For each namespace a vendored page gives keys of: its botocore model, each key read from the request with the member
# that carries it, each key read from the stored resource, and the operations each is read from.
SERVICES = {namespace: vendored_service(namespace) for namespace in CONDITION_SOURCES}
NO_SERVICE = {"request": {}, "stored": (), "caller": (), "keysOf": {}, "names": {}, "prefixes": {}, "defaults": {},
              "same": {}, "since": {}, "values": {}, "resources": {}, "paths": frozenset(), "qualifiers": {},
              "present": {}, "operationValues": {}, "forms": {}, "headers": {}, "apiValues": {}, "associated": {},
              "described": {}, "clients": {}, "byClient": {}, "vpcOf": {}, "namedRecords": {},
              "callerUsers": {}, "storedMembers": {}, "of": {}, "flags": {}, "sources": {}, "cases": {},
              "recorded": {}}


def page_reads(namespace: str, key: str, operation: str) -> bool:
    """Whether a vendored page (`SERVICES`) says where the request of `operation`, or the resource it acts on, carries
    `key`: for every operation taking a key the page gives, but only for the operations the page names for it, where it
    names them, the namespace's other actions taking the key reading it by name, as any other key: Lambda's developer
    guide gives `lambda:FunctionUrlAuthType` the `AuthType` of CreateFunctionUrlConfig and UpdateFunctionUrlConfig, and
    AddPermission and RemovePermission, which the Service Authorization Reference gives it on too, name it
    `FunctionUrlAuthType` where they carry it. A key a page equates with a global key (`equated_keys`) the page gives
    on every operation taking it."""
    service = SERVICES.get(namespace, NO_SERVICE)
    if key in service.get("caller", ()) or key in service.get("keysOf", {}) or key in service.get("same", {}) \
            or key in service.get("since", {}) or key in service.get("present", {}) \
            or key in service.get("associated", {}) or key in service.get("namedRecords", {}) \
            or key in service.get("callerUsers", {}):
        return True
    if key in equated_keys():
        # A key a page equates with a global key holds that key's value on every operation, read from no member.
        return True
    if key in service.get("names", {}) or key in service.get("qualifiers", {}):
        return operation in service["operations"][key]
    if operation in service.get("recorded", {}).get(key, {}).get("operations", ()):
        return True
    if operation in service.get("operationValues", {}).get(key, {}):
        # A key a page gives a value on some operations may be read from a member on others (`memorydb:TLSEnabled`).
        return True
    if key in service.get("apiValues", {}):
        # A key a request takes by the API it is of is the page's on every operation, read from no member.
        return True
    if key not in service["request"] and key not in service["stored"]:
        return False
    named = service.get("operations", {}).get(key)
    return named is None or operation in named

# The namespaces whose requests are also read by name, with the SDK clients each is read from: every namespace the
# request resources table reads the requests of (`regen_iam_request_resources.py`).
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
# The action AWS authorizes each operation as, where it is another action's name (`regen_iam_authorized_actions.py`).
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
# The EC2 user guide's section on `ec2:Attribute` (tools/aws/fetch_ec2_attribute_key.py): what the key, and the key with
# a property's name after it, hold of a request (`attribute_keys`).
ATTRIBUTE_KEY_SOURCE = fetch_ec2_attribute_key.OUTPUT
# The AWS managed policies' documents (`regen_managed_policies.py`): what AWS compares the attribute key to on an
# action, beside the EC2 user guide's example policies (`names_properties`).
MANAGED_POLICY_DOCUMENTS = REPO_ROOT / "src/main/resources/iam/managed-policy-documents.json"
# A member botocore documents as checking a request "without actually making the request" (EC2's `DryRun`): the
# request's own, no attribute of the resource it acts on (`attribute_member`).
UNMADE_REQUEST_RE = re.compile(r"\bwithout actually making the request\b")
# A key the tag-on-create table reads: the tags a request names, and the keys of the tags it names, by the key's own
# name after its namespace, so a key that only holds tag keys in its name is read by name as any other
# (`sts:TransitiveTagKeys`, AssumeRole's `TransitiveTagKeys`).
TAG_KEY_RE = re.compile(r":(?:RequestTag/|ResourceTag/|TagKeys$)")
# The condition key tables of their own namespaces, whose every key an action takes, read or not, is left to them:
# IAM's (`regen_iam_condition_keys.py`), by action and key in each of its lists, and DynamoDB's
# (`regen_dynamodb_condition_keys.py`), by the keys of each action.
IAM_CONDITION_KEYS = REPO_ROOT / "src/main/resources/aws/iam-condition-keys.json"
DYNAMODB_CONDITION_KEYS = REPO_ROOT / "src/main/resources/aws/dynamodb-condition-keys.json"

# The locations a request carries a member outside its body and query string in, which the request condition reader
# does not read: a map of the headers a prefix names (S3's `x-amz-meta-`), which no key is named as.
OUTSIDE_THE_BODY = {"headers"}
# The botocore types of a member in a header the reader reads, one value of each: a list in a header is its values
# joined by commas, and a `jsonvalue` string a JSON document encoded in base64, neither of which a key holds as sent.
HEADER_TYPES = {"string", "boolean", "integer", "long"}
# The namespaces whose requests' members in the URI's path, at its top level, are read where a key names them, from the
# label of the route the request matches (`carried_member` spells one `/` and its label): EKS's DisassociateAccessPolicy
# carries its `policyArn`, which the Service Authorization Reference gives `eks:policyArn` as, in its path, and S3
# Tables' table operations carry their `namespace` and `name`, which it gives `s3tables:namespace` and
# `s3tables:tableName` as ("the namespaces created in the table bucket", "the name of the tables in the table bucket"),
# in theirs (RenameTable's `/tables/{tableBucketARN}/{namespace}/{name}/rename`), and the IoT Jobs data plane's
# DescribeJobExecution and UpdateJobExecution carry their `jobId`, which its page gives `iot:JobId` as ("Filters access
# by jobId for iotjobsdata:DescribeJobExecution and iotjobsdata:UpdateJobExecution APIs"), in theirs
# (`/things/{thingName}/jobs/{jobId}`), and IoT's AttachThingPrincipal and DetachThingPrincipal carry the `thingName`
# `iot:thingArn` is read from (`named_arn_type`) in theirs (`/things/{thingName}/principals`). Bedrock AgentCore's
# GetEvent, DeleteEvent, ListEvents and ListSessions carry their `actorId` and `sessionId`, which its page gives
# `bedrock-agentcore:actorId` and `bedrock-agentcore:sessionId` as ("Filters access by Actor Id", "Filters access by
# Memory Session Id"), in theirs (`/memories/{memoryId}/actor/{actorId}/sessions/{sessionId}`), and Amazon Connect's
# actions within an instance carry the `InstanceId` `connect:InstanceId` is read from in theirs
# (`/instance/{InstanceId}/attribute/{AttributeType}`). Granted for each
# namespace whose path members a key is read from, by the namespace of the action taking the key; another's are not
# read.
PATH_MEMBER_NAMESPACES = ("bedrock-agentcore", "connect", "eks", "iot", "iotjobsdata", "s3tables")
# The namespaces whose hyphenated keys are read from the member spelled as the key is without its hyphens, letter case
# aside. Granted for ECS: the Service Authorization Reference gives `ecs:task-definition` ("Filters access by the ARN
# of the task definition that is specified in the request"), `ecs:enable-execute-command`, `ecs:propagate-tags` and
# `ecs:capacity-provider` among the keys CreateService, UpdateService, CreateTaskSet and the rest take, and the ECS
# model spells the members they name `taskDefinition`, `enableExecuteCommand`, `propagateTags` and `capacityProvider`.
# And granted for Application Auto Scaling: the reference gives `application-autoscaling:service-namespace` and
# `application-autoscaling:scalable-dimension` as "the service namespace that is passed in the request" and "the
# scalable dimension that is passed in the request", which its model spells `ServiceNamespace` and `ScalableDimension`.
# Another namespace's hyphenated keys keep to the member of the key's own spelling: S3's `s3:object-lock-mode` is read
# from the request's headers by the Object Lock rules themselves.
HYPHEN_SPELLED_NAMESPACES = ("application-autoscaling", "ecs")
# The namespaces whose keys naming a path of request members (`PATH_KEY_RE`) are read: the members joined by `.`,
# stepped through from the request's top level, letter case aside, and at most one variable after a `/` or a `:`,
# which the request fills from each entry of the map the key names, its key, or each element of the list, its member
# of the variable's name. Granted for CodeBuild: its user guide's page on condition keys says "The condition keys
# cover most of the CodeBuild API request contexts", gives `codebuild:vpcConfig.vpcId` for the VPC of the
# CreateProject and UpdateProject requests, and says "You can use variables in condition key names like
# secondarySources/${sourceIdentifier}.location and secondaryArtifacts/${artifactIdentifier}.location, where you can
# specify your secondary source or secondary artifact identifier in the IAM policy". For KMS: its developer guide's
# page on condition keys says "To use the kms:EncryptionContext:context-key condition key, replace the context-key
# placeholder with the encryption context key. Replace the context-value placeholder with the encryption context
# value." For SageMaker: the Service Authorization Reference gives
# `sagemaker:CustomerMetadataProperties/${MetadataKey}` as "Filters access by a metadata key and value pair", a pair of
# the request's `CustomerMetadataProperties`. A variable is read in a JSON or CBOR body alone, which the reader reads as
# one tree, a map's keys included. Another namespace's such keys are not read.
PATH_KEY_NAMESPACES = ("codebuild", "kms", "sagemaker")
PATH_KEY_RE = re.compile(r"(?P<head>[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*)"
                         r"(?:[/:]\$\{(?P<variable>[A-Za-z0-9_]+)}"
                         r"(?:\.(?P<tail>[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*))?)?")
VARIABLE_PROTOCOLS = ("json", "rest-json", "smithy-rpc-v2-cbor")
# The types the reference gives a key that holds a boolean, which is read only from a boolean member, as a key holding
# an ARN takes no name a member also accepts (`keyTypes`): CodeBuild types `codebuild:source.buildspec` as one, and
# its page says of the string member it names that the key "supports only the Null operator to check the existence of
# the API field. It doesn't evaluate the content of the buildspec." fetch_codebuild_conditions.py says what it is read
# from.
BOOLEAN_KEY_TYPES = frozenset({"Bool", "ArrayOfBool"})


def listed(types) -> bool:
    """Whether the reference types a key as a list of values alone (`ArrayOfString`, `ArrayOfARN`)."""
    return bool(types) and all(kind.startswith("ArrayOf") for kind in types)


def url(namespace: str) -> str:
    return f"{REFERENCE}v1/{namespace}/{namespace}.json"


def action_keys(namespace: str, reference: dict, models: dict[str, dict] | None = None) -> dict[str, list[str]]:
    """Every action of the namespace that takes a key it reads, with the ones it takes: those a vendored page gives
    (`SERVICES`), and
    those its request names by their own names in the namespace's SDK clients' `models` (`named_member`), a key the
    reference types as a boolean only from a boolean member (`BOOLEAN_KEY_TYPES`). A key a page gives the caller's
    account is taken where the action lists it, as is one a page equates with a global key (`equated_keys`), one a page
    gives the key of each pair another key holds where the action lists it and takes that key, one a page gives the
    names of members of, or as the qualifier of a resource's ARN, where the action lists it and the page names its
    operation, one a page gives whether an operation's
    resources are the same one where the action lists
    it and is a part of an operation the page names (`parts`), and one a page gives the time since a date of the
    resource's record, or whether the request has a member, where the action lists it and the page names its
    operation, as is one a page gives a value on each of some operations (`operationValues`), and one a page gives a
    value on each request of one SDK client's API (`apiValues`) where the action lists it and the reference authorizes
    some operation of that client as the action (`client_actions`), and one a page gives as what a resource is
    associated with (`associated`) where the action lists it."""
    service = SERVICES.get(namespace, NO_SERVICE)
    read = set(service["request"]) | set(service["stored"]) | set(service["vpcOf"])
    vendored = service.get("vendored", frozenset())
    resource_keys = _resource_keys([reference])
    types = {entry["Name"].lower(): set(entry.get("Types") or ()) for entry in reference.get("ConditionKeys", [])
             if isinstance(entry, dict) and isinstance(entry.get("Name"), str)}
    found = {}
    for action in sorted(reference["Actions"], key=lambda entry: entry["Name"]):
        own = set(action.get("ActionConditionKeys") or ())
        name = f"{namespace}:{action['Name']}"
        keys = {key for key in read & _condition_keys(namespace, action, resource_keys)
                if key not in vendored or key in own or key in service["stored"]
                or action["Name"] in service["operations"].get(key, ())}
        # A page's own key for a request member the reference's key names by a variable alone (`ASFFSyntaxPath`).
        keys |= {key for key in vendored if action["Name"] in service["operations"].get(key, ())
                 and key not in own and "/" in key and _listed_in(key, own)}
        candidates = set(named_candidates(namespace, action, frozenset(types))) \
            | parameter_candidates(namespace, action, resource_keys)
        for key in candidates:
            member = named_member(name, key, models or {}, listed(types.get(key.lower())))
            if member is None and (shaped_members(name, key, models or {}) is not None
                                   or resource_member_paths(name, key, models or {}) is not None):
                keys.add(key)
            if member is not None and (not types.get(key.lower()) or not types[key.lower()] <= BOOLEAN_KEY_TYPES
                                       or named_type(name, member, models or {}) == "boolean"):
                keys.add(key)
        keys |= {key for key in service["caller"]
                 if key in own and action["Name"] in service["operations"].get(key, (action["Name"],))}
        keys |= {key for key in equated_keys() if key in own}
        keys |= {key for key, paired in service["keysOf"].items() if key in own and paired in keys}
        keys |= {key for key in service["names"] if key in own and action["Name"] in service["operations"][key]}
        keys |= {key for key in service["associated"] if key in own}
        keys |= {key for key in service["qualifiers"] if key in own and action["Name"] in service["operations"][key]}
        keys |= {key for held in ("since", "present") for key, given in service[held].items()
                 if key in own and action["Name"] in given["operations"]}
        keys |= {key for key, given in service["namedRecords"].items()
                 if key in own and action["Name"] in given["names"]}
        keys |= {key for key, given in service["callerUsers"].items() if key in own and action["Name"] in given}
        # A page may give a value on each operation on a resource whose row lists the key (`rds:Vpc`, a DB instance's).
        keys |= {key for key, valued in service["operationValues"].items()
                 if key in _condition_keys(namespace, action, resource_keys) and action["Name"] in valued}
        keys |= {key for key, held in service["recorded"].items()
                 if key in own and action["Name"] in held["operations"]}
        keys |= {key for key, valued in service["apiValues"].items()
                 if key in own and any(action["Name"] in client_actions(namespace, reference, client)
                                       for client in valued)}
        keys |= {key for key, operations in service["same"].items() if key in own
                 and any(operation == f"{namespace}:{named}" for operation in parts().get(name, {})
                         for named in operations)}
        # A key given by its members' names is taken where the request has one of them.
        keys -= {key for key in keys if isinstance(by_name := service["request"].get(key, {}).get(None), Everywhere)
                 and not by_name.paths((models or {}).get(service["models"][key]), action["Name"])}
        if keys:
            found[name] = sorted(keys)
    return found


def client_actions(namespace: str, reference: dict, client: str) -> frozenset[str]:
    """The actions of the namespace the reference authorizes an operation of `client`, an SDK client, as: SES's v2
    SendEmail as `ses:SendEmail`, `ses:SendRawEmail` and `ses:SendTemplatedEmail`, its CreateEmailIdentity as
    `ses:CreateEmailIdentity` and `ses:TagResource`."""
    return frozenset(authorized["Name"] for operation in reference.get("Operations") or ()
                     if any(sdk.get("Name") == client for sdk in operation.get("SDK") or ())
                     for authorized in operation.get("AuthorizedActions") or ()
                     if authorized.get("Service") == namespace)


def named_type(action: str, member: tuple[str, str], models: dict[str, dict]) -> str | None:
    """The botocore type of each value the member `named_member` found for the action carries, a list's being its
    members'; None for an operation a vendored source gives the parameters of, which botocore types none of."""
    model = models[member[0]]
    if not model["metadata"]["protocol"]:
        return None
    _, shape = named_carried(model, model["operations"][action.split(":", 1)[1]]["input"]["shape"], member[1])
    return model["shapes"][shape].get("type")


def parameter_candidates(namespace: str, action: dict, resource_keys: dict) -> set[str]:
    """The keys an operation a vendored source gives the parameters of takes, on itself or its resource, that the
    source says are of what its request asks for (`PARAMETER_SOURCES`), letter case aside: OpenTunnel's endpoint
    takes `ec2-instance-connect:remotePort`, which the EC2 user guide says is the port of the connection the action
    establishes."""
    if namespace not in PARAMETER_SOURCES:
        return set()
    document = json.loads(PARAMETER_SOURCES[namespace]["source"].read_text(encoding="utf-8"))
    if action["Name"].lower() != document["operation"].lower():
        return set()
    said = {entry["key"].lower() for entry in document["keys"]}
    return {key for key in _condition_keys(namespace, action, resource_keys) if key.lower() in said}


@functools.cache
def primitive_types() -> frozenset[str]:
    """The botocore types of a property of a primitive data type, "such as strings or integers" as the EC2 user guide
    says: the scalar types pinned botocore's own parameter validator checks (`ParamValidator.SCALAR_TYPES`)."""
    try:
        validate = importlib.import_module("botocore.validate")
    except ImportError as missing:
        raise SystemExit("error: the ec2:Attribute keys read pinned botocore's scalar types; "
                         "pip install -r tools/aws/requirements.txt") from missing
    return frozenset(validate.ParamValidator.SCALAR_TYPES)


def _type_of_words(namespace: str, words: str) -> str:
    """The one resource type of the namespace a page names in words, spaces, hyphens and letter case aside: "event source
    mapping", `eventSourceMapping`."""
    plain = words.replace(" ", "").lower()
    found = [name for name in _request_resources()["arnFormats"].get(namespace, {})
             if re.sub(r"[ -]", "", name).lower() == plain]
    if len(found) != 1:
        raise ValueError(f"a vendored page names a {words} of {namespace}, which names {found or 'no'} resource type")
    return found[0]


def associated_reading(action: str, key: str, model: dict) -> dict | None:
    """Where an action has the value of a key holding the ARN of what a resource is associated with (`associated`), of
    the `type` whose ARN the key is: from the resource the request is checked on, one of that type itself (`own`,
    CreateFunctionUrlConfig's function); else from the member of the request giving that type's one variable, by a name
    or an ARN (`member`, CreateEventSourceMapping's `FunctionName`), and from the record of the resource associated with
    it that the request acts on (`record`, that resource's type and the member of the operation's output named as the
    key is, UpdateEventSourceMapping's stored mapping's `FunctionArn`), each it has. None for an action botocore models
    no operation of, whose value another table gives (InvokeFunctionUrl, `functionUrlInvocation`); an operation giving
    the key no value in any of these ways fails the run."""
    namespace, operation = action.split(":", 1)
    given = SERVICES[namespace]["associated"][key]
    kind, resource = _type_of_words(namespace, given["with"]), _type_of_words(namespace, given["resource"])
    table = _request_resources()
    if operation not in model["operations"]:
        return None
    acts_on = table["operations"].get(action, {}).get("types", [])
    if acts_on == [kind]:
        return {"type": kind, "own": True}
    variables = _own_variables(table["arnFormats"][namespace][kind])
    spec, shapes = model["operations"][operation], model["shapes"]
    sent = shapes[spec["input"]["shape"]].get("members", {}) if "input" in spec else {}
    held = shapes[spec["output"]["shape"]].get("members", {}) if "output" in spec else {}
    reading = {"type": kind}
    if len(variables) == 1 and variables[0] in sent and "location" not in sent[variables[0]]:
        reading["member"] = variables[0]
    if acts_on == [resource]:
        members = [name for name in held if name.lower() == key.split(":", 1)[1].lower()]
        if len(members) != 1:
            raise ValueError(f"{action} answers its {resource} with {members or 'no member'} named as {key}")
        reading["record"] = {"type": resource, "member": members[0]}
    if len(reading) == 1:
        raise ValueError(f"{action} takes {key}, but neither its request nor the {resource} it acts on names a {kind}")
    return reading


@functools.cache
def attribute_source() -> dict:
    """The vendored section on the attribute key (`ATTRIBUTE_KEY_SOURCE`)."""
    return json.loads(ATTRIBUTE_KEY_SOURCE.read_text(encoding="utf-8"))


def _sent_name(member: dict, name: str, protocol: str) -> str:
    """The name a request sends a member under outside an XML body, as `_sent_as_named` reads it: its `locationName`
    where it gives one, and EC2's form its `queryName`, else that name with its first letter upper-cased."""
    sent = member.get("locationName", name)
    if protocol == "ec2":
        return member.get("queryName") or sent[:1].upper() + sent[1:]
    return sent


@functools.lru_cache(maxsize=1)
def _parsed(path: Path, _modified: int, _size: int) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _request_resources() -> dict:
    """The generated request-resources table (`REQUEST_RESOURCES`), parsed once for as long as the file is the same:
    it is asked for once for each of its hundreds of namespaces. Callers only read it."""
    stat = REQUEST_RESOURCES.stat()
    return _parsed(REQUEST_RESOURCES, stat.st_mtime_ns, stat.st_size)


@functools.cache
def _request_resource_rows() -> dict[str, list[dict]]:
    """Each operation's rows in the generated request-resources table (`REQUEST_RESOURCES`)."""
    operations = _request_resources()["operations"]
    return {operation: entry.get("resources", []) for operation, entry in operations.items()}


def attribute_identifiers(action: str, kinds: set[str]) -> frozenset[str]:
    """The top-level members of the action's request that name a resource of the types `kinds`, as the generated
    request-resources table reads them (each row's `fill`, `find` and `arn`): the resource whose attributes the key
    filters by is named by them, and they are none of its attributes."""
    paths = [path for row in _request_resource_rows().get(action, []) if row.get("type") in kinds
             for path in [*row.get("fill", {}).values(), *row.get("find", []), *([row["arn"]] if "arn" in row else [])]]
    return frozenset(re.split(r"[.\[{]", path, maxsplit=1)[0] for path in paths)


def attribute_member(model: dict, operation: str, key: str,
                     identifiers: frozenset[str] = frozenset()) -> tuple[str, str] | None:
    """The member of the operation's request the attribute key (`ec2:Attribute`, `attribute_source`), or that key with
    a property's name after it (`ec2:Attribute/Description`), is read from, as the path it is sent under and the shape
    of its value, as the EC2 user guide gives it: the key itself the primitive property its example names (`Attribute`,
    "filter access by the primitive Attribute property of the ModifyImageAttribute API action"); the key with a name the
    property sent under that name (ModifyLaunchTemplate's `DefaultVersion`, sent as `SetDefaultVersion`), where it is of
    a primitive data type, "such as strings or integers" (`primitive_types`), or where it is an object holding only the
    property the page names (`Value`), that one: "complex AttributeValue objects that contain only a Value property
    (such as the Description or ImdsSupport objects of the ModifyImageAttribute API action)". An object of several
    properties, which "the condition key can't be used with", gives none. The key "filter[s] access by an attribute of a
    resource", so a property that is the request's own gives none either: one naming the resource (`identifiers`), one
    botocore marks as the request's idempotency token, one it documents as checking the request "without actually
    making the request" (`DryRun`), and the one the key itself reads. None for any other key."""
    source = attribute_source()
    primitive = next(example for example in source["examples"] if example["kind"] == "primitive")["property"]
    named = source["key"] + "/"
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec:
        return None
    protocol = model["metadata"]["protocol"]
    members = model["shapes"][spec["input"]["shape"]].get("members", {})
    if key == source["key"]:
        sent, nested = primitive, None
    elif key.startswith(named) and key[len(named):] != primitive:
        sent, nested = key[len(named):], source["supports"]["value"]
    else:
        return None
    found = next(((name, member) for name, member in members.items() if _sent_name(member, name, protocol) == sent),
                 None)
    if found is None:
        return None
    name, member = found
    if name in identifiers or member.get("idempotencyToken") \
            or UNMADE_REQUEST_RE.search(_lead(member.get("documentation"))):
        return None
    held = model["shapes"][member["shape"]]
    if held["type"] in primitive_types():
        return sent, member["shape"]
    fields = held.get("members", {}) if held["type"] == "structure" else {}
    if nested is None or list(fields) != [nested] or model["shapes"][fields[nested]["shape"]]["type"] \
            not in primitive_types():
        return None
    return f"{sent}.{_sent_name(fields[nested], nested, protocol)}", fields[nested]["shape"]


def attribute_keys(namespace: str, reference: dict, models: dict[str, dict]) -> dict[str, list[str]]:
    """For each action of the namespace whose reference lists the attribute key (`attribute_source`) or the key with a
    variable naming a property (`ec2:Attribute/${AttributeName}`) on a resource type it acts on, the keys its request
    carries (`attribute_member`): the key itself where the reference lists it and the request has the property its
    page names, and the key with the name each property carrying it is sent under (ModifyFleet's
    `ec2:Attribute/ExcessCapacityTerminationPolicy`), leaving out those naming a resource of the types the reference
    lists the key on (`attribute_identifiers`). The page says each "filter[s] access by" the request's property
    ("allows only requests that modify an image's description to either Production or Development"), so each is the
    request's, though the reference lists it on a resource type and not on the action."""
    source = attribute_source()
    if source["key"].split(":", 1)[0] != namespace:
        return {}
    found: dict[str, list[str]] = {}
    for action in reference.get("Actions", []):
        operation = action["Name"]
        kinds = {resource["Name"] for resource in action.get("Resources", [])
                 if any(key == source["key"] or key.startswith(source["key"] + "/${")
                        for key in resource.get("ConditionKeys", []))}
        listed = {key for resource in action.get("Resources", []) for key in resource.get("ConditionKeys", [])}
        model = next((each for each in models.values() if operation in each.get("operations", {})), None)
        if model is None or not kinds:
            continue
        identifiers = attribute_identifiers(f"{namespace}:{operation}", kinds)
        protocol = model["metadata"]["protocol"]
        candidates = [source["key"]] if source["key"] in listed else []
        if any(key.startswith(source["key"] + "/${") for key in listed):
            candidates += [f"{source['key']}/{_sent_name(member, name, protocol)}" for name, member
                           in model["shapes"][model["operations"][operation]["input"]["shape"]]
                           .get("members", {}).items()]
        keys = sorted(key for key in candidates if attribute_member(model, operation, key, identifiers) is not None)
        named = source["key"] + "/"
        if source["key"] in listed and source["key"] not in keys \
                and names_properties(f"{namespace}:{operation}", [key[len(named):] for key in keys]):
            keys = sorted([*keys, source["key"]])
        if keys:
            found[f"{namespace}:{operation}"] = keys
    return found


@functools.cache
def compared_values(key: str) -> tuple[tuple[tuple[str, ...], frozenset[str]], ...]:
    """Each statement comparing `key` under any operator, of the EC2 user guide's example policies on the attribute
    key (`attribute_source`) and of the AWS managed policies (`MANAGED_POLICY_DOCUMENTS`), as the actions it lists,
    wildcards kept, and the values it compares the key to, the key's name matched letter case aside, as IAM matches
    keys. A statement listing no actions (`NotAction`) compares the key on no one action."""
    documents = [example["policy"] for example in attribute_source()["examples"]] \
        + list(json.loads(MANAGED_POLICY_DOCUMENTS.read_text(encoding="utf-8")).values())
    found = []
    for document in documents:
        for statement in fetch_ec2_attribute_key.statements(document):
            if "Action" not in statement:
                continue
            actions = [statement["Action"]] if isinstance(statement["Action"], str) else statement["Action"]
            values = {value for name, given in fetch_ec2_attribute_key.compared(statement).items()
                      if name.lower() == key.lower() for value in given}
            if values:
                found.append((tuple(actions), frozenset(values)))
    return tuple(found)


def names_properties(action: str, properties: Iterable[str]) -> bool:
    """Whether a policy AWS gives compares the attribute key, on `action`, to names of `properties` alone
    (`compared_properties`)."""
    return bool(compared_properties(action, properties))


def compared_properties(action: str, properties: Iterable[str]) -> frozenset[str]:
    """The names a policy AWS gives (`compared_values`) compares the attribute key (`attribute_source`) to, on `action`,
    where it compares it to names of the properties its request carries the key with a name of (`properties`,
    `EnableDnsSupport` for `ec2:Attribute/EnableDnsSupport`) alone: the EC2 user guide's example denies
    `ec2:ModifyImageAttribute` where `ec2:Attribute` is `Description` ("The condition key denies all requests that
    attempt to modify an image's description"), `AWS-SSM-RemediationAutomation-ExecutionRolePolicy` allows
    `ec2:ModifyVpcAttribute` where it is `EnableDnsSupport` or `EnableDnsHostnames`, and
    `AmazonRDSCustomServiceRolePolicy` `ec2:ModifyInstanceAttribute` where it is `InstanceType`, so on such an action
    the key holds the name of each such property the request sets (`property_names`). The reference lists the key on
    actions whose request has no property the EC2 user guide says it holds, and no page says what it holds there; an
    action no such policy names stays unread."""
    held = set(properties)
    return frozenset(name for actions, values in compared_values(attribute_source()["key"]) if values <= held
                     and any(fnmatch.fnmatchcase(action.lower(), listed.lower()) for listed in actions)
                     for name in values)


def property_names(action: str, keys: Iterable[str], model: dict) -> dict[str, tuple[str, str]]:
    """For `action`, whose request carries `keys`, the property each member is whose name the attribute key holds where
    a policy AWS gives names the action's properties so (`compared_properties`), by the path the member is sent under,
    with the shape of its value: each property the request carries the key with a name of (`attribute_member`), as
    `EnableDnsSupport.Value` for `EnableDnsSupport`, of the kind of those the policies compare it to. The EC2 user
    guide sets the kinds apart: "properties that are of a primitive data type (such as strings or integers), or complex
    AttributeValue objects that contain only a Value property", the second read from that property. Each name the
    policies give is an object's, so a primitive property (ModifyInstanceAttribute's `Value`, which sets the attribute
    its `Attribute` names) is not one the key holds the name of. Empty where no such policy names them, or `model` does
    not give the action's operation."""
    source = attribute_source()
    named = source["key"] + "/"
    operation = action.split(":", 1)[1]
    properties = {key[len(named):]: read for key in keys if key.startswith(named)
                  and (read := attribute_member(model, operation, key)) is not None}
    compared = compared_properties(action, properties)
    if source["key"] not in keys or not compared:
        return {}
    # An object's property is read from the one property it holds, under the object's name; a primitive from itself.
    objects = {properties[name][0] != name for name in compared}
    return {path: (name, shape) for name, (path, shape) in sorted(properties.items()) if (path != name) in objects}


def named_namespaces() -> dict[str, list[str]]:
    """The namespaces read by name, with the SDK clients each is read from."""
    return _request_resources()["namespaces"]


@functools.cache
def parts() -> dict[str, dict[str, list[str]]]:
    """Each action the request resources table checks a part of an operation as, the operation being checked as several
    (`kms:ReEncryptFrom` and `kms:ReEncryptTo`, ReEncrypt's), with each such operation and the members of its request
    the part's resources are named in (ReEncryptFrom's `SourceKeyId`)."""
    found: dict[str, dict[str, list[str]]] = {}
    for operation, entry in _request_resources()["operations"].items():
        for action in entry.get("actions") or {}:
            found.setdefault(action, {})[operation] = [
                member for resource in entry.get("resources", []) if resource.get("action") == action
                for member in (resource.get("fill") or {}).values()]
    return found


def part_operations(action: str, model: dict) -> list[str]:
    """The operations of `model` that `action`, which no operation of the model bears the name of, is a part of
    (`parts`): ReEncrypt, for `kms:ReEncryptFrom`; none for any other action."""
    namespace, name = action.split(":", 1)
    if name in model["operations"]:
        return []
    return sorted(operation for owner, operation in (entry.split(":", 1) for entry in parts().get(action, {}))
                  if owner == namespace and operation in model["operations"])


def part_operation(action: str, model: dict) -> str | None:
    """The one operation of `model` that `action` is a part of (`part_operations`); None for an action of none."""
    operations = part_operations(action, model)
    if len(operations) > 1:
        raise ValueError(f"{action} is a part of {', '.join(operations)}, not of one")
    return operations[0] if operations else None


def _part_held(action: str, operation: str, name: str, model: dict) -> tuple[list[str], dict[str, list[str]]]:
    """The members of `operation`'s request holding the one shape the model's other requests hold a member `name` in,
    and each part of the operation (`parts`) with the members its resources are named in; no members where `name`
    holds several shapes, or none."""
    shapes = {spec["shape"] for each in model["operations"].values() if "input" in each
              for member, spec in model["shapes"][each["input"]["shape"]].get("members", {}).items() if member == name}
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    entry = f"{action.split(':', 1)[0]}:{operation}"
    each = {part: members[entry] for part, members in parts().items() if entry in members}
    held = [member for member, spec in request.items() if spec["shape"] in shapes] if len(shapes) == 1 else []
    return held, each


def part_holds(action: str, operation: str, name: str, model: dict) -> bool:
    """Whether `operation`'s request holds one member for each of its parts of the shape a member `name` holds in the
    model's other requests, which it does not have (ReEncrypt's `SourceEncryptionContext` and
    `DestinationEncryptionContext`, for Encrypt's `EncryptionContext`), so `part_member` reads the part's own."""
    held, each = _part_held(action, operation, name, model)
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    return bool(held) and len(held) == len(each) and name not in request


def part_member(action: str, operation: str, name: str, model: dict) -> str:
    """The member of `operation`'s request the part of it checked as `action` reads a key from where a vendored page
    or the key's own name gives the member `name`, which the request does not have but holds as many members of the
    shape `name` holds as the operation has parts: the one botocore documents as used to do what it documents the
    member the part's resources are named in as used to do (ReEncryptFrom's `SourceEncryptionAlgorithm`, "use to
    decrypt", as its `SourceKeyId`), or else the one no other part reads (ReEncryptTo's
    `DestinationEncryptionAlgorithm`, botocore's "use to reecrypt" being no verb its `DestinationKeyId`'s "used to
    reencrypt" names)."""
    held, each = _part_held(action, operation, name, model)
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    entry = f"{action.split(':', 1)[0]}:{operation}"
    if not held or len(held) != len(each):
        raise ValueError(f"{action} takes a key from {name}, which {entry}'s {len(each)} parts hold {len(held)} "
                         f"members of the shape of, not one each")

    def verb(member: str) -> str | None:
        found = USED_TO_RE.search(_lead(request[member].get("documentation")))
        return found.group("verb") if found else None

    taken = {}
    for part, members in each.items():
        verbs = {verb(member) for member in members if member in request} - {None}
        matching = [member for member in held if verb(member) in verbs]
        if len(matching) == 1:
            taken[part] = matching[0]
    left = [member for member in held if member not in taken.values()]
    if action not in taken and len(left) == 1 and len(taken) == len(each) - 1:
        taken[action] = left[0]
    if action not in taken:
        raise ValueError(f"{action} takes a key from {name}, which no one member of {entry}'s request holds for it")
    return taken[action]


@functools.cache
def read_elsewhere() -> frozenset[tuple[str, str]]:
    """Each action and key another condition key table gives, which is left to it."""
    iam = json.loads(IAM_CONDITION_KEYS.read_text(encoding="utf-8"))
    dynamodb = json.loads(DYNAMODB_CONDITION_KEYS.read_text(encoding="utf-8"))
    return frozenset({(row["action"], row["key"]) for rows in iam.values() if isinstance(rows, list)
                      for row in rows}
                     | {(action, key) for action, keys in dynamodb["actions"].items() for key in keys})


def named_candidates(namespace: str, action: dict, defined: frozenset[str] = frozenset()) -> list[str]:
    """The keys an action takes that its request may name by their own names: its own keys of its namespace, or of
    another prefix its reference defines (`defined`, letter case aside), not a tag's, not one a vendored page gives for
    it (`page_reads`), and not one whose name holds a slash (`Request/WebFunctionAuthType`), as no member's does,
    but before the variable of a key naming a path of members in a namespace `PATH_KEY_NAMESPACES` grants
    (`codebuild:secondarySources/${sourceIdentifier}.location`)."""
    name = f"{namespace}:{action['Name']}"
    return sorted(key for key in action.get("ActionConditionKeys") or ()
                  if (key.startswith(f"{namespace}:")
                      or key.lower() in defined)
                  and not TAG_KEY_RE.search(key)
                  and ("/" not in key or namespace in PATH_KEY_NAMESPACES
                       and PATH_KEY_RE.fullmatch(key.split(":", 1)[1]))
                  and not page_reads(namespace, key, action["Name"]) and (name, key) not in read_elsewhere())


def named_member(action: str, key: str, models: dict[str, dict], listed_key: bool = False) -> tuple[str, str] | None:
    """Where the action's request names a key by the key's own name: the SDK client and the path of the one member, at
    any depth, named as the key is after its namespace, letter case aside, that the request carries as a value or a
    list of values where the reader reads it (`_named_readable`), in one protocol. A key the reference types as a list
    of values alone (`listed_key`) is named by a list as each of its values is, where no member is named as the key
    itself: a list member named as the key is in the plural, its name followed by `s` (`lambda:Layer`, CreateFunction's
    `Layers`). None when no member is, or several
    are, as in the requests of an operation served without credentials, which no identity-based policy is checked on.
    A member in the URI's path is read only for an action of a namespace `PATH_MEMBER_NAMESPACES` grants. A key naming
    a path of members, in a namespace `PATH_KEY_NAMESPACES` grants, is read from the member at that path
    (`path_member`). In a namespace a vendored page says every key of is given by the member of its name, a member
    botocore sends where the page says (`same_name_locations`, a header or the query string) under the key's own name
    is named as the key too. A part of an operation
    whose request has no member of the name, but one of its shape for each part (`part_holds`), reads its own side's
    in its place (`part_member`): `kms:ReEncryptFrom`'s `kms:EncryptionContext:${EncryptionContextKey}`, from
    ReEncrypt's `SourceEncryptionContext`. A key named as the ARN of a type of its namespace is read from the top-level
    member giving that resource's name, where no member is named as the key (`named_arn_type`, `_name_alone`), a member
    taking an ARN too being read where the action's own resources say so (`resource_members`)."""
    namespace, local = key.split(":", 1)
    named_arn = named_arn_type(action.split(":", 1)[0], key)
    path_labels = action.split(":", 1)[0] in PATH_MEMBER_NAMESPACES
    pathed = namespace in PATH_KEY_NAMESPACES and ("." in local or "${" in local)
    located = same_name_locations(action.split(":", 1)[0], models)
    found: dict[str, set[str]] = {}
    clients: dict[str, str] = {}
    for client, model in sorted(models.items()):
        for name in request_operations(action, model):
            operation = model["operations"][name]
            if "input" not in operation or served_unsigned(operation):
                continue
            shape = operation["input"]["shape"]
            own = _part_named(action, name, local, model) if name != action.split(":", 1)[1] else local
            if pathed:
                stepped = path_member(model, shape, own)
                paths = [stepped] if stepped else []
            else:
                spelled = (own.replace("-", "") if namespace in HYPHEN_SPELLED_NAMESPACES else own).lower()
                names = {member for member in _member_names(model, shape) if member.lower() == spelled}
                plural = {member for member in _member_names(model, shape) if member.lower() == f"{spelled}s"} \
                    if listed_key and not names else set()
                names |= location_named_members(model, shape, local, located)
                if not names and named_arn is not None:
                    names = {member for member, spec in model["shapes"][shape].get("members", {}).items()
                             if member.lower() == named_arn["variable"].lower()
                             and _name_alone(model["shapes"][spec["shape"]], named_arn["arn"])}
                paths = member_paths(model, shape, names) if names else []
                # A member of the plural name names the key where it holds a list, and nowhere else.
                paths += [path for path in (member_paths(model, shape, plural) if plural else [])
                          if model["shapes"][_path_shape(model, shape, path)].get("type") == "list"]
            for path in paths:
                path = _wrapped_value(model, shape, path)
                if _named_readable(model, shape, path, path_labels):
                    found.setdefault(path, set()).add(model["metadata"]["protocol"])
                    clients.setdefault(path, client)
    if len(found) != 1 or len(next(iter(found.values()))) != 1:
        return None
    path = next(iter(found))
    return clients[path], path


def named_arn_type(namespace: str, key: str) -> dict[str, str] | None:
    """The resource type `key` is named as the ARN of: the `type` of the namespace whose name followed by `Arn` the
    key's is, letter case and hyphens aside, with its `arn` and the one `variable` of it (`iot:thingArn`, `thing` and
    its `ThingName`; `ses:AddonSubscriptionArn`, `addon-subscription` and its `AddonSubscriptionId`). None for a key not
    named so, or as a type of several variables."""
    if not key.startswith(f"{namespace}:"):
        return None
    named = key.split(":", 1)[1].lower()
    for name, arn_format in _request_resources()["arnFormats"].get(namespace, {}).items():
        variables = _own_variables(arn_format)
        if named == f"{name.replace('-', '')}arn".lower() and len(variables) == 1:
            return {"type": name, "variable": variables[0], "arn": arn_format}
    return None


def resource_members(action: str, key: str) -> list[str]:
    """The members giving, by its ID or its ARN, the resource a key named as the ARN of a type of its namespace
    (`named_arn_type`) holds the ARN of, where the action is checked on that resource as its request names it: those
    the request resources table fills the type's one variable from in the action's own resources, in the order the
    service reads them. One the table reads alone (`servicediscovery:ServiceArn`, RegisterInstance's `ServiceId`), or
    one with the member read where the request gives none of the first (`servicediscovery:NamespaceArn`, CreateService's
    `NamespaceId`, else its `DnsConfig.NamespaceId`). None for a resource the table reads another way, as Lambda's
    function by a partial ARN, or from outside the body."""
    named = named_arn_type(action.split(":", 1)[0], key)
    if named is None:
        return []
    entry = _request_resources()["operations"].get(action, {})
    rows = [resource for resource in entry.get("resources", [])
            if resource.get("type") == named["type"] and resource.get("fill")]
    if any(set(row) - {"type", "fill", "apis", "when", "unless"} or set(row["fill"]) != {named["variable"]}
           or set(row["fill"].values()) & set(entry.get("located", {})) for row in rows):
        return []
    read = [(row["fill"][named["variable"]], row.get("unless"), row.get("when")) for row in rows]
    if [conditions for _, *conditions in read] == [[None, None]]:
        return [read[0][0]]
    if len(read) == 2 and [conditions for _, *conditions in read] == [[{read[0][0]: [None]}, None],
                                                                      [None, {read[0][0]: [None]}]]:
        return [read[0][0], read[1][0]]
    return []


def resource_member_paths(action: str, key: str, models: dict[str, dict]) -> tuple[str, list[str]] | None:
    """The botocore client whose model has the action's operation and the members of its request a key is read from as
    the resource the request is checked on (`resource_members`); None for none, or for an operation of several
    clients."""
    members = resource_members(action, key)
    clients = [client for client, model in sorted(models.items()) if action.split(":", 1)[1] in model["operations"]]
    return (clients[0], members) if members and len(clients) == 1 else None


def _name_alone(spec: dict, arn_format: str) -> bool:
    """Whether a member of the botocore shape `spec` gives a resource by its name alone: a string whose pattern takes
    no ARN of the format, one of a Region and an account AWS has among them, as a pattern may spell those out (Lambda's
    `FunctionName`, a function's name or its ARN)."""
    placed = {"Partition": "aws", "Region": "us-east-1", "Account": "123456789012"}
    arns = (ARN_VARIABLE_RE.sub("a", arn_format),
            ARN_VARIABLE_RE.sub(lambda variable: placed.get(variable.group(1), "a"), arn_format))
    return spec.get("type") == "string" and "pattern" in spec \
        and not any(re.fullmatch(spec["pattern"], arn) for arn in arns)


def shaped_members(action: str, key: str, models: dict[str, dict]) -> tuple[str, list[str]] | None:
    """The botocore client and the member paths of a key naming a map and its variable
    (`kms:EncryptionContext:${EncryptionContextKey}`) that the reference lists on an action whose request has no member
    of the name: each map it holds, at any depth, of the one shape the model's other requests hold a member of the name
    in. CreateGrant, which has no `EncryptionContext`, holds the contexts of the grant's constraints in that shape, in
    `Constraints.EncryptionContextEquals` and `Constraints.EncryptionContextSubset`. None where the key names no such
    map, or the request holds none (RetireGrant's)."""
    namespace, local = key.split(":", 1)
    named = PATH_KEY_RE.fullmatch(local) if namespace in PATH_KEY_NAMESPACES else None
    if named is None or named["variable"] is None or named["tail"] or "." in named["head"]:
        return None
    name = named["head"].lower()
    found = {}
    for client, model in sorted(models.items()):
        operation = model["operations"].get(action.split(":", 1)[1])
        if operation is None or "input" not in operation or served_unsigned(operation):
            continue
        request = operation["input"]["shape"]
        members = _member_names(model, request)
        shapes = {spec["shape"] for each in model["operations"].values() if "input" in each
                  for member, spec in model["shapes"][each["input"]["shape"]].get("members", {}).items()
                  if member.lower() == name}
        if len(shapes) != 1 or name in {member.lower() for member in members}:
            continue
        shape = next(iter(shapes))
        if model["shapes"][shape].get("type") != "map":
            continue
        paths = [f"{path}.*()" for path in member_paths(model, request, members)
                 if _path_shape(model, request, path) == shape]
        if paths and all(_named_readable(model, request, path) for path in paths):
            found[client] = paths
    return next(iter(found.items())) if len(found) == 1 else None


def alternate_members(operation: str, path: str, models: dict[str, dict]) -> dict[str, str]:
    """The members of `operation`'s request that name what the list at `path`, a key's own, names, in a request giving
    them in its place, each with the first SDK client whose request has it: the field of a list of structures where
    botocore documents both lists with the sentence that one or the other is given (`EITHER_RE`, "You must specify
    either subnets or subnet mappings"), naming the two, and the structure has one field of the shape of the list's
    values. ELBv2's CreateLoadBalancer and SetSubnets give `elasticloadbalancing:Subnet` each `SubnetId` of their
    `SubnetMappings`, where they give no `Subnets`."""
    found: dict[str, str] = {}
    for client, model in sorted(models.items()):
        if "input" not in model["operations"].get(operation, {}):
            continue
        shapes = model["shapes"]
        members = shapes[model["operations"][operation]["input"]["shape"]].get("members", {})
        if path not in members or shapes[members[path]["shape"]].get("type") != "list":
            continue
        value = shapes[members[path]["shape"]]["member"]["shape"]
        for name, member in sorted(members.items()):
            if name == path or shapes[member["shape"]].get("type") != "list" \
                    or not all(_either(each) == {path.lower(), name.lower()} for each in (members[path], member)):
                continue
            fields = [field for field, spec in shapes[shapes[member["shape"]]["member"]["shape"]]
                      .get("members", {}).items() if spec["shape"] == value]
            if len(fields) == 1:
                found.setdefault(f"{name}.*.{fields[0]}", client)
    return found


def apis_carrying(operation: str, paths: dict[str, str], models: dict[str, dict]) -> dict[str, list[str]]:
    """The APIs, each its protocol and API version, whose request of `operation` has each member of `paths`, botocore's
    path by the member as the request carries it; empty where every API serving the operation has every one of them.
    Both Elastic Load Balancing APIs serve CreateLoadBalancer, and `SubnetMappings` is in the request of
    `query/2015-12-01` alone, so a Classic request adding it gives `elasticloadbalancing:Subnet` nothing by it."""
    def has(model: dict, path: str) -> bool:
        try:
            _path_shape(model, model["operations"][operation]["input"]["shape"], path)
        except KeyError:
            return False
        return True

    serving = {f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}": model
               for model in models.values() if "input" in model["operations"].get(operation, {})}
    carrying = {carried: sorted(api for api, model in serving.items() if has(model, path))
                for carried, path in paths.items()}
    return carrying if any(len(apis) < len(serving) for apis in carrying.values()) else {}


def _either(member: dict) -> set[str]:
    """The two members botocore documents a member as one of, one of which a request gives (`EITHER_RE`), each as the
    sentence names it, without its spaces; none where it says so of none."""
    found = EITHER_RE.search(member.get("documentation") or "")
    return {found[each].replace(" ", "").lower() for each in ("one", "other")} if found else set()


def _part_named(action: str, operation: str, local: str, model: dict) -> str:
    """A key's name after its namespace, `local`, for the part of `operation` checked as `action`: its first member,
    where the operation's request has none of that name but one of its shape for each part (`part_holds`), replaced
    by the part's own (`part_member`); as it is otherwise."""
    found = re.match(r"[A-Za-z0-9_-]+", local)
    if found is None:
        return local
    named = next((member for member in model["shapes"][model["operations"][operation]["input"]["shape"]]
                  .get("members", {}) if member.lower() == found.group(0).lower()), None)
    head = next((member for each in model["operations"].values() if "input" in each
                 for member in model["shapes"][each["input"]["shape"]].get("members", {})
                 if member.lower() == found.group(0).lower()), None)
    if named is not None or head is None or not part_holds(action, operation, head, model):
        return local
    return part_member(action, operation, head, model) + local[found.end():]


def request_operations(action: str, model: dict) -> list[str]:
    """The botocore operations whose requests carry the action's keys: the one of its own name, or, where no operation
    bears its name, each the request resources table checks it as a part of (`part_operations`: ReEncrypt, for
    `kms:ReEncryptFrom`), or, in a namespace a vendored page says every key of is given by the request member of its
    name on "the API on which the condition can be set" (`same_name`), each the model has that AWS authorizes as the
    action (`authorized_as`: `s3:ListBucket`'s ListObjects and ListObjectsV2, and HeadBucket, which carries none), or
    as the action when its request names a version (`versioned`), as the page's example sets `s3:GetObjectVersion`'s
    `s3:VersionId` in "a GET Object request"."""
    namespace, name = action.split(":", 1)
    if name in model["operations"]:
        return [name]
    parents = part_operations(action, model)
    if parents:
        return parents
    if namespace not in same_name():
        return []
    authorized = {operation for operation, as_action in authorized_as().get(namespace, {}).items()
                  if as_action == action and operation in model["operations"]}
    return sorted(authorized | set(versioned_operations(action, model)))


def versioned_operations(action: str, model: dict) -> list[str]:
    """The operations of `model` AWS authorizes as `action` when their request names a version (`versioned`, its own
    action with the version or one checked with it), in a namespace a vendored page says every key of is given by the
    request member of its name (`same_name`): GetObject and GetObjectAttributes, for `s3:GetObjectVersion`."""
    namespace = action.split(":", 1)[0]
    if namespace not in same_name():
        return []
    return sorted(operation for operation, entry in versioned().get(namespace, {}).items()
                  if (entry["with"] == action or action in entry.get("alsoWith", ()))
                  and operation in model["operations"])


def location_named_members(model: dict, shape: str, local: str, locations: frozenset[str]) -> set[str]:
    """The members at the top level of the request that botocore sends in one of `locations` under `local`, letter
    case aside: ListObjectsV2's MaxKeys, in the query string as `max-keys`; PutObjectAcl's ACL, as the `x-amz-acl`
    header."""
    return {name for name, member in model["shapes"][shape]["members"].items()
            if member.get("location") in locations and member.get("locationName", "").lower() == local.lower()}


def _wrapped_value(model: dict, shape: str, path: str) -> str:
    """The path of the one member of the structure at `path`, where the member named as the key wraps its one value
    (Bedrock Runtime's Converse `serviceTier`, a ServiceTier of one `type`, the tier InvokeModel sends as its
    `X-Amzn-Bedrock-Service-Tier` header); `path` itself for any other member."""
    for step in path.split("."):
        spec = model["shapes"][shape]
        shape = spec["member"]["shape"] if step == "*" and spec.get("type") == "list" else (
            spec.get("members", {}).get(step, {}).get("shape"))
        if shape is None:
            return path
    members = model["shapes"][shape].get("members", {}) if model["shapes"][shape].get("type") == "structure" else {}
    return f"{path}.{next(iter(members))}" if len(members) == 1 else path


def _member_names(model: dict, shape: str, seen: frozenset[str] = frozenset()) -> set[str]:
    """The name of every member of the shape, at any depth."""
    if shape in seen:
        return set()
    seen = seen | {shape}
    spec = model["shapes"][shape]
    names: set[str] = set()
    for name, member in spec.get("members", {}).items():
        names |= {name} | _member_names(model, member["shape"], seen)
    for field in ("member", "value"):
        if field in spec:
            names |= _member_names(model, spec[field]["shape"], seen)
    return names


def path_member(model: dict, shape: str, local: str) -> str | None:
    """The path of the member a key's name after its namespace names (`PATH_KEY_RE`), from the request's top level:
    each step the one member of its name, letter case aside, through each element of a list on the way (`*`), as
    `member_paths` spells one. Its variable steps into each entry of a map, `*()`, whose key fills it, or each element
    of a list of structures, `*(<member>)`, whose member of the variable's name fills it. None where a step names no
    one member, or the variable no map or list of structures."""
    found = PATH_KEY_RE.fullmatch(local)
    if found is None:
        return None
    steps: list[str] = []
    shape = _stepped(model, shape, found["head"].split("."), steps)
    if shape is None or found["variable"] is None:
        return ".".join(steps) if shape is not None else None
    spec = model["shapes"][shape]
    if spec.get("type") == "map":
        steps.append("*()")
        shape = spec["value"]["shape"]
    elif spec.get("type") == "list" and "members" in model["shapes"][spec["member"]["shape"]]:
        named = [name for name in model["shapes"][spec["member"]["shape"]].get("members", {})
                 if name.lower() == found["variable"].lower()]
        if len(named) != 1:
            return None
        steps.append(f"*({named[0]})")
        shape = spec["member"]["shape"]
    else:
        return None
    if found["tail"] and _stepped(model, shape, found["tail"].split("."), steps) is None:
        return None
    return ".".join(steps)


def _stepped(model: dict, shape: str, names: list[str], steps: list[str]) -> str | None:
    """The shape the members `names` reach from `shape`, each the one member of its name, letter case aside, stepping
    into each element of a list before it, with each step appended to `steps`; None where one names no one member."""
    for name in names:
        while model["shapes"][shape].get("type") == "list":
            steps.append("*")
            shape = model["shapes"][shape]["member"]["shape"]
        named = [member for member in model["shapes"][shape].get("members", {}) if member.lower() == name.lower()]
        if len(named) != 1:
            return None
        steps.append(named[0])
        shape = model["shapes"][shape]["members"][named[0]]["shape"]
    return shape


def uncaptured(path: str) -> str:
    """A member path with each step a variable is filled from (`*()`, `*(<member>)`), and each to one element of a list
    by its place (`ELEMENT_STEP_RE`), as the element step it is, `*`."""
    return ".".join("*" if step.startswith("*(") or ELEMENT_STEP_RE.fullmatch(step) else step
                    for step in path.split("."))


def _named_readable(model: dict, shape: str, path: str, path_labels: bool = False) -> bool:
    """Whether the request reader reads the member at `path`: a value or a list of values the request carries in its
    body, or at the top level of its query string; in a flat form only at the top level, a list as its numbered values
    (`flat_list_carried`). A member the request names as its whole body (`payload`) is no value of it: its own members
    are the body's. A path a variable is filled from in (`*()`, `*(<member>)`) is read in a JSON or CBOR body alone,
    of a request no member is the whole body of, so its steps are the body's own."""
    spec = model["shapes"][shape]
    first, _, rest = path.partition(".")
    protocol = model["metadata"]["protocol"]
    if "*(" in path:
        return protocol in VARIABLE_PROTOCOLS and "payload" not in spec and _named_readable(
            model, shape, uncaptured(path), path_labels)
    if spec.get("payload") == first:
        return bool(rest) and _named_readable(model, spec["members"][first]["shape"], rest, path_labels)
    if spec["members"][first].get("location") in OUTSIDE_THE_BODY or (protocol in FLAT_PROTOCOLS and "." in path) \
            or spec["members"][first].get("location") == "uri" and (not path_labels or "." in path):
        return False
    if spec["members"][first].get("location") == "header":
        # Read from the header by its own name, which no body spelling bears on.
        return _one_header_value(model, shape, path)
    if spec["members"][first].get("location") == "uri":
        # Read from the route's label by its own name, which no body spelling bears on.
        return _scalar_or_list(model, shape, path)
    if not _scalar_or_list(model, shape, path) or (protocol != "rest-xml" and not _sent_as_named(model, shape, path,
                                                                                                  protocol)):
        return False
    try:
        named_carried(model, shape, path)
    except ValueError:
        return False
    return True


def named_carried(model: dict, shape: str, path: str) -> tuple[str, str]:
    """The member at `path` as the request carries it (`carried_member`), with its botocore shape; for a list of values
    in a body, each value of it, as an ArrayOfString key holds them, and in a flat form each numbered parameter
    (`flat_list_carried`). A list in the query string is its one parameter, repeated. A body the request names a
    member as the whole of (`payload`, S3's CreateBucketConfiguration) is that member: a JSON object of its members,
    or its XML element, which the reader steps over as it does every body's outermost one. A step a variable is filled
    from keeps its place (`EncryptionContext.*()`), in a JSON or CBOR body, whose steps are the path's own. A path
    ending in `GIVEN_STEP` keeps it, after a member of any type of such a body."""
    if "*(" in path:
        carried, member = named_carried(model, shape, uncaptured(path))
        steps = carried.split(".")
        for index, step in enumerate(path.split(".")):
            if step.startswith("*("):
                steps[index] = step
        return ".".join(steps), member
    protocol = model["metadata"]["protocol"]
    first, _, rest = path.partition(".")
    if path.endswith(GIVEN_STEP):
        if protocol not in VARIABLE_PROTOCOLS:
            raise ValueError(f"{path} asks whether a member is given that no JSON or CBOR body carries")
        carried, member = carried_member(model, shape, path.removesuffix(GIVEN_STEP), False)
        return carried + GIVEN_STEP, member
    if rest and model["shapes"][shape].get("payload") == first:
        return named_carried(model, model["shapes"][shape]["members"][first]["shape"], rest)
    carried, member = carried_member(model, shape, path, protocol == "rest-xml")
    if model["shapes"][member].get("type") != "list" or carried.startswith(("?", "/", "^")):
        return carried, member
    if protocol in FLAT_PROTOCOLS:
        return flat_carried(model, shape, path, protocol)
    return carried_member(model, shape, path + ".*", protocol == "rest-xml")


def flat_list_carried(model: dict, shape: str, path: str, protocol: str) -> tuple[str, str]:
    """A top-level list of a flat form, as botocore numbers its values from 1: under the list's name and the name of
    its member (`member` unless botocore names one) in a Query form (`TransitiveTagKeys.member.*`), under the name of
    its member alone for a flattened list, and under the list's own name in EC2's (`GroupId.*`), with the shape of each
    value."""
    spec = model["shapes"][model["shapes"][shape]["members"][path]["shape"]]
    element = spec["member"]
    if protocol == "ec2":
        prefix = path
    elif spec.get("flattened"):
        prefix = element.get("locationName", path)
    else:
        prefix = path + "." + element.get("locationName", "member")
    return prefix + ".*", element["shape"]


def flat_carried(model: dict, shape: str, path: str, protocol: str) -> tuple[str, str]:
    """The member at `path` of a flat form, each list's elements under `*` (`Destinations.*.Destination.ToAddresses`),
    with the shape of each value: each list the path passes through or ends at numbered as `flat_list_carried` numbers
    a top-level one (`Destinations.member.*.Destination.ToAddresses.member.*`), each other member under its name. A
    path stepping into a list's elements anywhere but after the list fails. A path ending in one of `COUNT_STEPS` is that
    list's with that step in place of the number, and the shape of the list, whose elements must be what it counts."""
    listed, _, step = path.rpartition(".")
    if step in COUNT_STEPS:
        numbered, element = flat_carried(model, shape, listed, protocol)
        if not numbered.endswith(".*"):
            raise ValueError(f"{path} counts what is no list")
        if (model["shapes"][element].get("type") == "structure") != (COUNT_STEPS[step] == "structure"):
            raise ValueError(f"{path} counts the {COUNT_STEPS[step]}s of a list of {element}")
        return numbered.removesuffix("*") + step, _path_shape(model, shape, listed)
    steps = path.split(".")
    carried = []
    for index, step in enumerate(steps):
        if step == "*":
            if index == 0 or not carried[-1].endswith("*"):
                raise ValueError(f"{path} steps into the elements of no list")
            continue
        if step not in model["shapes"][shape].get("members", {}):
            raise ValueError(f"{path} names no member {step}")
        member = model["shapes"][shape]["members"][step]["shape"]
        if model["shapes"][member].get("type") == "list":
            if index + 1 < len(steps) and steps[index + 1] != "*":
                raise ValueError(f"{path} steps into a member of the list {step}")
            spelled, shape = flat_list_carried(model, shape, step, protocol)
        else:
            spelled, shape = step, member
        carried.append(spelled)
    return ".".join(carried), shape


def _sent_as_named(model: dict, shape: str, path: str, protocol: str) -> bool:
    """Whether every member on the path is sent under its own name, as the reader looks it up outside an XML body: a
    member of the query string aside, botocore sends one under its `locationName` where it gives one, and EC2's form
    under its `queryName`, else that name with its first letter upper-cased."""
    for index, step in enumerate(path.split(".")):
        spec = model["shapes"][shape]
        if step == "*":
            shape = (spec.get("member") or spec["value"])["shape"]
            continue
        member = spec["members"][step]
        if index == 0 and member.get("location") == "querystring":
            return True
        sent = member.get("locationName", step)
        if protocol == "ec2":
            sent = member.get("queryName") or sent[:1].upper() + sent[1:]
        if sent != step:
            return False
        shape = member["shape"]
    return True


def request_members(namespace: str, model: dict | None, actions: dict[str, list[str]],
                    client: str | None = None) -> dict[str, dict[str, list[str]]]:
    """For every action of the namespace and key read from its request, where the request carries the value; only the
    keys a page read in `client`'s model gives, where it is named."""
    found = {}
    for action, key, path, _, _ in _located(namespace, model, actions, client):
        found.setdefault(action, {}).setdefault(key, []).append(path)
    service = SERVICES.get(namespace, NO_SERVICE)
    for key, words in sorted(service.get("of", {}).items()):
        # A member a page names in words is read from some request taking its key, or the words name no member.
        taken = any(key in keys for action, keys in actions.items() if action.startswith(f"{namespace}:"))
        if taken and (client is None or client in service["clients"].get(key, ())) \
                and not any(key in keys for keys in found.values()):
            raise ValueError(f"a vendored page names {key}'s member in words ending in its name, after '{words}', "
                             f"which no request of an action taking {key} has")
    return found


def member_shapes(namespace: str, model: dict | None, actions: dict[str, list[str]],
                  client: str | None = None) -> dict[str, dict[str, str]]:
    """For every action of the namespace, the botocore shape of each request member a key is read from; only the keys
    a page read in `client`'s model gives, where it is named."""
    found = {}
    for action, _, path, shape, _ in _located(namespace, model, actions, client):
        if shape is not None:
            found.setdefault(action, {})[path] = shape
    return found


def input_members(namespace: str, model: dict | None, actions: dict[str, list[str]],
                  client: str | None = None) -> dict[str, dict[str, str]]:
    """The SDK input paths of members a vendored page gives, where their wire names differ."""
    found = {}
    for action, _, _, _, inputs in _located(namespace, model, actions, client):
        for carried, path in inputs.items():
            if carried != path:
                _input_member(found, action, carried, path)
    return found


def _input_member(found: dict, action: str, carried: str, path: str) -> None:
    previous = found.setdefault(action, {}).setdefault(carried, path)
    if previous != path:
        raise ValueError(f"{action} carries {carried} from both {previous} and {path}")


def _input_path(model: dict, shape: str, path: str) -> str:
    """A scalar member's SDK input path, each value of a list, retaining payload and variable-filling steps, and the
    step that counts a list (`COUNT_STEPS`) or asks whether a member is given (`GIVEN_STEP`)."""
    if path.rpartition(".")[2] in COUNT_STEPS or path.endswith(GIVEN_STEP):
        return path
    for step in uncaptured(path).split("."):
        spec = model["shapes"][shape]
        shape = (spec.get("member") or spec["value"])["shape"] if step == "*" or spec.get("type") == "map" \
            else spec["members"][step]["shape"]
    return path + (".*" if model["shapes"][shape].get("type") == "list" else "")


def unsigned(model: dict | None, action: str) -> bool:
    """Whether botocore marks the operation of `action` as served without credentials: `authtype: none`, Smithy's
    `noAuth` alone. A namespace botocore does not model marks none."""
    return served_unsigned((model or {}).get("operations", {}).get(action.split(":", 1)[1], {}))


def _located(namespace: str, model: dict | None, actions: dict[str, list[str]], client: str | None = None):
    """Each (action, key, wire path, shape, input paths) of a key the namespace reads from its requests, the path as `members` gives
    it and the shape botocore gives the member; only the keys a page read in `client`'s model gives, where it is
    named."""
    service = SERVICES[namespace]
    protocol = model["metadata"]["protocol"]
    for action, keys in sorted(actions.items()):
        if not action.startswith(f"{namespace}:") or unsigned(model, action):
            continue
        # A part of an operation (`parts`) is read from the operation's request.
        part = part_operation(action, model)
        name_of = part or action.split(":", 1)[1]
        for key in keys:
            if key not in service["request"] or client is not None and client not in service["clients"].get(key, ()):
                continue
            # A vendored page names the operations it reads a key from; another taking the key is not read.
            if name_of not in service.get("operations", {}).get(key, {name_of}):
                continue
            # Each client's request is read where a page gives that client's operation a reading.
            given = service["request"][key] if client is None else service["byClient"][client]["request"][key]
            members = given.get(name_of, given.get(None))
            if members is None:
                continue
            everywhere = isinstance(members, Everywhere)
            if everywhere:
                members = members.paths(model, name_of)
            # A source may give one value several members (`paths`): each is read.
            for member in members if isinstance(members, tuple) else (members,):
                if "{" in member:
                    yield from _formatted(action, key, member, model, protocol)
                    continue
                name, _, document = member.partition("#")
                operation = model["operations"].get(name_of)
                if operation is None and key in service.get("vendored", ()) \
                        and key not in service.get("operations", {}):
                    # A permission of no request of its own taking a key a vendored page names the member of for
                    # every action taking it (S3 Tables' GetTableData) carries no member; an operation a page names
                    # for its key, and one taking a key read otherwise, has to be botocore's. A botocore operation
                    # gone is still seen: the members it carried leave the table, which request-condition-keys-check
                    # compares.
                    continue
                if operation is None or "input" not in operation:
                    raise ValueError(f"{action} takes {key} but botocore has no request for it")
                # A vendored page gives a member by its path, or by its name, letter case aside, wherever it is; a
                # member it gives by its path from the top level (`paths`) is read there alone.
                shape = operation["input"]["shape"]
                # A page naming the header giving the key reads the member botocore sends in that header alone, and one
                # naming an AWS CLI flag the member the AWS CLI spells as it.
                header = name.startswith("^")
                flag = name.startswith("--")
                exact = header or flag or everywhere or (key, name) in service.get("paths", ())
                paths = sorted(location_named_members(model, shape, name[1:], frozenset({"header"}))) if header \
                    else _flagged(model, shape, name[2:]) if flag \
                    else [name] if "." in name or exact else member_paths(
                        model, shape, {member for member in _member_names(model, shape)
                                       if member.lower() == name.lower()})
                if part and not paths and "." not in name and not document:
                    # A part reads the member of its own of those its operation holds in place of the one named.
                    paths = [part_member(action, part, name, model)]
                vendored = key in service.get("vendored", ())
                if vendored and "." not in name and not exact and not document:
                    # A request carrying the member a vendored page names outside its body, or as a structure, which
                    # the page does not say which value of holds the key, carries no value read here.
                    paths = [path for path in paths if _in_the_body(model, operation["input"]["shape"], path,
                                                                     namespace in PATH_MEMBER_NAMESPACES)
                             and _scalar_or_list(model, operation["input"]["shape"], path)]
                    if not paths:
                        continue
                words = service.get("of", {}).get(key)
                if words is not None:
                    # A page naming the member in words ("the access entry type") reads it where botocore's
                    # documentation of the member has the words before its name too ("The type of the new access
                    # entry"); a member of the name botocore documents as something else is not the one the page names.
                    undocumented = [path for path in paths if words.lower() not in _lead(
                        (_member_spec(model, operation["input"]["shape"], path) or {}).get("documentation"))]
                    if undocumented:
                        raise ValueError(f"a vendored page names {key}'s member as the {words} {name}, but botocore "
                                         f"documents {action}'s {', '.join(undocumented)} as no {words}'s")
                if not paths:
                    raise ValueError(f"{action} takes {key} but its request has no {name} member")
                # A member a source gives by its path from the top level is read there, a flat form numbering each
                # list it passes through (`flat_carried`); one found by its name is read at the top level alone.
                nested = [path for path in paths if protocol in FLAT_PROTOCOLS and "." in path and not exact]
                if nested:
                    raise ValueError(f"{action} takes {key} from {', '.join(nested)}, which a flat form does not carry")
                for path in paths:
                    if protocol in FLAT_PROTOCOLS and exact:
                        wire, flat_shape = flat_carried(model, operation["input"]["shape"], path, protocol)
                        yield (action, key, wire, flat_shape,
                               {wire: _input_path(model, operation["input"]["shape"], path)})
                        continue
                    within, top = path, operation["input"]["shape"]
                    first, _, rest = path.partition(".")
                    if rest and model["shapes"][top].get("payload") == first:
                        # A body the request names a member as the whole of is that member, its outermost element or
                        # object, which the reader steps over (`named_carried`): S3's InventoryConfiguration.
                        within, top = rest, model["shapes"][top]["members"][first]["shape"]
                    # A path a variable is filled from in, or that asks whether a member is given, keeps those steps.
                    kept = "*(" in path or path.endswith(GIVEN_STEP)
                    try:
                        input_path = _input_path(model, operation["input"]["shape"], path)
                        carried, shape = named_carried(model, top, within) if kept \
                            else carried_member(model, top, within, protocol == "rest-xml")
                    except KeyError as e:
                        raise ValueError(f"{action} takes {key} from {path}, which its request does not have") from e
                    if kept:
                        yield action, key, carried, shape, {carried: input_path}
                        continue
                    if document and model["shapes"][shape].get("type") not in ("string", "blob"):
                        raise ValueError(f"{action} takes {key} from a document in {path}, which is not a string or "
                                         f"a blob")
                    if model["shapes"][shape].get("type") == "list" and not document:
                        # Each value of a list of them, as an ArrayOfString key holds them: in an XML body each
                        # element botocore names the list's own by.
                        carried, shape = carried_member(model, top, within + ".*", True) if protocol == "rest-xml" \
                            else (carried + ".*", model["shapes"][shape]["member"]["shape"])
                    if model["shapes"][shape].get("type") == "map" and "${" in key and exact:
                        # A map a page gives a key ending in a variable by its path: each entry's value, under the
                        # key its own key fills the variable of.
                        carried, shape = carried + ".*()", model["shapes"][shape]["value"]["shape"]
                    suffix = f"#{document}" if document else ""
                    wire = carried + suffix
                    yield action, key, wire, shape, {wire: input_path + suffix}


def _flagged(model: dict, shape: str, flag: str) -> list[str]:
    """The member of the top level of a request the AWS CLI takes as the flag `flag`, spelled as botocore's
    `xform_name` spells it with hyphens (`enable-execute-command`, RunTask's `enableExecuteCommand`); none where no
    member is."""
    # Imported here so that a module reading the generated table alone needs no botocore.
    from botocore import xform_name

    return [member for member in model["shapes"][shape].get("members", {}) if xform_name(member, "-") == flag]


def _formatted(action: str, key: str, template: str, model: dict, protocol: str):
    """The (action, key, path, shape) of a key a vendored page gives as a format of request members: the format with
    each member's place holding the path the request carries it at, in braces (`VPCId={VPC.VPCId}`), and no shape. Each
    member must be one member of the request."""
    operation = model["operations"].get(action.split(":", 1)[1])
    if operation is None or "input" not in operation:
        raise ValueError(f"{action} takes {key} but botocore has no request for it")

    inputs = {}

    def carried(found: re.Match) -> str:
        paths = member_paths(model, operation["input"]["shape"], {found.group("member")})
        if len(paths) != 1:
            raise ValueError(f"{action} takes {key} from {found.group('member')}, which its request has "
                             f"{len(paths)} of, not one")
        wire = carried_member(model, operation["input"]["shape"], paths[0], protocol == "rest-xml")[0]
        inputs[wire] = paths[0]
        return "{" + wire + "}"
    yield action, key, FORMAT_PLACE_RE.sub(carried, template), None, inputs


def _in_the_body(model: dict, shape: str, path: str, path_labels: bool) -> bool:
    """Whether the request carries the member at `path` where the reader reads it: in its body, its query string, a
    header holding one value (`_one_header_value`), or, where `path_labels` (`PATH_MEMBER_NAMESPACES`), at the top
    level of its URI's path; not in a map of headers."""
    location = model["shapes"][shape]["members"][path.split(".", 1)[0]].get("location")
    if location == "header":
        return _one_header_value(model, shape, path)
    return location not in OUTSIDE_THE_BODY and (location != "uri" or path_labels and "." not in path)


def _one_header_value(model: dict, shape: str, path: str) -> bool:
    """Whether the request's header member at `path` holds one value the reader reads as sent (`HEADER_TYPES`)."""
    if "." in path:
        return False
    spec = model["shapes"][model["shapes"][shape]["members"][path]["shape"]]
    return spec.get("type") in HEADER_TYPES and not spec.get("jsonvalue")


def _path_shape(model: dict, shape: str, path: str) -> str:
    """The shape of the member at `path`, a path of member names and `*` for each element of a list or a map."""
    for step in path.split("."):
        spec = model["shapes"][shape]
        shape = (spec.get("member") or spec.get("value"))["shape"] if step == "*" else spec["members"][step]["shape"]
    return shape


def _scalar_or_list(model: dict, shape: str, path: str) -> bool:
    """Whether the member at `path` holds a value or a list of them, not a structure or a map."""
    spec = model["shapes"][_path_shape(model, shape, path)]
    return spec.get("type") not in ("structure", "map") and (
        spec.get("type") != "list" or model["shapes"][spec["member"]["shape"]].get("type") not in ("structure", "map",
                                                                                                   "list"))


def carried_member(model: dict, shape: str, path: str, xml: bool) -> tuple[str, str]:
    """The member at `path`, as `member_paths` spells it, as the request carries it, with its botocore shape: the
    same path in a form or a JSON body; in an XML body the elements botocore names, a list's own by the name of its
    member. A member of the query string is `?` and the parameter's name (`?vpcid`), read from the query of a request
    of any protocol, one of the URI's path `/` and its label (`/policyArn`), read from the route the request matches,
    and one in a header `^` and the header's name (`^X-Amzn-SageMaker-Target-Model`), read from the request's headers
    in any protocol. An XML body is read from its elements alone, so a member in a map of headers, or one reached
    through a map or a flattened list, which do not nest as these paths do, fails rather than being read wrong."""
    first = model["shapes"][shape]["members"].get(path.split(".", 1)[0], {})
    if first.get("location") == "querystring" and "." not in path:
        return "?" + first.get("locationName", path), first["shape"]
    if first.get("location") == "header" and "." not in path:
        return "^" + first.get("locationName", path), first["shape"]
    if first.get("location") == "uri" and "." not in path:
        return "/" + first.get("locationName", path), first["shape"]
    steps = []
    for index, step in enumerate(path.split(".")):
        spec = model["shapes"][shape]
        if ELEMENT_STEP_RE.fullmatch(step):
            if xml or spec.get("type") != "list":
                raise ValueError(f"{path} reaches one element of what is no list of a JSON body")
            steps.append(step)
            shape = spec["member"]["shape"]
            continue
        if step == "*":
            element = spec.get("member") or spec["value"]
            if xml and ("member" not in spec or spec.get("flattened")):
                raise ValueError(f"{path} reaches the elements of a map or a flattened list, "
                                 "which the XML reader does not read")
            steps.append(element.get("locationName", "member") if xml else "*")
            shape = element["shape"]
            continue
        if spec.get("type") == "map" and not xml:
            # An entry of a map a vendored page names (`entry`), which a JSON body holds under its own name.
            steps.append(step)
            shape = spec["value"]["shape"]
            continue
        member = spec["members"][step]
        if xml and index == 0 and "location" in member:
            raise ValueError(f"{path} is carried in the {member['location']}, which the XML reader does not read")
        steps.append(member.get("locationName", step) if xml else step)
        shape = member["shape"]
    return ".".join(steps), shape


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def _source_resource(resource) -> bool:
    """Whether a `sourceMembers` resource is one `source_members` writes: a type and the members filling its
    variables, the types an ARN a member gives may be of and that member, or a type its service finds by the one member
    and when the request leaves another out."""
    if not isinstance(resource, dict):
        return False
    if set(resource) == {"type", "fill"}:
        return isinstance(resource["type"], str) and bool(resource["type"]) \
            and isinstance(resource["fill"], dict) and bool(resource["fill"]) \
            and all(isinstance(part, str) and part for pair in resource["fill"].items() for part in pair)
    if "find" in resource:
        return {"type", "fill", "find"} <= set(resource) <= FOUND_SOURCE_KEYS \
            and isinstance(resource["type"], str) and bool(resource["type"]) and resource["fill"] == {} \
            and isinstance(resource["find"], list) and len(resource["find"]) == 1 \
            and isinstance(resource["find"][0], str) and bool(resource["find"][0]) \
            and all(isinstance(resource.get(part, {}), dict) for part in ("when", "unless"))
    return set(resource) == {"types", "arn"} and isinstance(resource["arn"], str) and bool(resource["arn"]) \
        and isinstance(resource["types"], list) and bool(resource["types"]) \
        and all(isinstance(kind, str) and kind for kind in resource["types"])


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    problems = []
    for section in ("actions", "members"):
        if not isinstance(document.get(section), dict) or not document[section]:
            problems.append(f"{section} is missing or empty")
    if problems:
        return problems
    inputs = document.get("inputMembers", {})
    if not isinstance(inputs, dict) or any(not isinstance(paths, dict)
            or any(not isinstance(wire, str) or not wire or not isinstance(path, str) or not path
                   for wire, path in paths.items()) for paths in inputs.values()):
        problems.append("inputMembers is not a map of wire names to SDK input paths")
    actions, members = document["actions"], document["members"]
    key_kinds = document.get("keyResourceTypes")
    if not isinstance(key_kinds, dict):
        problems.append("keyResourceTypes is missing")
        key_kinds = {}
    entries: dict[str, list[str]] = {}
    for entry, action in _authorized_names().items():
        entries.setdefault(action, []).append(entry)
    for action, keys in key_kinds.items():
        takes = set(actions.get(action, [])).union(*(actions.get(entry, []) for entry in entries.get(action, [])))
        for key, kinds in keys.items():
            if key not in takes or not kinds or kinds != sorted(set(kinds)):
                problems.append(f"{action} gives {key} the resource types {kinds}, but neither it nor an operation "
                                f"authorized as it takes the key, or they are no sorted list of types")
    rows = document.get("actionResourceTypes")
    if not isinstance(rows, dict):
        problems.append("actionResourceTypes is missing")
        rows = {}
    for action, keys in key_kinds.items():
        kinds = rows.get(action)
        if not isinstance(kinds, list) or not kinds or kinds != sorted(set(kinds)) or not all(
                set(types) <= set(kinds) for types in keys.values() if isinstance(types, list)):
            problems.append(f"actionResourceTypes gives {action} no sorted list of the resource types it has a row "
                            f"for, holding each type keyResourceTypes gives its keys")
    if "lambda:Request/WebFunctionAuthType" not in actions.get("lambda:CreateWebFunctionEndpoint", []):
        problems.append("lambda:CreateWebFunctionEndpoint takes no lambda:Request/WebFunctionAuthType")
    if "lambda:Resource/WebFunctionAuthType" not in actions.get("lambda:GetWebFunctionEndpoint", []):
        problems.append("lambda:GetWebFunctionEndpoint takes no lambda:Resource/WebFunctionAuthType")
    if not {"ResourceConfig.InstanceGroups.*.InstanceType", "ResourceConfig.InstanceType"} <= set(
            members.get("sagemaker:CreateTrainingJob", {}).get("sagemaker:InstanceTypes", [])) \
            or members.get("sagemaker:CreateModel", {}).get("sagemaker:VpcSubnets") != ["VpcConfig.Subnets.*"]:
        problems.append("sagemaker:CreateTrainingJob does not read sagemaker:InstanceTypes from its cluster and each "
                        "of its groups, or CreateModel sagemaker:VpcSubnets from its VpcConfig")
    if members.get("redshift:GetClusterCredentials", {}).get("redshift:DbUser") != ["DbUser"]:
        problems.append("redshift:GetClusterCredentials does not read redshift:DbUser from DbUser")
    if members.get("ec2-instance-connect:OpenTunnel", {}).get("ec2-instance-connect:remotePort") != ["?remotePort"]:
        problems.append("ec2-instance-connect:OpenTunnel does not read ec2-instance-connect:remotePort from its "
                        "remotePort query parameter")
    if members.get("s3:ListObjectsV2", {}).get("s3:max-keys") != ["?max-keys"]:
        problems.append("s3:ListObjectsV2 does not read s3:max-keys from its max-keys query parameter")
    record_name = "ChangeBatch.Changes.Change.ResourceRecordSet.Name"
    if members.get("route53:ChangeResourceRecordSets", {}).get(
            "route53:ChangeResourceRecordSetsNormalizedRecordNames") != [record_name]:
        problems.append("route53:ChangeResourceRecordSets does not read its record names from " + record_name)
    if document.get("memberShapes", {}).get("route53:ChangeResourceRecordSets", {}).get(record_name) != "DNSName":
        problems.append(f"route53:ChangeResourceRecordSets does not give {record_name} the shape DNSName")
    if document.get("protocols", {}).get("route53:ChangeResourceRecordSets") != "rest-xml":
        problems.append("route53:ChangeResourceRecordSets is not read as rest-xml")
    key_types = document.get("keyTypes")
    if not isinstance(key_types, dict) or not all(
            isinstance(types, list) and types and all(isinstance(kind, str) and kind for kind in types)
            for types in key_types.values()):
        problems.append("keyTypes is no list of types for each key")
    else:
        untyped = sorted({key for keys in actions.values() for key in keys} - set(key_types))
        if untyped:
            problems.append(f"keyTypes gives no types for {', '.join(untyped[:5])}")
        member_types = document.get("memberTypes", {})
        # A key the table gives a value for each value of its member holds that value, not the member's. A mapping
        # of another shape is left to the check of memberValues below.
        mapped = document.get("memberValues")
        mapped = mapped if isinstance(mapped, dict) else {}
        by_case = document.get("memberCases", {})
        boolean = sorted(f"{action} {key}" for action, keys in members.items() for key, paths in keys.items()
                         if key_types.get(key) and set(key_types[key]) <= BOOLEAN_KEY_TYPES
                         and key not in by_case.get(action, {})
                         and (not all(value in ("true", "false") for value in mapped[action][key].values())
                              if isinstance(mapped.get(action), dict) and isinstance(mapped[action].get(key), dict)
                              else any(member_types.get(action, {}).get(path) != "boolean" for path in paths)))
        if boolean:
            problems.append(f"a key typed as a boolean is read from a member that holds none, nor takes a boolean for "
                            f"its value: {', '.join(boolean[:5])}")
    if members.get("codebuild:CreateProject", {}).get("codebuild:vpcConfig.vpcId") != ["vpcConfig.vpcId"]:
        problems.append("codebuild:CreateProject does not read codebuild:vpcConfig.vpcId from vpcConfig.vpcId")
    if members.get("kms:Encrypt", {}).get("kms:EncryptionContext:${EncryptionContextKey}") != ["EncryptionContext.*()"]:
        problems.append("kms:Encrypt does not read kms:EncryptionContext:${EncryptionContextKey} from each pair of its "
                        "EncryptionContext")
    if members.get("kms:Decrypt", {}).get("kms:EncryptionContextKeys") != ["EncryptionContext.*()"]:
        problems.append("kms:Decrypt does not read kms:EncryptionContextKeys from the key of each pair of its "
                        "EncryptionContext")
    if any(members.get("kms:CreateGrant", {}).get(key) != [
            "Constraints.EncryptionContextEquals.*()", "Constraints.EncryptionContextSubset.*()"]
           for key in ("kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys")):
        problems.append("kms:CreateGrant does not read the encryption context keys from the contexts of its "
                        "Constraints")
    if members.get("kms:Decrypt", {}).get("kms:RecipientAttestation:ImageSha384") != [
            "Recipient.AttestationDocument#pcrs.0"] \
            or members.get("kms:GenerateRandom", {}).get("kms:RecipientAttestation:NitroTPMPCR4") != [
                "Recipient.AttestationDocument#nitrotpm_pcrs.4"]:
        problems.append("kms:Decrypt and kms:GenerateRandom do not read their attestation keys from the registers of "
                        "the attestation document of their Recipient")
    if "kms:CallerAccount" not in document.get("callerAccountKeys", []) \
            or "kms:CallerAccount" not in actions.get("kms:DescribeKey", []):
        problems.append("kms:DescribeKey does not carry kms:CallerAccount, the caller's account")
    if members.get("kms:GenerateDataKeyPair", {}).get("kms:DataKeyPairSpec") != ["KeyPairSpec"]:
        problems.append("kms:GenerateDataKeyPair does not read kms:DataKeyPairSpec from its KeyPairSpec")
    if members.get("kms:CreateGrant", {}).get("kms:GrantConstraintType") != ["Constraints.*()"] \
            or document.get("memberNames", {}).get("kms:GrantConstraintType") != [
                "EncryptionContextEquals", "EncryptionContextSubset"]:
        problems.append("kms:CreateGrant does not read kms:GrantConstraintType from the encryption context types of "
                        "its Constraints")
    if members.get("kms:Decrypt", {}).get("kms:RequestAlias") != ["KeyId"] \
            or document.get("namePrefixes", {}).get("kms:RequestAlias") != "alias/":
        problems.append("kms:Decrypt does not read kms:RequestAlias from the alias name or ARN of its KeyId")
    defaults = document.get("memberDefaults", {})
    if defaults.get("kms:GenerateDataKey", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT" \
            or defaults.get("kms:Encrypt", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT" \
            or defaults.get("kms:ReEncryptTo", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT":
        problems.append("kms:EncryptionAlgorithm is not SYMMETRIC_DEFAULT on GenerateDataKey and on an Encrypt or a "
                        "ReEncrypt giving no algorithm")
    if members.get("kms:ReEncryptFrom", {}).get("kms:EncryptionAlgorithm") != ["SourceEncryptionAlgorithm"] \
            or members.get("kms:ReEncryptTo", {}).get("kms:EncryptionAlgorithm") != ["DestinationEncryptionAlgorithm"] \
            or members.get("kms:ReEncryptFrom", {}).get("kms:RequestAlias") != ["SourceKeyId"] \
            or members.get("kms:ReEncryptTo", {}).get("kms:RequestAlias") != ["DestinationKeyId"]:
        problems.append("ReEncrypt's parts do not read kms:EncryptionAlgorithm and kms:RequestAlias from the source "
                        "and the destination members of their own")
    if any(members.get(part, {}).get(key) != [f"{side}EncryptionContext.*()"]
           for part, side in (("kms:ReEncryptFrom", "Source"), ("kms:ReEncryptTo", "Destination"))
           for key in ("kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys")):
        problems.append("ReEncrypt's parts do not read the encryption context keys from the source and the "
                        "destination encryption contexts of their own")
    for part in ("kms:ReEncryptFrom", "kms:ReEncryptTo"):
        if document.get("sameResourceKeys", {}).get(part) != ["kms:ReEncryptOnSameKey"]:
            problems.append(f"{part} does not take kms:ReEncryptOnSameKey, whether ReEncrypt's keys are one")
    present = document.get("presentMembers", {})
    if present.get("secretsmanager:RotateSecret") != {"secretsmanager:ModifyRotationRules": "RotationRules"} or any(
            key not in actions.get(action, []) or key in members.get(action, {})
            or not {"Bool"} <= set((document.get("keyTypes") or {}).get(key, [])) or not isinstance(member, str)
            for action, keys in present.items() for key, member in keys.items()):
        problems.append("presentMembers is not the boolean keys holding whether a request has a member, "
                        "secretsmanager:ModifyRotationRules of a RotateSecret's RotationRules among them")
    if any(members.get(f"secretsmanager:{operation}", {}).get(f"secretsmanager:{key}") != ["KmsKeyId"]
           for operation in ("CreateSecret", "UpdateSecret") for key in ("KmsKeyArn", "KmsKeyId")):
        problems.append("secretsmanager:CreateSecret and UpdateSecret do not read secretsmanager:KmsKeyArn and "
                        "secretsmanager:KmsKeyId from their own KmsKeyId")
    elapsed = document.get("elapsedKeys", {}).get("kms:TrailingDaysWithoutKeyUsage", {})
    if elapsed.get("actions") != ["kms:DisableKey", "kms:ScheduleKeyDeletion"] \
            or (elapsed.get("unit"), elapsed.get("rounding")) != ("day", "down") \
            or (elapsed.get("record"), elapsed.get("created")) != ("GetKeyLastUsage", "KeyCreationDate") \
            or {"used": True, "member": "KeyLastUsage.Timestamp"} not in elapsed.get("formulas", []) \
            or elapsed.get("recordedBy", {}).get("ReEncrypt") != ["KeyId", "SourceKeyId"]:
        problems.append("kms:TrailingDaysWithoutKeyUsage is not the whole days since the last use of DisableKey's and "
                        "ScheduleKeyDeletion's key, as GetKeyLastUsage records it, with ReEncrypt recording both of "
                        "its keys")
    uploaded = document.get("uploadKeys", {})
    if not isinstance(uploaded, dict) or any(
            not isinstance(entry, dict) or not {"upload", "action", "keys"} <= set(entry)
            or not set(entry) <= {"upload", "action", "keys", "notHeld"} or not entry["keys"]
            or any(key not in members.get(entry["upload"], {}) or key not in actions.get(entry["action"], [])
                   for key in entry["keys"])
            or any(key in members.get(operation, {}) for key in entry["keys"])
            for operation, entry in uploaded.items()):
        problems.append("uploadKeys is not the keys an operation takes from what its upload's creation reads from "
                        "its request, listed on the action it is checked as, and its own request does not give")
    sources = document.get("sourceMembers", {})
    if not isinstance(sources, dict) or any(
            not isinstance(keys, dict) or any(
                key not in document.get("actions", {}).get(action, []) or not isinstance(entry, dict)
                or set(entry) - {"member", "unset", "sources"} or not isinstance(entry.get("member"), str)
                or not isinstance(entry.get("sources"), list) or not entry["sources"]
                or any(not _source_resource(resource) for resource in entry["sources"])
                for key, entry in keys.items())
            for action, keys in sources.items()):
        problems.append("sourceMembers is not, for keys the actions take, the member of a record each holds and the "
                        "resources a request names the record by")
    entry_lists = document.get("entryLists", {})
    if not isinstance(entry_lists, dict) or any(
            not isinstance(listed, str) or not any(path.startswith(f"{listed}.*.")
                                                   for paths in members.get(action, {}).values() for path in paths)
            for action, listed in entry_lists.items()):
        problems.append("entryLists is not the list of each action's request whose entries' fields its keys read")
    elif entry_lists.get("events:PutEvents") != "Entries":
        problems.append("events:PutEvents does not authorize each of its Entries on its own")
    elif entry_lists.get("ecs:RegisterTaskDefinition") != "containerDefinitions":
        problems.append("ecs:RegisterTaskDefinition does not check each of its containerDefinitions on its own")
    nested = document.get("nestedEntries", {})
    if not isinstance(nested, dict) or any(
            action in entry_lists or not isinstance(entries, list) or not entries or entries != sorted(set(entries))
            or not all(any(path.startswith(f"{entry}.") for paths in members.get(action, {}).values() for path in paths)
                       for entry in entries) for action, entries in nested.items()):
        problems.append("nestedEntries is not what an action's request holds, sorted, whose fields its keys read")
    elif not {"containerProperties", "eksProperties.podProperties.containers.*",
              "nodeProperties.nodeRangeProperties.*.container", "ecsProperties.taskProperties.*.containers.*"
              } <= set(nested.get("batch:RegisterJobDefinition", [])):
        problems.append("batch:RegisterJobDefinition does not check each container of its job definition on its own")
    pseudo = document.get("pseudoActions", {})
    if not isinstance(pseudo, dict) or any(
            set(held) != {"entries", "actions", "notCarried"} or not held["actions"]
            or not all(name.split(":", 1)[0] == action.split(":", 1)[0] and name not in actions
                       and all(isinstance(path, str) for path in keys.values())
                       for name, keys in held["actions"].items())
            or not all(key.startswith("aws:") for key in held["notCarried"]) for action, held in pseudo.items()):
        problems.append("pseudoActions is not the entries of an action's request that are actions of their own, each "
                        "with the member giving each of its keys a value")
    elif "swf:ScheduleActivityTask" not in pseudo.get("swf:RespondDecisionTaskCompleted", {}).get("actions", {}):
        problems.append("swf:RespondDecisionTaskCompleted does not check each of its decisions on its own")
    if defaults.get("kms:GetKeyPolicy", {}).get("kms:PolicyName") != "default":
        problems.append("kms:GetKeyPolicy does not give kms:PolicyName the value default without a PolicyName")
    member_values = document.get("memberValues", {})
    if not isinstance(member_values, dict) or any(
            not isinstance(keys, dict) or any(
                key not in members.get(action, {}) or not isinstance(taken, dict) or not taken
                or not all(isinstance(given, str) and isinstance(value, str) for given, value in taken.items())
                for key, taken in keys.items())
            for action, keys in member_values.items()):
        problems.append("memberValues is not the value each key read from a member takes for a value of it")
    elif members.get("kms:CreateKey", {}).get("kms:MultiRegionKeyType") != ["MultiRegion"] \
            or member_values.get("kms:CreateKey", {}).get("kms:MultiRegionKeyType") != {"true": "PRIMARY"}:
        problems.append("kms:CreateKey does not give kms:MultiRegionKeyType the value PRIMARY where its MultiRegion "
                        "is true")
    cases = document.get("memberCases", {})
    if any(not set((key_types or {}).get(key, [""])) <= BOOLEAN_KEY_TYPES or not held or any(
            set(case) != {"when", "value"} or case["value"] not in ("true", "false") or not case["when"]
            or not set(case["when"]) <= set(members.get(action, {}).get(key, []))
            or not all(accepted and all(isinstance(value, str) for value in accepted)
                       for accepted in case["when"].values()) for case in held)
            for action, keys in cases.items() for key, held in keys.items()):
        problems.append("memberCases is not, for each boolean key it gives, cases of what members the key is read from "
                        "hold, each with true or false")
    elif cases.get("elasticache:ModifyReplicationGroup", {}).get("elasticache:TransitEncryptionEnabled", [])[:1] != [
            {"when": {"TransitEncryptionEnabled": ["", "true"], "TransitEncryptionMode": ["required"]},
             "value": "true"}]:
        problems.append("elasticache:ModifyReplicationGroup does not give elasticache:TransitEncryptionEnabled as true "
                        "for a TransitEncryptionMode of required")
    property_names = document.get("propertyNames", {})
    if not isinstance(property_names, dict) or any(
            not isinstance(keys, dict) or any(
                not isinstance(named, dict) or not named
                or not all(isinstance(name, str) and member in members.get(action, {}).get(key, [])
                           for member, name in named.items())
                for key, named in keys.items())
            for action, keys in property_names.items()):
        problems.append("propertyNames is not the name of the property each member a key reads is")
    qualifiers = document.get("qualifiers", {})
    if not isinstance(qualifiers, dict) or any(
            not isinstance(qualifier, dict) or not isinstance(qualifier.get("type"), str)
            or not isinstance(qualifier.get("names", {}), dict) or any(
                not isinstance(names, list) or not names
                or not set(names) <= set(members.get(action, {}).get(key, []))
                for action, names in qualifier.get("names", {}).items())
            for key, qualifier in qualifiers.items()):
        problems.append("qualifiers is not the type each key holds the qualifier of, with the members of an action "
                        "it reads that give the name as it is")
    elif members.get("states:DescribeStateMachine", {}).get("states:StateMachineQualifier") != ["stateMachineArn"] \
            or qualifiers.get("states:StateMachineQualifier") != {
                "type": "statemachine", "names": {"states:CreateStateMachineAlias": ["name"]}}:
        problems.append("states:DescribeStateMachine does not read states:StateMachineQualifier from the qualifier "
                        "of its stateMachineArn, nor CreateStateMachineAlias from the alias's name")
    if members.get("cloudwatch:CreateResourceMetricsConfiguration", {}).get("cloudwatch:ResourceArn") != [
            "ResourceArn"]:
        problems.append("cloudwatch:CreateResourceMetricsConfiguration does not read cloudwatch:ResourceArn from "
                        "ResourceArn")
    arn_resources = document.get("arnKeyResources", {})
    if not isinstance(arn_resources, dict) or any(
            not isinstance(keys, dict) or any(
                not isinstance(resource, dict) or not isinstance(resource.get("type"), str)
                or len({"each", "fill", "ids", "name", "namespace", "place"} & set(resource)) != 1
                or not {"each", "ids", "namespace"} & set(resource)
                and len(members.get(action, {}).get(key) or []) != 1
                or not members.get(action, {}).get(key)
                or "each" in resource and (set(resource) != {"each", "type"}
                                           or resource["each"] != members[action][key])
                or "ids" in resource and (set(resource) != {"ids", "type"} or not resource["ids"]
                                          or resource["ids"] != members.get(action, {}).get(key))
                or "fill" in resource and (not isinstance(resource["fill"], dict) or not resource["fill"])
                or "namespace" in resource and (set(resource) != {"namespace", "type"}
                                                or not isinstance(resource["namespace"], str))
                or "place" in resource and (set(resource) != {"place", "type"} or not isinstance(resource["place"], str)
                                            or "{" + resource["place"] + "}" not in members[action][key][0])
                or "name" in resource and (set(resource) != {"name", "type"}
                                           or resource["name"] != members[action][key][0])
                for key, resource in keys.items())
            for action, keys in arn_resources.items()):
        problems.append("arnKeyResources is not the resource of a type and its fill, another service's type, or a type "
                        "and the place of its ID, the member of its name, the members of its ID or ARN or each member "
                        "naming one, that each key read from those members is the ARN of")
    elif arn_resources.get("ecs:RunTask", {}).get("ecs:cluster") != {"type": "cluster",
                                                                    "fill": {"ClusterName": "cluster"}} \
            or arn_resources.get("secretsmanager:GetSecretValue", {}).get("secretsmanager:SecretId") != {
                "type": "Secret", "fill": {"SecretId": "SecretId"}}:
        problems.append("ecs:RunTask's cluster and secretsmanager:GetSecretValue's SecretId do not give ecs:cluster "
                        "and secretsmanager:SecretId the ARN of the cluster and of the secret they name")
    elif arn_resources.get("ecs:CreateService", {}).get("ecs:namespace") != {"namespace": "servicediscovery",
                                                                            "type": "namespace"}:
        problems.append("ecs:CreateService does not give ecs:namespace the ARN of the Cloud Map namespace it names")
    elif arn_resources.get("sagemaker:CreateEndpointConfig", {}).get("sagemaker:ModelArn", {}).get("type") != "model" \
            or arn_resources.get("sagemaker:CreateTrainingJob", {}).get("sagemaker:VolumeKmsKeyArn") != {
                "namespace": "kms", "type": "key"}:
        problems.append("sagemaker:CreateEndpointConfig does not give sagemaker:ModelArn the ARN of each model it "
                        "names, or CreateTrainingJob sagemaker:VolumeKmsKeyArn that of its KMS key")
    elif arn_resources.get("s3:PutObject", {}).get("s3:x-amz-server-side-encryption-aws-kms-key-id") != {
            "namespace": "kms", "type": "key"}:
        problems.append("s3:PutObject does not give s3:x-amz-server-side-encryption-aws-kms-key-id the ARN of the KMS "
                        "key it names")
    elif any(arn_resources.get(f"secretsmanager:{operation}", {}).get("secretsmanager:KmsKeyArn") != {
            "namespace": "kms", "type": "key"} for operation in ("CreateSecret", "UpdateSecret")):
        problems.append("secretsmanager:CreateSecret and UpdateSecret do not give secretsmanager:KmsKeyArn the ARN of "
                        "the KMS key they name")
    elif arn_resources.get("bedrock:Converse", {}).get("bedrock:GuardrailIdentifier") != {
            "type": "guardrail", "place": "guardrailConfig.guardrailIdentifier"}:
        problems.append("bedrock:Converse does not give bedrock:GuardrailIdentifier the ARN of the guardrail its "
                        "guardrailConfig names by its ID")
    elif any(arn_resources.get(f"iot:{operation}", {}).get("iot:thingArn") != {"type": "thing", "name": "/thingName"}
             for operation in ("AttachThingPrincipal", "DetachThingPrincipal")):
        problems.append("iot:AttachThingPrincipal and DetachThingPrincipal do not give iot:thingArn the ARN of the "
                        "thing their path names")
    elif arn_resources.get("servicediscovery:CreateService", {}).get("servicediscovery:NamespaceArn") != {
            "type": "namespace", "ids": ["NamespaceId", "DnsConfig.NamespaceId"]}:
        problems.append("servicediscovery:CreateService does not give servicediscovery:NamespaceArn the ARN of the "
                        "namespace its NamespaceId gives, or else its DnsConfig's")
    associated = document.get("associatedKeys", {})
    if not isinstance(associated, dict) or any(
            not isinstance(keys, dict) or not keys or any(
                key not in actions.get(action, []) or not isinstance(entry, dict)
                or not isinstance(entry.get("type"), str) or not set(entry) <= {"own", "record", "type"}
                or {"own", "record"} <= set(entry) or entry.get("own", True) is not True
                or "record" in entry and (not isinstance(entry["record"], dict)
                                          or set(entry["record"]) != {"member", "type"}
                                          or not all(isinstance(part, str) for part in entry["record"].values()))
                or "own" in entry and key in members.get(action, {})
                or len(entry) == 1 and key not in members.get(action, {})
                for key, entry in keys.items())
            for action, keys in associated.items()):
        problems.append("associatedKeys is not the type each key holds the ARN of, with the resource checked itself, a "
                        "member of its record or a member of the request giving it")
    else:
        named = {"lambda:FunctionArn": {"type": "function", "fill": {"FunctionName": "FunctionName"},
                                        "partialArn": True}}
        stored = {"type": "function", "record": {"type": "eventSourceMapping", "member": "FunctionArn"}}
        for operation, given in (("Create", {"type": "function"}), ("Delete", stored), ("Get", stored),
                                 ("Update", stored)):
            action = f"lambda:{operation}EventSourceMapping"
            if associated.get(action) != {"lambda:FunctionArn": given} \
                    or operation in ("Create", "Update") and arn_resources.get(action) != named:
                problems.append(f"{action} does not give lambda:FunctionArn the ARN of the function its request names, "
                                f"where it names one, and of the one its stored mapping has")
    named = document.get("namedRecordKeys", {})
    if not isinstance(named, dict) or any(
            key not in actions.get(action, []) or key in members.get(action, {})
            or set(read) - {"refused"} != {"names", "type", "member", "vpc"} or read.get("refused", True) is not True
            or "." in read["names"] and not read["names"].endswith(".*")
            for action, keys in named.items() for key, read in keys.items()):
        problems.append("namedRecordKeys is not the member naming the resources, their type and the member of their "
                        "record holding each key that an action takes")
    elif any(set(named.get(f"glue:{operation}", {})) != {"glue:SecurityGroupIds", "glue:SubnetIds", "glue:VpcIds"}
             for operation in ("CreateJob", "UpdateJob")):
        problems.append("glue:CreateJob and UpdateJob do not give glue:VpcIds, glue:SubnetIds and "
                        "glue:SecurityGroupIds what the connections they name are configured with")
    elif any(named.get(f"organizations:{operation}", {}).get("organizations:PolicyType", {}).get("member") != "Type"
             for operation in fetch_organizations_conditions.NAMED):
        problems.append("a request on a policy does not give organizations:PolicyType the type of the policy it names")
    elif any(named.get(f"identitystore:{operation}", {}).get(key, {}).get("member")
             != fetch_identitystore_conditions.OF[key][2]
             for key, operations in fetch_identitystore_conditions.NAMED.items() for operation in operations):
        problems.append("a request on an identity store, a user or a group does not give the identitystore keys its "
                        "primary Region and its external identifiers' issuers")
    owned = document.get("callerUserKeys", {})
    if not isinstance(owned, dict) or any(
            key not in actions.get(action, []) or key in members.get(action, {}) or set(read) - {"roleLevel"}
            for action, keys in owned.items() for key, read in keys.items()):
        problems.append("callerUserKeys is not each key an action takes that holds the caller's aws:userid, with the "
                        "member asking for what the caller's role owns")
    elif any(owned.get(f"redshift-data:{operation}", {}).get(key) != ({"roleLevel": level} if level else {})
             for key, given in fetch_redshift_data_conditions.CALLERS.items() for operation, level in given.items()) \
            or any(named.get(f"redshift-data:{operation}", {}).get(key, {}).get("names") != name
                   for key, (_, given) in fetch_redshift_data_conditions.NAMED.items()
                   for operation, name in given.items()):
        problems.append("a request on a statement or a session does not give the redshift-data owner keys whose it is")
    recorded = document.get("recordKeys", {})
    if not isinstance(recorded, dict) or any(
            not isinstance(keys, dict) or not keys or any(
                key not in actions.get(action, []) and not HELD_KEY_RE.match(key) or key in members.get(action, {})
                or not _held_entries(held) for key, held in keys.items())
            for action, keys in recorded.items()):
        problems.append("recordKeys is not the resources by their ARN format and the member of their record holding "
                        "each key that an action takes and its request does not carry")
    else:
        url_auth_type = {"lambda:FunctionUrlAuthType": [{
            "arn": "arn:${Partition}:lambda:${Region}:${Account}:function:${FunctionName}", "member": "AuthType"}]}
        if any(recorded.get(f"lambda:{operation}FunctionUrlConfig") != url_auth_type
               for operation in ("Delete", "Get")):
            problems.append("lambda:GetFunctionUrlConfig and DeleteFunctionUrlConfig do not give "
                            "lambda:FunctionUrlAuthType the AuthType of the function's URL")
        api = "arn:${Partition}:apigateway:${Region}::/restapis/${restapi_id}"
        types = {"arn": api, "member": "endpointConfiguration.types"}
        if any(types not in recorded.get(f"apigateway:{method}", {}).get("apigateway:Resource/EndpointType", [])
               for method in ("DELETE", "PATCH", "PUT")):
            problems.append("apigateway:DELETE, PATCH and PUT on a REST API do not give "
                            "apigateway:Resource/EndpointType the endpoint types it has")
    return problems


def _held_entries(held: object) -> bool:
    """Whether `held` is the resources, by ARN format, no format twice, and the member of their record holding a key."""
    return isinstance(held, list) and bool(held) and all(
        isinstance(entry, dict) and set(entry) == {"arn", "member"} and all(isinstance(part, str) for part in
                                                                            entry.values())
        and entry["arn"].startswith("arn:${Partition}:") and "*" not in entry["member"] for entry in held) \
        and len({entry["arn"] for entry in held}) == len(held)


def _reference(namespace: str, source_dir: Path | None) -> dict:
    if source_dir is not None:
        return json.loads((source_dir / f"{namespace}.json").read_text(encoding="utf-8"))
    return json.loads(http_fetch.get(url(namespace), headers={"Accept": "application/json"}, timeout=30))


def with_undefined_keys(namespace: str, reference: dict) -> dict:
    """The Service Reference of a namespace with each key it does not define that a vendored page conditions an operation
    on (`undefined`, the types of the key's values), on the actions of those operations: the CloudWatch user guide's
    policy on PutInsightRule with `cloudwatch:requestInsightRuleLogGroupARNs`. Refused once the reference defines the key,
    which then says itself which actions take it."""
    added = {entry["key"]: entry for vendored in CONDITION_SOURCES.get(namespace, ())
             for entry in json.loads(vendored["source"].read_text(encoding="utf-8")).get("keys", ())
             if "undefined" in entry}
    defined = {key["Name"].lower() for key in reference.get("ConditionKeys", ())}
    if both := sorted(key for key in added if key.lower() in defined):
        raise ValueError(f"the Service Reference defines {', '.join(both)}, which a vendored page says it does not")
    if not added:
        return reference
    return {**reference,
            "ConditionKeys": [*reference.get("ConditionKeys", ()),
                              *({"Name": key, "Types": entry["undefined"]} for key, entry in added.items())],
            "Actions": [{**action, "ActionConditionKeys": [*(action.get("ActionConditionKeys") or ()), *(
                key for key, entry in added.items() if action["Name"] in entry["request"])]}
                        for action in reference["Actions"]]}


@functools.cache
def _model(data: Path, client: str) -> dict:
    return load_model(latest_model_dir(data, client))


def _models(data: Path, namespace: str) -> dict[str, dict]:
    """The models of the SDK clients a namespace is read by name from, by client, and of the operations botocore does
    not model that a vendored source gives the parameters of (`PARAMETER_SOURCES`), by source."""
    models = {client: _model(data, client) for client in named_namespaces().get(namespace, [])}
    if namespace in PARAMETER_SOURCES:
        source = PARAMETER_SOURCES[namespace]["source"]
        models[source.name] = parameter_model(json.loads(source.read_text(encoding="utf-8")))
    return models


def parameter_model(document: dict) -> dict:
    """A vendored source's operation (`PARAMETER_SOURCES`) in botocore's shape: the operation, named as botocore names
    one, with its first letter upper-cased (`openTunnel`, OpenTunnel), or as the action the source says it is
    authorized as (`airflow:AccessAirflowResource`), whose request carries each parameter in its query string, in no
    protocol botocore names; one the source gives as a list (`lists`) is one of strings."""
    operation = document["action"].split(":", 1)[1] if "action" in document \
        else document["operation"][:1].upper() + document["operation"][1:]
    lists = document.get("lists", ())
    return {"metadata": {"protocol": None}, "operations": {operation: {"input": {"shape": "Request"}}}, "shapes": {
        "Request": {"type": "structure", "members": {
            parameter: {"shape": "Strings" if parameter in lists else "String", "location": "querystring",
                        "locationName": parameter}
            for parameter in document["parameters"]}},
        "String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}}}}


def service_reference_index(source_dir: Path | None) -> set[str]:
    """The IAM namespaces AWS's Service Reference index lists. Read from the index itself; with saved references, from
    the vendored copy of the index, which `make iam-namespaces-verify` checks against it, since no index is saved with
    them."""
    if source_dir is not None:
        return set(json.loads(SERVICE_NAMESPACES.read_text(encoding="utf-8"))["serviceNamespaces"])
    index = json.loads(http_fetch.get(REFERENCE, headers={"Accept": "application/json"}, timeout=30))
    if not isinstance(index, list) or not index or not all(isinstance(entry, dict) and "service" in entry
                                                           for entry in index):
        raise http_fetch.FetchError(REFERENCE, None, f"could not fetch {REFERENCE}: its index is not a list of "
                                                     f"services; the check could not run")
    return {entry["service"] for entry in index}


def unlisted_served(namespaces: Iterable[str], listed: set[str], served: set[str]) -> list[str]:
    """The namespaces Floci serves that AWS's index does not list: AWS has no page for them, so there is nothing to
    read. A namespace the index does not list and Floci does not serve is still read, so its refusal fails the check."""
    return sorted(namespace for namespace in namespaces if namespace in served and namespace not in listed)


def skipped_namespaces(namespaces: Iterable[str], source_dir: Path | None) -> set[str]:
    """The namespaces left unread because AWS's index does not list them (`unlisted_served`), each named on a line of its
    own."""
    skipped = unlisted_served(namespaces, service_reference_index(source_dir), set(served_namespaces()))
    for namespace in skipped:
        print(f"skipped {namespace}: AWS's Service Reference index does not list it, so there is no page to read")
    return set(skipped)


def _actions(source_dir: Path | None, botocore_data: Path | None) \
        -> tuple[dict[str, list[str]], dict[str, list[str]], dict[str, dict[str, list[str]]], dict[str, list[str]]]:
    """The `actions`, `keyTypes`, `keyResourceTypes` and `actionResourceTypes` sections the reference gives: each key
    of an action, with the types the reference of the key's namespace gives it, letter case aside, as IAM matches keys
    (an action of EC2 Instance Connect takes `MaxTunnelDuration`, its list of keys gives `maxTunnelDuration`), the
    resource types it lists a key on where that is some of the action's (`key_resource_types`), and the rows of each
    such action (`action_resource_types`)."""
    data, _ = resolve_botocore_data(botocore_data)
    actions, types = {}, {}
    candidates: dict[str, set[str]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    references: dict[str, dict] = {}
    wanted = sorted(set(SERVICES) | set(named_namespaces()) | set(PARAMETER_SOURCES))
    skipped = skipped_namespaces(wanted, source_dir)
    for namespace in wanted:
        if namespace in skipped:
            continue
        reference = references[namespace] = with_undefined_keys(namespace, _reference(namespace, source_dir))
        loaded[namespace] = _models(data, namespace)
        taken = action_keys(namespace, reference, loaded[namespace])
        actions.update(taken)
        defined = {entry["Name"].lower(): list(entry.get("Types") or [])
                   for entry in reference.get("ConditionKeys", [])
                   if isinstance(entry, dict) and isinstance(entry.get("Name"), str)}
        types.update(defined)
        attributes = attribute_keys(namespace, reference, loaded[namespace])
        for action, keys in attributes.items():
            actions[action] = sorted(set(actions.get(action, [])) | set(keys))
        for key in {key for named in (taken, attributes) for keys in named.values() for key in keys if "/" in key}:
            # A key with a property's name is typed as the reference types the key with its variable.
            variable = next((name for name in defined if name.startswith(key.lower().rsplit("/", 1)[0] + "/${")), None)
            types.setdefault(key.lower(), defined.get(key.lower()) or defined.get(variable, []))
        candidates.update({f"{namespace}:{action['Name']}": set(named_candidates(namespace, action, frozenset(defined)))
                           for action in reference["Actions"]})
    actions.update(operation_entries(actions, types, lambda namespace: loaded.get(namespace) or _models(data,
                                                                                                         namespace),
                                     candidates))
    for namespace in sorted(available_sources()):
        for entry, keys in available_entries(namespace, references[namespace], data, types).items():
            actions[entry] = sorted(set(actions.get(entry, ())) | set(keys))
    unread = unread_operations(actions)
    if unread:
        raise ValueError(f"a vendored page names {', '.join(unread)} for its key, but no action taking it is that "
                         f"operation's or authorizes it: the page or its operation names changed")
    keys = {key for taken in actions.values() for key in taken}
    key_kinds = key_resource_types(actions, references)
    return (dict(sorted(actions.items())), {key: types[key.lower()] for key in sorted(keys) if types.get(key.lower())},
            key_kinds, action_resource_types(key_kinds, references))


@functools.cache
def every_resource_keys(entry: str) -> frozenset[str]:
    """The keys of the operation `entry` names that a vendored page's policies need on every resource it is checked on
    (`everyResource`): the DB engine and class RDS's guide conditions a CreateDBInstance on for the DB instance, option
    group, parameter group and subnet group in one statement. Empty for an operation no page shows such a policy of."""
    namespace, _, operation = entry.partition(":")
    given = [json.loads(granted["source"].read_text(encoding="utf-8")).get("everyResource", {})
             for granted in CONDITION_SOURCES.get(namespace, ())]
    return frozenset(key for shown in given if shown.get("operation") == operation for key in shown["keys"])


def key_resource_types(actions: dict[str, list[str]], references: dict[str, dict]) -> dict[str, dict[str, list[str]]]:
    """For each action, the keys the table reads that the reference lists on some of the resource types the action acts
    on, not on all of them and not on the action itself, each with those types: a key is in a resource's context only
    where the reference lists it in that resource's row ("Condition keys might be supported with an action, or with
    an action and a specific resource. Pay close attention to whether the key is in the same row as a specific
    resource type"), so ModifyInstanceAttribute's `ec2:Attribute/InstanceType`, in its `instance` row, is not in the
    context of a security group it names. A row's keys are those it lists, or the resource type's own where it lists
    none (`_condition_keys`); a key with a property's name is listed as the key with its variable
    (`ec2:Attribute/${AttributeName}`), letter case aside. An operation AWS authorizes under another action's name
    takes the keys of that action's rows. A key a vendored page's policies need on every resource of an operation
    (`every_resource_keys`) stays on each: CreateDBInstance's subnet group is checked with the engine asked for."""
    named = _authorized_names()
    found: dict[str, dict[str, list[str]]] = {}
    for entry, keys in actions.items():
        action = entry
        listed = _reference_action(references, entry)
        if listed is None and named.get(entry, "").count(":") == 1:
            action = named[entry]
            listed = _reference_action(references, action)
        if listed is None:
            continue
        resource_keys = _resource_keys([references[action.split(":", 1)[0]]])
        rows = {resource["Name"]: _condition_keys(action.split(":", 1)[0], {"Resources": [resource]}, resource_keys)
                for resource in listed.get("Resources") or [] if isinstance(resource, dict)}
        everywhere = every_resource_keys(entry)
        for key in keys:
            if key in everywhere or _listed_in(key, listed.get("ActionConditionKeys") or []):
                continue
            kinds = sorted(kind for kind, row in rows.items() if _listed_in(key, row))
            if kinds and len(kinds) < len(rows):
                found.setdefault(action, {})[key] = kinds
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def action_resource_types(key_kinds: dict[str, dict[str, list[str]]],
                          references: dict[str, dict]) -> dict[str, list[str]]:
    """For each action `key_kinds` gives keys of, the resource types the reference gives it a row for. A key is left
    out of a check only where the resource's row does not list it; a resource of a type the action has no row for is
    one the reference does not tell the keys of, so its check keeps them: PUT's rows name no Method, though PutMethod
    puts one, and the reference names PutMethod for `apigateway:Request/ApiKeyRequired`."""
    return {action: sorted({resource["Name"]
                            for resource in _reference_action(references, action).get("Resources") or []
                            if isinstance(resource, dict) and isinstance(resource.get("Name"), str)})
            for action in key_kinds}


def _authorized_names() -> dict[str, str]:
    """The action each operation AWS authorizes under another action's name is authorized as, by its
    `namespace:operation`."""
    return {f"{namespace}:{operation}": action for namespace, operations in authorized_as().items()
            for operation, action in operations.items() if isinstance(action, str)}


def _reference_action(references: dict[str, dict], action: str) -> dict | None:
    """The Service Reference's entry for `action` (`namespace:Name`), or None where its namespace lists no such
    action."""
    namespace, name = action.split(":", 1)
    return next((each for each in references.get(namespace, {}).get("Actions", []) if each["Name"] == name), None)


def _listed_in(key: str, listed: Iterable[str]) -> bool:
    """Whether the reference lists the key among `listed`, itself or as a key with a variable in place of a name it
    has (`ec2:Attribute/${AttributeName}` for `ec2:Attribute/InstanceType`), letter case aside."""
    return any(re.fullmatch(re.sub(r"\\\$\\\{\w+\\}", ".+", re.escape(each)), key, re.IGNORECASE)
               for each in listed)


@functools.cache
def authorized_as() -> dict[str, dict]:
    """The action each operation AWS authorizes under another action's name is authorized as, by namespace."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedActions"]


@functools.cache
def authorized_by_method() -> dict[str, list[str]]:
    """The operations AWS authorizes as the action their route's HTTP method names, by namespace."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedByMethod"]


def operation_entries(actions: dict[str, list[str]], key_types: dict[str, list[str]],
                      models: Callable[[str], dict[str, dict]],
                      candidates: dict[str, set[str]] | None = None) -> dict[str, list[str]]:
    """Each operation AWS authorizes under another action's name taking a key read from requests, under its own name,
    with the keys of that action its own request carries, none included: its request is not the action's own
    operation's, so the table gives its members apart. Those are the keys read from the action's own requests, and
    any other the action takes that the operation's request names by the key's own name (`candidates`, the keys
    `named_candidates` gives each action): `s3:PutObject` takes `s3:x-amz-copy-source`, which only CopyObject's and
    UploadPartCopy's requests send. A vendored key is the operation's where its page names the
    operation (Converse's `bedrock:GuardrailIdentifier`, in its `guardrailConfig`), and another where the operation's
    request names it as `named_member` reads it (Converse's `bedrock:ServiceTier`, its `serviceTier`'s one `type`);
    StartAsyncInvoke, which carries no tier, takes none of InvokeModel's `X-Amzn-Bedrock-Service-Tier` header."""
    found: dict[str, list[str]] = {}
    for namespace, operations in sorted(authorized_as().items()):
        service = SERVICES.get(namespace, NO_SERVICE)
        for operation, action in sorted(operations.items()):
            entry = f"{namespace}:{operation}"
            # The operation's own name under another namespace is that namespace's operation, its request the
            # action's own (the Jobs data plane's StartCommandExecution is iot:StartCommandExecution).
            if not isinstance(action, str) or action == entry or not actions.get(action) \
                    or action.split(":", 1)[1] == operation:
                continue
            keys = []
            for key in sorted(set(actions[action]) | (candidates or {}).get(action, set())):
                if key in service.get("apiValues", {}):
                    # A key a request takes by the API it is of is the operation's as it is the action's.
                    keys.append(key)
                    continue
                valued = service.get("operationValues", {})
                if operation in valued.get(key, {}):
                    keys.append(key)
                    continue
                if key in valued and key not in service["request"] and key not in service["stored"]:
                    continue
                if key in service["request"] or key in service["stored"]:
                    if operation in service.get("operations", {}).get(key, ()):
                        keys.append(key)
                        continue
                    if page_reads(namespace, key, operation):
                        continue
                member = named_member(entry, key, models(namespace), listed(key_types.get(key.lower())))
                typed = set(key_types.get(key.lower(), ()))
                if member is not None and (not typed or not typed <= BOOLEAN_KEY_TYPES
                                           or named_type(entry, member, models(namespace)) == "boolean"):
                    keys.append(key)
            found[entry] = sorted(keys)
    return found


# The fetchers of the vendored tables of the operations a namespace's own keys on what a request carries,
# `<namespace>:Request/<Name>`, are available during, each on the page of the SDK client its actions are listed for,
# where the reference lists those keys on the resource types the namespace's actions act on and not on the actions;
# each table's namespace is its keys' (`available_sources`). Granted for API Gateway: its
# management actions are HTTP methods (`apigateway:POST`), which every operation creating a resource of any type is
# authorized as, so the reference lists `apigateway:Request/ApiName` on the RestApis and Apis types and on no action,
# and the Service Authorization Reference's tables of its keys say which operations each is available during
# ("Filters access by API name. Available during the CreateRestApi and UpdateRestApi operations",
# `fetch_apigateway_conditions.py`).
AVAILABLE_KEY_FETCHERS = (fetch_apigateway_conditions,)
# The fetchers of the vendored sentences of a service's guide equating a key of the service with a global key, the
# value the global key holds on a request being the service key's where an action takes it (`equated_keys`). Granted
# for EC2: the reference lists `ec2:Region` on every EC2 action ("Filters access by the name of the AWS Region"), and
# the EC2 user guide says which Region ("All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region
# condition keys"; "Alternatively, you can use the condition key ec2:Region", after a policy using
# `aws:RequestedRegion`), `fetch_ec2_equated_condition_keys.py`.
EQUATED_KEY_FETCHERS = (fetch_ec2_equated_condition_keys,)
# A key on what a request carries, with its name after `Request/`.
REQUEST_KEY_RE = re.compile(r"^[a-z0-9-]+:Request/(?P<name>[A-Za-z0-9]+)$")
# The member each key of `AVAILABLE_KEY_FETCHERS`'s tables holds the value of where the request names it otherwise than
# the key, by SDK client, as botocore spells it: what the key's row says it filters by is what the member's own
# documentation says it holds ("Filters access by API name", CreateRestApi's `name`, "The name of the RestApi";
# "Filters access by URI of the truststore used for mutual TLS authentication", `mutualTlsAuthentication`'s
# `truststoreUri`, "An Amazon S3 URL that specifies the truststore for mutual TLS authentication"; "Filters access by
# authorization type, for example NONE, AWS_IAM, CUSTOM, JWT, COGNITO_USER_POOLS", PutMethod's `authorizationType`).
AVAILABLE_KEY_MEMBERS = {
    "apigateway": {
        "AccessLoggingDestination": "accessLogSettings.destinationArn",
        "AccessLoggingFormat": "accessLogSettings.format",
        "ApiName": "name",
        "AuthorizerType": "type",
        "EndpointType": "endpointConfiguration.types",
        "MtlsTrustStoreUri": "mutualTlsAuthentication.truststoreUri",
        "MtlsTrustStoreVersion": "mutualTlsAuthentication.truststoreVersion",
        "RouteAuthorizationType": "authorizationType",
    },
    "apigatewayv2": {
        "AccessLoggingDestination": "AccessLogSettings.DestinationArn",
        "AccessLoggingFormat": "AccessLogSettings.Format",
        "ApiName": "Name",
        "MtlsTrustStoreUri": "MutualTlsAuthentication.TruststoreUri",
        "MtlsTrustStoreVersion": "MutualTlsAuthentication.TruststoreVersion",
        "RouteAuthorizationType": "AuthorizationType",
    },
}
# The operations a row of those tables means where it names one no request of which carries the key's value, by the
# key's name: "Available during the CreateDomain and UpdateDomain operations", which no client has, for SecurityPolicy,
# a key the reference lists on the DomainNames, DomainName, RestApis and RestApi types, whose creations and updates
# carry a `securityPolicy`; and "Available during the CreateRestApi and DeleteRestApi operations" for
# DisableExecuteApiEndpoint, which a deletion carries no value of and the reference lists on the RestApi type, whose
# update does.
MEANT_OPERATIONS = {
    "SecurityPolicy": {"CreateDomain": ("CreateDomainName", "CreateRestApi"),
                       "UpdateDomain": ("UpdateDomainName", "UpdateRestApi")},
    "DisableExecuteApiEndpoint": {"DeleteRestApi": ("UpdateRestApi",)},
}
# The value a key of those tables holds, and in which operations, where the request leaves its member out, by the key's
# name: "When a user attempts to create or import an API, the DisableExecuteApiEndpoint condition key is always
# populated", which CreateRestApi and CreateApi leave false; and a route or method without an `authorizationType` has
# none, on which the guide's policy "causes attempts to create or update a route ... to fail if the route has no
# authorization":
# https://docs.aws.amazon.com/apigateway/latest/developerguide/security_iam_id-based-policy-examples.html
AVAILABLE_KEY_DEFAULTS = {
    "DisableExecuteApiEndpoint": {"value": "false", "operations": ("CreateApi", "CreateRestApi")},
    "RouteAuthorizationType": {"value": "NONE", "operations": ("CreateRoute", "PutMethod")},
}
# A key on what the resource a request acts on is before the call, with its name after `Resource/`.
HELD_KEY_RE = re.compile(r"^[a-z0-9-]+:Resource/(?P<name>[A-Za-z0-9]+)$")
# As `MEANT_OPERATIONS`, for the keys on what a resource has: "Available during UpdateDomain and DeleteDomain
# operations", which no client has, for SecurityPolicy, listed on the DomainName and RestApi types; and EndpointType on
# PutRestApi beside UpdateRestApi, which the guide's policy for private REST APIs conditions `apigateway:PUT` on
# (`apigateway:Resource/EndpointType`, "We use a resource condition key to allow any update to an API as long as it's
# PRIVATE", https://docs.aws.amazon.com/apigateway/latest/developerguide/security_iam_id-based-policy-examples.html).
MEANT_HELD_OPERATIONS = {
    "SecurityPolicy": {"UpdateDomain": ("UpdateDomainName", "UpdateRestApi"),
                       "DeleteDomain": ("DeleteDomainName", "DeleteRestApi")},
    "EndpointType": {"UpdateRestApi": ("UpdateRestApi", "PutRestApi")},
}


@functools.cache
def equated_keys() -> dict[str, str]:
    """Each key a vendored page of `EQUATED_KEY_FETCHERS` equates with a global key, with that key: one global key a
    key, which no page equates with another."""
    found: dict[str, str] = {}
    for fetcher in EQUATED_KEY_FETCHERS:
        for row in json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))["keys"]:
            if found.setdefault(row["key"], row["equals"]) != row["equals"]:
                raise ValueError(f"{row['key']} is equated with {found[row['key']]} and with {row['equals']}")
    return dict(sorted(found.items()))


@functools.cache
def available_sources() -> dict[str, object]:
    """Each namespace a vendored table of `AVAILABLE_KEY_FETCHERS` gives the keys of, with the table's fetcher: the
    one namespace its keys are of."""
    found = {}
    for fetcher in AVAILABLE_KEY_FETCHERS:
        namespaces = {row["key"].split(":", 1)[0]
                      for row in json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))["keys"]}
        if len(namespaces) != 1 or namespaces & set(found):
            raise ValueError(f"{fetcher.OUTPUT.name} gives the keys of {sorted(namespaces)}, not of one namespace of "
                             f"its own")
        found[namespaces.pop()] = fetcher
    return found


@functools.cache
def available_rows(namespace: str) -> tuple[dict, ...]:
    """The rows of the vendored table of a namespace `available_sources` gives."""
    return tuple(json.loads(available_sources()[namespace].OUTPUT.read_text(encoding="utf-8"))["keys"])


def _available_member(model: dict, operation: str, name: str, client: str) -> tuple[str, str] | None:
    """The member of the operation's request holding the value of the key named `name` after `Request/`, as its JSON
    body carries it (`_sent_in_json`), with its botocore shape: the one named as the key, letter case aside, at any
    depth, a value or a list of values in its body, as any key is read by its own name, or else the one the client's
    requests name it as (`AVAILABLE_KEY_MEMBERS`). An update sending its changes as patch operations gives the value of
    each naming that member (`_patched_member`). None where the client has no such operation, or its request none or
    several, or none in a JSON body (VARIABLE_PROTOCOLS's JSON ones), the one body these tables' requests have."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or served_unsigned(spec) \
            or model["metadata"]["protocol"] not in ("json", "rest-json"):
        return None
    shape = spec["input"]["shape"]
    if "payload" in model["shapes"][shape]:
        return None
    if "patchOperations" in model["shapes"][shape]["members"]:
        return _patched_member(model, spec, name, client)
    path = _held_member(model, shape, name, client)
    return None if path is None else _sent_in_json(model, shape, path)


def _held_member(model: dict, shape: str, name: str, client: str) -> str | None:
    """The one member of `shape`'s body the key named `name` holds the value of, as `_available_member` finds it."""
    paths = member_paths(model, shape, {member for member in _member_names(model, shape)
                                        if member.lower() == name.lower()})
    readable = [path for path in paths if "location" not in model["shapes"][shape]["members"][path.split(".", 1)[0]]
                and _scalar_or_list(model, shape, path)]
    if readable:
        return readable[0] if len(readable) == 1 else None
    named = AVAILABLE_KEY_MEMBERS.get(client, {}).get(name)
    return named if named is not None and _has_member(model, shape, named) and _scalar_or_list(model, shape, named) \
        else None


def _has_member(model: dict, shape: str, path: str) -> bool:
    """Whether `shape` has a member at `path`, each step a structure's member."""
    for step in path.split("."):
        members = model["shapes"][shape].get("members", {})
        if step not in members:
            return False
        shape = members[step]["shape"]
    return True


def _patched_member(model: dict, spec: dict, name: str, client: str) -> tuple[str, str] | None:
    """The value of each patch operation of an update changing the member the key named `name` holds the value of, as
    API Gateway's reference has a patch operation name it by its path in the resource
    (https://docs.aws.amazon.com/apigateway/latest/api/patch-operations.html: UpdateRestApi's `/name` and
    `/endpointConfiguration/types/{type}`, UpdateStage's `/accessLogSettings/destinationArn`):
    `patchOperations[path=/name].value`, with `/*` after the path of a list, whose entries an operation names. The
    member is the one of the resource the update answers with, and the value is of its shape, sent as text (`true`)."""
    request = model["shapes"][spec["input"]["shape"]]["members"]
    element = model["shapes"][model["shapes"][request["patchOperations"]["shape"]]["member"]["shape"]]
    if "output" not in spec or not {"path", "value"} <= set(element.get("members", {})):
        return None
    path = _held_member(model, spec["output"]["shape"], name, client)
    if path is None:
        return None
    sent, shape = _sent_in_json(model, spec["output"]["shape"], path)
    named = sent.removesuffix(".*")
    if "*" in named:
        return None
    entries = "/*" if named != sent else ""
    return f"patchOperations[path=/{named.replace('.', '/')}{entries}].value", shape


def _sent_in_json(model: dict, shape: str, path: str) -> tuple[str, str]:
    """The member at `path` as a JSON body carries it, each step under the name botocore sends it by, its
    `locationName` where it gives one (API Gateway v2's `ApiKeyRequired`, sent as `apiKeyRequired`), as the reader
    looks a JSON body's members up; each value of a list of values, as an ArrayOfString key holds them; with the
    botocore shape of the value."""
    steps = []
    for step in path.split("."):
        spec = model["shapes"][shape]
        if step == "*":
            steps.append("*")
            shape = spec["member"]["shape"]
            continue
        steps.append(spec["members"][step].get("locationName", step))
        shape = spec["members"][step]["shape"]
    if model["shapes"][shape].get("type") == "list":
        steps.append("*")
        shape = model["shapes"][shape]["member"]["shape"]
    return ".".join(steps), shape


@functools.cache
def available_keys(data: Path, namespace: str) -> dict[tuple[str, str], list[dict]]:
    """Each (operation, key) the vendored table of a namespace `available_sources` gives says a `Request/` key is
    available during (or means, `MEANT_OPERATIONS`), with each member it is read from (`_available_member`): the
    clients whose requests carry it, the member as they carry it, its shape in the first of them (`model`), and the
    APIs it is read for (`apis`). A client's request is read where the client has the operation, its page names it for
    the key and its request carries the member; clients carrying it under one name must carry it as one botocore type,
    and every client reading the key in one protocol. Where another client has the operation too, its request naming
    the member otherwise or not carrying it (v1's CreateAuthorizer, whose `type` gives
    `apigateway:Request/AuthorizerType`, beside v2's `authorizerType`), `apis` gives each reading client's API, its
    protocol and API version as the request resources table spells one (`rest-json/2018-11-29`), and the reader reads
    the member in a request of one of them alone (`memberApis`): it otherwise takes a request by its operation's name
    alone. Empty where every client having the operation reads it (CreateDeployment's `stageName`). Any other
    operation a row names leaves the key unread there: one no client has (the reference page's `CreateMethod`), or one
    no request carries the key's value in (v1's CreateStage, which takes no access log settings)."""
    models = {client: _model(data, client) for client in named_namespaces()[namespace]}
    named: dict[tuple[str, str], set[str]] = {}
    for row in available_rows(namespace):
        if (match := REQUEST_KEY_RE.match(row["key"])) and row["model"] in models:
            meant = MEANT_OPERATIONS.get(match.group("name"), {})
            for operation in (each for one in row["operations"] for each in meant.get(one, (one,))):
                named.setdefault((operation, row["key"]), set()).add(row["model"])
    api = {client: f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}"
           for client, model in models.items()}
    found = {}
    for (operation, key), pages in sorted(named.items()):
        having = {client for client, model in models.items() if operation in model["operations"]}
        name = REQUEST_KEY_RE.match(key).group("name")
        read = {client: member for client in sorted(pages & having)
                if (member := _available_member(models[client], operation, name, client)) is not None}
        if len({models[client]["metadata"]["protocol"] for client in read}) != 1:
            continue
        carried: dict[str, list[str]] = {}
        for client, (member, _) in read.items():
            carried.setdefault(member, []).append(client)
        for member, clients in sorted(carried.items()):
            others = having - set(clients)
            if len({models[client]["shapes"][read[client][1]]["type"] for client in clients}) != 1 \
                    or {api[client] for client in others} & {api[client] for client in clients}:
                # A request of a client not carrying it would be read as one of a client carrying it.
                continue
            found.setdefault((operation, key), []).append({
                "clients": clients, "member": member, "shape": read[clients[0]][1], "model": clients[0],
                "apis": sorted(api[client] for client in clients) if others else []})
    return found


def _authorizing_action(namespace: str, operation: str, model: dict) -> str | None:
    """The action AWS authorizes the operation of `model` as, by its name after the namespace: the one the authorized
    actions table gives it, the one its HTTP method names where the table authorizes it by its method, or its own."""
    authorized = authorized_as().get(namespace, {}).get(operation)
    if isinstance(authorized, str):
        return authorized.split(":", 1)[1]
    if operation in authorized_by_method().get(namespace, ()):
        return model["operations"][operation]["http"]["method"]
    return operation


def available_entries(namespace: str, reference: dict, data: Path, types: dict[str, list[str]]) \
        -> dict[str, list[str]]:
    """Each operation's entry, under its own name, taking a key `available_keys` reads in its request, with those keys:
    where the reference lists the key on the action AWS authorizes the operation as in each client reading it
    (`_authorizing_action`), or on a resource type that action acts on, and, for a key the reference types as a
    boolean, the member is one."""
    resource_keys = _resource_keys([reference])
    by_name = {action["Name"]: action for action in reference["Actions"]}
    found: dict[str, set[str]] = {}
    for (operation, key), reads in available_keys(data, namespace).items():
        actions = [by_name.get(_authorizing_action(namespace, operation, _model(data, client)))
                   for read in reads for client in read["clients"]]
        if any(action is None or key not in _condition_keys(namespace, action, resource_keys) for action in actions):
            continue
        typed = set(types.get(key.lower(), ()))
        if typed and typed <= BOOLEAN_KEY_TYPES and any(
                _model(data, read["model"])["shapes"][read["shape"]].get("type") != "boolean" for read in reads):
            continue
        found.setdefault(f"{namespace}:{operation}", set()).add(key)
    return {entry: sorted(keys) for entry, keys in sorted(found.items())}


def unread_operations(actions: dict[str, list[str]]) -> list[str]:
    """Each operation a vendored page names for a key that neither an action of its own name taking the key, its own
    entry (`operation_entries`), nor each part of it the request resources table checks (`parts`) reads, as
    `<key> on <namespace>:<Operation>`: a name the page misspells, or one AWS renamed, would otherwise leave the key
    unread on it without a word. The KMS guide's EncryptionAlgorithm and ReEncryptOnSameKey on ReEncrypt are read on
    its kms:ReEncryptFrom and kms:ReEncryptTo."""
    unread = []
    for namespace, service in SERVICES.items():
        for key, operations in [*service["operations"].items(), *service["same"].items(),
                                *((key, given["operations"]) for held in ("since", "present")
                                  for key, given in service[held].items())]:
            for operation in operations:
                entry = f"{namespace}:{operation}"
                each = [part for part, of in parts().items() if entry in of]
                if key not in actions.get(entry, ()) and not (each and all(key in actions.get(part, ())
                                                                           for part in each)):
                    unread.append(f"{key} on {entry}")
    return sorted(unread)


def omitted_places(namespace: str, model: dict, actions: dict[str, list[str]],
                   client: str | None = None) -> dict[str, dict[str, list[str]]]:
    """For each action of the namespace, or operation under its own name, whose key a vendored page gives as a format
    with a version (`omitted`), each member of its request whose place, and the separator before it, the page's
    versions leave out of the format, as the request carries it, with those versions; only the keys a page read in
    `client`'s model gives, where it is named."""
    service = SERVICES[namespace]
    found: dict[str, dict[str, list[str]]] = {}
    for action, key, _, _, _ in _located(namespace, model, actions, client):
        if key not in service["omitted"]:
            continue
        shape = model["operations"][part_operation(action, model) or action.split(":", 1)[1]]["input"]["shape"]
        for member, values in service["omitted"].get(key, {}).items():
            paths = member_paths(model, shape, {member})
            if len(paths) != 1:
                raise ValueError(f"{action} takes {key} without {member}, which its request has {len(paths)} of")
            carried, _ = carried_member(model, shape, paths[0], model["metadata"]["protocol"] == "rest-xml")
            found.setdefault(action, {})[carried] = values
    return found


# A variable of an ARN format, as the Service Reference spells one (`${ClusterName}`).
ARN_VARIABLE_RE = re.compile(r"\$\{(\w+)}")
# The variables of an ARN format that place it rather than name its resource.
PLACING_VARIABLES = ("Partition", "Region", "Account")
# What a resource of the request resources table gives besides what names it: the action of an operation's part it is
# checked for, whether the request makes it, the APIs reading it, and when it is checked at all.
JOINED_RESOURCE_KEYS = {"type", "fill", "arnOf", "defaults", "action", "made", "apis", "when", "unless"}
# The parts of a resource its service finds by one member, as `source_members` writes it: that member, and when read.
FOUND_SOURCE_KEYS = {"type", "fill", "find", "when", "unless"}


def _own_variables(arn_format: str) -> list[str]:
    """The variables of an ARN format naming its resource, in order (`ClusterName`, `ServiceName` of a service)."""
    return [variable for variable in ARN_VARIABLE_RE.findall(arn_format) if variable not in PLACING_VARIABLES]


def _ending_in(formats: dict[str, str], variable: str) -> str | None:
    """The one type of `formats` whose ARN's last own variable is `variable`; None for none or several."""
    types = [name for name, arn_format in formats.items()
             if (own := _own_variables(arn_format)) and own[-1] == variable]
    return types[0] if len(types) == 1 else None


def arn_key_resources(members: dict[str, dict[str, list[str]]], key_types: dict[str, list[str]]) -> dict:
    """The resource each key an action reads from one member of its request is the ARN of, where the Service Reference
    gives the key an ARN (`keyTypes` ARN or ArrayOfARN), as the request resources table spells a resource: `type`,
    `fill`, and the `arnOf` and `defaults` of the members filling its other variables (`arnKeyResources`). A member
    naming that resource by its name or id gives the key the ARN of the resource it names, as the request is checked
    on it; one giving an ARN gives it as it is.

    The type is the one of the action's namespace whose ARN ends in the variable the member fills in the action's own
    resources, its other variables filled by the members filling them there: `ecs:service`, UpdateService's `service`,
    a service of the cluster `cluster` names. What a resource says of when it is checked (`when`, `unless`) or which
    part of an operation it is checked for, beside the key's action, is not what its member names. An action whose
    own resources give none takes the variable every resource of its namespace filling one from a member of that name
    fills, for a type of that one variable (`ecs:cluster`, RunTask's `cluster`, which its resources fill nothing
    from), unless a vendored page gives the key its resource type (`resources`), whose one variable the member then
    fills (`emr-containers:JobTemplateArn`, StartJobRun's `jobTemplateId`), or, for a type of several variables, the
    one the action's own resources do not fill, the others filled as they fill them (`_paged_beside`:
    `elasticbeanstalk:FromApplicationVersion`, UpdateEnvironment's `VersionLabel` in its `ApplicationName`). A page
    giving the key a resource type of
    another service (`namespace`) gives the key that type, which that service finds by what the member gives, with
    nothing filled (`ecs:namespace`, CreateService's `serviceConnectConfiguration.namespace`, a Cloud Map namespace's
    name or ARN). A page giving the type of a key whose member is a format of members gives it the format's first
    place, the member the page names, which holds the resource's ID or ARN (`bedrock:GuardrailIdentifier`, Converse's
    `{guardrailConfig.guardrailIdentifier}:{guardrailConfig.guardrailVersion}`, a guardrail's ID or ARN and its
    version). A key named for a type of its namespace that the request resources table finds by a member, which no
    resource fills the variables of, gives it that type as its service finds it by what the member gives
    (`_own_type_resource`). A key named as the ARN of a type of its namespace and read from the member giving that
    resource's name (`named_arn_type`) gives the type and that member (`name`), whose value is a name whatever it looks
    like; one holding what a resource is associated with (`associated_reading`) gives the type filled from the member, by
    a partial ARN too where every resource of the namespace the member fills that type for is (`partialArn`, Lambda's
    `FunctionName`); one read from the members giving the resource its request is checked on by its ID or its ARN
    (`resource_members`) gives the type and those members (`ids`), the first the request gives being the one read. A key
    a page gives by the names of its members (`Everywhere`) and as the ARN of a type of its namespace gives the type and
    those members (`each`), every one of which names a resource (`sagemaker:ModelArn`, the model of each variant of an
    endpoint configuration), or, for another service's type, that type as its service finds it by what each gives. A
    member
    the action's resources name two
    resources by, or name one by in a way this reading does not read, or another than a page gives, and a page's type
    whose ARN the request resources table gives otherwise or with more than one variable, fail the run rather than
    leaving its key no resource."""
    table = _request_resources()
    formats, operations = table["arnFormats"], table["operations"]
    arn_keys = {key for key, types in key_types.items() if {"ARN", "ArrayOfARN"} & set(types)}
    filled: dict[str, dict[str, set[str]]] = {}
    for operation, entry in operations.items():
        for resource in entry.get("resources", []):
            for variable, member in (resource.get("fill") or {}).items():
                filled.setdefault(operation.split(":", 1)[0], {}).setdefault(member, set()).add(variable)
    found: dict[str, dict[str, dict]] = {}
    for action, keys in members.items():
        namespace = action.split(":", 1)[0]
        for key, paths in keys.items():
            given = SERVICES.get(namespace, NO_SERVICE)["associated"].get(key)
            if given is not None:
                kind = _type_of_words(namespace, given["with"])
                fill = {_own_variables(formats[namespace][kind])[0]: paths[0]}
                same = [resource for operation, entry in operations.items() if operation.startswith(f"{namespace}:")
                        for resource in entry.get("resources", [])
                        if resource.get("type") == kind and resource.get("fill") == fill]
                partial = {"partialArn": True} if same and all(row.get("partialArn") for row in same) else {}
                found.setdefault(action, {})[key] = {"type": kind, "fill": fill, **partial}
                continue
            named = named_arn_type(namespace, key)
            page = SERVICES.get(namespace, NO_SERVICE)["resources"].get(key)
            ids = bool(paths) and resource_members(action, key) == paths
            if named is not None and page is None and (
                    ids or [path.lstrip("/?^").lower() for path in paths] == [named["variable"].lower()]):
                if key not in arn_keys:
                    raise ValueError(f"{action} reads {key} from {paths[0]} as the ARN of {named['type']}, and the "
                                     f"Service Reference gives the key no ARN")
                found.setdefault(action, {})[key] = {"type": named["type"], **({"ids": paths} if ids
                                                                               else {"name": paths[0]})}
                continue
            if key not in arn_keys:
                continue
            by_name = isinstance(SERVICES.get(namespace, NO_SERVICE)["request"].get(key, {}).get(None), Everywhere)
            if page is not None and page.get("namespace", namespace) != namespace and (by_name or len(paths) == 1):
                for path in paths:
                    found.setdefault(action, {})[key] = _found_resource(
                        action, key, path, formats.get(page["namespace"], {}),
                        operations.get(action, {}).get("resources", []), page)
                continue
            if page is not None and by_name:
                if formats[namespace].get(page["type"]) != page["arn"] or len(_own_variables(page["arn"])) != 1:
                    raise ValueError(f"a vendored page gives {key} the ARN of {page['type']}, {page['arn']}, which the "
                                     f"request resources table gives as {formats[namespace].get(page['type'])}, not "
                                     f"that ARN of one variable")
                found.setdefault(action, {})[key] = {"type": page["type"], "each": paths}
                continue
            if len(paths) != 1:
                continue
            if page is not None and MEMBER_PLACE_RE.search(paths[0]):
                found.setdefault(action, {})[key] = _placed_resource(
                    action, key, paths[0], formats.get(namespace, {}),
                    operations.get(action, {}).get("resources", []), page)
                continue
            resource = _key_resource(action, key, paths[0], formats.get(namespace, {}),
                                     operations.get(action, {}).get("resources", []), filled.get(namespace, {}), page)
            if resource is None:
                resource = _own_type_resource(namespace, key, paths[0], formats.get(namespace, {}), operations)
            if resource is not None:
                found.setdefault(action, {})[key] = resource
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def _own_type_resource(namespace: str, key: str, member: str, formats: dict[str, str],
                       operations: dict[str, dict]) -> dict | None:
    """The resource of its own namespace a key named for a type of it is the ARN of, where no member fills the type's
    variables: the type the request resources table finds, in an action of the namespace, by what a member gives
    (`find`), which its service then finds by what the key's member gives (`ecs:task-definition`, a task definition's
    ARN of its family and revision, which a request names by its family, by `family:revision`, or by the ARN), or the
    type of one variable that the key's member, named for it too, then fills (`ecs:capacity-provider`, the
    `capacityProvider` of each item of a strategy, which gives the name, the list's items spelled `[]` as the request
    resources table does). None for a key not named for such a type."""
    own = key.split(":", 1)[1]
    if any(resource.get("type") == own and resource.get("find")
           for action, entry in operations.items() if action.split(":", 1)[0] == namespace
           for resource in entry.get("resources", [])):
        return {"namespace": namespace, "type": own}
    variables = _own_variables(formats.get(own, ""))
    if len(variables) != 1 or member.split(".")[-1].lower() != own.replace("-", "").lower():
        return None
    return {"type": own, "fill": {variables[0]: member.replace(".*", "[]")}}


def source_members(actions: dict[str, list[str]], members: dict[str, dict[str, list[str]]]) -> dict:
    """The resources whose record gives each key an action takes where its request carries none of the key's members,
    by action and key, where a vendored page says what a request leaving the key's member out takes from what it names
    (`sources`: RDS's restores and read replicas, as botocore documents "Default: Inherits the value from the source DB
    instance."): the member of that record the key holds, the value it holds where the record holds none of it
    (`unset`), and each resource the page's members name, as the request resources table spells one (`sources`). A
    member filling a variable is read as the key resource of an ARN would be (`_key_resource`): the action's own
    resource filled from it, else the type whose ARN ends in the variable every resource of the namespace fills from a
    member of that name (CreateDBInstanceReadReplica's `SourceDBInstanceIdentifier`, a `db`, as a
    RestoreDBInstanceToPointInTime's names it); one giving an ARN as the action's own resource giving it is
    (`SourceDBInstanceAutomatedBackupsArn`), beside the resource it fills a variable of where it gives both
    (RestoreDBClusterFromSnapshot's `SnapshotIdentifier`, a DB cluster snapshot's name or ARN, or a DB snapshot's
    ARN); one its service finds a resource by, the resource as the action's own
    finds it (`SourceDbiResourceId`, a DB instance's resource ID, which no ARN holds, read only where the request leaves
    `SourceDBInstanceIdentifier` out); one the page says gives the resource ID of what another member gives the
    identifier of, the same for an action authorized on none of the two (RestoreDBClusterToPointInTime's
    `SourceDbClusterResourceId`, `_found_beside`). A member no resource names gives none here. A source standing in
    for no member of the request (`given` None, RestoreDBClusterFromSnapshot's storage, which its request carries no
    member of) gives the key always; a key the action takes no member of fails the run otherwise, and so does one it
    takes a member of given as none (`sourceMembers`)."""
    table = _request_resources()
    formats, operations = table["arnFormats"], table["operations"]
    filled: dict[str, dict[str, set[str]]] = {}
    for operation, entry in operations.items():
        for resource in entry.get("resources", []):
            for variable, member in (resource.get("fill") or {}).items():
                filled.setdefault(operation.split(":", 1)[0], {}).setdefault(member, set()).add(variable)
    found: dict[str, dict[str, dict]] = {}
    for namespace, service in sorted(SERVICES.items()):
        for key, sources in sorted(service["sources"].items()):
            for source in sources:
                action = f"{namespace}:{source['operation']}"
                alone = "given" in source and source["given"] is None
                if key not in actions.get(action, ()) or (key in members.get(action, {})) == alone:
                    raise ValueError(f"a vendored page says what {action} takes for {key} from what it names, and the "
                                     f"action takes {'a' if alone else 'no'} member of the key")
                rows = [row for row in operations.get(action, {}).get("resources", [])
                        if row.get("action", action) == action]
                named = []
                for given in source["from"]:
                    resource = _key_resource(action, key, given["member"], formats.get(namespace, {}), rows,
                                             filled.get(namespace, {}))
                    arns = [row for row in rows if row.get("arn") == given["member"]]
                    unread = sorted({part for row in arns for part in row} - {"action", "apis", "arn", "types"})
                    if unread:
                        raise ValueError(f"{action} names a source of {key} by the ARN {given['member']} gives in a "
                                         f"resource giving {unread}, which no source reads")
                    finding = [row for row in rows if row.get("find") == [given["member"]] and "type" in row
                               and not row.get("fill")]
                    unread = sorted({part for row in finding for part in row} - FOUND_SOURCE_KEYS - {"action", "apis"})
                    if resource is None and not arns and unread:
                        raise ValueError(f"{action} names a source of {key} found by {given['member']} in a "
                                         f"resource giving {unread}, which no source reads")
                    given_arns = [{"types": row["types"], "arn": row["arn"]} for row in arns]
                    if resource is None and not arns and not finding:
                        named += _found_beside(given, source["from"], lambda member: _key_resource(
                            action, key, member, formats.get(namespace, {}), rows, filled.get(namespace, {})))
                        continue
                    named += ([resource] if resource is not None else []) + given_arns if resource is not None or arns \
                        else [{part: row[part] for part in sorted(FOUND_SOURCE_KEYS) if part in row} for row in finding]
                if named:
                    found.setdefault(action, {})[key] = {"member": source["recorded"],
                                                         **({"unset": source["unset"]} if "unset" in source else {}),
                                                         "sources": named}
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def _found_beside(given: dict, beside: list[dict], named: Callable[[str], dict | None]) -> list[dict]:
    """The resource a source's member gives the resource ID of (`given`), of the type its action names by the identifier
    another member of the source gives of the same thing (`beside`, `named`), read where the request leaves that member
    out: RestoreDBClusterToPointInTime's `SourceDbClusterResourceId`, "The resource ID of the source DB cluster from
    which to restore", beside `SourceDBClusterIdentifier`. None for a member documented as anything else, and where no
    member, or more than one, gives the identifier of what it is of."""
    if given["by"] != "resource ID":
        return []
    names = [other["member"] for other in beside if other["by"] == "identifier" and other["thing"] == given["thing"]]
    found = [{"type": resource["type"], "fill": {}, "find": [given["member"]], "when": {name: [None]}}
             for name in names if (resource := named(name)) and list(resource["fill"].values()) == [name]]
    return found if len(found) == 1 else []


def _placed_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                     page: dict) -> dict:
    """The resource `key`'s `member`, a format of members, names for `action` in its first place, as a vendored page
    gives it (`page`, the type and its ARN): the type, whose ARN, rendered from the ID the place holds, the resolver
    puts in that place, a place holding an ARN keeping it (`arn_key_resources`). The page's member is the format's
    first place, as `_vendored_entries` writes it ahead of the version. A type whose ARN the request resources table
    gives otherwise or with more than one variable, and a place the action's own resources fill a variable from, fail
    the run."""
    place = MEMBER_PLACE_RE.search(member).group("member")
    if formats.get(page["type"]) != page["arn"] or len(_own_variables(page["arn"])) != 1:
        raise ValueError(f"a vendored page gives {key} the ARN of {page['type']}, {page['arn']}, which the request "
                         f"resources table gives as {formats.get(page['type'])}, not that ARN of one variable")
    if any(place in (resource.get("fill") or {}).values() for resource in resources
           if resource.get("action", action) == action):
        raise ValueError(f"{action} names {key}'s resource from {place} in its own resources, and a vendored page as "
                         f"{page['type']}")
    return {"type": page["type"], "place": place}


def _found_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                    page: dict) -> dict:
    """The resource of another service `key`'s `member` names for `action`, as a vendored page gives it (`page`, the
    service's `namespace`, the type and its ARN): that service's type, whose ARN the service finds by what the member
    gives (`arn_key_resources`). The member gives no variable of the ARN, so nothing is filled from it. A type whose ARN
    the request resources table gives otherwise, and a member the action's own resources fill a variable from, fail
    the run."""
    if formats.get(page["type"]) != page["arn"]:
        raise ValueError(f"a vendored page gives {key} the ARN of {page['namespace']}'s {page['type']}, {page['arn']}, "
                         f"which the request resources table gives as {formats.get(page['type'])}")
    if any(member in (resource.get("fill") or {}).values() for resource in resources
           if resource.get("action", action) == action):
        raise ValueError(f"{action} names {key}'s resource from {member} in its own resources, and a vendored page as "
                         f"{page['namespace']}'s {page['type']}")
    return {"namespace": page["namespace"], "type": page["type"]}


def _key_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                  filled: dict[str, set[str]], page: dict | None = None) -> dict | None:
    """The resource `key`'s `member` names for `action` (`arn_key_resources`); None for none. An action whose own
    resources fill a variable from `member` takes the one they give, and none from the namespace's other resources
    and no other than a vendored page gives (`page`, its type and ARN)."""
    paged = None
    if page is not None:
        own = _own_variables(formats.get(page["type"], ""))
        if formats.get(page["type"]) != page["arn"] or not own:
            raise ValueError(f"a vendored page gives {key} the ARN of {page['type']}, {page['arn']}, which the request "
                             f"resources table gives as {formats.get(page['type'])}, not that ARN")
        paged = {"type": page["type"], "fill": {own[0]: member}} if len(own) == 1 \
            else _paged_beside(action, key, member, page["type"], own, resources)
    joined, referenced = set(), []
    for resource in resources:
        fill = resource.get("fill") or {}
        variables = [variable for variable, filling in fill.items() if filling == member]
        if not variables or resource.get("action", action) != action:
            continue
        unread = sorted(set(resource) - JOINED_RESOURCE_KEYS)
        if unread or "type" not in resource or len(variables) != 1:
            raise ValueError(f"{action} names {key}'s resource from {member} in a resource giving "
                             f"{unread or variables}, which no key's resource reads")
        referenced.append(resource["type"])
        named = _ending_in(formats, variables[0])
        own = _own_variables(formats[named]) if named is not None else []
        if not own or not set(own) <= set(fill):
            continue
        resource_of = {"type": named, "fill": {variable: fill[variable] for variable in own}}
        others = set(resource_of["fill"].values()) - {member}
        for part in ("arnOf", "defaults"):
            kept = {filling: type_ for filling, type_ in (resource.get(part) or {}).items() if filling in others}
            if kept:
                resource_of[part] = dict(sorted(kept.items()))
        joined.add(json.dumps(resource_of, sort_keys=True))
    if len(joined) > 1:
        raise ValueError(f"{action} names {key}'s resource from {member} as each of {sorted(joined)}, not as one")
    if joined:
        resource_of = json.loads(joined.pop())
        resource_of = {part: resource_of[part] for part in ("type", "fill", "arnOf", "defaults") if part in resource_of}
        if paged is not None and resource_of != paged:
            raise ValueError(f"{action} names {key}'s resource from {member} as {resource_of}, and a vendored page as "
                             f"{paged}")
        return resource_of
    if referenced:
        raise ValueError(f"{action} names {key}'s resource from {member} only in {sorted(referenced)}, none of whose "
                         f"ARN ends in what it fills with every variable of that ARN filled")
    if paged is not None:
        return paged
    variables = filled.get(member, set())
    if len(variables) != 1:
        return None
    variable = next(iter(variables))
    named = _ending_in(formats, variable)
    return {"type": named, "fill": {variable: member}} \
        if named is not None and _own_variables(formats[named]) == [variable] else None


def _paged_beside(action: str, key: str, member: str, type_: str, own: list[str], resources: list[dict]) -> dict:
    """The resource of a vendored page's type of several variables (`_key_resource`) `key`'s `member` names for
    `action`: the variables the action's own resources fill, each from one member, filled from those members, with their
    `arnOf` and `defaults`, and the one other variable from `member` (`elasticbeanstalk:FromApplicationVersion`,
    UpdateEnvironment's `VersionLabel`, a version of the application its `ApplicationName` names, which the condition
    resolver fills from the environment the request is checked on where the request leaves it out). A type of more than
    one variable the action's resources do not fill, a variable they fill from two members or from `member`, fail the
    run."""
    fill: dict[str, str] = {}
    kept: dict[str, dict[str, str]] = {}
    for variable in own:
        fillings = {resource["fill"][variable] for resource in resources
                    if resource.get("action", action) == action and variable in (resource.get("fill") or {})}
        if len(fillings) > 1 or member in fillings:
            raise ValueError(f"{action}'s resources fill {variable} of {type_}, whose ARN a vendored page gives {key}, "
                             f"from {sorted(fillings)}, not from one member other than {member}")
        if fillings:
            fill[variable] = fillings.pop()
            for resource in resources:
                for part in ("arnOf", "defaults"):
                    if fill[variable] in (resource.get(part) or {}):
                        kept.setdefault(part, {})[fill[variable]] = resource[part][fill[variable]]
    rest = [variable for variable in own if variable not in fill]
    if len(rest) != 1:
        raise ValueError(f"{action}'s resources leave {rest} of {type_}, whose ARN a vendored page gives {key}, "
                         f"unfilled, not the one variable {member} fills")
    fill[rest[0]] = member
    return {"type": type_, "fill": {variable: fill[variable] for variable in own},
            **{part: dict(sorted(given.items())) for part, given in sorted(kept.items())}}


def _fits(arn_format: str, arn: str) -> bool:
    """Whether `arn` is of the ARN format, each variable one ARN part or path segment."""
    pattern = "".join("[^:/]+" if part.startswith("${") else re.escape(part)
                      for part in re.split(r"(\$\{[^}]+\})", arn_format))
    return re.fullmatch(pattern, arn) is not None


def qualifier_members(action: str, given: dict, model: dict) -> dict:
    """What the request of `action` gives a key a vendored page gives as the qualifier of a resource's ARN (`given`, a
    `qualifiers` reading): the type whose ARN format the page's example fits without the qualifier it names, of those
    the request resources table checks without one (`unqualified`), the example fitting one of its narrower formats;
    each member the table reads an ARN of that type from, as the request carries it, whose qualifier the key holds; and,
    for an operation the page's evidence says writes a name of the qualified resource that is a create of one of the
    narrower types (CreateStateMachineAlias, an alias), the member naming what it makes, as the request resources
    generator fills that type's last variable (`_filling`: `name`), the key holding its value as it is. The evidence's
    member holding the versions must be among the ARNs read. A page whose example fits no such type, or several, or an
    operation the table reads no ARN of the type for, fails the generation."""
    table = _request_resources()
    namespace, operation = action.split(":", 1)
    formats = table["arnFormats"].get(namespace, {})
    unqualified = given["example"][:-len(":" + given["qualifier"])]
    kinds = [kind for kind in table.get("unqualified", {}).get(namespace, [])
             if _fits(formats[kind], unqualified)
             and any(_fits(formats[narrower], given["example"])
                     for narrower in table.get("narrowerFormats", {}).get(namespace, {}).get(kind, []))]
    if len(kinds) != 1:
        raise ValueError(f"the example {given['example']} qualifies {len(kinds)} types of {namespace} the request "
                         f"resources table checks without a qualifier, not one")
    kind = kinds[0]
    shape = model["operations"][operation]["input"]["shape"]
    arns = sorted({named_carried(model, shape, row["arn"].replace("[]", ".*"))[0]
                   for row in table["operations"].get(action, {}).get("resources", [])
                   if "arn" in row and kind in (row.get("types") or [row.get("type")])})
    if not arns:
        raise ValueError(f"{action} takes a qualifier of a {kind}, but the request resources table reads no ARN of one")
    names = []
    if operation in given["written"]:
        if not any(arn.split(".", 1)[0] == given["versionsIn"] for arn in arns):
            raise ValueError(f"{action} writes versions in its {given['versionsIn']}, which names no {kind} ARN")
        made = [narrower for narrower in table["narrowerFormats"][namespace][kind]
                if CREATING_RE.match(operation) and stem(narrower) == stem(CREATING_RE.sub("", operation))]
        if made:
            members = model["shapes"][shape]["members"]
            listed = {member: member + ("[]" if model["shapes"][spec["shape"]]["type"] == "list" else "")
                      for member, spec in members.items()}
            variables = re.findall(r"\$\{([^}]+)\}", formats[made[0]])
            filled = _filling(variables[-1], stem(made[0]), len(variables), listed, set(listed))
            if filled is None:
                raise ValueError(f"{action} writes a {made[0]}, but its request names none")
            names.append(named_carried(model, shape, filled)[0])
    return {"type": kind, "arns": arns, "names": names}


def present_members(actions: dict[str, list[str]], data: Path) -> dict[str, dict[str, str]]:
    """For each action, the keys a vendored page gives whether its request has a member (`present`), each with that
    member of the request's top level: `secretsmanager:ModifyRotationRules`, RotateSecret's `RotationRules`. The reader
    reads it in a JSON body, so a request of another protocol, or one with no such member in its body, fails the
    run."""
    found: dict[str, dict[str, str]] = {}
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            given = service["present"].get(key)
            if given is None:
                continue
            model = _model(data, service["models"][key])
            request = model["operations"].get(operation, {}).get("input", {}).get("shape")
            member = model["shapes"].get(request, {}).get("members", {}).get(given["member"])
            if member is None or "location" in member or model["metadata"]["protocol"] not in ("json", "rest-json"):
                raise ValueError(f"{action} takes {key} from whether its request has a {given['member']}, which its "
                                 f"JSON body does not carry")
            found.setdefault(action, {})[key] = given["member"]
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def vpc_of_members(actions: dict[str, list[str]], data: Path) -> dict[str, dict[str, dict]]:
    """For each action, the keys a vendored page gives the VPC of the subnets its request names (`vpcOf`): the member
    of the request holding them, `VpcConfig.SubnetIds`, which botocore must model as a list of strings, and the member
    whose absence means the request names no VPC configuration, `VpcConfig`. Where that member is absent and the page
    names the action among those that read the stored function (`stored`), the key is the function's stored VPC. The
    reader gives the key the VPC of the subnets in the request, none when that member is present with no subnet, and
    the stored VPC otherwise."""
    found: dict[str, dict[str, dict]] = {}
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            given = service["vpcOf"].get(key)
            if given is None or operation not in service["operations"].get(key, ()):
                continue
            model = _model(data, service["models"][key])
            shapes = model["shapes"]
            request = model["operations"].get(operation, {}).get("input", {}).get("shape")
            if request is None:
                continue
            members = shapes.get(request, {}).get("members", {})
            config, _, subnets = given["subnets"].partition(".")
            if config not in members or subnets != "SubnetIds":
                raise ValueError(f"{action} takes {key} from {given['subnets']}, which botocore does not model")
            config_shape = shapes[members[config]["shape"]]
            subnet_list = shapes.get(config_shape.get("members", {}).get(subnets, {}).get("shape"), {})
            if subnet_list.get("type") != "list" or shapes[subnet_list["member"]["shape"]].get("type") != "string":
                raise ValueError(f"{action} takes {key} from {given['subnets']}, which is not a list of strings")
            if given["absent"] not in members:
                raise ValueError(f"{action} takes {key} from {given['absent']}, which its request does not carry")
            found.setdefault(action, {})[key] = {"subnets": given["subnets"], "absent": given["absent"],
                                                 "stored": operation in given["stored"]}
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def named_record_keys(actions: dict[str, list[str]], data: Path) -> dict[str, dict[str, dict]]:
    """For each action, the keys a vendored page gives as what the resources its request names are configured with
    (`namedRecord`): the path of each of their names in the request, a string or a list of strings in its JSON body,
    their type, which the request resources table must give an ARN format, the member of their record, `vpc` where the key
    holds the VPC of the subnet there, and `refused` where the service refuses a request naming one it does not have,
    which it finds by that name, so that its type needs no ARN format. A key that a request of another operation says
    itself is read from that request (`request`), and one that is its caller there from none (`callerUser`)."""
    found: dict[str, dict[str, dict]] = {}
    formats = _request_resources()["arnFormats"]
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            given = service["namedRecords"].get(key)
            if given is None or operation not in given["names"] and (
                    operation in service["request"].get(key, {}) or operation in service["callerUsers"].get(key, {})):
                continue
            model = _model(data, service["models"][key])
            names = given["names"][operation]
            shapes = model["shapes"]
            shape = shapes[model["operations"][operation]["input"]["shape"]]
            for step in names.split("."):
                shape = shapes.get(shape.get("members", {}).get(step, {}).get("shape"), {})
            many = shape.get("type") == "list"
            if (shapes[shape["member"]["shape"]] if many else shape).get("type") != "string" \
                    or model["metadata"]["protocol"] != "json":
                raise ValueError(f"{action} takes {key} from what its {names} names, which is no string and no list of "
                                 f"strings in its JSON body")
            if given["type"] not in formats.get(namespace, {}) and not given.get("refused"):
                raise ValueError(f"{action} takes {key} from a {given['type']}, which has no ARN format")
            found.setdefault(action, {})[key] = {"names": f"{names}.*" if many else names, "type": given["type"],
                                                 "member": given["member"], "vpc": given["vpc"],
                                                 **({"refused": True} if given.get("refused") else {})}
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def caller_user_keys(actions: dict[str, list[str]], data: Path) -> dict[str, dict[str, dict]]:
    """For each action, the keys a vendored page gives as the `aws:userid` of the caller, whose own what the request is
    on is (`callerUser`), each with the boolean member of the JSON body that has the request cover what every session of
    the caller's role owns unless it is false (`roleLevel`), where the operation has one."""
    found: dict[str, dict[str, dict]] = {}
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            if operation not in service["callerUsers"].get(key, {}):
                continue
            member = service["callerUsers"][key][operation]
            if member is not None:
                model = _model(data, service["models"][key])
                shapes = model["shapes"]
                members = shapes[model["operations"][operation]["input"]["shape"]].get("members", {})
                if shapes.get(members.get(member, {}).get("shape"), {}).get("type") != "boolean" \
                        or model["metadata"]["protocol"] != "json":
                    raise ValueError(f"{action} is said to be on what the caller's role owns by its {member}, which is "
                                     f"no boolean in its JSON body")
            found.setdefault(action, {})[key] = {} if member is None else {"roleLevel": member}
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def held_keys(namespace: str, data: Path) -> dict[str, dict[str, list[dict]]]:
    """For each action the operations of a vendored table's `Resource/` rows are authorized as (UpdateStage,
    `apigateway:PATCH`), each key on what the resource has before the call ("Filters access by access log destination of
    the current Stage resource. Available during the UpdateStage and DeleteStage operations"), with the ARN format of
    each resource it is read from and the member of its record holding the value (`arn`, `member`). The resource is the
    one the operation's URL is of, named by its path (`_url_arn`), and the member the one the operations of the row on
    that URL answer with, found as the key of its name on a request is (`_held_member`). A resource two clients act on,
    a domain name, is read as the first of them names its members. A row whose operations answer with the value in no
    one member gives none (the routing rules', whose update has another name)."""
    found: dict[str, dict[str, dict[str, dict]]] = {}
    for row in sorted(available_rows(namespace), key=lambda row: (row["model"], row["key"])):
        match = HELD_KEY_RE.match(row["key"])
        if match is None or row["model"] not in named_namespaces()[namespace]:
            continue
        name, model = match.group("name"), _model(data, row["model"])
        meant = MEANT_HELD_OPERATIONS.get(name, {})
        there: dict[str, list[str]] = {}
        for operation in dict.fromkeys(each for one in row["operations"] for each in meant.get(one, (one,))):
            if operation in model["operations"]:
                there.setdefault(_url_arn(namespace, model["operations"][operation]), []).append(operation)
        for arn, operations in there.items():
            answered = {_held_member(model, model["operations"][operation]["output"]["shape"], name, row["model"])
                        for operation in operations if "output" in model["operations"][operation]}
            if len(answered) != 1 or answered == {None}:
                continue
            for operation in operations:
                action = f"{namespace}:{_authorizing_action(namespace, operation, model)}"
                # Two clients name the variables of one URL otherwise.
                found.setdefault(action, {}).setdefault(row["key"], {}).setdefault(
                    re.sub(r"\$\{[^}]+\}", "*", arn), {"arn": arn, "member": next(iter(answered))})
    return {action: {key: [entry for _, entry in sorted(held.items())] for key, held in sorted(keys.items())}
            for action, keys in sorted(found.items())}


def _url_arn(namespace: str, operation: dict) -> str:
    """The ARN format of the resource the operation's URL is of, in a namespace whose ARNs end in it: the format of the
    collection the URL starts with, the request resources table's (`arn:${Partition}:apigateway:${Region}::/apis`), and
    the rest of the URL, without the API version, which no ARN has (UpdateApi's `/v2/apis/{apiId}`)."""
    collection, rest = re.fullmatch(r"(?:/v\d+)?(/[^/]+)(.*)", operation["http"]["requestUri"]).groups()
    under = {arn for arn in _request_resources()["arnFormats"][namespace].values()
             if arn.split(":", 5)[5] == collection}
    if len(under) != 1:
        raise ValueError(f"{namespace} has {len(under)} ARN formats of {collection}, which {operation['name']} is on")
    return next(iter(under)) + rest.replace("{", "${")


def record_keys(actions: dict[str, list[str]], data: Path) -> dict[str, dict[str, list[dict]]]:
    """For each action, the keys a vendored page says describe what a resource has (`described`: "Defines an enum value
    describing the auth type that your function URL uses") that its request sets no value of, each with the ARN format
    of the resource the action is checked on and the member of the record holding the value (`arn`, `member`). It is an
    action
    the reference lists the key on whose operation botocore gives the path of the operations the page says set the
    member, so on the same URL: GetFunctionUrlConfig, which answers with the `AuthType`, and DeleteFunctionUrlConfig.
    ListFunctionUrlConfigs, on every URL of a function, and RemovePermission, on a statement of its policy, are on
    another path, and read none. An operation setting the member at another path than the rest, a path on which none
    answers with the member, or an action on more than one resource type fails the run. Each key a page says is read
    from the stored resource on the operations it names (`recorded`: "For AddTagsToCertificate and RevokeCertificate,
    the value is read from the existing certificate") is there too, with the ARN format of the type it names; one of
    those actions not checked on that type alone fails the run."""
    checked = _request_resources()["operations"]
    formats = _request_resources()["arnFormats"]
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, service in sorted(SERVICES.items()):
        for key, described in sorted(service["described"].items()):
            model = _model(data, service["models"][key])
            operations, shapes = model["operations"], model["shapes"]
            setting = service["request"][key]
            paths = {operations[operation]["http"]["requestUri"] for operation in setting}
            members = set(setting.values())
            if len(paths) != 1 or len(members) != 1 or model["metadata"]["protocol"] not in REST_PROTOCOLS:
                raise ValueError(f"{key} describes a {described} that {', '.join(sorted(setting))} set at no one path "
                                 f"and member: {sorted(paths)}, {sorted(members)}")
            member = next(iter(members))
            there = {operation for operation, spec in operations.items() if spec["http"]["requestUri"] in paths}
            if not any(member in shapes[operations[operation]["output"]["shape"]].get("members", {})
                       for operation in there - set(setting) if "output" in operations[operation]):
                raise ValueError(f"{key} describes a {described}, but no operation reading one answers with its "
                                 f"{member}")
            for operation in sorted(there - set(setting)):
                action = f"{namespace}:{operation}"
                if key not in actions.get(action, ()):
                    continue
                types = checked.get(action, {}).get("types", [])
                if len(types) != 1:
                    raise ValueError(f"{action} takes {key} from the {described} it is on, but is checked on "
                                     f"{types or 'no resource type'}")
                found.setdefault(action, {})[key] = [{"arn": formats[namespace][types[0]], "member": member}]
        for key, held in sorted(service["recorded"].items()):
            for operation in sorted(held["operations"]):
                action = f"{namespace}:{operation}"
                if key not in actions.get(action, ()):
                    continue
                if (types := checked.get(action, {}).get("types", [])) != [held["type"]]:
                    raise ValueError(f"{action} takes {key} from the {held['type']} it is on, but is checked on "
                                     f"{types or 'no resource type'}")
                found.setdefault(action, {})[key] = [{"arn": formats[namespace][held["type"]],
                                                      "member": held["member"]}]
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def member_headers(actions: dict[str, list[str]], data: Path,
                   clients: dict[str, str] | None = None) -> dict[str, dict[str, dict]]:
    """For each action a vendored source gives the header lines of a raw message holding a key's value where its
    members hold none (`headers`), and taking the key: the member carrying the message, as its request carries it, the
    lines, and whether the line's first instance is read, a mailbox, or every one, each an address list. `clients`,
    where given, gains the client each action's message is carried by the request of."""
    found: dict[str, dict[str, dict]] = {}
    for namespace, service in sorted(SERVICES.items()):
        for client, own in sorted(service["byClient"].items()):
            model = _model(data, client)
            protocol = model["metadata"]["protocol"]
            for key, operation, read in sorted(((key, operation, read) for key, by_operation in own["headers"].items()
                                                for operation, read in by_operation.items()),
                                               key=lambda each: each[:2]):
                action = f"{namespace}:{operation}"
                if key not in actions.get(action, ()):
                    continue
                if key in found.get(action, {}):
                    raise ValueError(f"{action} reads {key} from the raw messages of two clients' requests")
                if operation not in model["operations"] or "input" not in model["operations"][operation]:
                    raise ValueError(f"{action} reads {key} from a raw message, but botocore has no request for it")
                shape = model["operations"][operation]["input"]["shape"]
                carried, held = flat_carried(model, shape, read["in"], protocol) if protocol in FLAT_PROTOCOLS \
                    else carried_member(model, shape, read["in"], protocol == "rest-xml")
                if model["shapes"][held].get("type") not in ("blob", "string") or "*" in carried:
                    # A message is one value: a blob or a string, outside any list.
                    raise ValueError(f"{action} reads {key} from a raw message in {read['in']}, which holds none")
                found.setdefault(action, {})[key] = {"in": carried, "names": list(read["names"]),
                                                     "instances": read["instances"]}
                if clients is not None:
                    clients[action] = client
    return found


def _read_in(protocols: dict[str, str | None], read_apis: dict[str, dict[str, set[str]]], action: str, model: dict,
             paths: list[str]) -> None:
    """Records `action` read at `paths` in `model`'s request: in its protocol, the first an action is read in being the
    one `protocols` gives, and each path for the API it is read for, its protocol and API version. An operation a
    vendored source gives the parameters of is read in no protocol botocore names."""
    protocol = model["metadata"].get("protocol")
    protocols.setdefault(action, protocol)
    if protocol:
        for path in paths:
            read_apis.setdefault(action, {}).setdefault(path, set()).add(
                f"{protocol}/{model['metadata']['apiVersion']}")


def _apis_of_protocols(protocols: dict[str, str | None], read_apis: dict[str, dict[str, set[str]]],
                       members: dict[str, dict[str, list[str]]], member_apis: dict[str, dict[str, list[str]]],
                       headers: dict[str, dict[str, dict]]) -> None:
    """For an action read in two protocols (SES's SendEmail, v1's Query form and v2's JSON body), the APIs each member
    is read for (`memberApis`), so a request is read in its own API's protocol and gives a member only where its API
    carries it: no Query parameter added to a v1 request gives a key v2's body carries. A member of such an action read
    for no API fails."""
    for action, read in read_apis.items():
        if len({api.split("/", 1)[0] for apis in read.values() for api in apis}) < 2:
            continue
        for path in {path for paths in members.get(action, {}).values() for path in paths} \
                | {each["in"] for each in headers.get(action, {}).values()}:
            if path not in read:
                raise ValueError(f"{action} is read in {' and '.join(sorted(set(protocols.values())))}, and its "
                                 f"{path} for no API")
            member_apis.setdefault(action, {}).setdefault(path, sorted(read[path]))


def _named_reads(action: str, model: dict, operation: str, paths: list[str]) -> list[tuple[str, str, str]] | None:
    """The member each of `paths` is as the request of `operation` carries it, with its botocore shape and its SDK
    input path (`named_carried`, `_input_path`). An action AWS authorizes the operations of when their request names a
    version, where `operation` is none of them, is read from their requests, where each carries the key in one place:
    `s3:GetObjectVersion`'s `s3:versionid`, the `versionId` of GetObject's and GetObjectAttributes'. None where a path
    is read from no one place."""
    if operation in model["operations"]:
        request = model["operations"][operation]["input"]["shape"]
        return [(*named_carried(model, request, path), _input_path(model, request, path)) for path in paths]
    reads = []
    for path in paths:
        read = {(*named_carried(model, request, path), _input_path(model, request, path))
                for request in (model["operations"][each]["input"]["shape"]
                                for each in versioned_operations(action, model))
                if re.split(r"[.*]", path, maxsplit=1)[0] in model["shapes"][request]["members"]}
        if len({(carried, shape) for carried, shape, _ in read}) != 1:
            return None
        if len(read) != 1:
            raise ValueError(f"{action} carries {path} from more than one input path: {sorted(read)}")
        reads.append(next(iter(read)))
    return reads


def member_separators(members: dict[str, dict[str, list[str]]]) -> dict[str, dict[str, str]]:
    """The separator a request's string member is split on, where AWS documents the member's value as a list in one
    string, by action and member: a vendored page gives it as the `separator` of the member's request paths. Each
    separator must name a member the table reads its key from, so a source naming another is refused."""
    found: dict[str, dict[str, str]] = {}
    for granted in (grant for grants in CONDITION_SOURCES.values() for grant in grants):
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        for entry in document["keys"]:
            for operation, read in entry.get("request", {}).items():
                if "separator" not in read:
                    continue
                action = f"{granted['model']}:{operation}"
                if action not in members:
                    # An operation the table reads no members of (a partial table, as a test's) has no separator to give.
                    continue
                for path in read.get("paths", ()):
                    if path not in members[action].get(entry["key"], []):
                        raise ValueError(f"{action} splits {path} for {entry['key']}, which the table does not read it "
                                         f"from")
                    found.setdefault(action, {})[path] = read["separator"]
    return {action: dict(sorted(read.items())) for action, read in sorted(found.items())}


def default_exception(action: str, key: str, model: dict, unless: dict[str, str]) -> dict[str, str]:
    """The member, and the value of it, with which a request for `action` leaves `key` without the value a page gives it
    where the request has none for it: a GetWebIdentityToken of the `TokenType` JWT_SVID has no `sts:SubjectMode`. The
    request must have the member, and its enumeration the value."""
    shapes = model["shapes"]
    held = shapes[model["operations"][action.split(":", 1)[1]]["input"]["shape"]]["members"].get(unless["member"])
    if held is None or unless["value"] not in shapes[held["shape"]].get("enum", ()):
        raise ValueError(f"a vendored page leaves {key} out of a request whose {unless['member']} is "
                         f"{unless['value']}, which a request for {action} cannot give")
    return {unless["member"]: unless["value"]}


def member_cases(members: dict[str, dict[str, list[str]]],
                 inputs: dict[str, dict[str, str]]) -> dict[str, dict[str, list[dict]]]:
    """For each action, the keys a vendored page gives by what several members of the request hold together (`cases`),
    each with its cases in order: the value of the first that holds is the key's. A case gives, for each member it
    names, as the request carries it, what the member may hold (`when`): `""` where it is left out, `*` for any value,
    `>1` for a whole number above one, a number, or a text, letter case aside; and the value the key takes there
    (`value`). A request having one of the key's members for which no case holds gives the key no one value: the reader
    reads it as each of the two. So only a boolean key has cases (`validate`), and a member the key is not read from,
    which could change the value unseen, fails the run."""
    found: dict[str, dict[str, list[dict]]] = {}
    for action, keys in members.items():
        namespace, operation = action.split(":", 1)
        for key, paths in keys.items():
            cases = SERVICES.get(namespace, NO_SERVICE)["cases"].get(key, {}).get(operation)
            if cases is None:
                continue
            carried = {inputs.get(action, {}).get(path, path): path for path in paths}
            unread = sorted({name for case in cases for name in case["when"]} - set(carried))
            if unread:
                raise ValueError(f"a vendored page gives {key} by {', '.join(unread)} of {action}, which it is not "
                                 f"read from")
            found.setdefault(action, {})[key] = [
                {"when": {carried[name]: accepted for name, accepted in case["when"].items()}, "value": case["value"]}
                for case in cases]
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def _members(actions: dict[str, list[str]], botocore_data: Path | None,
             key_types: dict[str, list[str]] | None = None) -> tuple[dict, str]:
    """The `members`, `memberShapes`, `memberTypes`, `omittedPlaces`, `memberApis`, `protocols`, `callerAccountKeys`,
    `equatedKeys`, `memberDefaults`, `defaultExceptions`, `memberValues`, `memberCases`, `apiValues`, `propertyNames`,
    `memberNames`, `namePrefixes`, `qualifiers`, `sameResourceKeys`, `presentMembers`, `associatedKeys`, `recordKeys`,
    `namedRecordKeys`, `callerUserKeys`, `storedMembers`, `elapsedKeys` and `uploadKeys` sections
    botocore and the vendored pages give, and botocore's provenance. `equatedKeys` gives the global key each key an
    action takes holds the value of (`equated_keys`). `memberApis` gives the APIs a member is read for where another API
    serves the operation too (`available_keys`) or has a member another has not (`apis_carrying`), each its protocol and
    API version.
    `protocols` gives the protocol each action's request is read in: the one of the client whose model gives its
    members. `memberDefaults` gives the value an action's key takes where its request has none for it,
    `defaultExceptions` the member and its value with which a request gives the key none even then, `memberValues`
    the value it takes where its member holds the one given, as the reader reads the member (`member_value`),
    `memberCases` the value it takes by what several members hold together (`member_cases`),
    `apiValues` the value it takes on a request of one API, its protocol and API version, whatever its members hold,
    `propertyNames` the name of the property each of a key's members is, which the key holds in place of the member's
    value where the request carries it (`property_names`),
    `memberNames` the names a key takes of the members of its structure, `namePrefixes` the start of the name a key
    takes, `qualifiers` the type each key holds the qualifier of an ARN of, with the members of each action giving a
    name rather than an ARN (`qualifier_members`), `sameResourceKeys` the keys each part of an operation takes whether
    the operation's parts are checked on the same resource, `presentMembers` the keys holding whether the request has a
    member (`present_members`), `associatedKeys` the keys holding the ARN of what a resource is associated with and
    where, beside a member of the request, each action has it (`associated_reading`), `recordKeys` the keys holding what
    the resource an action is on has (`record_keys`), `namedRecordKeys` the keys holding what the resources its request
    names have (`named_record_keys`), `callerUserKeys` the keys holding who the caller is (`caller_user_keys`),
    `storedMembers` the resource whose stored member each key holds,
    with that member, `elapsedKeys` the keys holding the time since a date of the
    resource's record (`elapsed_keys`), and `uploadKeys` the keys a part or a completion takes from what its upload
    recorded (`upload_keys`)."""
    data, provenance = resolve_botocore_data(botocore_data)
    members, shapes, types, omitted, protocols, inputs, member_apis, read_apis = {}, {}, {}, {}, {}, {}, {}, {}
    associated: dict[str, dict[str, dict]] = {}
    properties: dict[str, dict[str, dict[str, str]]] = {}
    # Each member a key is named by, at the path botocore gives it, and the actions one is read in place of another in.
    named_at: dict[str, dict[str, str]] = {}
    alternated: set[str] = set()
    for namespace, service in SERVICES.items():
        for client in sorted({client for named in service["clients"].values() for client in named}):
            model = _model(data, client)
            read = request_members(namespace, model, actions, client)
            for action, keys in read.items():
                # A key two clients' requests carry is read from the members of each (`memberApis`).
                for key, paths in keys.items():
                    held = members.setdefault(action, {}).setdefault(key, [])
                    held.extend(path for path in paths if path not in held)
            omitted.update(omitted_places(namespace, model, actions, client))
            for action, paths in input_members(namespace, model, actions, client).items():
                for carried, path in paths.items():
                    _input_member(inputs, action, carried, path)
            for action, paths in member_shapes(namespace, model, actions, client).items():
                shapes.setdefault(action, {}).update(paths)
                types.setdefault(action, {}).update({
                    path: "boolean" if path.endswith(GIVEN_STEP) else model["shapes"][shape]["type"]
                    for path, shape in paths.items()})
            for action, keys in read.items():
                _read_in(protocols, read_apis, action, model, [path for paths in keys.values() for path in paths])
                for key, paths in keys.items():
                    by_type = service["request"][key].get(None)
                    if isinstance(by_type, Everywhere) and by_type.entry is not None \
                            and (key_types or {}).get(key) and set(key_types[key]) <= BOOLEAN_KEY_TYPES:
                        # An entry of a map of text, as a log driver's options are, holds the text of a boolean where
                        # the reference types its key as one.
                        types[action].update(dict.fromkeys(paths, "boolean"))
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            if key in service["associated"]:
                model = _model(data, service["models"][key])
                reading = associated_reading(action, key, model)
                if reading is None:
                    continue
                associated.setdefault(action, {})[key] = {part: held for part, held in reading.items()
                                                          if part != "member"}
                if "member" in reading:
                    member = reading["member"]
                    carried, shape = named_carried(model, model["operations"][operation]["input"]["shape"], member)
                    members.setdefault(action, {})[key] = [carried]
                    shapes.setdefault(action, {})[carried] = shape
                    types.setdefault(action, {})[carried] = model["shapes"][shape]["type"]
                    _read_in(protocols, read_apis, action, model, [carried])
                continue
            if page_reads(namespace, key, operation):
                continue
            available = available_keys(data, namespace).get((operation, key)) \
                if namespace in available_sources() else None
            if available is not None:
                members.setdefault(action, {})[key] = [read["member"] for read in available]
                for read in available:
                    model = _model(data, read["model"])
                    shapes.setdefault(action, {})[read["member"]] = read["shape"]
                    types.setdefault(action, {})[read["member"]] = model["shapes"][read["shape"]]["type"]
                    if read["apis"]:
                        member_apis.setdefault(action, {})[read["member"]] = read["apis"]
                    _read_in(protocols, read_apis, action, model, [read["member"]])
                continue
            models = _models(data, namespace)
            attribute = next(((client, read) for client, model in sorted(models.items())
                              if (read := attribute_member(model, operation, key)) is not None), None)
            # The attribute key holds, where a policy AWS gives names the properties so, the name of each property the
            # request sets, as well as the Attribute property's value where the request has one.
            named = next(((client, read) for client, model in sorted(models.items())
                          if (read := property_names(action, keys, model))), None) \
                if key == attribute_source()["key"] else None
            if attribute is not None or named is not None:
                model = models[(attribute or named)[0]]
                read = ([attribute[1]] if attribute is not None else []) \
                    + ([(path, shape) for path, (_, shape) in named[1].items()] if named is not None else [])
                members.setdefault(action, {})[key] = [path for path, _ in read]
                for path, shape in read:
                    shapes.setdefault(action, {})[path] = shape
                    types.setdefault(action, {})[path] = model["shapes"][shape]["type"]
                if named is not None:
                    properties.setdefault(action, {})[key] = {path: name for path, (name, _) in named[1].items()}
                _read_in(protocols, read_apis, action, model, [path for path, _ in read])
                continue
            member = named_member(action, key, models, listed((key_types or {}).get(key)))
            found = (member[0], [member[1]]) if member is not None else shaped_members(action, key, models) \
                or resource_member_paths(action, key, models)
            if found is None and (key in service["request"] or key in service["stored"] or key in service["vpcOf"]):
                # A key a page gives for other operations, which this request names no member of, is not read here;
                # nor is a key a page gives as the VPC of a member (`vpcOf`), read by vpc_of_members.
                continue
            if found is None:
                raise ValueError(f"{action} takes {key}, but its request names no one member "
                                 f"{key.split(':', 1)[1]}")
            model = models[found[0]]
            operation = part_operation(action, model) or operation
            reads = _named_reads(action, model, operation, found[1])
            if reads is None:
                # An action no operation bears the name of is read from the entries of the operations AWS authorizes
                # as it (`operation_entries`), each request its own.
                continue
            protocol = model["metadata"]["protocol"]
            members.setdefault(action, {})[key] = []
            for carried, shape, input_path in reads:
                members[action][key].append(carried)
                named_at.setdefault(action, {})[carried] = input_path
                if carried != input_path:
                    _input_member(inputs, action, carried, input_path)
                if protocol:
                    # An operation a vendored source gives the parameters of has no botocore shape.
                    shapes.setdefault(action, {})[carried] = shape
                    types.setdefault(action, {})[carried] = model["shapes"][shape]["type"]
            _read_in(protocols, read_apis, action, model, members[action][key])
            for path, client in (alternate_members(operation, found[1][0], models) if len(found[1]) == 1
                                 else {}).items():
                model = models[client]
                request = model["operations"][operation]["input"]["shape"]
                alternate, shape = flat_carried(model, request, path, protocol) if protocol in FLAT_PROTOCOLS \
                    else named_carried(model, request, path)
                members[action][key].append(alternate)
                shapes[action][alternate] = shape
                types[action][alternate] = model["shapes"][shape]["type"]
                named_at[action][alternate] = path
                if alternate != path:
                    _input_member(inputs, action, alternate, path)
                alternated.add(action)
    qualifiers: dict[str, dict] = {}
    for action, keys in actions.items():
        service = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)
        for key in keys:
            given = service["qualifiers"].get(key)
            if given is None:
                continue
            model = _model(data, service["models"][key])
            read = qualifier_members(action, given, model)
            shape = model["operations"][action.split(":", 1)[1]]["input"]["shape"]
            members.setdefault(action, {})[key] = read["arns"] + read["names"]
            for path in read["arns"] + read["names"]:
                shapes.setdefault(action, {})[path] = named_carried(model, shape, path)[1]
                types.setdefault(action, {})[path] = model["shapes"][shapes[action][path]]["type"]
            _read_in(protocols, read_apis, action, model, read["arns"] + read["names"])
            entry = qualifiers.setdefault(key, {"type": read["type"], "names": {}})
            if entry["type"] != read["type"]:
                raise ValueError(f"{key} is the qualifier of a {entry['type']} and of a {read['type']}")
            if read["names"]:
                entry["names"][action] = read["names"]
    for action, keys in actions.items():
        keys_of = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)["keysOf"]
        for key in keys:
            if key in keys_of:
                # The key of each pair is read where its key and value are, its variable's name in place of its value.
                members[action][key] = list(members[action][keys_of[key]])
    carriers: dict[str, str] = {}
    headers = member_headers(actions, data, carriers)
    for action, read in headers.items():
        model = _model(data, carriers[action])
        _read_in(protocols, read_apis, action, model, sorted({each["in"] for each in read.values()}))
    _apis_of_protocols(protocols, read_apis, members, member_apis, headers)
    for action in sorted(alternated):
        namespace, operation = action.split(":", 1)
        limited = apis_carrying(operation, named_at[action], _models(data, namespace))
        if limited:
            member_apis.setdefault(action, {}).update(limited)
    caller = sorted({key for keys in actions.values() for key in keys
                     if key in SERVICES.get(key.split(":", 1)[0], NO_SERVICE)["caller"]})
    defaults, exceptions, taken = {}, {}, {}
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            valued = service["values"].get(key)
            if key in service["names"]:
                model = _model(data, service["models"][key])
                held = names_member(action, model, service["names"][key])
                members.setdefault(action, {})[key] = [f"{held}.*()" if held else "*()"]
                if valued is not None:
                    # A name the request has takes the page's value in its place.
                    taken.setdefault(action, {})[key] = {valued["given"]: valued["value"]}
            elif valued is not None and key in members.get(action, {}):
                given = member_value(action, key, valued["given"],
                                     {types.get(action, {}).get(path) for path in members[action][key]})
                taken.setdefault(action, {})[key] = {given: valued["value"]}
            if operation in service["operationValues"].get(key, {}):
                # A key the page gives a value on the operation holds it there, read from no member.
                defaults.setdefault(action, {})[key] = service["operationValues"][key][operation]
                continue
            if operation in service["flags"].get(key, ()) and key in members.get(action, {}):
                # A key a page gives as the AWS CLI flag turning something on is off, `false`, on a request leaving the
                # flag out, where botocore models its member as a boolean that is not boxed (`box`), which the service
                # holds a value of when the request gives none: RunTask's `enableExecuteCommand`, and not
                # UpdateService's, which "you can set ... to null" to keep the value the service was created with.
                model = _model(data, service["models"][key])
                if all(model["shapes"][shapes[action][path]]["type"] == "boolean"
                       and not model["shapes"][shapes[action][path]].get("box") for path in members[action][key]):
                    defaults.setdefault(action, {})[key] = "false"
                continue
            given = service["defaults"].get(key)
            named = REQUEST_KEY_RE.match(key)
            populated = AVAILABLE_KEY_DEFAULTS.get(named["name"], {}) \
                if named is not None and namespace in available_sources() else {}
            if operation in populated.get("operations", ()):
                defaults.setdefault(action, {})[key] = populated["value"]
            if given is None:
                continue
            if operation in given["always"]:
                defaults.setdefault(action, {})[key] = given["alwaysValue"]
            elif given["value"] is not None and key in members.get(action, {}) \
                    and operation in (given["defaultOperations"] or (operation,)):
                # The value the request gives no value for: one whose request carries no member of the key, which the
                # page names, takes none, nor one the page gives the value on other operations than
                # (`defaultOperations`: a CreateDBInstance's `rds:Piops`, and no restore's).
                defaults.setdefault(action, {})[key] = given["value"]
                if given["unless"] is not None:
                    exceptions.setdefault(action, {})[key] = default_exception(
                        action, key, _model(data, service["models"][key]), given["unless"])
    for namespace, service in sorted(SERVICES.items()):
        for key, valued in sorted(service["operationValues"].items()):
            unread = sorted(operation for operation in valued
                            if key not in defaults.get(f"{namespace}:{operation}", {}))
            if unread:
                raise ValueError(f"a vendored page gives {key} a value on {unread}, whose requests no entry of the "
                                 f"table is read for: the Service Reference lists the key on none of their actions")
    api_values: dict[str, dict[str, dict[str, str]]] = {}
    for action, keys in actions.items():
        service = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)
        for key in keys:
            for client, value in sorted(service["apiValues"].get(key, {}).items()):
                # A key a page gives a value on each request of one client's API holds it on a request of that API,
                # its protocol and API version, as `memberApis` names one; the reader takes the value of the API the
                # request is of, so that of an API no request of which is checked as the action is never read.
                metadata = _model(data, client)["metadata"]
                api_values.setdefault(action, {}).setdefault(key, {})[
                    f"{metadata['protocol']}/{metadata['apiVersion']}"] = value
    # An operation a vendored source gives the parameters of is read in no protocol botocore names.
    return {"members": {action: dict(sorted(read.items())) for action, read in sorted(members.items())},
            "memberSeparators": member_separators(members),
            "memberShapes": {action: dict(sorted(read.items())) for action, read in sorted(shapes.items())},
            "memberTypes": {action: dict(sorted(read.items())) for action, read in sorted(types.items())},
            "omittedPlaces": {action: dict(sorted(read.items())) for action, read in sorted(omitted.items())},
            "inputMembers": {action: dict(sorted(read.items())) for action, read in sorted(inputs.items())},
            "memberApis": {action: dict(sorted(read.items())) for action, read in sorted(member_apis.items())},
            "protocols": {action: protocol for action, protocol in sorted(protocols.items()) if protocol},
            "callerAccountKeys": caller,
            "equatedKeys": {key: equals for key, equals in equated_keys().items()
                            if any(key in keys for keys in actions.values())},
            "memberDefaults": {action: dict(sorted(read.items())) for action, read in sorted(defaults.items())},
            "defaultExceptions": {action: dict(sorted(read.items())) for action, read in sorted(exceptions.items())},
            "memberValues": {action: dict(sorted(read.items())) for action, read in sorted(taken.items())},
            "memberCases": member_cases(members, inputs),
            "apiValues": {action: dict(sorted(read.items())) for action, read in sorted(api_values.items())},
            "propertyNames": {action: dict(sorted(read.items())) for action, read in sorted(properties.items())},
            "memberNames": {key: names for namespace in sorted(SERVICES)
                            for key, names in sorted(SERVICES[namespace]["names"].items())
                            if any(key in keys for keys in actions.values())},
            "namePrefixes": {key: prefix for namespace in sorted(SERVICES)
                             for key, prefix in sorted(SERVICES[namespace]["prefixes"].items())
                             if any(key in keys for keys in actions.values())},
            "qualifiers": {key: {"type": entry["type"], "names": dict(sorted(entry["names"].items()))}
                           for key, entry in sorted(qualifiers.items())},
            "sameResourceKeys": {action: same for action, keys in sorted(actions.items())
                                 if (same := sorted(set(keys) & set(SERVICES.get(action.split(":", 1)[0],
                                                                                 NO_SERVICE)["same"])))},
            "presentMembers": present_members(actions, data),
            "vpcOf": vpc_of_members(actions, data),
            "namedRecordKeys": named_record_keys(actions, data),
            "callerUserKeys": caller_user_keys(actions, data),
            "associatedKeys": {action: dict(sorted(keys.items())) for action, keys in sorted(associated.items())},
            "recordKeys": dict(sorted({**record_keys(actions, data),
                                       **{action: keys for namespace in available_sources()
                                          for action, keys in held_keys(namespace, data).items()}}.items())),
            "storedMembers": {key: dict(entry) for namespace in sorted(SERVICES)
                              for key, entry in sorted(SERVICES[namespace]["storedMembers"].items())
                              if any(key in keys for keys in actions.values())},
            "elapsedKeys": elapsed_keys(actions, data),
            "uploadKeys": upload_keys(members, actions, data),
            "entryLists": entry_lists(members, data, key_types),
            "nestedEntries": nested_entries(members, key_types, protocols),
            "addressForms": {key: form for namespace in sorted(SERVICES)
                             for key, form in sorted(SERVICES[namespace]["forms"].items())
                             if any(key in keys for keys in actions.values())},
            "memberHeaders": headers, "keyValues": key_values(actions, data),
            "operationActions": operation_actions(actions),
            "pseudoActions": pseudo_actions()}, provenance


# A failure an entry's code is documented with that refuses the entry to its caller: PutEvents' "AccessDeniedException
# You do not have sufficient access to perform this action." and "NotAuthorizedForSourceException You do not have
# permissions to publish events with this source onto this event bus." (`PutEventsResultEntry`'s `ErrorCode`).
ENTRY_REFUSED_RE = re.compile(r"\bAccessDenied|\bNotAuthorized|\bnot authorized\b|\bdo not have permissions?\b",
                              re.I)
# A member read from a field of each structure of a top-level list: `Entries.*.Source`.
ENTRY_FIELD_RE = re.compile(r"^(?P<list>[A-Za-z][A-Za-z0-9]*)\.\*\.")


def entry_lists(members: dict[str, dict[str, list[str]]], data: Path,
                key_types: dict[str, list[str]] | None = None) -> dict[str, str]:
    """The list of an action's request whose entries AWS authorizes one by one, so a key read from a field of each
    entry holds that entry's value alone and each entry is checked with its own: the one top-level list of structures
    the action's keys are read from fields of (`Entries.*.Source`), where the operation's response gives each entry's
    failure with a code its documentation names a refusal in (`ENTRY_REFUSED_RE`; PutEvents' `Entries[].ErrorCode`),
    or where a key the reference types as one value (`key_types`, no `ArrayOf` type: `listed` false) is read from a
    field of each entry. The IAM User Guide: "Single-valued condition context keys have at most one value in the
    request context", and "Condition keys with the ArrayOf data type prefix are multivalued condition keys", so such a
    key is checked once for each entry (RegisterTaskDefinition's `ecs:privileged`, from
    `containerDefinitions.*.privileged`), but for one that asks whether any entry gives a member (`GIVEN_STEP`), which has
    one answer for the request. None for an action whose list's fields are one key's several values alone
    (CodeBuild's `secondaryArtifacts.*.location`, a list of values in the reference), nor for one whose single-valued
    keys are read from the entries of two lists (CreateEndpointConfig's variants and shadow variants), which the
    evaluator compares each value of on its own. Refused where two clients of the action give it different lists."""
    found: dict[str, str] = {}
    for action, keys in sorted(members.items()):
        namespace, operation = action.split(":", 1)
        lists = {matched.group("list") for paths in keys.values() for path in paths
                 if (matched := ENTRY_FIELD_RE.match(path))}
        if not lists:
            continue
        single = {matched.group("list") for key, paths in keys.items()
                  if (key_types or {}).get(key) and not listed(key_types[key])
                  for path in paths if not path.endswith(GIVEN_STEP) and (matched := ENTRY_FIELD_RE.match(path))}
        if len(single) > 1:
            continue
        for model in _models(data, namespace).values():
            spec = model["operations"].get(operation, {})
            if "input" not in spec or not single and "output" not in spec:
                continue
            shapes = model["shapes"]
            request = shapes[spec["input"]["shape"]].get("members", {})
            entries = sorted(name for name in lists if name in request and _structures(shapes, request[name]["shape"]))
            if single:
                entries = sorted(single & set(entries))
            elif len(entries) != 1 or not _entries_refused(shapes, spec["output"]["shape"]):
                continue
            if len(entries) != 1:
                continue
            if found.setdefault(action, entries[0]) != entries[0]:
                raise ValueError(f"{action} authorizes the entries of {found[action]} and of {entries[0]} one by one")
    return found


def nested_entries(members: dict[str, dict[str, list[str]]], key_types: dict[str, list[str]] | None = None,
                   protocols: dict[str, str | None] | None = None) -> dict[str, list[str]]:
    """What an action's request holds that its single-valued keys are read from fields of, one thing beside another,
    where a structure of the request and not its top level (`entry_lists`) holds the lists of them: the entries of each
    list, `*`, and each structure that stands beside those lists (`_beside`). Of an AWS Batch job definition these are
    `containerProperties`, the pod of `eksProperties` and each of its containers, and each task, node range and container.
    A key of one value has "at most one value in the request context", so such a request is checked once for each of the
    innermost it holds, with its own values and those of what is around it. A request in a flat form (`protocols`) is
    checked once, its key holding every value: the replicas of each node group of a CreateReplicationGroup, which makes
    one replication group of them."""
    found: dict[str, list[str]] = {}
    for action, keys in sorted(members.items()):
        if (protocols or {}).get(action) in FLAT_PROTOCOLS:
            continue
        paths = {path for key, read in keys.items() if (key_types or {}).get(key) and not listed(key_types[key])
                 for path in read if "#" not in path and "[" not in path}
        lists = {path[:step.start()] for path in paths for step in re.finditer(r"\.\*(?=\.)", path)}
        if lists and all("." in one.split(".*", 1)[0] for one in lists):
            found[action] = sorted({f"{one}.*" for one in lists} | {_beside(path, lists) for path in paths} - {None})
    return found


def _beside(path: str, lists: set[str]) -> str | None:
    """The structure that the member at a path is one of, where it is no entry of one of the lists: the one holding a
    list, whose other members are around that list's entries (`eksProperties.podProperties`, of its
    `securityContext.runAsUser`), and else the outermost that has no list in it (`containerProperties`). None for a
    member of the request itself or of an entry."""
    holders = {one.rpartition(".")[0] for one in lists}
    steps = path.removesuffix(".*").split(".")
    for end in range(1, len(steps)):
        place, member = ".".join(steps[:end]), ".".join(steps[:end + 1])
        if place in lists:
            continue
        if place in holders and member not in lists or not any(one.startswith(f"{place}.") for one in lists):
            return None if steps[end - 1] == "*" else place
    return None


def _structures(shapes: dict, shape: str) -> bool:
    """Whether a shape is a list of structures."""
    return shapes[shape].get("type") == "list" and shapes[shapes[shape]["member"]["shape"]].get("type") == "structure"


def _entries_refused(shapes: dict, output: str) -> bool:
    """Whether a response gives a list of structures each with a code a refusal is documented in (`ENTRY_REFUSED_RE`):
    the member's or its shape's documentation, or one of its shape's values."""
    for ref in shapes[output].get("members", {}).values():
        if not _structures(shapes, ref["shape"]):
            continue
        entry = shapes[shapes[ref["shape"]]["member"]["shape"]]
        for name, member in entry.get("members", {}).items():
            shape = shapes[member["shape"]]
            documented = " ".join([member.get("documentation") or "", shape.get("documentation") or "",
                                   *shape.get("enum", [])])
            if "code" in name.lower() and ENTRY_REFUSED_RE.search(documented):
                return True
    return False


def member_value(action: str, key: str, given: str, member_types: set[str | None]) -> str:
    """The value a vendored page gives a key's member (`given`), as the reader reads the member: a boolean's `True` or
    `False` as `true` or `false`, as JSON spells it; any other member's as the page gives it. A page giving a boolean
    member another value is refused."""
    if member_types != {"boolean"}:
        return given
    if given.lower() not in ("true", "false"):
        raise ValueError(f"{action} reads {key} where its boolean member is {given!r}, which is no boolean")
    return given.lower()


def elapsed_keys(actions: dict[str, list[str]], data: Path) -> dict[str, dict]:
    """Each key a vendored page gives the time since a date of the resource's record (`since`) that an action takes:
    the actions taking it, the unit and rounding the page gives, its formulas as the page gives them, each the member
    of the record it counts from and the keys it is for, and what `elapsed_record` reads in the botocore model of the
    page's SDK client."""
    found = {}
    for namespace, service in sorted(SERVICES.items()):
        for key, given in sorted(service["since"].items()):
            taking = sorted(action for action, keys in actions.items() if key in keys)
            if taking:
                formulas = [{name: value for name, value in formula.items() if name != "sentence"}
                            for formula in given["since"]]
                found[key] = {"actions": taking, "unit": given["unit"], "rounding": given["rounding"],
                              "formulas": formulas,
                              **elapsed_record(key, formulas, given["tracked"],
                                               _model(data, service["models"][key]))}
    return found


# ---------------------------------------------------------------------------------------------------------------------
# What AWS answers where neither botocore nor a vendored page says it: a part or a completion of a multipart upload
# sends no encryption header, its API reference saying only that "you only need to specify the server-side encryption
# parameters in the initial Initiate Multipart request", and no page says how a policy on the encryption keys reads
# one. AWS was measured reading them as the upload recorded them at its creation, and answering a part naming an
# upload it does not hold NoSuchUpload, before the policy. Each entry is AWS's answer to a probe run against AWS and
# published with its results in a Floci pull request, linked: the upload's creating operation, the keys read from it,
# the error a part naming no upload is answered before the policy (None where that was not measured), and the
# evidence. An entry is refused without a link, for an operation or an error botocore does not model, for a key the
# upload's creation does not read from its request or the Service Reference does not list on the action the operation
# is authorized as, and for a key the operation's own request gives, which the table then reads (`upload_keys`).
# ---------------------------------------------------------------------------------------------------------------------
_UPLOAD_ENCRYPTION_PROBE = "https://github.com/floci-io/floci/pull/7050"
_UPLOAD_ENCRYPTION_KEYS = ("s3:x-amz-server-side-encryption", "s3:x-amz-server-side-encryption-aws-kms-key-id")
MEASURED_UPLOAD_KEYS: dict[tuple[str, str], tuple[str, tuple[str, ...], str | None, str]] = {
    ("s3", "UploadPart"): (
        "CreateMultipartUpload", _UPLOAD_ENCRYPTION_KEYS, "NoSuchUpload",
        f"measured on AWS in us-east-1 on 2026-10-30 and published in {_UPLOAD_ENCRYPTION_PROBE}: under a bucket "
        "policy denying s3:PutObject unless s3:x-amz-server-side-encryption is aws:kms and "
        "s3:x-amz-server-side-encryption-aws-kms-key-id, if it exists, the bucket's key, a part of an upload opened "
        "with aws:kms and that key was admitted, one of an upload opened before the policy with AES256 was refused, "
        "and one naming an unknown upload was answered NoSuchUpload"),
    ("s3", "CompleteMultipartUpload"): (
        "CreateMultipartUpload", _UPLOAD_ENCRYPTION_KEYS, None,
        f"measured on AWS in us-east-1 on 2026-10-30 and published in {_UPLOAD_ENCRYPTION_PROBE}: under the same "
        "bucket policy, an aws s3 cp of 20 MB with --sse aws:kms and the bucket's key was admitted in 3 parts, its "
        "completion included, and the object stands under that key"),
}


def upload_keys(members: dict[str, dict[str, list[str]]], actions: dict[str, list[str]], data: Path,
                measured: dict[tuple[str, str], tuple[str, tuple[str, ...], str | None, str]] | None = None
                ) -> dict[str, dict]:
    """Each operation `measured` (`MEASURED_UPLOAD_KEYS`, unless given) gives the keys its upload recorded: the upload's
    creating operation, the action the operation is checked as that takes them, the keys read from what it recorded, and
    the error a request naming an upload not held is answered before the policy, where measured. The keys are the ones
    its creation reads from its request (`members`) and the Service Reference lists on the action the operation is
    authorized as (`actions`, `authorized_as`), and ones its own request does not give; the operations and the error are
    botocore's."""
    found: dict[str, dict] = {}
    for (namespace, operation), (upload, keys, not_held, evidence) in sorted(
            (MEASURED_UPLOAD_KEYS if measured is None else measured).items()):
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} with no link to its evidence")
        models = _models(data, namespace)
        model = next((model for model in models.values() if operation in model.get("operations", {})), None)
        if model is None or upload not in model["operations"]:
            raise ValueError(f"MEASURED_UPLOAD_KEYS gives {namespace}:{operation} the upload of {upload}, which "
                             f"botocore's {namespace} model does not give both of")
        if not_held is not None and not model["shapes"].get(not_held, {}).get("exception"):
            raise ValueError(f"MEASURED_UPLOAD_KEYS answers {operation} {not_held}, an error botocore's "
                             f"{namespace} model does not give")
        action = authorized_as().get(namespace, {}).get(operation, f"{namespace}:{operation}")
        created, own = members.get(f"{namespace}:{upload}", {}), members.get(f"{namespace}:{operation}", {})
        for key in keys:
            if key not in created or key not in actions.get(action, []):
                raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} {key} from its upload, which {upload}'s "
                                 f"request does not give or the Service Reference does not list on {action}")
            if key in own:
                raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} {key} from its upload, which its own "
                                 f"request gives: take it from the table")
        found[f"{namespace}:{operation}"] = {"upload": f"{namespace}:{upload}", "action": action, "keys": sorted(keys),
                                             **({"notHeld": not_held} if not_held is not None else {})}
    return found


# What botocore documents of the record's members: the one absent while the resource has not been used since tracking
# started, and the one holding the date the resource was created.
UNUSED_ABSENT_RE = re.compile(r"\bAbsent if the [\w ]+ has not been used since\b")
CREATED_RE = re.compile(r"^<p>The date and time when the [\w ]+ was created\.</p>$")


def elapsed_record(key: str, formulas: list[dict], tracked: dict, model: dict) -> dict:
    """The record a key's formulas read (`formulas`), in botocore's model: the output of the one operation holding
    each member they name as a timestamp (`record`), the member holding the date the resource was created, which the
    formulas for a resource not used since tracking started compare with the date they name (`created`), and the keys
    each operation the usage page lists records its use for (`recordedBy`). The formula for a used resource must count
    from the member botocore documents as absent while it is unused; the page's operations must be the values of an
    enumeration of the record; and each must name in its output, in the shape the record's request names its resource
    in, one key, or two where the page says it records its use for both of the two it uses."""
    shapes = model["shapes"]
    used = [formula for formula in formulas if formula["used"]]
    unused = sorted(formula.get("created", "") for formula in formulas if not formula["used"])
    if len(used) != 1 or unused != ["before", "on or after"] \
            or len({formula["than"] for formula in formulas if not formula["used"]}) != 1:
        raise ValueError(f"{key}'s formulas are not one for a resource used since tracking started and one for each "
                         f"side of the date tracking started of one that was not")
    members = sorted({formula["member"] for formula in formulas} | {formula["than"] for formula in formulas
                                                                     if "than" in formula})
    records = [name for name, operation in sorted(model["operations"].items())
               if all(_member_spec(model, operation.get("output", {}).get("shape"), member) is not None
                      and shapes[_member_spec(model, operation["output"]["shape"], member)["shape"]]["type"]
                      == "timestamp" for member in members)]
    if len(records) != 1:
        raise ValueError(f"{len(records)} operations give {', '.join(members)} as timestamps, not one")
    record = model["operations"][records[0]]
    output = record["output"]["shape"]
    if not UNUSED_ABSENT_RE.search(_member_spec(model, output, used[0]["member"]).get("documentation", "")):
        raise ValueError(f"{records[0]} does not document {used[0]['member']} as absent while the resource is unused")
    created = [member for member, spec in shapes[output]["members"].items()
               if CREATED_RE.match(spec.get("documentation", "")) and shapes[spec["shape"]]["type"] == "timestamp"]
    if len(created) != 1:
        raise ValueError(f"{records[0]} documents {len(created)} members as when the resource was created, not one")
    if sorted(tracked["operations"]) not in [sorted(shape["enum"]) for shape in _reached(model, output)
                                             if "enum" in shape]:
        raise ValueError(f"{records[0]} names no enumeration of the operations the usage page tracks")
    request = shapes[record["input"]["shape"]]
    named = [request["members"][member]["shape"] for member in request.get("required", [])]
    if len(named) != 1:
        raise ValueError(f"{records[0]}'s request names no one resource")
    recorded_by = {}
    for operation in tracked["operations"]:
        if operation not in model["operations"]:
            raise ValueError(f"the usage page tracks {operation}, which botocore does not model")
        result = shapes[model["operations"][operation]["output"]["shape"]]
        keys = sorted(member for member, spec in result.get("members", {}).items() if spec["shape"] == named[0])
        if len(keys) != (2 if operation in tracked["twoKeys"] else 1):
            raise ValueError(f"{operation}'s output names {len(keys)} keys in {named[0]}, not the "
                             f"{'two' if operation in tracked['twoKeys'] else 'one'} the usage page records its use "
                             f"for")
        recorded_by[operation] = keys
    return {"record": records[0], "created": created[0], "recordedBy": recorded_by}


def _member_spec(model: dict, shape: str | None, member: str) -> dict | None:
    """The botocore member spec of the dotted `member` of the structure `shape`, or None where it has no such member."""
    spec = None
    for part in member.split("."):
        spec = model["shapes"].get(shape, {}).get("members", {}).get(part) if shape else None
        if spec is None:
            return None
        shape = spec["shape"]
    return spec


def _reached(model: dict, shape: str, seen: frozenset = frozenset()) -> list[dict]:
    """Each shape the structure `shape` holds, at any depth, itself included."""
    if shape in seen:
        return []
    found = [model["shapes"][shape]]
    for spec in model["shapes"][shape].get("members", {}).values():
        found += _reached(model, spec["shape"], seen | {shape})
    return found


def names_member(action: str, model: dict, names: list[str]) -> str:
    """The member of the request of `action` holding every member `names` gives, as its request carries it: one
    structure of its request's own members, or none (`""`) where the request holds them itself, as EKS's CreateCluster
    holds the `kubeApiServerConfig` that `eks:kubeApiServerConfig` is whether it has."""
    shape = model["operations"][action.split(":", 1)[1]]["input"]["shape"]
    if set(names) <= set(model["shapes"][shape]["members"]):
        return ""
    found = [member for member, spec in model["shapes"][shape]["members"].items()
             if set(names) <= set(model["shapes"][spec["shape"]].get("members", {}))]
    if len(found) != 1:
        raise ValueError(f"{action}'s request has {len(found)} members holding {', '.join(names)}, not one")
    return carried_member(model, shape, found[0], model["metadata"]["protocol"] == "rest-xml")[0]


def pseudo_actions() -> dict[str, dict]:
    """What each action's request holds that a vendored page says is an action of its own (`pseudoActions`)."""
    return json.loads(fetch_swf_conditions.OUTPUT.read_text(encoding="utf-8"))["pseudoActions"]


def operation_actions(actions: dict[str, list[str]]) -> dict[str, str]:
    """The action each operation a vendored source of parameters (`PARAMETER_SOURCES`) gives is authorized as, where
    the source names one: MWAA's `CheckAuthorization`, `airflow:AccessAirflowResource`."""
    found = {}
    for namespace, granted in sorted(PARAMETER_SOURCES.items()):
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        if "action" in document:
            if document["action"] not in actions:
                raise ValueError(f"{granted['source'].name} names {document['action']}, which takes no key")
            found[f"{namespace}:{document['operation']}"] = document["action"]
    return found


# A row of the Service Authorization Reference that leaves a key's values to a request's member: "For possible values
# refer to the engine parameter in CreateDBInstance API", of `rds:DatabaseEngine`.
REFERRED_VALUES_RE = re.compile(r"\b[Ff]or possible values,? refer to the (?P<member>[A-Za-z]+) parameter in (?:the )?"
                                r"(?P<operation>[A-Z][A-Za-z0-9]+) API\b")
# The values botocore's documentation of a member lists, each as code, after the last words that say so.
VALID_VALUES_RE = re.compile(r"\bValid [Vv]alues?:(?P<values>(?:(?!\bValid [Vv]alues?:).)*)$", re.S)
CODE_RE = re.compile(r"<code>\s*([^<]+?)\s*</code>")


def referred_values(key: str, named: re.Match[str], models: dict[str, dict]) -> list[str]:
    """The values `key` has where its row names the member of a request that takes them (`REFERRED_VALUES_RE`), as
    botocore's `models`, every one with the operation, list them: RDS's `aurora-mysql` and on, and the `docdb` and
    `neptune` of the two services whose requests are RDS's."""
    found: list[str] = []
    for client, model in sorted(models.items()):
        operation = model["operations"].get(named["operation"])
        if operation is None:
            continue
        members = model["shapes"][operation["input"]["shape"]]["members"]
        spec = next((given for name, given in members.items() if name.lower() == named["member"].lower()), {})
        listed = VALID_VALUES_RE.search(spec.get("documentation", ""))
        values = CODE_RE.findall(listed["values"]) if listed else []
        if not values:
            raise ValueError(f"{client} lists no values of the {named['member']} of {named['operation']}, which the row "
                             f"of {key} refers to")
        found.extend(value for value in values if value not in found)
    if not found:
        raise ValueError(f"no model has {named['operation']}, which the row of {key} refers to")
    return found


def key_values(actions: dict[str, list[str]], data: Path) -> dict[str, list[str]]:
    """The values each key supports, where the vendored source of its operation's parameters (`PARAMETER_SOURCES`)
    lists them, as it gives them: the MWAA user guide's `DAG`, `Connection` and on for `airflow:ResourceType`. And
    those of the member of a request its vendored row names (`referred_values`), or its vendored entry lists
    (`spelledAs`): the protocols of a load balancer's listener, which the Classic API reads in any letter case."""
    taken = {key for keys in actions.values() for key in keys}
    found = {}
    for granted in PARAMETER_SOURCES.values():
        for entry in json.loads(granted["source"].read_text(encoding="utf-8"))["keys"]:
            if "values" in entry:
                if entry["key"] not in taken:
                    raise ValueError(f"{granted['source'].name} gives {entry['key']} values, but no action takes it")
                found[entry["key"]] = entry["values"]
    for namespace, grants in CONDITION_SOURCES.items():
        for granted in grants:
            for entry in json.loads(granted["source"].read_text(encoding="utf-8")).get("keys", []):
                if "spelledAs" in entry and entry["key"] in taken:
                    found[entry["key"]] = entry["spelledAs"]
                named = REFERRED_VALUES_RE.search(entry.get("row") or "")
                if named is not None and entry["key"] in taken:
                    found[entry["key"]] = referred_values(entry["key"], named, _models(data, namespace))
    return dict(sorted(found.items()))


def verify_condition_sources() -> list[str]:
    """Where a vendored page (`CONDITION_SOURCES`, `PARAMETER_SOURCES`, `ATTRIBUTE_KEY_SOURCE`,
    `AVAILABLE_KEY_FETCHERS`, `EQUATED_KEY_FETCHERS`) no longer says what its file does: online."""
    problems = []
    for granted in [*(grant for grants in CONDITION_SOURCES.values() for grant in grants),
                    *PARAMETER_SOURCES.values(), {"source": ATTRIBUTE_KEY_SOURCE, "fetcher": fetch_ec2_attribute_key},
                    *({"source": fetcher.OUTPUT, "fetcher": fetcher} for fetcher in AVAILABLE_KEY_FETCHERS)]:
        fetcher = granted["fetcher"]
        # A fetcher reading several pages names them all, in the order its `stale` takes them, and one fetching them
        # itself gives them in that order (`fetch_all`): RDS's reads the code of each operation botocore gives a
        # source member, beside its pages.
        urls = fetcher.PAGES if hasattr(fetcher, "PAGES") else (fetcher.PAGE,)
        try:
            pages = list(fetcher.fetch_all()) if hasattr(fetcher, "fetch_all") \
                else [fetcher.fetch_url(page_url) for page_url in urls]
        except OSError as e:
            problems.append(f"could not read {', '.join(urls)} ({e})")
            continue
        if fetcher.stale(json.loads(granted["source"].read_text(encoding="utf-8")), *pages):
            problems.append(f"{granted['source'].relative_to(REPO_ROOT)} no longer says what {', '.join(urls)} does: "
                            f"run {granted['source'].relative_to(REPO_ROOT).parent.parent}/"
                            f"{fetcher.__name__}.py and then make request-condition-keys-sync")
    for fetcher in EQUATED_KEY_FETCHERS:
        # A fetcher reading every page a guide's table of contents lists reads them as it does.
        try:
            changed = fetcher.stale(json.loads(fetcher.OUTPUT.read_text(encoding="utf-8")), *fetcher.fetch_all())
        except OSError as e:
            problems.append(f"could not read {fetcher.TOC_PAGE} and the pages it lists ({e})")
            continue
        if changed:
            problems.append(f"{fetcher.OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages "
                            f"{fetcher.TOC_PAGE} lists do: run {fetcher.OUTPUT.relative_to(REPO_ROOT).parent.parent}/"
                            f"{fetcher.__name__}.py and then make request-condition-keys-sync")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: members must match the pinned botocore")
    parser.add_argument("--verify", action="store_true", help="online: actions must match the Service Reference")
    parser.add_argument("--source-dir", type=Path, help="read saved <namespace>.json Service Reference files")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)

    if args.check or args.verify:
        document = json.loads(OUTPUT.read_text(encoding="utf-8"))
        problems = validate(document)
        if args.check and not problems:
            try:
                sections, provenance = _members(document["actions"], args.botocore_data, document.get("keyTypes"))
                sections["arnKeyResources"] = arn_key_resources(sections["members"], document.get("keyTypes", {}))
                sections["sourceMembers"] = source_members(document["actions"], sections["members"])
            except ValueError as e:
                sections, provenance = {}, ""
                problems.append(str(e))
            for section, expected in sections.items():
                if document.get(section) != expected:
                    problems.append(f"{section} differ from {provenance}")
        if args.verify:
            actions, key_types, key_kinds, action_rows = _actions(args.source_dir, args.botocore_data)
            if document.get("actions") != actions:
                problems.append("actions differ from the AWS Service Reference")
            if document.get("keyTypes") != key_types:
                problems.append("keyTypes differ from the AWS Service Reference")
            if document.get("keyResourceTypes") != key_kinds:
                problems.append("keyResourceTypes differ from the AWS Service Reference")
            if document.get("actionResourceTypes") != action_rows:
                problems.append("actionResourceTypes differ from the AWS Service Reference")
        if args.verify:
            problems += verify_condition_sources()
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    actions, key_types, key_kinds, action_rows = _actions(args.source_dir, args.botocore_data)
    sections, provenance = _members(actions, args.botocore_data, key_types)
    sections["arnKeyResources"] = arn_key_resources(sections["members"], key_types)
    sections["sourceMembers"] = source_members(actions, sections["members"])
    document = {"_source": {"generator": "tools/aws/regen_request_condition_keys.py", "reference": REFERENCE,
                            "botocore": provenance,
                            "note": "make request-condition-keys-check re-derives members, their SDK input paths, shapes and "
                                    "protocols from botocore; make request-condition-keys-verify checks actions "
                                    "against AWS."},
                "actions": actions, "keyTypes": key_types, "keyResourceTypes": key_kinds,
                "actionResourceTypes": action_rows, **sections}
    problems = validate(document)
    if problems:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {OUTPUT.name} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(http_fetch.run_main(main))
