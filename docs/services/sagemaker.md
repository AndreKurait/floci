# Amazon SageMaker

Floci emulates SageMaker control-plane APIs and runs real Docker containers for local training jobs and hosted endpoints. Containers use the SageMaker `/opt/ml` contract rather than mocks. Step Functions can train, deploy and invoke a model: see [Amazon SageMaker tasks](step-functions.md#amazon-sagemaker-tasks).

## Supported operations

| Area | Operations |
| --- | --- |
| Models | `CreateModel`, `DescribeModel`, `DeleteModel`, `ListModels` |
| Endpoint configs | `CreateEndpointConfig`, `DescribeEndpointConfig`, `DeleteEndpointConfig`, `ListEndpointConfigs` |
| Endpoints | `CreateEndpoint`, `DescribeEndpoint`, `UpdateEndpoint`, `DeleteEndpoint`, `ListEndpoints` |
| Training | `CreateTrainingJob`, `DescribeTrainingJob`, `ListTrainingJobs`, `StopTrainingJob` |
| Studio domains | `CreateDomain`, `DescribeDomain`, `ListDomains`, `UpdateDomain`, `DeleteDomain` |
| User profiles | `CreateUserProfile`, `DescribeUserProfile`, `ListUserProfiles`, `UpdateUserProfile`, `DeleteUserProfile` |
| Notebook instances | `CreateNotebookInstance`, `DescribeNotebookInstance`, `UpdateNotebookInstance`, `StartNotebookInstance`, `StopNotebookInstance`, `DeleteNotebookInstance`, `ListNotebookInstances` |
| Notebook lifecycle configurations | `CreateNotebookInstanceLifecycleConfig`, `DescribeNotebookInstanceLifecycleConfig`, `UpdateNotebookInstanceLifecycleConfig`, `DeleteNotebookInstanceLifecycleConfig`, `ListNotebookInstanceLifecycleConfigs` |
| Code repositories | `CreateCodeRepository`, `DescribeCodeRepository`, `UpdateCodeRepository`, `DeleteCodeRepository`, `ListCodeRepositories` |
| Model package groups | `CreateModelPackageGroup`, `DescribeModelPackageGroup`, `ListModelPackageGroups`, `DeleteModelPackageGroup`, `PutModelPackageGroupPolicy`, `GetModelPackageGroupPolicy`, `DeleteModelPackageGroupPolicy` |
| Tags | `AddTags`, `ListTags`, `DeleteTags` |
| Runtime | `InvokeEndpoint` (`POST /endpoints/{EndpointName}/invocations`), `InvokeEndpointWithResponseStream` (`POST /endpoints/{EndpointName}/invocations-response-stream`), `InvokeEndpointAsync` (`POST /endpoints/{EndpointName}/async-invocations`) |

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: a model, an endpoint configuration, an endpoint or a
training job by its name, as `arn:aws:sagemaker:<region>:<account>:<type>/<name>`, the ARN Floci
mints, and a tag call on its `ResourceArn`. `CreateEndpoint` and `UpdateEndpoint` are checked on the
endpoint their `EndpointName` names and the configuration their `EndpointConfigName` names, and
`ListTags` on the resource its `ResourceArn` names; the other list actions name no resource and are
checked on `*`. A create carrying `Tags` also needs `sagemaker:AddTags`. A runtime invocation is
checked as `sagemaker:InvokeEndpoint` on the endpoint its path names, by the route botocore's
SageMaker Runtime model gives it, and on the inference component its
`X-Amzn-SageMaker-Inference-Component` header names, a streamed one as
`sagemaker:InvokeEndpointWithResponseStream` and `sagemaker:InvokeEndpoint`, both, and an asynchronous one as
`sagemaker:InvokeEndpointAsync` on the endpoint. The model of a multi-model endpoint its
`X-Amzn-SageMaker-Target-Model` header names is its `sagemaker:TargetModel` condition key, so a
policy can allow `company_a/*` alone, as the SageMaker guide's example does.

A create or an update is also checked with what it names as SageMaker's condition keys: the instance types, subnets and
security groups, network isolation, the KMS keys of its volumes and output and the models of its variants
(`sagemaker:InstanceTypes`, `sagemaker:VpcSubnets`, `sagemaker:NetworkIsolation`, `sagemaker:VolumeKmsKeyArn`,
`sagemaker:ModelArn` and others), so the developer guide's policies that allow only some of them hold. See
[IAM](iam.md) for what each key is read from.

A model and a training job keep the `VpcConfig` they are created with, and their describe calls return it. Their
containers join no network of that VPC.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateModel` | Registers a model from `PrimaryContainer` or `Containers`; rejects an empty `Containers` array rather than dereferencing it. |
| `DescribeModel` | Returns a model by name, scoped to the calling region. |
| `DeleteModel` | Deletes a model by name, scoped to the calling region. |
| `ListModels` | Lists models for the calling region; supports `NameContains`, `CreationTimeAfter`, `CreationTimeBefore`, `MaxResults` (1-100), and `NextToken` pagination. |
| `CreateEndpointConfig` | Creates an endpoint configuration; every `ProductionVariants[].ModelName` must already exist. |
| `DescribeEndpointConfig` | Returns an endpoint configuration by name, scoped to the calling region. |
| `DeleteEndpointConfig` | Deletes an endpoint configuration by name, scoped to the calling region. |
| `ListEndpointConfigs` | Lists endpoint configurations for the calling region; supports `MaxResults` and `NextToken`. |
| `CreateEndpoint` | Starts hosting the configured model image asynchronously; the endpoint is `Creating` until the container passes its `/ping` check. |
| `DescribeEndpoint` | Returns an endpoint's status, scoped to the calling region. |
| `DeleteEndpoint` | Stops and removes the endpoint's container; a start still in flight for this endpoint discards its result instead of resurrecting the deleted record. |
| `ListEndpoints` | Lists endpoints for the calling region; supports `MaxResults` and `NextToken`. |
| `UpdateEndpoint` | Swaps an endpoint to a new endpoint configuration, restarting its container; a superseded in-flight start discards its result. |
| `CreateTrainingJob` | Runs `AlgorithmSpecification.TrainingImage` asynchronously against the `/opt/ml` contract and uploads the resulting model artifacts to S3. |
| `DescribeTrainingJob` | Returns a training job's status and its `Environment`, scoped to the calling region. |
| `ListTrainingJobs` | Lists training jobs for the calling region; supports `NameContains`, `StatusEquals`, `MaxResults`, and `NextToken`. |
| `StopTrainingJob` | Moves an `InProgress` training job to `Stopping`, and to `Stopped` once its container has stopped, keeping the model it saved; a no-op against a job already in a terminal state. |
| `CreateDomain` | Creates an in-service Studio domain with its settings, VPC fields and tags. |
| `DescribeDomain` | Returns a domain by ID in the caller's account and region. |
| `ListDomains` | Lists domains in the caller's account and region with `MaxResults` and `NextToken`. |
| `UpdateDomain` | Updates supplied domain settings and network fields. |
| `DeleteDomain` | Deletes a domain after its user profiles have been removed. |
| `CreateUserProfile` | Creates a profile in an existing domain with its own user settings. |
| `DescribeUserProfile` | Returns a profile by domain ID and name. |
| `ListUserProfiles` | Lists profiles with domain and name filters, sorting and pagination. |
| `UpdateUserProfile` | Updates supplied user settings on an existing profile. |
| `DeleteUserProfile` | Deletes a profile by domain ID and name. |
| `CreateNotebookInstance` | Keeps a notebook instance `InService` with its settings, tags and, given a subnet, a network interface there. |
| `DescribeNotebookInstance` | Returns a notebook instance by name with its settings, the defaults included. |
| `UpdateNotebookInstance` | Changes the settings a stopped instance's request gives and takes away those it disassociates; the volume only grows. |
| `StartNotebookInstance` | Puts a stopped instance `InService`. |
| `StopNotebookInstance` | Puts an instance in service to `Stopped`. |
| `DeleteNotebookInstance` | Deletes a stopped instance and its network interface. |
| `ListNotebookInstances` | Lists notebook instances with name, status, time, lifecycle configuration and repository filters, sorting and pagination. |
| `CreateNotebookInstanceLifecycleConfig` | Keeps a lifecycle configuration with its `OnCreate` and `OnStart` scripts. |
| `DescribeNotebookInstanceLifecycleConfig` | Returns a lifecycle configuration by name. |
| `UpdateNotebookInstanceLifecycleConfig` | Replaces the scripts the request gives. |
| `DeleteNotebookInstanceLifecycleConfig` | Deletes a lifecycle configuration by name. |
| `ListNotebookInstanceLifecycleConfigs` | Lists lifecycle configurations with name and time filters, sorting and pagination. |
| `CreateCodeRepository` | Keeps a Git repository's URL, branch and secret under a name. |
| `DescribeCodeRepository` | Returns a repository by name. |
| `UpdateCodeRepository` | Gives a repository another secret. |
| `DeleteCodeRepository` | Deletes a repository by name. |
| `ListCodeRepositories` | Lists repositories with name and time filters, sorting and pagination. |
| `CreateModelPackageGroup` | Keeps a model package group; no model package is registered in one. |
| `DescribeModelPackageGroup` | Returns a group by name or ARN. |
| `ListModelPackageGroups` | Lists the caller's groups with name and time filters, sorting and pagination. |
| `DeleteModelPackageGroup` | Deletes a group by name or ARN, with its policy. |
| `PutModelPackageGroupPolicy` | Gives a group its resource policy, which IAM enforcement evaluates. |
| `GetModelPackageGroupPolicy` | Returns a group's resource policy. |
| `DeleteModelPackageGroupPolicy` | Takes a group's resource policy away. |
| `AddTags` | Adds tags to a model, endpoint config, endpoint, training job, domain, user profile, notebook instance, lifecycle configuration, code repository or model package group identified by ARN. |
| `ListTags` | Lists tags on a SageMaker resource identified by ARN. |
| `DeleteTags` | Removes tags by key from a SageMaker resource identified by ARN. |
<!-- floci:actions:end -->

Studio domains and user profiles are control-plane records. This emulation does not create EFS storage,
Studio applications, or an IAM Identity Center user. Domain and profile operations return `InService`
without waiting for those resources.

## Notebook instances

A [notebook instance](https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateNotebookInstance.html), a
[lifecycle configuration](https://docs.aws.amazon.com/sagemaker/latest/dg/notebook-lifecycle-config.html) and a
[Git repository](https://docs.aws.amazon.com/sagemaker/latest/dg/nbi-git-resource.html) are control-plane records: no
Jupyter server runs, no script or `git clone` either, so `DescribeNotebookInstance` gives no `Url` and
`CreatePresignedNotebookInstanceUrl` is not supported. A call takes effect at once: an instance is `InService` or
`Stopped` and never in a status between them. An update or a deletion needs a stopped one, and a volume can be made
larger but not smaller, as the API reference says.

An instance with a `SubnetId` gets a network interface in that subnet with its `SecurityGroupIds`, which no one can
delete while the instance has it and which goes with the instance. A lifecycle configuration and a repository an
instance names by its name must exist; a repository named by its URL is not looked at.

With IAM enforcement on, the caller also needs what the
[API permissions reference](https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html) lists
beside the SageMaker action and `iam:PassRole` on the instance's role. To create or start an instance these are, with
a subnet, `ec2:CreateNetworkInterface` in it and with its groups, `ec2:DescribeSecurityGroups`, `ec2:DescribeSubnets`
and `ec2:DescribeVpcs`, on a start `ec2:DescribeNetworkInterfaces` too; with a `KmsKeyId`, `kms:DescribeKey` and
`kms:CreateGrant` on the key; and `secretsmanager:GetSecretValue` on the secret of each repository it names. To delete
one they are `ec2:DeleteNetworkInterface` on its interface and `kms:DescribeKey` on its key. The volume is not
encrypted and the secret's value is not read.

## Model package groups

A [model package group](https://docs.aws.amazon.com/sagemaker/latest/dg/model-registry-model-group.html) is a record
with its tags and resource policy; the calls on model packages are not supported, so a group stays empty. With IAM
enforcement on, the [policy](https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_PutModelPackageGroupPolicy.html)
decides a request on the group with the caller's own policies: a `Deny` in it holds for every caller, and another
account reaches the group by its ARN only where the policy allows it. Groups are not shared through AWS RAM, so
`ListModelPackageGroups` with `CrossAccountFilterOption` `CrossAccount` gives none.

## Training contract

`CreateTrainingJob` starts `AlgorithmSpecification.TrainingImage` with command `train` unless `ContainerEntrypoint`/`ContainerArguments` are supplied. Floci writes SageMaker config files under `/opt/ml/input/config`, downloads channel data from S3 into `/opt/ml/input/data/<channel>`, waits for container exit, and uploads `/opt/ml/model` as `model.tar.gz` under `OutputDataConfig.S3OutputPath/<TrainingJobName>/output/`.

When the container exits with a non-zero code, the `FailureReason` in `DescribeTrainingJob` is the first 1024 characters of `/opt/ml/output/failure`, without leading or trailing whitespace. If the container did not write that file, or left it blank, `FailureReason` is the end of its stderr, or the exit code when stderr is empty too.

The variables in `Environment` are set in the training container, up to 100 of them. Floci also sets `TRAINING_JOB_NAME`, `TRAINING_JOB_ARN`, `SAGEMAKER_REGION`, `AWS_REGION`, `AWS_DEFAULT_REGION`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `AWS_ENDPOINT_URL` and `FLOCI_ENDPOINT`; with [IAM enforcement](iam.md) on it sets no AWS credentials, and the ones in `Environment` reach the container. AWS does not document what happens when `Environment` has a name the service sets too; in Floci the container gets Floci's value, and `DescribeTrainingJob` returns the value from the request.

`StopTrainingJob` and a job that reaches `StoppingCondition.MaxRuntimeInSeconds` send the container SIGTERM and give it 120 seconds to save its model before it is killed. What is then in `/opt/ml/model` is uploaded as usual, and the job ends as `Stopped`. The secondary status is `MaxRuntimeExceeded` when the time limit ended it.

With a [storage mode](../configuration/storage.md) that keeps the jobs over a restart, Floci takes up every job that had not ended when it stopped:

- A job whose container still runs is followed to its end. Its log goes on from there, without what the container wrote while Floci was stopped, and `MaxRuntimeInSeconds` counts from the job's first start.
- A job whose container has ended meanwhile gets the end its exit code says: `Completed` with its model artifacts, or `Failed` with its failure reason.
- A job whose container is gone, and with it the exit code, is `Failed` with a `FailureReason` that says so. So is one that was still running when Floci shut down, since a shutdown removes the containers, and one that had not begun to train.
- A job that was `Stopping` becomes `Stopped`, with its model when its container is still there.

While Docker does not answer, a job stays as it is and Docker is asked again. A container that belongs to another Floci is left alone, and so is one that a run in memory knows from the [seed files](../configuration/shared-core.md) of a state directory.

## GPU-backed training

On AWS, `ResourceConfig.InstanceType` *is* the hardware: `ml.g5.xlarge` provisions a machine that physically has one A10G. Floci has one host with whatever cards it has, so a GPU instance type is served by substituting a local device. That substitution is off by default and the SDK request is unchanged either way.

How many accelerators each `ml.*` type carries is a property of AWS, so it ships with Floci in `sagemaker/instance-type-catalog.yaml`. Configuration covers only the local decision of which of this machine's devices may be handed out:

```yaml
floci:
  services:
    sagemaker:
      gpu:
        enabled: true
        mode: cdi            # cdi | device-ids | count
        devices:
          - nvidia.com/gpu=GPU-0e1f2a3b
```

| Setting | Meaning |
| --- | --- |
| `enabled` | Off by default. While off, every training container is CPU-only, exactly as before. |
| `mode` | How the request reaches the daemon. `cdi` names [Container Device Interface](https://github.com/cncf-tags/container-device-interface) devices, `device-ids` uses daemon device ids, and `count` asks for a number and lets the daemon choose. |
| `devices` | The devices Floci may use, for `cdi` and `device-ids`. Unset allows none, so a shared machine does not hand over every GPU by default. Name every device the same way, all by index or all by GPU UUID: a list that mixes them could name one card twice, which would count it as two, and is refused, as is one that mixes whole cards with slices of cards (`MIG-` UUIDs) or writes one index two ways (`0` and `00`). Ignored by `count`. |

EC2 instances have settings of their own under `floci.services.ec2.gpu`, so enabling one service never hands GPUs to the other (see [EC2 GPU instance types](ec2.md#gpu-instance-types)).

`mode` defaults to `cdi` because daemons differ: Podman resolves only CDI and will accept a count request while attaching no device ([containers/podman#22645](https://github.com/containers/podman/issues/22645)). Choosing CDI means a misconfiguration fails the container start rather than quietly training on CPU. Use `count` or `device-ids` against Docker.

Floci does not reserve configured devices across concurrent training jobs. In `cdi` and `device-ids` modes, each job takes the first devices it needs from the allowlist, so two simultaneous one-GPU jobs can target the same local card and contend for memory.

A training job fails with an explanatory `FailureReason`, rather than running on CPU, when:

- the instance type belongs to a GPU family (`ml.g*`, `ml.p*`, `ml.inf*`, `ml.trn*`) that the catalog does not list, so its accelerator count is unknown
- fewer devices are allowed than the instance type needs
- `cdi` or `device-ids` is selected with no `devices` configured
- `devices` names its devices in more than one way
- `InstanceCount` is above one, since Floci runs a job as a single container

Only the accelerator is substituted. An instance type also implies vCPU and memory, which Floci does not emulate for any service: EC2 instance types are metadata for `DescribeInstanceTypes` and do not size containers, and RDS records `DBInstanceClass` without acting on it. Resource limits are applied only where an API supplies an explicit number, as Lambda's `MemorySize` does.

## Image pulls under IAM enforcement

With IAM enforcement on, a training job or endpoint whose image is in a private ECR repository pulls it with its
execution role: the training job's `RoleArn` (stored, and returned by `DescribeTrainingJob`) or the model's
`ExecutionRoleArn` for an endpoint. The role must trust `sagemaker.amazonaws.com`, and the role's ECR permissions
(`ecr:GetAuthorizationToken`, `ecr:BatchCheckLayerAvailability`, `ecr:GetDownloadUrlForLayer`, `ecr:BatchGetImage`)
and the repository policy are evaluated for the pull. A job or endpoint without a usable role fails with
`AccessDeniedException` naming what is missing, and its image is not taken from the local image cache. Images outside
ECR are unaffected.

## KMS keys {#kms-keys}

A request can name the key that encrypts a volume: `CreateDomain` as `KmsKeyId`, `CreateTrainingJob` as
`ResourceConfig.VolumeKmsKeyId`, and `CreateEndpointConfig` as `KmsKeyId` for the endpoints it configures. Floci stores
the key and encrypts nothing with it. With [IAM enforcement](iam.md) on, whoever makes a domain, an endpoint or a
training job also needs what the [API permissions
reference](https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html) lists on the key:

| Request | On the key |
| --- | --- |
| `CreateDomain` | `kms:CreateGrant`, `kms:Decrypt`, `kms:DescribeKey` and `kms:GenerateDataKeyWithoutPlaintext` |
| `CreateEndpoint`, `UpdateEndpoint` with a configuration that has a key | `kms:CreateGrant` |
| `CreateTrainingJob` | `kms:CreateGrant`, of the job's `RoleArn` or else of the caller |

- The reference lists nothing for `UpdateEndpoint`. The key's policy ["must grant permission to the IAM role that you
  specify in your `CreateEndpoint`, `UpdateEndpoint`
  requests"](https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_CreateEndpointConfig.html), so both need the
  same. `CreateEndpointConfig` needs nothing on the key, as the reference lists nothing for it.
- A domain's `HomeEfsFileSystemKmsKeyId`, the former name of `KmsKeyId`, needs the same where it is given alone.
- A domain or an endpoint of a stack needs them of whoever the stack acts as, an endpoint also when an update gives it
  another configuration.
- The caller's requests carry `kms:ViaService` as `sagemaker.<region>.amazonaws.com`. AWS doesn't say whom a grant is
  for or which encryption context they carry, so a policy that limits them by either refuses the request.
- A caller of a domain or an endpoint without a permission gets `AccessDeniedException` with the message of AWS KMS, and
  a key that is asymmetric, disabled, pending deletion or not in the Region is refused with `ValidationException`. AWS
  documents neither answer. With enforcement off any key is taken for these.

A training job's key is [checked as AWS describes
it](https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training.html), with IAM enforcement on or off:

- `CreateTrainingJob` refuses an alias (`VolumeKmsKeyId can not be Key Alias`) and the ARN of a key in another Region
  (`Cross-region keys are not supported`) with `ValidationException`.
- Any other key is taken, and a job that can't use it is `Failed` at once with the `FailureReason` AWS lists: `KMS Key
  not found`, `Unable to use KMS key ... please check KMS key state` for one that is disabled or pending deletion, and
  with enforcement on `Access denied to KMS Key`. AWS gives no reason for an asymmetric key; the job fails with the one
  AWS KMS gives.
- With enforcement on, the job's `RoleArn` is asked for `kms:CreateGrant` first, a role that doesn't trust
  `sagemaker.amazonaws.com` left out, and then the caller. The role's request comes [through no other
  service](https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training-permissions.html), so it has no
  `kms:ViaService`, `kms:GrantIsForAWSResource` or `aws:CalledVia`, which the caller's has; the grant is for the
  operations AWS lists there (`kms:GrantOperations`).

What a notebook instance needs is [under notebook instances](#notebook-instances). Floci makes no grant.

## S3 access under IAM enforcement

With IAM enforcement on, SageMaker uses S3 as the same role: an endpoint reads its model's `ModelDataUrl` as the model's
`ExecutionRoleArn` (`s3:GetObject`), and a training job lists and reads its input channels and writes
`model.tar.gz` as its `RoleArn` (`s3:ListBucket`, `s3:GetObject`, `s3:PutObject`), as in the
[execution role permissions](https://docs.aws.amazon.com/sagemaker/latest/dg/sagemaker-roles.html) AWS gives. A job's
[`OutputDataConfig.KmsKeyId`](https://docs.aws.amazon.com/sagemaker/latest/APIReference/API_OutputDataConfig.html), a
key or an alias, encrypts `model.tar.gz`, with enforcement on or off, and the role has to be allowed to use it. The
role's policies, the bucket's policy and the KMS key of an encrypted object decide each call. An endpoint or job whose role is
missing, does not trust `sagemaker.amazonaws.com` or may not make the call fails with the reason in `FailureReason`.

An [asynchronous inference](#asynchronous-inference) reads its `InputLocation` (`s3:GetObject`), writes its output and
failure (`s3:PutObject`) and publishes to `SuccessTopic` and `ErrorTopic` (`sns:Publish`, and the use of the topic's KMS
key) as the `ExecutionRoleArn` of the model the endpoint served when it took the request. An input that may not be read
or an output that may not be written fails the inference with the reason. A failure that may not be written and a topic
that may not be told are in Floci's own log alone.

The role's trust policy is evaluated with the
[`aws:SourceArn`](https://docs.aws.amazon.com/sagemaker/latest/dg/security-confused-deputy-prevention.html) AWS documents:
the training job's ARN for a job, and `arn:aws:sagemaker:<region>:<account>:*`, not the endpoint's ARN, for an endpoint.

## Logs under IAM enforcement

With IAM enforcement on, a training job's output goes to `/aws/sagemaker/TrainingJobs` as its `RoleArn`, and an
endpoint's to `/aws/sagemaker/Endpoints/<EndpointName>` as the `ExecutionRoleArn` of its model. The
[execution role permissions](https://docs.aws.amazon.com/sagemaker/latest/dg/sagemaker-roles.html) of both include
`logs:CreateLogGroup`, `logs:CreateLogStream` and `logs:PutLogEvents`. Floci asks for `logs:CreateLogGroup` only while
the log group does not exist. A job whose role may not write its logs still trains and such an endpoint still serves, and
the output is in Floci's own log alone. AWS documents no failure for either, and what AWS does was not measured.

## Endpoint hosting

`CreateEndpoint` starts the model image as a long-lived Docker container with command `serve`, port `8080`, `/ping` health checks, and `/invocations` runtime proxying. `ModelDataUrl` artifacts are downloaded from S3 and placed in `/opt/ml/model`. An invocation passes its `Content-Type`, `Accept` and `X-Amzn-SageMaker-Target-Model` headers on to the container; Floci does not load the models of a multi-model endpoint itself. An endpoint has one container: one whose model names more than one in `Containers` ends `Failed`, and no container is started for it.

`InvokeEndpointWithResponseStream` calls the same `/invocations` and sends each piece of the container's answer as a `PayloadPart` event as it arrives, so a container that streams its answer is seen streaming. It passes on `Content-Type`, `X-Amzn-SageMaker-Accept` (as `Accept`) and `X-Amzn-SageMaker-Custom-Attributes`, and returns the container's content type and custom attributes and the variant that answered. A container that answers 4xx or 5xx gives `ModelError` (424). Once the stream has started, an answer that breaks off ends it with `ModelStreamError` `StreamBroken`, and one that is not finished within 8 minutes with `ModelInvocationTimeExceeded`. An endpoint runs its first production variant only, so a `TargetVariant` naming another one is refused. The inference component, session, target container, inference ID and prefix-aware ID headers are accepted and have no effect.

### Asynchronous inference

An endpoint whose configuration has an `AsyncInferenceConfig` takes `InvokeEndpointAsync` only, and the other two runtime operations refuse it. The call answers 202 with the inference ID and where the outcome will be. The request then waits in the endpoint's queue, goes to the container's `/invocations`, and the answer is written to `S3OutputPath`. The input is either `Body`, up to 128,000 bytes, or an object of up to 1 GB that `InputLocation` names.

- `S3OutputPathExtension` and `Filename` shape the output's key, which is `<inference ID>.out` without them. A failure goes to `S3FailurePath` as `<inference ID>-error.out`: the container's answer when it was 4xx or 5xx, otherwise the reason. Outputs are encrypted with `KmsKeyId` when it is set.
- `SuccessTopic` and `ErrorTopic` get an `InferenceResult` message for each outcome, with the response in it when `IncludeInferenceResponseIn` asks for it and it is at most 128 KB. `CreateEndpoint` and `UpdateEndpoint` send both topics a `TestNotification`.
- `MaxConcurrentInvocationsPerInstance` limits how many invocations run at once, 4 when it is not set. An invocation that waits longer than `RequestTTLSeconds` or runs longer than `InvocationTimeoutSeconds` fails. A failed invocation is not retried.
- An endpoint keeps the `AsyncInferenceConfig` it was created or last updated with, whatever happens to its endpoint configuration afterwards. A request that waits while `UpdateEndpoint` restarts the container is sent once the endpoint is `InService` again, under the new limit, and fails when the endpoint is no longer asynchronous. Requests still waiting are lost when the endpoint is deleted or Floci restarts.
- S3 locations are read as `s3://` only. Floci does not publish the CloudWatch metrics or the data log of an asynchronous endpoint.

Endpoint container stdout and stderr are forwarded to CloudWatch Logs in the endpoint's account and Region.
The log group is `/aws/sagemaker/Endpoints/<EndpointName>`, with the hosted variant and local container ID
forming the stream name `<VariantName>/<ContainerId>`.

Endpoint containers are CPU-only for now; the `gpu` settings above apply to training jobs.

The model's and the training job's execution roles are not vended: with IAM enforcement on, endpoint and training
containers get no AWS credentials from Floci (see [Workloads Floci launches, under IAM enforcement](../configuration/multi-account.md#workloads-floci-launches-under-iam-enforcement)).

Floci stops endpoint containers when it shuts down. With persistent storage, each endpoint that was `InService` or still `Creating` goes back to `Creating` when Floci starts again. Its container is started afresh from its endpoint config and model, `ModelDataUrl` included, and the endpoint reports `InService` once `/ping` answers. If the container can't be started, the endpoint reports `Failed` with the reason, for instance when its model was deleted. A container a crash left running is replaced, a `Failed` endpoint stays as it is, and one a crash left `Deleting` is deleted with its container. Endpoint containers are named after the endpoint's account, Region and name, so endpoints of the same name in two accounts or Regions don't share one.

## CloudFormation

A stack creates, updates and deletes
[`AWS::SageMaker::Model`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-model.html),
[`EndpointConfig`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-endpointconfig.html),
[`Endpoint`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-endpoint.html),
[`Domain`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-domain.html),
[`UserProfile`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-userprofile.html),
[`NotebookInstance`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-notebookinstance.html),
[`NotebookInstanceLifecycleConfig`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-notebookinstancelifecycleconfig.html),
[`CodeRepository`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-coderepository.html) and
[`ModelPackageGroup`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-sagemaker-modelpackagegroup.html).

- The stack waits until an endpoint is `InService`. One whose container does not start fails the stack with the
  endpoint's `FailureReason`, and a failed update starts the former configuration again.
- `ExecutionRoleArn` of a model or endpoint configuration needs `iam:PassRole` for `sagemaker.amazonaws.com`, as in the
  direct calls.
- `DescribeModel` and `DescribeEndpointConfig` return the other settings, like `EnableNetworkIsolation`,
  `DataCaptureConfig` or `KmsKeyId`, but they change nothing for the container: it is not isolated, nothing is captured
  and no volume is encrypted.
- `DeploymentConfig` and the `Retain` settings of an endpoint are ignored: its container is replaced at once.
- `Ref` returns the ID of a domain, and `<profile name>|<domain ID>` for a user profile. An update keeps a setting that
  the template drops, as `UpdateDomain` and `UpdateUserProfile` do, and a failed one puts the former settings back.
- The roles in the settings of a domain or user profile need `iam:PassRole` for `sagemaker.amazonaws.com`.
- A domain has no file system, security groups or IAM Identity Center application of its own, so `Url`,
  `HomeEfsFileSystemId` and the like have no value. One that still has user profiles is not deleted.
- `Ref` returns the ARN of the last four types. An update keeps a setting that the template drops, except for
  `ModelPackageGroupPolicy`, whose policy it deletes, and a failed one puts the former settings back.
- An update of a notebook instance that runs stops it, changes it and starts it again, and a deletion stops it first.
  With IAM enforcement on, that takes `sagemaker:StopNotebookInstance` and, for an update or its rollback,
  `sagemaker:StartNotebookInstance`, along with what the direct calls need.

## Examples

```python
import boto3
sm = boto3.client("sagemaker", endpoint_url="http://localhost:4566", region_name="us-east-1")
sm.create_model(ModelName="m", PrimaryContainer={"Image":"my-image"}, ExecutionRoleArn="arn:aws:iam::000000000000:role/r")
sm.create_endpoint_config(EndpointConfigName="cfg", ProductionVariants=[{"VariantName":"AllTraffic","ModelName":"m","InitialInstanceCount":1,"InstanceType":"ml.t2.medium"}])
sm.create_endpoint(EndpointName="ep", EndpointConfigName="cfg")
```

```bash
aws --endpoint-url=http://localhost:4566 sagemaker list-models
```
