# Bedrock AgentCore

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/runtimes/...`

Emulates the Amazon Bedrock AgentCore **control plane** (`bedrock-agentcore-control`)
as a stateful local registry across runtimes, endpoints, gateways, memories, browser/code-interpreter
resources, credential providers, gateway rules, and resource policies. No real agent execution:
runtimes reach `READY` immediately and hold metadata only. See
[the design note](../design/bedrock-agentcore.md) for scope and protocol details.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateAgentRuntime` | Register an agent runtime; returns an id, versioned ARN, and workload identity |
| `ListAgentRuntimes` | List runtimes (paginated) |
| `GetAgentRuntime` | Get a runtime, optionally a specific `version` |
| `UpdateAgentRuntime` | Update a runtime; appends a new immutable version |
| `ListAgentRuntimeVersions` | List a runtime's versions (paginated) |
| `DeleteAgentRuntime` | Delete a runtime |
| `CreateAgentRuntimeEndpoint` | Creates a named runtime endpoint targeting an agent runtime version |
| `GetAgentRuntimeEndpoint` | Returns a runtime endpoint |
| `UpdateAgentRuntimeEndpoint` | Updates the target version or description of a runtime endpoint |
| `DeleteAgentRuntimeEndpoint` | Deletes a runtime endpoint |
| `ListAgentRuntimeEndpoints` | Lists runtime endpoints for an agent runtime |
| `CreateWorkloadIdentity` | Creates a workload identity |
| `GetWorkloadIdentity` | Returns a workload identity |
| `UpdateWorkloadIdentity` | Updates a workload identity |
| `DeleteWorkloadIdentity` | Deletes a workload identity |
| `ListWorkloadIdentities` | Lists workload identities |
| `CreateApiKeyCredentialProvider` | Creates an API key credential provider |
| `GetApiKeyCredentialProvider` | Returns an API key credential provider |
| `ListApiKeyCredentialProviders` | Lists API key credential providers |
| `UpdateApiKeyCredentialProvider` | Updates an API key credential provider |
| `DeleteApiKeyCredentialProvider` | Deletes an API key credential provider |
| `CreateOauth2CredentialProvider` | Creates an OAuth2 credential provider |
| `GetOauth2CredentialProvider` | Returns an OAuth2 credential provider |
| `ListOauth2CredentialProviders` | Lists OAuth2 credential providers |
| `UpdateOauth2CredentialProvider` | Updates an OAuth2 credential provider |
| `DeleteOauth2CredentialProvider` | Deletes an OAuth2 credential provider |
| `CreateGateway` | Creates a gateway |
| `GetGateway` | Returns a gateway |
| `UpdateGateway` | Updates a gateway |
| `DeleteGateway` | Deletes a gateway |
| `ListGateways` | Lists gateways |
| `CreateGatewayTarget` | Creates a target on a gateway |
| `GetGatewayTarget` | Returns a gateway target |
| `UpdateGatewayTarget` | Updates a gateway target |
| `DeleteGatewayTarget` | Deletes a gateway target |
| `ListGatewayTargets` | Lists targets on a gateway |
| `CreateMemory` | Creates a memory resource |
| `GetMemory` | Returns a memory resource |
| `UpdateMemory` | Updates a memory resource |
| `DeleteMemory` | Deletes a memory resource |
| `ListMemories` | Lists memory resources |
| `CreateEvent` | Appends an event to a memory. `sessionId` is optional and generated when omitted |
| `ListEvents` | Lists a session's events, newest first. `POST` to the session path, not `GET` |
| `GetEvent` | Returns one event |
| `DeleteEvent` | Deletes one event and echoes its id |
| `CreateBrowser` | Creates a custom browser |
| `GetCodeInterpreter` | Returns a custom or system code interpreter |
| `DeleteCodeInterpreter` | Deletes a custom code interpreter |
| `ListCodeInterpreters` | Lists custom and system code interpreters |
| `CreateCodeInterpreter` | Creates a custom code interpreter |
| `CreateBrowserProfile` | Creates a browser profile |
| `ListBrowserProfiles` | Lists browser profiles |
| `DeleteBrowserProfile` | Deletes a browser profile |
| `GetBrowserProfile` | Returns a browser profile |
| `GetBrowser` | Returns a custom or system browser |
| `DeleteBrowser` | Deletes a custom browser |
| `ListBrowsers` | Lists custom and system browsers |
| `CreateGatewayRule` | Creates a gateway rule |
| `GetGatewayRule` | Returns a gateway rule |
| `ListGatewayRules` | Lists rules on a gateway |
| `UpdateGatewayRule` | Updates a gateway rule |
| `DeleteGatewayRule` | Deletes a gateway rule |
| `GetResourcePolicy` | Returns the policy attached to an AgentCore resource |
| `PutResourcePolicy` | Creates or replaces a policy on an AgentCore resource |
| `DeleteResourcePolicy` | Deletes the policy attached to an AgentCore resource |
| `CreateHarness` | Creates a harness at version 1, filling in AWS's defaults; see [Harnesses](#harnesses) |
| `ListHarnesses` | Lists harnesses (paginated) |
| `GetHarness` | Returns a harness, optionally at a specific `harnessVersion` |
| `UpdateHarness` | Updates a harness; appends a new immutable version |
| `DeleteHarness` | Deletes a harness |
| `ListHarnessVersions` | Lists a harness's versions, newest first (paginated) |
<!-- floci:actions:end -->

A `DEFAULT` endpoint is created automatically with each runtime, and each runtime
is associated with an auto-created, resolvable workload identity.

With IAM enforcement on, a call on an API key or OAuth2 credential provider or on a workload identity is checked on the
ARN of the one its `name` gives and on what it is kept in, `token-vault/default` or
`workload-identity-directory/default`: a policy has to allow both, as
[AWS's policies for one credential provider](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/scope-credential-provider-access.html)
do.

Responses use `runtime/<agentRuntimeId>` and `runtime/<agentRuntimeId>/runtime-endpoint/<name>`,
and requests take those forms alone, the ones AgentCore's ARN formats give: the
`agent/<uuid>:<version>` and `agentEndpoint/<uuid>` ARNs Floci wrote before name no AWS
resource, so the tag routes refuse them
with `ValidationException` and, with runtime existence validation enabled, an invocation of an
`agent/` ARN is `ResourceNotFoundException`. A CloudFormation stack that holds an
`agentEndpoint/<uuid>` physical id still updates and deletes that endpoint.
With runtime existence validation enabled, a harness runtime ARN is valid while its harness remains
registered; unknown and deleted runtime ARNs return `ResourceNotFoundException`.

Runtimes, runtime endpoints, gateways, memories, harnesses, custom browsers, browser profiles, custom
code interpreters and credential providers take tags through `/tags/{resourceArn}`. AWS's own
`aws.browser.v1` and `aws.codeinterpreter.v1` take none.

A credential provider's own ARN is one of `acps`. The tag calls name it by its `bedrock-agentcore` ARN
(`token-vault/default/apikeycredentialprovider/<name>`), the only service whose ARNs they take.
No API key or client secret is stored: the secret ARN of a `MANAGED` provider names no secret in
Secrets Manager, and an `EXTERNAL` one is not read.

## Gateways

A gateway and its targets are stored with the configuration a request gives and are `READY` at once.
Floci routes no MCP or HTTP traffic through them and applies none of their authorizers,
interceptors, policy engines or rules.

- `name`, `authorizerType` and `roleArn` are required, and `authorizerConfiguration` for `CUSTOM_JWT`.
  A second gateway of the same name in the Region is a `ConflictException`, and so is a second target
  of the same name on a gateway. A repeated `clientToken` answers what the first call created.
- `UpdateGateway` replaces the whole configuration: an optional member it leaves out is reset. The
  `name` it gives has to be the one the gateway has.
- `UpdateGatewayTarget` leaves a member the request does not give as it is. AWS does not document that
  case.
- A target's `protocolType` is `HTTP` for an `http` configuration and `MCP` for any other.
- A rule takes up to three conditions, on principals, paths or models.

## Memory events

The event data plane is backed by real storage, so what a read returns is what was written rather
than a fixed answer. Behaviour measured against real AgentCore:

- events come back **newest first**, and the event id embeds a zero-padded timestamp so ids sort
  chronologically as plain strings
- `includePayloads: false` omits the `payload` key entirely rather than emptying it
- `maxResults` accepts 1 to 100
- a **malformed** memory id is a `ValidationException`, while a **well-formed but unknown** one is a
  `ResourceNotFoundException`. A memory id is a name followed by exactly ten alphanumerics
- an unknown actor or session is an empty list, not an error
- a new event lands on the `main` branch, and an empty payload is accepted, though `payload` is a
  required member: omitting it is a `ValidationException` while `[]` is valid
- `CreateEvent` answers `201`, not `200`
- `ListEvents` pages with `nextToken` and defaults to 20 events when a caller names no `maxResults`

With IAM enforcement on, `bedrock-agentcore:actorId` and `bedrock-agentcore:sessionId` hold the actor and session each
of these requests names, and `bedrock-agentcore:namespaceVariable/<name>` a `CreateEvent`'s custom namespace variable
(see [IAM](iam.md)).

Memory *records* (extraction and retrieval) are not emulated: they depend on an extraction engine
rather than on stored events.

## Harnesses

Harness tags use the `harness/<id>` ARN. Tagging a harness runtime-environment ARN is not emulated.

A harness is stored with its configuration and settles in `READY` at once. No agent runtime is
started for it, and `InvokeHarness` does not read it.

- `harnessName` (a letter, then up to 39 letters, digits and underscores) and `executionRoleArn`
  are required. The id is the name plus `-` and 10 alphanumerics, and a second harness with the
  same name in the Region is a `ConflictException`. A repeated `clientToken` answers the harness
  the first call created.
- Members a request leaves out are filled in as AWS fills them: `apiFormat` `converse_stream` on a
  `bedrockModelConfig`, empty `systemPrompt`, `tools`, `skills`, `allowedTools` and
  `environmentVariables`, and a `sliding_window` truncation keeping 150 messages. `memory`, `hooks`,
  `maxIterations`, `maxTokens` and `timeoutSeconds` are returned only when given.
- `environment.agentCoreRuntimeEnvironment` names the harness's runtime `harness_<name>`, with an
  id and ARN that stay the same across updates, a 900-second idle session timeout and an 8-hour
  maximum lifetime unless given, and `PUBLIC` networking.
- Each `UpdateHarness` appends a version. A member the request carries replaces the current one;
  `environmentArtifact`, `authorizerConfiguration` and `memory` are set through `optionalValue`,
  and an empty wrapper removes them. `GetHarness?harnessVersion=` reads an earlier version.
- An unknown harness is `ResourceNotFoundException` with AWS's message, "Agent with name `<id>` not
  found.", and an unknown version "Version `<n>` not found for harness `<id>`".
- Tags are set with `tags` on create and through the shared `/tags/{resourceArn}` route.
  `deleteManagedMemory` on `DeleteHarness` is accepted and has no effect.

## Data plane — `InvokeAgentRuntime`

`POST /runtimes/{agentRuntimeArn}/invocations` returns a fixed, configurable JSON
body (default `{"output":"yes"}`) and echoes the
`X-Amzn-Bedrock-AgentCore-Runtime-Session-Id` header. The request payload (opaque
binary, up to 100 MB) is never parsed. This operation returns a single non-streaming
`200`; `InvokeHarness` below is the streaming one.

## Data plane — `InvokeHarness`

`POST /harnesses/invoke` returns an `application/vnd.amazon.eventstream` response, the same
framing `ConverseStream` uses, so an SDK client's stream iterator works unchanged. The frames
arrive in AWS's order: `messageStart`, `contentBlockStart`, one `contentBlockDelta` per chunk,
`contentBlockStop`, `messageStop`, `metadata`.

`harnessArn`, `runtimeSessionId` and `messages` are all required, and the first two are validated
against their modelled shapes rather than merely checked for presence: a harness ARN ends in the
same `name-<10 alphanumerics>` form AgentCore uses elsewhere, and a runtime session id is 33 to 100
characters. `messages` may be an empty array, but omitting the member is a `ValidationException`.

Note the wire bindings, which are easy to get wrong: `harnessArn` and `qualifier` are **query
parameters**, `runtimeSessionId` and `runtimeUserId` are **headers**
(`X-Amzn-Bedrock-AgentCore-Runtime-Session-Id` / `-User-Id`), and only `messages`, `model`,
`tools` and friends travel in the JSON body. A missing `harnessArn` or `runtimeSessionId` is a
`ValidationException`.

There is no agent loop and no model. The assistant's reply **echoes the caller's last user
message**, so a chat client visibly works end to end and a request that failed to parse is obvious
rather than hidden behind a fixed string. A request whose `messages` array is present but empty, or
carries no user turn, is legitimate and gets a canned reply rather than an error.

The `harnessArn` is not resolved against the [harnesses](#harnesses) created through the control
plane, so an application can invoke a harness it never created here. Tool execution, skills and multi-turn iteration are not emulated, so no tool-use
block is ever produced even when a request supplies `tools`.

## Inbound auth

A runtime or harness is invoked with a SigV4 signature, or with a JWT bearer token when it is configured
with a `customJWTAuthorizer`: "An AgentCore Runtime can support either IAM SigV4 or JWT Bearer Token based
inbound auth, but not both simultaneously". With IAM enforcement on, a bearer token invoking such a target
runs as the account and in the Region its ARN names, and is left to it; one invoking a target that takes
SigV4 is refused, as is an unsigned invocation. A signed one that IAM allows answers `403 AccessDeniedException`,
"Authorization method mismatch", where the target takes bearer tokens, as [AWS's agent
toolkit](https://github.com/aws/agent-toolkit-for-aws/blob/4115119642690da3677f9da8daa1dd0d12dc1eec/plugins/aws-agents/skills/agents-harden/SKILL.md)
has it. A runtime's authorizer is the one of the version the
invocation's `qualifier` endpoint serves, the newest for `DEFAULT`. A harness's is its current version's,
served through `DEFAULT`, the only harness endpoint Floci serves, so a bearer token naming another
`qualifier` is refused.

With IAM enforcement on, the authorizer checks the token as [AWS's
guide](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/runtime-oauth.html) has it: its signature
against the keys of the discovery document, its `iss` against the issuer the document names, `exp` and `nbf`, and each
of `allowedClients` (`client_id`), `allowedAudience` (`aud`), `allowedScopes` (`scope`, one of them) and `customClaims`
that is set, an empty list allowing none. A token that fails one answers `403 AccessDeniedException`. AWS's page gives
no text for it, so Floci's is its own. A Floci user pool is recognized by the discovery URL Floci serves and by
`https://cognito-idp.<region>.amazonaws.com/<user pool ID>/.well-known/openid-configuration`, and its tokens are
verified with the pool's own key. Other issuers are fetched under the [JWT issuer network
policy](api-gateway.md#jwt-issuer-network-policy), and only RS256 tokens are verified. A target with an
`allowedWorkloadConfiguration` takes requests that come through a gateway alone, and Floci's gateways send none, so it
refuses every bearer token. With enforcement off, a request to either kind of target is served whatever credentials it
carries, or none.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_CONTROL_ENABLED` | `true` | Enable/disable the control plane |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_ENABLED` | `true` | Enable/disable the data plane (invoke) |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_INVOKE_RESPONSE` | `{"output":"yes"}` | Canned `InvokeAgentRuntime` response body |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_VALIDATE_RUNTIME_EXISTS` | `false` | When `true`, `InvokeAgentRuntime` returns `ResourceNotFoundException` for an unknown runtime ARN instead of the canned response |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_HARNESS_ECHO_PREFIX` | `You said: ` | Prefix on the reply `InvokeHarness` streams back |
| `FLOCI_SERVICES_BEDROCK_AGENT_CORE_HARNESS_EMPTY_REPLY` | `No user message was supplied.` | Reply used when a request carries no user message |

> **Note on YAML config keys.** The status endpoint reports these services as
> `bedrock-agentcore-control` and `bedrock-agentcore`, but the YAML property paths
> use hyphenated words: `floci.services.bedrock-agent-core-control.enabled` and
> `floci.services.bedrock-agent-core.enabled` (and `…bedrock-agent-core.invoke-response`,
> `…bedrock-agent-core.validate-runtime-exists`, `…bedrock-agent-core.harness-echo-prefix`,
> `…bedrock-agent-core.harness-empty-reply`). The `FLOCI_*` environment variables
> above map to these paths directly and are the recommended way to configure the service.

## Behavior notes

`TagResource`, `UntagResource` and `ListTagsForResource` take the ARN in their path as the
model's `/tags/{resourceArn}` gives it, URL-encoded as the SDKs send it; an ARN whose `/` is not
encoded is refused with `BadRequestException` ("Invalid resource ARN").

`TagResource` requires a string-to-string `tags` map with at most 50 entries. Keys have
1 to 128 characters and values 0 to 256, using the AgentCore tag character pattern.
Missing or malformed maps and invalid entries return `ValidationException` without
changing stored tags. An empty map is valid; keys omitted from a request stay unchanged.

- `agentRuntimeId` is `<name>-<10 alphanumerics>`; the runtime ARN is
  `arn:<partition>:bedrock-agentcore:<region>:<account>:runtime/<agentRuntimeId>` and
  stays the same across versions. Endpoint ARNs append `/runtime-endpoint/<name>`, including `DEFAULT`.
- `agentRuntimeName` must match `[a-zA-Z][a-zA-Z0-9_]{0,47}` (no hyphens); invalid
  names return `ValidationException`.
- Each `UpdateAgentRuntime` increments the version and preserves prior versions for
  `GetAgentRuntime?version=` and `ListAgentRuntimeVersions`. As on AWS, the new version holds
  exactly the configuration the request carries: an omitted `description`,
  `authorizerConfiguration`, `protocolConfiguration` or `environmentVariables` is cleared on
  it rather than carried over from the previous version.
- `networkConfiguration.networkMode` must be `PUBLIC` or `VPC` and
  `protocolConfiguration.serverProtocol` must be `MCP`, `HTTP`, `A2A` or `AGUI`; anything else returns
  the API's `ValidationException`.
- Timestamps (`createdAt`, `lastUpdatedAt`) are ISO-8601 strings.
- Config blobs (`agentRuntimeArtifact`, `networkConfiguration`, …) are otherwise stored opaquely
  and echoed back; they are not deeply validated.
- `CreateMemory` persists `tags`, `encryptionKeyArn` (see [KMS keys](#kms-keys)), and `memoryExecutionRoleArn`;
  `UpdateMemory` applies `description`, `eventExpiryDuration`, and
  `memoryExecutionRoleArn`. As in AWS, memory tags are returned only by
  `ListTagsForResource`, never embedded in the `memory` response shape.
- `CreateMemory` also stores `indexedKeys`, `namespaceKeys` and `streamDeliveryResources`, and
  `GetMemory` returns them. `UpdateMemory` adds the keys of `addIndexedKeys` to the indexed keys
  (a declared key is never removed), replaces the namespace keys and the stream delivery
  configuration when the request carries them, and leaves them alone otherwise. A value outside
  the API's limits is a `ValidationException`: 1 to 10 indexed keys of up to 128 characters with the type
  `STRING`, `STRINGLIST` or `NUMBER`, at most 5 namespace keys (lowercase alphanumerics, not
  `memoryStrategyId`, `actorId` or `sessionId`) with up to 10 allowed values each, and at most one
  Kinesis stream with a single `MEMORY_RECORDS` content configuration. The stream ARN is checked for its shape only:
  nothing is delivered, and the memory's role is not checked against it.

## KMS keys {#kms-keys}

### Memories {#memory-kms-keys}

`CreateMemory` uses the key in `encryptionKeyArn` when it makes the memory, and so does a stack's
`AWS::BedrockAgentCore::Memory`. A disabled or asymmetric key is refused as on AWS, with
`400 ValidationException` "Validation failed during CreateMemory: Provided encryption key <arn> is
missing required kms:CreateGrant permission.", and no memory is kept. Floci answers the same for a key
that does not exist, is in another region or is pending deletion, as AWS KMS makes no grant on these
either.

With IAM enforcement on, whoever creates the memory also needs the permissions of the policy in the
[developer guide](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/storage-encryption.html):
`kms:CreateGrant`, `kms:Decrypt`, `kms:DescribeKey`, `kms:GenerateDataKey`,
`kms:GenerateDataKeyWithoutPlaintext`, `kms:ReEncryptFrom` and `kms:ReEncryptTo`. The requests carry
`kms:ViaService` with the value `bedrock-agentcore.<region>.amazonaws.com`. The first permission that
is missing is named in the message above, so the message does not tell a key's state from a missing
permission. A stack needs the permissions of whoever it acts as, and only for a memory it creates.

AWS's guide does not say what the memory's grant or the encryption context of the requests holds, so a
policy that limits either, such as one with `kms:GrantOperations`, allows nothing here.

Floci checks the key when the memory is created, and not again. It makes no grant on the key and does not
encrypt the memory's events with it.

### Gateways {#gateway-kms-keys}

`CreateGateway` uses the key in `kmsKeyArn` when it makes the gateway, and so does a stack's
`AWS::BedrockAgentCore::Gateway`. A disabled or asymmetric key and one pending deletion are refused as on
AWS, with `403 AccessDeniedException` and the reason AWS KMS gives, such as "<arn> is disabled.", and no
gateway is kept. Floci answers alike for a key that does not exist or is in another region.

With IAM enforcement on, the gateway's role needs the permissions that the
[developer guide](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/gateway-encryption.html)
lists for "the gateway service role": `kms:GenerateDataKey`, `kms:DescribeKey`, `kms:Decrypt` and
`kms:CreateGrant`. Whoever creates the gateway needs none of them. A missing one is a
`400 ValidationException` "Failed to encrypt data with the Gateway encryption key, User: ... is not
authorized to perform: ...". So is a role that does not trust `bedrock-agentcore.amazonaws.com`, with
"Gateway service is not authorized to perform AssumeRole on Gateway role".

The requests carry what the guide's example key policy limits them by:

- `kms:ViaService` is `bedrock-agentcore.<region>.amazonaws.com`.
- `kms:EncryptionContext:aws:bedrock-agentcore-gateway:arn` is the gateway's ARN, except for
  `kms:DescribeKey`. The gateway's ID ends in random characters, so a policy for a gateway that does not
  exist yet needs a wildcard, such as `gateway/my-gateway-*`.
- The grant has the `kms:GrantConstraintType` `EncryptionContextSubset` and the `kms:GrantOperations`
  `Decrypt` and `GenerateDataKey`. The guide does not say who the grant is for, so a policy that limits
  its grantee or its retiring principal allows nothing here.

`UpdateGateway` checks the same when it gives the gateway another key or another role for its key. The
guide says that an update can encrypt a gateway, but not what an update that changes neither asks for:
Floci then asks for nothing. When a stack's update is rolled back, the gateway gets the key it had, also
when that key is disabled by then. Floci makes no grant on the key and does not encrypt the gateway's
configuration with it.

## CloudFormation

Floci provisions these resource types:

- `AWS::BedrockAgentCore::Runtime`
- `AWS::BedrockAgentCore::RuntimeEndpoint`
- `AWS::BedrockAgentCore::Memory`
- `AWS::BedrockAgentCore::BrowserCustom`, `AWS::BedrockAgentCore::BrowserProfile` and
  `AWS::BedrockAgentCore::CodeInterpreterCustom`
- `AWS::BedrockAgentCore::Gateway`, `AWS::BedrockAgentCore::GatewayTarget` and
  `AWS::BedrockAgentCore::GatewayRule`
- `AWS::BedrockAgentCore::ApiKeyCredentialProvider`, `AWS::BedrockAgentCore::OAuth2CredentialProvider` and
  `AWS::BedrockAgentCore::Harness`
- [`AWS::BedrockAgentCore::ResourcePolicy`](cloudformation.md#resource-policy-types)

`Ref` follows each registry schema's `primaryIdentifier`: the runtime's `AgentRuntimeId`, the
endpoint's `AgentRuntimeEndpointArn` and the memory's `MemoryArn`. Every read-only attribute the
schemas declare resolves through `Fn::GetAtt`, including the runtime's nested
`WorkloadIdentityDetails.WorkloadIdentityArn`; `FailureReason` is always empty because the
emulated resources never leave `READY` / `ACTIVE`. Nested configuration objects
(`AgentRuntimeArtifact`, `NetworkConfiguration`, `AuthorizerConfiguration`) are stored in the
API's camelCase shape, so `GetAgentRuntime` returns what the template declared; the template's
string `ProtocolConfiguration` becomes the API's `{"serverProtocol": …}`, and an omitted
`NetworkConfiguration` defaults to `PUBLIC`.

An update that keeps the create-only properties (the runtime's `AgentRuntimeName` and `CpuConfigurations`, the endpoint's
`AgentRuntimeId` and `Name`, the memory's `Name` and `EncryptionKeyArn`) is applied in place with a
tag diff; a runtime whose declared configuration did not change keeps its version. The template is
the whole declared configuration: an optional property it no longer carries (a `Description`, the
runtime's `AuthorizerConfiguration`, `ProtocolConfiguration` or `EnvironmentVariables`, the
memory's `MemoryExecutionRoleArn`) is cleared on the resource. A member whose `Fn::If` selects
`AWS::NoValue` inside a nested configuration object is omitted. When a later resource fails the
stack update, an in-place change is rolled back onto the resource (a runtime as a further
version, as on AWS), and a provision that fails after its own change undoes it before the failure
propagates. Changing a create-only property creates a replacement and deletes the displaced
resource once the stack update commits, as on AWS. A runtime always has a custom name, so changing
its `CpuConfigurations` without a new `AgentRuntimeName` fails the update and rolls it back, as AWS
does for any custom-named resource that would need replacing. Deleting the stack deletes the resources.

Properties the emulated control plane has no model for are accepted rather than failing the stack,
logged at `WARN` and named in the resource's stack event: the runtime's `CpuConfigurations`, `HooksConfiguration`,
`ResourceConfigurations` and `WorkloadIdentityTemplateArn`; and the memory's `MemoryStrategies`.

A runtime's `LifecycleConfiguration`, `RequestHeaderConfiguration`, `FilesystemConfigurations`, `PlatformVersion` and
`CapacityProviderConfiguration` are stored in the API's camelCase shape and returned by `GetAgentRuntime`, per version, like
the other configuration. `CreateAgentRuntime` and `UpdateAgentRuntime` accept the same five members and refuse a value
outside the API's limits with a `ValidationException` (a lifetime or idle timeout of 60 to 1209600 seconds, 1 to 20 header
names, at most 5 filesystems with a `/mnt/<name>` mount path, a platform version of 1 to 128 characters without whitespace,
a capacity provider ARN of the documented shape). An update that omits them clears them, and a template's string-typed
lifecycle numbers are stored as numbers. The filesystem's access point or volume is stored as given: nothing is mounted. The
capacity provider ARN is checked for its shape only, as the emulated control plane has no capacity providers; the template's
`CapacityProviderConfiguration.OperatingSystemConfiguration` has no field in the API, so it is accepted, logged at `WARN`
and not stored.

A memory's `IndexedKeys`, `NamespaceKeys` and `StreamDeliveryResources` are stored in the API's camelCase shape and returned by
`GetMemory`, through the same service call as `CreateMemory` and `UpdateMemory`, so a value the API refuses fails the resource
and an in-place update that fails is rolled back onto the previous settings. As the API never removes an indexed key,
an update that drops one from the template leaves it indexed; the namespace keys and stream delivery are the template's
whole declaration, so dropping them clears them.

A browser, a browser profile or a code interpreter has its ID as `Ref`. Only its `Tags` change in place; any other changed
property replaces it, and as its name is always custom, the replacement needs a new `Name`. No session is ever saved to a
profile, so its `LastSaved` attributes are empty. The secret of a certificate is not read.

A gateway's update sends its whole configuration to `UpdateGateway`, so a dropped property is reset,
and a changed `Name` fails, as in the API. A target's and a rule's update leave a dropped property as
it is. Another `GatewayIdentifier` replaces them. `Ref` of a target is `<gateway ID>|<target ID>`, as
the template reference shows it, and of a rule `<gateway ID>|<rule ID>`, which it does not say. A
target needs a `GatewayIdentifier`: Floci makes no default gateway. A create refuses a gateway or
target name that is taken. The calls on a gateway, its targets and its rules are checked on the
gateway's ARN (`CreateGateway` on `*`), and its `RoleArn` needs `iam:PassRole`.

`Ref` of a credential provider and of a harness is the ARN, the schema's `primaryIdentifier`; their
template references do not say. A create refuses a name that is taken, a new name replaces the
resource, and a dropped property stays. A changed harness gets a new version, and so does one an
update's rollback puts back; a change of its tags alone makes none. Its `ExecutionRoleArn` needs
`iam:PassRole`. The calls on a credential provider are checked on its `bedrock-agentcore` ARN.
Floci makes no managed memory, so `Memory.ManagedMemoryConfiguration.Arn` is empty. The secrets,
KMS keys, functions and private endpoints a template names are stored as given.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create an agent runtime
aws bedrock-agentcore-control create-agent-runtime \
  --agent-runtime-name myAgent \
  --agent-runtime-artifact '{"containerConfiguration":{"containerUri":"public.ecr.aws/x/agent:latest"}}' \
  --network-configuration '{"networkMode":"PUBLIC"}' \
  --role-arn "arn:aws:iam::000000000000:role/agent-runtime" \
  --endpoint-url $AWS_ENDPOINT_URL

# Get / list
aws bedrock-agentcore-control get-agent-runtime --agent-runtime-id <id> --endpoint-url $AWS_ENDPOINT_URL
aws bedrock-agentcore-control list-agent-runtimes --endpoint-url $AWS_ENDPOINT_URL

# Delete
aws bedrock-agentcore-control delete-agent-runtime --agent-runtime-id <id> --endpoint-url $AWS_ENDPOINT_URL
```
