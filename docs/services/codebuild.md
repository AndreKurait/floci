# CodeBuild

Floci implements the CodeBuild API — stored-state management plus real build execution inside Docker containers.

**Protocol:** JSON 1.1 — `POST /` with `X-Amz-Target: CodeBuild_20161006.<Action>`
**Smithy RPC v2 CBOR:** `POST /service/CodeBuild_20161006/operation/<Action>` with `smithy-protocol: rpc-v2-cbor`, which the service model lists first

**ARN formats:**

- `arn:aws:codebuild:<region>:<account>:project/<name>`
- `arn:aws:codebuild:<region>:<account>:report-group/<name>`
- `arn:aws:codebuild:<region>:<account>:token/<type>-<uuid>`
- `arn:aws:codebuild:<region>:<account>:build/<project>:<uuid>`

## Supported Operations (29 total)

`CreateProject`, `UpdateProject` and `StartBuild` read a member sent as `null` as one left out, in nested structures
too: `UpdateProject` with a null `timeoutInMinutes` keeps the timeout, and `StartBuild` with a null
`environmentVariablesOverride` runs with the project's variables.

### Projects

| Operation | Notes |
|---|---|
| `CreateProject` | Stores project config; requires `name`, `source.type`, `artifacts.type`, `environment`, `serviceRole` |
| `UpdateProject` | Partial update — only supplied fields are modified |
| `DeleteProject` | Removes project by name |
| `BatchGetProjects` | Returns found projects and a `projectsNotFound` list |
| `ListProjects` | Returns project names in the region, with optional name, creation-time, or last-modified-time sorting |
| `UpdateProjectVisibility` | Stores `PUBLIC_READ` or `PRIVATE` and the `resourceAccessRole`; a public project gets a `publicProjectAlias` |
| `InvalidateProjectCache` | Answers for a stored project; builds keep no cache between runs, so there is none to reset |

### Webhooks

| Operation | Notes |
|---|---|
| `CreateWebhook` | Returns the payload URL and, except for Bitbucket, the secret; see [Webhook deliveries](#webhook-deliveries) |
| `UpdateWebhook` | Changes the members it is given; `rotateSecret` makes a new secret and returns it |
| `DeleteWebhook` | Removes the project's webhook; succeeds when it has none |

### Resource Policies

| Operation | Notes |
|---|---|
| `PutResourcePolicy` | Stores the policy of a project or report group; see [Sharing](#sharing) |
| `GetResourcePolicy` | Returns the stored policy |
| `DeleteResourcePolicy` | Removes the policy; succeeds when there is none |

### Build Execution

| Operation | Notes |
|---|---|
| `StartBuild` | Launches a real Docker container using the project's image; runs buildspec phases (`INSTALL`, `PRE_BUILD`, `BUILD`, `POST_BUILD`); returns immediately with `IN_PROGRESS` status |
| `BatchGetBuilds` | Returns current build state; poll until `buildComplete` is `true` |
| `ListBuilds` | Returns all build IDs in the region, most recent first |
| `ListBuildsForProject` | Returns build IDs for a specific project |
| `StopBuild` | Signals a running build to stop; build transitions to `STOPPED` |
| `RetryBuild` | Starts a new build using the same config as a completed build; returns a new build record |
| `BatchDeleteBuilds` | Deletes ended builds and answers their ARNs; a running one is in `buildsNotDeleted` with `BUILD_IN_PROGRESS` |

### Report Groups

| Operation | Notes |
|---|---|
| `CreateReportGroup` | Stores report group config |
| `UpdateReportGroup` | Partial update by ARN |
| `DeleteReportGroup` | Removes report group by ARN |
| `BatchGetReportGroups` | Returns found report groups and a `reportGroupsNotFound` list |
| `ListReportGroups` | Returns all report group ARNs in the region |

### Source Credentials

| Operation | Notes |
|---|---|
| `ImportSourceCredentials` | Stores server type and auth type; deduplicated by `serverType+authType`; token is accepted but not returned |
| `ListSourceCredentials` | Returns stored credential metadata (no tokens) |
| `DeleteSourceCredentials` | Removes source credentials by ARN |

### CloudFormation

A stack makes [`AWS::CodeBuild::ReportGroup`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-codebuild-reportgroup.html) and
[`AWS::CodeBuild::SourceCredential`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-codebuild-sourcecredential.html).
`Ref` returns the ARN of either. A credential fails when the account has one for its `ServerType` and `AuthType`, so a
stack never takes the place of one it did not make. A new `Token` updates it in place, and a new `ServerType` or
`AuthType` replaces it. `DeleteReports` is ignored, and `Username` is not stored.

`AWS::CodeBuild::Project` applies `Triggers` as the project's webhook, and `Visibility` with `ResourceAccessRole`; a
template that drops them removes the webhook and makes the project private. As on AWS, a stack whose GitHub project asks
for a webhook fails without a credential, so make the project depend on it.

Another `Name` [replaces](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-codebuild-project.html)
an `AWS::CodeBuild::Project`: the new project is made first, and the former one is deleted once the update is done. The
update fails when a project has that name, and leaves that one as it is. A rollback deletes only the project the update
made.

The rollback of a stack update gives the project back as the update found it, with its tags. A project that was deleted
in the meantime is not made again, and one that was made under its name since is left as it is: the stack then ends in
`UPDATE_ROLLBACK_FAILED`. A webhook that the update removed comes back with a new secret.

### Images

| Operation | Notes |
|---|---|
| `ListCuratedEnvironmentImages` | Returns a static list of standard CodeBuild images for AL2 and Ubuntu |

An operation above that takes a project, a build or a report group refuses a request without its name, ID or ARN with
`InvalidInputException`, and so does `ImportSourceCredentials` without its `token`, `serverType` or `authType`.

## Build Execution Model

Each `StartBuild` call:

1. Pulls the project's Docker image (e.g. `public.ecr.aws/docker/library/alpine:latest`)
2. Starts a container with the working directories pre-created
3. Injects source files into the container via `docker cp` (`NO_SOURCE` builds skip this step)
4. Executes buildspec phases sequentially inside the container via `docker exec`
5. Streams phase output to CloudWatch Logs under `/aws/codebuild/<project>`, or where the project's `logsConfig` says
6. Extracts artifact files from the container via `docker cp` and uploads them to S3 if `artifacts.type=S3`
7. Marks the build complete with `SUCCEEDED`, `FAILED`, or `STOPPED`

Source injection and artifact extraction both use the Docker API's archive copy endpoints — no bind mounts are required. This works correctly when Floci itself runs inside a Docker container (Docker-in-Docker).

### Logs (`logsConfig`)

A build's log goes where the [`cloudWatchLogs`](https://docs.aws.amazon.com/codebuild/latest/APIReference/API_CloudWatchLogsConfig.html)
of its project's `logsConfig` says, or of the `logsConfigOverride` its `StartBuild` names in its place: into the group
`groupName`, in a stream whose name starts with `streamName` and a slash, and nowhere in CloudWatch Logs when `status` is
`DISABLED`; the output is then in Floci's own log alone. The build returns the settings it runs with as
`logs.cloudWatchLogs`, and a retry has those of the build it retries. `s3Logs` is kept with the project but not applied.

### VPC (`vpcConfig`)

CodeBuild runs a build of a project with a `vpcConfig` with a network interface in one of the project's subnets. Floci puts the build container on that VPC's Docker network, at an address leased from the first subnet, before the first phase runs, the way it places EC2 instances, VPC-configured Lambda functions and MWAA environments, so a build reaches a database or anything else in the VPC by its private IP. The container keeps the network it was created on as well. A subnet EC2 does not know, or `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false`, leaves it there alone. Security groups are not enforced, as for EC2. While a build runs, `DeleteSubnet` refuses its subnet and `DeleteVpc` its VPC (`DependencyViolation`), as the build's network interface does on AWS; a project's `vpcConfig` alone holds none. `BatchGetBuilds` returns the project's `vpcConfig` on each build.

## Webhook Deliveries

`CreateWebhook` stores the webhook and returns a `payloadUrl` on Floci's own address, under `/_floci/codebuild/webhooks`, with the secret that signs its deliveries. Floci never calls the source provider, so it registers nothing there and returns no `url`: add the payload URL and the secret to the repository's webhook settings yourself, with the content type `application/json`, or send a delivery from a test. As on AWS, a `GITHUB` project needs a source credential (`ImportSourceCredentials`, or the project's own `source.auth`) unless `manualCreation` is true.

GitHub and GitHub Enterprise Server deliveries are received. One whose `X-Hub-Signature-256` header does not match the secret is refused with 403, and a URL that is no longer a webhook's answers 404. Any other delivery is answered with what it did:

```bash
PAYLOAD='{"ref":"refs/heads/main","after":"0123abcd","commits":[]}'
SIGNATURE=$(printf %s "$PAYLOAD" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/.* //')
curl -X POST "$PAYLOAD_URL" -H 'Content-Type: application/json' -H 'X-GitHub-Event: push' \
  -H "X-Hub-Signature-256: sha256=$SIGNATURE" -d "$PAYLOAD"
# {"message":"Build started","buildId":"my-project:..."}
```

- **Filter groups**: a build starts when every filter of any one group passes. Patterns are RE2 expressions, and `excludeMatchedPattern` passes what does not match. A filter whose value the delivery does not hold does not pass, such as `FILE_PATH` on a pull request, for which AWS asks GitHub. Without filter groups, pushes and opened, reopened or updated pull requests start a build, limited by `branchFilter`.
- **Pull requests**: `pullRequestBuildPolicy` applies as on AWS, where the default asks for a comment approval on every pull request. A delivery names the role of the repository's owner only, so another contributor's pull request starts no build until the policy's `requiresCommentApproval` is `DISABLED`, or `FORK_PULL_REQUESTS` for a branch of the repository itself. Approving by comment is not supported.
- **The build** has the commit as its `sourceVersion`, or `pr/<number>` for a pull request, and gets the `CODEBUILD_WEBHOOK_*` variables. Its source is not cloned from GitHub, so give the project an inline buildspec.

Deliveries of GitLab, Bitbucket and Buildkite, batch builds and GitHub Actions runners start nothing. Their webhooks are stored and returned.

## Sharing

`PutResourcePolicy` accepts the policy of a project or a report group of the caller's account and refuses, as CodeBuild does, any action that the user guide does not list for [sharing](https://docs.aws.amazon.com/codebuild/latest/userguide/project-sharing.html) that type. With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the stored policy is part of the decision on a request for that resource. An operation reads projects and report groups of the caller's own account only, so a shared one is not returned to the account it is shared with. The policy goes with its project or report group.

## The Build's Credentials

A build runs as its project's `serviceRole`, as CodeBuild uses the service role for every operation it performs on the account's behalf. Floci mints a session of that role in the project's account, named `AWSCodeBuild-<build id after the project's name>`, so `aws sts get-caller-identity` inside the build answers `arn:aws:sts::<account>:assumed-role/<role name>/AWSCodeBuild-<id>`, and with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the role's policies decide what the build may call. Floci puts no access keys of its own in the build's environment.

How the session reaches the build depends on the Docker network the build joins, `FLOCI_SERVICES_CODEBUILD_DOCKER_NETWORK`, else `FLOCI_DOCKER_NETWORK`, else Floci's own when Floci runs in a container:

- **On a user-defined network**, the session is served the way CodeBuild serves it: the build gets `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` and none of `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `AWS_CONTAINER_CREDENTIALS_FULL_URI` or `AWS_CONTAINER_AUTHORIZATION_TOKEN`, and the AWS SDKs and CLI read the role's credentials at `http://169.254.170.2$AWS_CONTAINER_CREDENTIALS_RELATIVE_URI`, with no code change. Floci serves that address with the same credentials server and per-network proxy container ECS task roles use (see [ECS](ecs.md#task-iam-role-credentials)), and gives the build's container its own address in `169.254.0.0/16` so it can reach it. Reads near expiry return a fresh session at the same path, and the path answers nothing once the build has ended.
- **On Docker's default bridge**, where no container can hold a link-local address, the same session is handed as `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN`, so the build still runs as the role; these keys are not renewed during the build, and they expire after `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_TTL_SECONDS` (6 hours by default), which a build on the bridge should not outlive.

A build whose role does not exist in its project's account fails in `PROVISIONING`, before its first command, with `CLIENT_ERROR` and the message CodeBuild gives, `CodeBuild is not authorized to perform: sts:AssumeRole on <role ARN>`. A build on a user-defined network whose endpoint cannot be served, as where the Docker runtime does not honour link-local addresses, is handed its session as the three keys instead, with a warning. A variable of any of these names that the project, the buildspec or `StartBuild` sets still reaches the build.

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, Floci also evaluates the role's trust policy as CodeBuild does: a role that does not allow `codebuild.amazonaws.com` to assume it for the project, its `aws:SourceArn` and `aws:SourceAccount` conditions included, fails the build the same way, with the same message. With enforcement off, Floci does not evaluate the trust policy: a role that does not trust `codebuild.amazonaws.com` is still assumed.

## Image pulls under IAM enforcement

With IAM enforcement on, a build whose image is in a private ECR repository pulls it as the build's
`imagePullCredentialsType` says. `CODEBUILD`, the default, pulls as CodeBuild's own service principal: the repository
policy must allow `codebuild.amazonaws.com` (with the project's ARN as `aws:SourceArn` if it conditions on it)
`ecr:GetDownloadUrlForLayer`, `ecr:BatchGetImage` and `ecr:BatchCheckLayerAvailability`. `SERVICE_ROLE` pulls with
the project's `serviceRole`, as it was when the build started and which must trust `codebuild.amazonaws.com` and hold those permissions and
`ecr:GetAuthorizationToken`, as the repository policy requires. A build whose pull is not allowed, or whose repository or image
is missing, ends `FAILED`, its `PROVISIONING` phase failing with a `CLIENT_ERROR` that carries the reason, and its image is not taken from the local image cache. Images outside ECR are unaffected.

## Build logs under IAM enforcement

With IAM enforcement on, a build's log is written as its `serviceRole`, which needs `logs:CreateLogStream` and
`logs:PutLogEvents`, and `logs:CreateLogGroup` where the log group does not exist, as in
[the policy CodeBuild gives the role](https://docs.aws.amazon.com/codebuild/latest/userguide/setting-up-service-role.html).
A build whose role may not create the group or the stream ends `FAILED` before its container is created, its
`PROVISIONING` phase failing with `ACCESS_DENIED` and the reason (which phase fails on AWS is not measured). A line the
role may not write is left out of CloudWatch Logs. A project whose `logsConfig` turns CloudWatch Logs off needs none of
this.

## Buildspec secrets under IAM enforcement

With IAM enforcement on, the `env.parameter-store` and `env.secrets-manager` variables of a buildspec are read as the
build's service role, which must trust `codebuild.amazonaws.com` and be allowed `ssm:GetParameters` on each parameter and
`secretsmanager:GetSecretValue` on each secret, by its own policies and by the resource policy of the parameter or secret.
A secret is named as the [buildspec reference](https://docs.aws.amazon.com/codebuild/latest/userguide/build-spec-ref.html)
has it, `<secret-id>:<json-key>:<version-stage>:<version-id>`, and one of another account by its ARN. A variable that
cannot be read, because the role may not read it or because it does not exist, fails the build in its `DOWNLOAD_SOURCE`
phase with a `CLIENT_ERROR`, as CodeBuild's
[troubleshooting page](https://docs.aws.amazon.com/codebuild/latest/userguide/troubleshooting.html) describes for a
parameter: "Parameter does not exist". With enforcement off, no role is checked, and a variable that cannot be read is
left out of the build. A secret or `SecureString` parameter under a customer managed key also needs `kms:Decrypt` on the
key.

## Buildspec Support

Floci parses the `buildspec.yml` embedded in the project or provided via `buildspecOverride`. Supported fields:

- `phases` — `install`, `pre_build`, `build`, `post_build` command lists
- `artifacts.files` — list of file patterns to collect; supports `**/*` glob, specific filenames, and path patterns
- `artifacts.base-directory` — base directory for artifact collection (default: `$CODEBUILD_SRC_DIR`)

## Artifact Upload

When `artifacts.type=S3`, collected files are uploaded to the configured S3 bucket. The bucket must exist (created via `CreateBucket`). File paths in S3 match the relative path from the artifact base directory.

Floci collects artifacts only from the source directory it copies out of the build container, `$CODEBUILD_SRC_DIR`. As in the [buildspec reference](https://docs.aws.amazon.com/codebuild/latest/userguide/build-spec-ref.html), `base-directory` is relative to the original build location and each `files` entry is relative to it or to the base directory. An absolute path or glob pattern, or one that climbs out of the source directory (through `..` or a symbolic link), fails the `UPLOAD_ARTIFACTS` phase with `CLIENT_ERROR`, and the build ends `FAILED`. Every entry is checked, even when the base directory is missing or nothing matches. To publish a file from elsewhere in the container, copy it under the source directory in a build command.

## S3 source and artifacts under IAM enforcement

With IAM enforcement on, a build reads an S3 source and writes S3 artifacts as the project's service role, in the
project's account, which must trust `codebuild.amazonaws.com`. As in the policy the
[user guide](https://docs.aws.amazon.com/codebuild/latest/userguide/setting-up-service-role.html) gives that role, it
needs `s3:GetObject` on the source object and `s3:PutObject` on each artifact object, by its own policies and by the
bucket's policy. An object encrypted with an AWS KMS key also needs the role allowed to use the key. A role that is
refused fails the build in its `DOWNLOAD_SOURCE` phase or its `UPLOAD_ARTIFACTS` phase, with S3's `AccessDenied` message.

`StartBuild` may name another service role (`serviceRoleOverride`, by ARN or by name) or another artifact key
(`encryptionKeyOverride`) for one build. The build then runs as that role, and its artifacts are encrypted under that key,
instead of the project's. `RetryBuild` starts the new build with the role and key of the build it retries.

## IAM Condition Keys

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, the CodeBuild condition keys that name a path of request members are read from the member at that path, as the [user guide](https://docs.aws.amazon.com/codebuild/latest/userguide/action-context-keys.html) describes them: `codebuild:vpcConfig.vpcId` holds a `CreateProject` or `UpdateProject` request's `vpcConfig.vpcId`, and `codebuild:environment.environmentVariables.name` each of its environment variables' names. A key holding a variable is read under each identifier the request gives: `codebuild:secondarySources/mySecondSource.location` holds the location of the secondary source whose `sourceIdentifier` is `mySecondSource`, and the same goes for `secondaryArtifacts/${artifactIdentifier}`, `fileSystemLocations/${identifier}` and `environment.environmentVariables/${name}.value`. A key that the Service Authorization Reference types as a boolean while its field is none, such as `codebuild:source.buildspec`, `codebuild:vpcConfig` or `codebuild:cache`, is `true` where the request has the field and absent where it has not, for a policy with the `Null` operator. A field given blank counts as not given, and an empty structure as given.

A `StartBuild` or `StartBuildBatch` request is checked with the settings of its project that it overrides, and with nothing for those it leaves as they are:

| Condition key | Read from |
|---|---|
| `codebuild:source.buildspec` | whether there is a `buildspecOverride` |
| `codebuild:source.location`, `codebuild:source.insecureSsl` | `sourceLocationOverride`, `insecureSslOverride` |
| `codebuild:source`, `codebuild:environment` | whether any setting of the source or the environment is overridden |
| `codebuild:environment.image`, `computeType`, `type`, `privilegedMode`, `certificate` | `imageOverride`, `computeTypeOverride`, `environmentTypeOverride`, `privilegedModeOverride`, `certificateOverride` |
| `codebuild:environment.environmentVariables/${name}.value` | the value `environmentVariablesOverride` gives that variable |
| `codebuild:serviceRole`, `codebuild:encryptionKey` | `serviceRoleOverride`, `encryptionKeyOverride`, as the request gives them |
| `codebuild:artifacts`, `codebuild:cache`, `codebuild:logsConfig` and the keys below them | `artifactsOverride`, `cacheOverride`, `logsConfigOverride` |

A stack's `AWS::CodeBuild::Project` is checked with what its template gives, and has none of the keys of what the template leaves out, on an update too: "The policy enforces the VPC requirement when creating or updating projects." A switch the template leaves out, such as `PrivilegedMode`, is off, so a policy that wants it off allows the project.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CODEBUILD_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS` | `false` | Allow builds with `privilegedMode` to run their container with Docker privilege on the host |

A project or a `StartBuild` override may set `environment.privilegedMode`, but `StartBuild` (and a
CodePipeline CodeBuild action) refuses such a build with `InvalidInputException` unless the Floci
operator sets `FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS=true`. A privileged container
can take over the Docker host, so enable this only when everyone who can start builds is trusted,
for example to run Docker inside a build. `privilegedModeOverride` replaces the project's setting
for one build, as on AWS, so `privilegedModeOverride: false` runs a privileged project's build
unprivileged without the switch. The setting is fixed when the build starts: a later
`UpdateProject` does not change it.

Every request body of an operation Floci serves, including the one an `AWS::CodeBuild::Project`
stack resource sends, is checked against botocore's CodeBuild request shapes, vendored by
`tools/aws/regen_codebuild_shapes.py`, before it is read; an operation Floci does not serve is
answered with `InvalidAction` whatever its body holds. A boolean member given anything but a JSON
boolean or the text `true` or `false` in any case (`"fAlsE"` is read as false), such as
`"privilegedMode": 1` or `"privilegedModeOverride": 1`, is refused with `SerializationException`,
so it cannot reach a project or a build as `true` while its condition key, such as
`codebuild:environment.privilegedMode`, carries no value. A structure, list or map of the wrong
kind is refused the same way. CodeBuild's own wording for this error has not been measured; Floci
answers as KMS's JSON deserializer was measured to, `NUMBER_VALUE can not be converted to a
Boolean` for a number.

## CLI Examples

```bash
# Create a project with S3 artifacts
aws --endpoint-url http://localhost:4566 codebuild create-project \
  --name my-project \
  --source type=NO_SOURCE \
  --artifacts type=S3,location=my-bucket \
  --environment type=LINUX_CONTAINER,image=public.ecr.aws/docker/library/alpine:latest,computeType=BUILD_GENERAL1_SMALL \
  --service-role arn:aws:iam::000000000000:role/codebuild-role

# Start a build with inline buildspec
aws --endpoint-url http://localhost:4566 codebuild start-build \
  --project-name my-project \
  --buildspec-override 'version: 0.2
phases:
  build:
    commands:
      - echo hello > output.txt
artifacts:
  files:
    - output.txt'

# Poll until complete
aws --endpoint-url http://localhost:4566 codebuild batch-get-builds --ids <build-id>

# List all builds
aws --endpoint-url http://localhost:4566 codebuild list-builds

# List curated images
aws --endpoint-url http://localhost:4566 codebuild list-curated-environment-images
```
