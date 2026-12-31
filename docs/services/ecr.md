# ECR

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonEC2ContainerRegistry_V20150921.*`) for the control plane.
**Data plane:** OCI Distribution Spec v2 (`/v2/...`), proxied by Floci to a real `registry:2` container.
**Endpoint:** `POST http://localhost:4566/` (or `https://...`) for the control plane; `<account>.dkr.ecr.<region>.localhost:4566/<repo>` (HTTP) or `<account>.dkr.ecr.<region>.localhost.floci.io:4566/<repo>` (TLS) for `docker push` / `docker pull`.

## Supported Actions

| Action | Description |
| --- | --- |
| `RegisterPullTimeUpdateExclusion` / `DeregisterPullTimeUpdateExclusion` | Store or remove an IAM principal excluded from pull time updates (stored, not applied) |
| `ListPullTimeUpdateExclusions` | List the registry's excluded principal ARNs with pagination |
| `CreateRepository` | Create a new repository, optionally encrypted with an [AWS KMS key](#kms-keys) (lazy-starts the backing registry on first call) |
| `CreatePullThroughCacheRule` | Create and persist pull-through cache rule configuration |
| `DescribePullThroughCacheRules` | List or filter pull-through cache rules with pagination |
| `UpdatePullThroughCacheRule` | Update a rule's credential or custom role |
| `ValidatePullThroughCacheRule` | Validate that a configured rule exists and report it as usable |
| `DeletePullThroughCacheRule` | Delete a pull-through cache rule by repository prefix |
| `CreateRepositoryCreationTemplate` | Store a repository creation template under its prefix (recorded, not applied) |
| `DescribeRepositoryCreationTemplates` | List templates, or those for given prefixes, with pagination |
| `UpdateRepositoryCreationTemplate` | Replace the fields a request sets on a template |
| `DeleteRepositoryCreationTemplate` | Delete a template by prefix |
| `DescribeRepositories` | Page repositories or fetch by name |
| `DeleteRepository` | Delete a repository (with `force=true` semantics for non-empty repos) |
| `GetAuthorizationToken` | Returns a docker-login token + proxy endpoint |
| `ListImages` | Enumerate paginated tags and digests in a repository, tagged and untagged, filtered by `tagStatus` and `imageStatus` |
| `DescribeImages` | Image metadata: digest, size, push timestamp, manifest media type, `imageStatus` |
| `BatchGetImage` | Fetch image manifests, honoring `acceptedMediaTypes` |
| `BatchDeleteImage` | Delete images by tag or digest; a tag delete removes only that tag |
| `PutImage` | Write an image manifest under a tag, or under its digest, into the backing registry |
| `BatchCheckLayerAvailability` | Report which layers a repository holds, with their sizes |
| `GetDownloadUrlForLayer` | Return the layer's address on Floci's registry endpoint |
| `InitiateLayerUpload` | Open a layer upload backed by a registry upload session |
| `UploadLayerPart` | Send the next part of a layer upload |
| `CompleteLayerUpload` | Store an uploaded layer under its digest |
| `PutImageTagMutability` | Set tag mutability and wildcard exclusion filters |
| `PutImageScanningConfiguration` | Set a repository's `scanOnPush` flag and return the updated configuration; a non-boolean value is rejected |
| `BatchGetRepositoryScanningConfiguration` | Report each repository's `scanOnPush` setting with a derived `scanFrequency` (`SCAN_ON_PUSH` or `MANUAL`); a missing repository fails the whole batch instead of appearing in `failures` |
| `TagResource` / `UntagResource` / `ListTagsForResource` | Resource tagging |
| `PutLifecyclePolicy` / `GetLifecyclePolicy` / `DeleteLifecyclePolicy` | Lifecycle policies, applied by a background sweep (see [Lifecycle policies](#lifecycle-policies)) |
| `StartLifecyclePolicyPreview` / `GetLifecyclePolicyPreview` | Preview which images a lifecycle policy expires, without applying it (see [Lifecycle policy previews](#lifecycle-policy-previews)) |
| `SetRepositoryPolicy` / `GetRepositoryPolicy` / `DeleteRepositoryPolicy` | Repository policy, evaluated with [IAM enforcement](#cross-account-repository-reads) on |
| `PutRegistryPolicy` / `GetRegistryPolicy` / `DeleteRegistryPolicy` | Registry policy, evaluated with [IAM enforcement](#cross-account-repository-reads) on |
| `PutReplicationConfiguration` / `DescribeRegistry` | Store the registry's replication rules and return them with the registry ID (stored, not acted on) |
| `PutRegistryScanningConfiguration` / `GetRegistryScanningConfiguration` | Store the registry's scan type and scanning rules (stored, not acted on) |
| `GetAccountSetting` / `PutAccountSetting` | Read and store account settings for the registry (stored, not acted on) |

`PutLifecyclePolicy` checks that the document is one JSON object with a nonempty
`rules` array and unique positive integer priorities. Rejected documents return
`InvalidParameterException` without replacing the prior policy. Storage validates the policy; the background lifecycle sweep applies it separately.
Preview evaluation is described below.

`GetAccountSetting` and `PutAccountSetting` keep values per account and Region.
Supported names are `BASIC_SCAN_TYPE_VERSION` (`AWS_NATIVE`), `REGISTRY_POLICY_SCOPE`
(`V2`), and `BLOB_MOUNTING` (`ENABLED` or `DISABLED`). Floci defaults to `AWS_NATIVE`,
`V2`, and `DISABLED`, respectively. Unsupported setting names and values return
`ValidationException`. Requests are checked against the vendored ECR model: missing
or non-string members and names outside 1-64 characters return `InvalidParameterException`.
These settings are metadata only: they do not start scanning, enforce registry policies,
or change the registry's blob upload behavior.

`ListImages` and `DescribeImages` accept `maxResults` from 1 to 1000 (default 100) and
return `nextToken` when another page remains. Tokens are scoped to the action, region,
registry, repository, `tagStatus` filter and `imageStatus` filter; local pages use stable tag
order. `ListImages` and `DescribeImages` also list untagged images by digest, taken from the
recorded pushes, and honour `filter.tagStatus` (`TAGGED`, `UNTAGGED` or `ANY`) and
`filter.imageStatus` (`ACTIVE`, `ARCHIVED`, `ACTIVATING` or `ANY`). Floci keeps every image in
standard storage, so `ACTIVE`, `ANY` and an absent status return the same listing, while
`ARCHIVED` and `ACTIVATING` return no image and no token without contacting the registry, so
they answer empty even when no Docker daemon is reachable. `ANY` and `UNTAGGED` cost one
manifest HEAD per tag while an untagged digest is recorded. With explicit `imageIds`,
`DescribeImages` refuses `maxResults` or `nextToken` with `InvalidParameterException`, returns
the requested images, and applies neither filter, because telling tagged from untagged for an
explicit id would need the same walk of every tag. A registry error fails the call instead of
returning an empty list, except where the status filter already decides that no image matches.

`ListImages` and `DescribeImages` requests are checked against the vendored model: an
empty `imageIds` list, an unknown `tagStatus` or `imageStatus`, or a missing `repositoryName`
is refused with the model's message, as AWS does. `DescribeImages` reports each image it
returns with `imageStatus` `ACTIVE`, the status AWS gives an image in standard storage.

### Admin Endpoints

| Endpoint | Description |
| --- | --- |
| `POST /_floci/ecr/gc` | Run garbage collection on the backing `registry:2` container to reclaim disk after image deletions |

## Emulation Behavior

- **Real OCI registry backing.** A single shared `registry:2` container per Floci instance stores all repositories. Floci proxies Docker Distribution traffic to it and starts it lazily on the first ECR API call. The container is reused across Floci restarts (`keep-running-on-shutdown: true` by default), so pushed image bytes survive restarts.
- **TLS registry data plane.** Real AWS ECR is HTTPS-only. When TLS is enabled (`FLOCI_TLS_ENABLED=true`), Floci serves the registry data plane over TLS at `<account>.dkr.ecr.<region>.localhost.floci.io:<port>/<repo>`. The server certificate automatically includes regional wildcards `*.dkr.ecr.<region>.localhost.floci.io` for every advertised AWS region as Subject Alternative Names (SANs). Container runtimes and tools (Docker, containerd, nerdctl, podman) connect over HTTPS after trusting Floci's root CA certificate (`GET /_floci/ca.pem` or system trust store). The plain HTTP loopback path (`<account>.dkr.ecr.<region>.localhost:<port>`) remains fully supported without changes.
- **Advertise TLS addresses.** Set `FLOCI_SERVICES_ECR_TLS_URI=true` together with `FLOCI_TLS_ENABLED=true` to return the TLS hostname in `repositoryUri` and an HTTPS `proxyEndpoint` from `GetAuthorizationToken`. This opt-in defaults to `false`. With `uri-style: path`, the URI becomes `localhost.floci.io:<port>/<account>/<region>/<repo>` and the login endpoint is `https://localhost.floci.io:<port>`. Its regionless `GET /v2/` login probe validates an issued password without a Region in the URL; subsequent repository requests still require the password's issuing Region. Existing repository records acquire the current URI when described or returned by deletion. If global TLS is disabled, the option has no effect. Clients must trust the Floci CA, or the configured certificate must cover the advertised names.
- **Storage cleanup.** `DeleteRepository --force` removes repository manifests, including untagged manifests. When it deletes the final repository, or when a non-retained runtime stops, Floci removes the named registry volume only in `memory` mode or when `prune-volumes-on-delete: true`, and never one that another state directory created, or whose registry another Floci has now. A volume without the label of a state directory, made by a Floci in `memory` mode or by an earlier version, goes only when this run made it and no other Floci has used the registry since: another one can have pushed images into it. A warning names one that stays. With [seed files](../configuration/shared-core.md#memory-seed-files), a run in `memory` mode works on the registry of the state directory they come from: images that a call, a lifecycle policy or an account's closing deletes there are gone for that directory too.
- **Loopback URI scheme.** Repository URIs follow `<account>.dkr.ecr.<region>.localhost:<flociPort>/<repoName>`. RFC 6761 reserves `*.localhost` to resolve to the loopback address, and a Docker daemon with the classic image store auto-trusts loopback as an insecure registry, so `docker push` and `docker pull` work without daemon configuration. A Linux daemon with the containerd image store, the default from Docker Engine 29, reaches only `localhost` and `127.0.0.1` over plain HTTP and takes `*.localhost` for an HTTPS registry: use the `path` URI style (`localhost:<flociPort>/<account>/<region>/<repo>`, `floci.services.ecr.uri-style: path`) there, as well as where `*.localhost` resolution misbehaves.

- **Native registry hostnames.** The data plane also recognizes `<account>.dkr.ecr.<region>.<partition DNS suffix>` in the request host or a registry mirror's `ns` query parameter. The region's partition must match the suffix. These requests retain the same account/Region storage isolation, upload continuation paths and immutable-tag enforcement as local hostnames. Clients using native names must route them to Floci and trust its TLS certificate, as Floci's DNS does for the containers it starts with `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true` and as clients such as Flux with `provider: aws` need (see [Transparent endpoints](../configuration/environment-variables.md#transparent-endpoints)); advertised repository URIs and login endpoints retain their configured local form.
- **Image tag mutability.** `IMMUTABLE` repositories allow the first manifest write for a tag and reject every replacement. `IMMUTABLE_WITH_EXCLUSION` rejects replacements except for the tags an exclusion filter matches, and `MUTABLE_WITH_EXCLUSION` rejects replacements only for the tags a filter matches. `CreateRepository` and `PutImageTagMutability` take up to five `WILDCARD` filters (`*` matches any run of characters, and the whole tag must match). `PutImageTagMutability` replaces the stored filters, so a request without them clears them. For `AWS::ECR::Repository`, set `ImageTagMutabilityExclusionFilters`; CloudFormation restores the previous filters if the stack update rolls back, and refuses a filter object given in place of the list before it changes the repository. An exclusion mode needs one to five filters, and `MUTABLE` or `IMMUTABLE` takes none; a violation, an unknown mode or a filter that is only `*` is refused with `InvalidParameterException` in ECR's wording. Duplicate filters are accepted. The proxy forwards blob uploads and digest-addressed manifests unchanged. `PutImage` follows the same rule and answers `ImageTagAlreadyExistsException` (`ImageAlreadyExistsException` when the manifest is the one already stored under that tag); a `docker push` and a `PutImage` of the same tag cannot both succeed.
- **Pushing through the API.** `PutImage` and the layer API write to the same `registry:2` container as `docker push`, so an image written through the API is the one `docker pull` and `BatchGetImage` return. Retagging without Docker works as on AWS: read the manifest with `batch-get-image`, then write it with `put-image --image-tag <new>`.
  - `PutImage` takes the media type from `imageManifestMediaType`, else from the manifest's own `mediaType`; a manifest with neither is `InvalidParameterException`, as on AWS. A tag outside ECR's rule (`[a-zA-Z0-9-_.]+`, at most 300 characters) is `InvalidParameterException` with ECR's message. The backing registry follows the OCI tag grammar, so Floci also refuses two kinds of tag ECR takes, with a message naming the limit: one starting with `.` or `-`, and one longer than 128 characters. A manifest whose layers the repository does not hold answers `LayersNotFoundException`; writing the manifest a tag already points at answers `ImageAlreadyExistsException`.
  - Layer uploads map onto the registry's upload sessions. `InitiateLayerUpload` reports a `partSize` of 10 MiB. Each part must start at the byte after the last one received and can be at most 20 MiB, and every part but the last must be at least 5 MiB (`LayerPartTooSmallException`). `CompleteLayerUpload` checks the digest (`InvalidLayerException`) and refuses a layer the repository already holds (`LayerAlreadyExistsException`).
  - Upload sessions live in memory: a restart ends them, and one left idle for a day is dropped.
  - `GetDownloadUrlForLayer` returns `<scheme>://<repository URI host>/v2/<repo>/blobs/<digest>`. In unauthenticated mode the URL works without credentials. With IAM enforcement enabled, downloading currently requires an ECR login password with layer-read permission; the URL is not self-authorizing like AWS's pre-signed S3 URL.
  - `BatchCheckLayerAvailability` lists held layers as `AVAILABLE`, and a layer the repository does not hold under `failures` as `MissingLayerDigest`.
- **Image deletion.** `BatchDeleteImage` follows the AWS rules. Deleting by `imageTag` removes only that tag: when other tags reference the same manifest they keep serving the shared digest, so `docker pull`, `batch-get-image` and `describe-images` by a surviving tag still find the image. The manifest is deleted once the last tag referencing it goes. Deleting by `imageDigest` removes the image together with all of its tags, and the response reports one `imageIds` entry per removed tag, as the API reference's example does. Unknown tags come back per entry under `failures` as `ImageNotFound`. A manifest write to the repository, a `docker push`, a `crane delete` or a `PutImage`, is coordinated with the delete that rewrites a shared manifest under its surviving tags, so a push that arrives during the delete is never overwritten by the restore; it waits and lands after it.
- **Authorization.** `GetAuthorizationToken` returns an opaque login password plus a proxy endpoint. With IAM enforcement enabled, the Floci registry proxy authenticates that password and checks repository permissions before forwarding requests to the backing `registry:2`. The backing `registry:2` itself takes only Floci's own requests (see [The backing registry](#the-backing-registry)).
- **Pull through cache rule configuration.** Pull-through cache rule actions persist AWS-compatible rule metadata with account and Region isolation. A rule created without `upstreamRepositoryPrefix` reports `ROOT` only when its upstream is another ECR registry; for any other upstream the field is left out of the response, as AWS does. A rule stored by an earlier Floci release keeps the `ROOT` it was saved with until it is recreated. `UpdatePullThroughCacheRule` preserves fields omitted by the request and refreshes `updatedAt`. `ValidatePullThroughCacheRule` checks that the rule exists and reports it as valid; Floci does not contact the upstream registry or validate credentials. Rules do not proxy or cache images from the configured upstream registry. A rule for Docker Hub, GitHub, GitLab, Azure or Chainguard needs a `credentialArn`, a rule for ECR Public, Quay or the Kubernetes registry [takes no credentials](https://docs.aws.amazon.com/AmazonECR/latest/userguide/pull-through-cache.html) in an update, and no rule may name the registry it caches in. Floci doesn't look the secret up.
- **Registry settings.** The registry policy, replication configuration and scanning configuration are kept per account and Region. The configurations are returned as written, the policy with the principals [it was put for](#cross-account-repository-reads). Floci does not replicate or scan images. With IAM enforcement on, the registry policy counts for requests on the registry's repositories, as a repository's own policy does.
  - Each request is checked against the constraints of the ECR service model, vendored in `src/main/resources/aws/ecr-request-shapes.json` by `tools/aws/regen_ecr_shapes.py`: member types, required members, lengths and counts, patterns and enum values. A request outside them is `InvalidParameterException` in ECR's form, `Invalid parameter at '<member>' failed to satisfy constraint: '<rule>'`. The operations on a repository, its images and its layers are checked the same way, so one without `repositoryName` is refused.
  - Concurrent writes to the policy, replication and scanning configuration, as Terraform makes, each keep their setting.
  - `GetRegistryPolicy` and `DeleteRegistryPolicy` answer `RegistryPolicyNotFoundException` when no policy is set. `PutRegistryPolicy` refuses text that is not a JSON object.
  - An empty `rules` list in `PutReplicationConfiguration` clears the configuration. `DescribeRegistry` returns `{"rules": []}` until rules are set.
  - The scanning configuration is `BASIC` with no rules until one is put. `CONTINUOUS_SCAN` is refused with `BASIC`, since AWS offers it only with enhanced scanning. `BatchGetRepositoryScanningConfiguration` still reports each repository's own `scanOnPush`. Missing repository names appear in `failures` with `REPOSITORY_NOT_FOUND`, alongside configurations for the names that exist.
- **Repository creation templates.** Templates are kept per account and Region, keyed by `prefix` (`ROOT` included). A new template defaults to `AES256` encryption and `MUTABLE` tags. `UpdateRepositoryCreationTemplate` replaces each field the request sets, an empty string or list clears it, and fields left out are kept. The exclusion filters are the exception: the model requires at least one, so `[]` is refused. Instead, an update that leaves the template in a mode without exclusions (`MUTABLE` or `IMMUTABLE`) drops the filters, which is what Terraform relies on, since it leaves the member out when the filters are removed. `DescribeRepositoryCreationTemplates` leaves out a requested prefix with no template rather than failing. Requests are checked against the vendored ECR model constraints, as the registry settings are, with `InvalidParameterException`. On top of the model, `appliedFor` must name at least one value, and policy text must be a JSON object. Nothing in Floci creates repositories through replication, pull through cache or create-on-push, so templates are never applied.
- **Manifest format negotiation.** `BatchGetImage` forwards the caller's `acceptedMediaTypes` as the upstream `Accept` header. Modern OCI manifests (`application/vnd.oci.image.manifest.v1+json`) and Docker v2 schema 2 are both supported.
- **Cross-account / cross-region isolation.** Internally the registry namespaces repositories as `<account>/<region>/<repoName>`, so the same repository name in different accounts or regions cannot collide. The data plane reads a repository in the account its registry host names, so a repository any account created takes pushes and pulls at `<account>.dkr.ecr.<region>...` with its own settings, `IMMUTABLE` tags included. A management call that names another account's `registryId` and a repository reads and changes that account's repository; with IAM enforcement on, that account's repository or registry policy must allow the caller as well, and a repository neither grants refuses every other account. `DescribeRepositories` without `repositoryNames` lists no repository of another account's registry, and `CreateRepository` never creates one there.
- **Unknown repositories.** A push or pull for a repository nobody created answers `404 NAME_UNKNOWN` (`The repository with name '<name>' does not exist in the registry with id '<account>'`) before any byte reaches the registry, as ECR does, rather than storing the image.
- **Reconcile on first start.** When the registry container starts, or is recovered after it stopped or disappeared, Floci queries `GET /v2/_catalog` and recreates `Repository` metadata entries for any namespaces present in the registry but missing from local storage, in the account each namespace belongs to. This means image bytes are never orphaned across restarts. Until the catalog has been read, a name without metadata answers `503 UNAVAILABLE` rather than `NAME_UNKNOWN`, since its images may be in the registry; a read that failed is retried on the next push or pull, at most every 30 seconds.

- **Registry startup readiness.** Starting or adopting a backing container waits for its `GET /v2/` endpoint before reporting it ready, even when repository metadata reconciliation is not registered. HTTP probes share a ten-second startup deadline. A timeout or interruption leaves startup unsuccessful; a later request can retry the same container, and normal shutdown still retires it when retention is disabled.
- **Upgrade from direct registry access.** Floci recreates an older backing container with the same volume and a loopback-only port binding. Repositories written through the former direct endpoint retain their physical paths and map to the default account and Region; their returned URI moves to port `4566`.
- **Lambda, ECS and EMR Serverless integration.** Image-backed Lambda functions (`PackageType=Image`), ECS task containers and the custom images of EMR Serverless applications (in its `docker` runner mode) reference the same loopback `repositoryUri`. Floci rewrites real-AWS-shaped `<account>.dkr.ecr.<region>.amazonaws.com/...` URIs to the loopback registry at pull time, path style on `localhost` (`localhost:<flociPort>/<account>/<region>/<repo>`) in either URI style and with or without TLS, an address a Linux Docker daemon pulls from over plain HTTP. On Docker Desktop the rewrite is `<account>.dkr.ecr.<region>.localhost:<flociPort>/<repo>` instead: Desktop's daemon runs in a VM and dials `localhost` there, where a host port Docker chose for Floci is not bound, while it sends `*.localhost` through its host proxy to the port Floci publishes. Floci asks the daemon once whether it is Docker Desktop. CDK's `DockerImageFunction` (which generates AWS-shaped URIs in CloudFormation templates) works without any user-side rewriting. With `FLOCI_DOCKER_IMAGE_REGISTRY_BASE` set, the rewritten reference, and a loopback `repositoryUri` named directly, are still pulled from Floci's registry: the base goes in front of the images a mirror holds, never of one on `localhost`.
- **Locally built images win in unauthenticated mode.** When IAM enforcement is disabled, an AWS-shaped URI that names an image already present on the Docker daemon is used as-is instead of being rewritten (`FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES`, default `true`). Build the image under the exact URI your function or task definition declares (`docker build -t <account>.dkr.ecr.<region>.amazonaws.com/<repo>:<tag> .`) and it runs without a push to the emulated registry, and without the registry container being started. The check uses the reference Floci would launch, so with `FLOCI_DOCKER_IMAGE_REGISTRY_BASE` set the image must be present as `<base>/<account>.dkr.ecr.<region>.amazonaws.com/<repo>:<tag>`. Enforced mode checks the workload's permissions and pulls through the registry even when an image is cached.

## Lifecycle policies

`PutLifecyclePolicy`, and an `AWS::ECR::Repository` in CloudFormation, check the document
as ECR does, against the rules in the ECR user guide:

- The text is 100 to 30720 characters, as the API model bounds it.
- One to 50 rules, each with a unique positive `rulePriority`, a `selection` and an `action`.
- `tagStatus` is `tagged`, `untagged` or `any`. A `tagged` rule needs exactly one of `tagPrefixList` (at most 10 prefixes) and `tagPatternList`, and the other two statuses allow neither. A pattern can have at most four `*` wildcards.
- `countType` is `imageCountMoreThan`, `sinceImagePushed`, `sinceImagePulled` or `sinceImageTransitioned`. The three `since` types need `countUnit` `days`, and `imageCountMoreThan` takes no `countUnit`. `countNumber` is a positive integer, at least 90 for `sinceImageTransitioned`.
- `storageClass` is `standard`, the default, except for `sinceImageTransitioned`, which needs `archive`.
- `action.type` is `expire` or `transition`. An `expire` action carries nothing else, a `transition` needs `targetStorageClass` `archive`, and `sinceImageTransitioned` allows only `expire`.
- Among the rules selecting one storage class, an `any` rule has the highest `rulePriority`, so there is one at most, only one rule selects untagged images, and no tag prefix appears in two rules.

Values are matched exactly as the guide spells them, and a selection member the guide does not
list is refused. A refused document returns `InvalidParameterException` in ECR's message form,
`Invalid parameter at 'LifecyclePolicyText' failed to satisfy constraint: '...'`, with the prior
policy kept. As on ECR, malformed JSON, or a document that does not map onto ECR's rule types,
gives `Lifecycle policy parsing failure: ...`, a document breaking the JSON schema gives the schema
validator's own text after `Lifecycle policy validation failure: `, and a broken rule gives a sentence
naming it. Where ECR's wording is known, from refusals quoted publicly and replays recorded against
ECR, Floci uses it.

A background sweep applies every repository's policy every
`FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_INTERVAL_SECONDS` (60 by default). ECR expires an image within
24 hours of it meeting a rule, so the interval only bounds how late Floci is. The sweep follows the
evaluation rules in the user guide:

- The images are every manifest the registry holds for the repository, read from its storage: each tagged one with its tags, and the rest untagged. One pushed before Floci recorded push times counts as pushed when the sweep first sees it.
- Rules apply in `rulePriority` order. Each selects the images its tag filter matches. `imageCountMoreThan` marks all but the newest `countNumber` of them, and `sinceImagePushed` marks those pushed more than `countNumber` days ago. The push time is the `imagePushedAt` that `DescribeImages` reports.
- A rule never marks an image that a higher-priority rule selected, so one rule at most expires an image.
- An image named by a manifest list in the repository, such as one platform of a multi-arch image, is kept until the list is gone. A later sweep expires it if a rule still marks it.
- An artifact naming another image as its `subject`, such as a signature or an SBOM, is protected from the rules while the repository holds that image. It expires once the image is gone, whether the policy expired it or it was deleted with `BatchDeleteImage`.
- Floci keeps every image in standard storage, so a rule selecting `archive` storage selects nothing, and a `transition` rule moves nothing. The images a transition rule selects are still off-limits to lower-priority rules.
- Floci records no pull times, so a `sinceImagePulled` rule marks nothing. The images it selects are still off-limits to lower-priority rules.

`GetLifecyclePolicy` and `DeleteLifecyclePolicy` return `lastEvaluatedAt`, the time the sweep last
applied the current policy, or the epoch before it has. Floci keeps that time in memory, so after a
restart it reads as the epoch until the next sweep. `DeleteLifecyclePolicy` also returns the
policy it deleted. A policy stored before `PutLifecyclePolicy`
checked every rule, and that it now refuses, is not applied, and the sweep logs a warning for it.
The sweep reads a repository's images without holding up pushes to it, and takes the repository's
write lock only to expire what its policy selects. A push in between puts the expiry off to the next
sweep, and a policy put or deleted while the sweep applies the old one waits for it. The sweep
never starts the backing registry, so nothing expires while the registry is not running.
Blobs of expired images stay on disk until garbage collection runs; see
[Troubleshooting](#troubleshooting). Set `FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_ENABLED=false` to keep
policies without applying them.

## Lifecycle policy previews

`StartLifecyclePolicyPreview` evaluates the policy text it is given, or the repository's own policy
when it is given none, against the repository's images by the same rules the sweep applies, and
changes neither the policy nor an image. The text is checked as `PutLifecyclePolicy` checks it. With
no text and no policy on the repository it answers `LifecyclePolicyNotFoundException`. The preview
needs the backing registry, as `DescribeImages` does. Like the sweep, it reads the images without
holding up pushes; when a write lands while it reads, it reads them again, so a preview never mixes
two states of the repository. An image whose push Floci did not record counts as pushed when Floci
first saw it, and a tag that `PutImage` adds later does not change that time. A registry error fails
the start with `ServerException` and leaves the preview before it in place.

The evaluation finishes before `StartLifecyclePolicyPreview` answers. It answers `IN_PROGRESS`, as
the AWS example does, and `GetLifecyclePolicyPreview` then answers `COMPLETE`, so the
`LifecyclePolicyPreviewComplete` waiter returns on its first poll. While a start is still running,
`GetLifecyclePolicyPreview` answers `IN_PROGRESS`, and a second start for the repository is refused
with `LifecyclePolicyPreviewInProgressException`. A repository keeps its last preview until the next
one or its deletion. It is stored with the repository, so it survives a restart as the
[storage mode](../configuration/storage.md) keeps it; a repository created again under the same name
has none. `GetLifecyclePolicyPreview` before any preview answers
`LifecyclePolicyPreviewNotFoundException`, and never contacts or starts the registry.

- `previewResults` lists the images a rule expires, by digest, each with its tags, push time,
  `EXPIRE` action, `appliedRulePriority` and `STANDARD` storage class. An artifact the sweep removes
  only because the image it names is gone is not listed, as no rule applies to it.
- `filter.tagStatus` and `imageIds` narrow the results. `maxResults` and `nextToken` page them, and
  cannot be combined with `imageIds`. A `nextToken` belongs to the preview it came from: once a new
  preview replaces it, the token is refused as invalid.
- `summary.expiringImageTotalCount` counts the whole preview, whatever the request narrows.

Both actions take only the caller's own registry: a `registryId` of another account is refused with
`InvalidParameterException`, and a repository policy grants no preview across accounts. With IAM
enforcement on, they are checked on the repository's ARN with the current `aws:ResourceTag/` and
`ecr:ResourceTag/` values, and a refused request leaves the stored repository as it is.

## Pull-time update exclusions

Exclusions are stored per account and Region, with up to 100 registered IAM role or
user ARNs per registry. Registration returns the principal ARN and creation timestamp;
a duplicate is `ExclusionAlreadyExistsException`, and removing an unknown ARN is
`ExclusionNotFoundException`. Listing accepts `maxResults` from 1 to 1000 (default 100)
and returns a scoped `nextToken` when more results remain. Registry settings and
exclusions survive storage reloads together. Floci records this metadata without
changing image pull-time tracking.

## CloudFormation

`AWS::ECR::Repository` and the types for the registry itself are provisioned: `AWS::ECR::RegistryPolicy`,
`AWS::ECR::RepositoryCreationTemplate`, `AWS::ECR::PullThroughCacheRule` and the three below. As the settings are stored
and not acted on, so are those that a stack makes: no image is replicated or scanned.

| Type | `Ref` | `Fn::GetAtt` | Delete |
|---|---|---|---|
| `AWS::ECR::RegistryScanningConfiguration` | the registry ID | `RegistryId` | puts `BASIC` with no rules back |
| `AWS::ECR::ReplicationConfiguration` | the registry ID | `RegistryId` | clears the rules |
| `AWS::ECR::PullTimeUpdateExclusion` | the principal's ARN | none | removes the principal from the list |

`RegistryId` is read-only: a template that sets it is refused before the registry changes.

A registry has one scanning configuration and one replication configuration in each Region. As with AWS's resource
handler, a stack that creates replication rules fails when the registry has some already, and an update fails when
somebody removed them meanwhile. A scanning configuration takes the place of what the registry has. An update changes
the setting in place. A create or an update that is rolled back puts back what the registry had. A template that gives
the scanning configuration another logical ID keeps it: only the last resource that declares it resets the registry.
Replication rules under another logical ID fail the update, as the create behind it finds them. Another `PrincipalArn`
replaces an exclusion, and a principal the registry excludes already fails the stack before anything is created.

## Repositories created again under a name

A write that waits while its repository is deleted and created again under the same name does not
reach the new repository: neither its image metadata nor a preview of the old one is attached to it.
A deletion removes the repository's image metadata before the repository itself, so a deletion that
fails between the two leaves the repository and its preview without that metadata. A push through the
registry endpoint picks its repository before it waits for the repository's write lock, so Floci does
not promise to refuse every push that was waiting during the re-creation.

## AWS KMS keys {#kms-keys}

A repository whose `encryptionType` is `KMS` or `KMS_DSSE` is encrypted with the key `kmsKey` names by its ID, its ARN,
an alias or an alias ARN, or with the AWS managed key `aws/ecr` without one. The repository returns the key's own ARN,
and stays with that key when the alias moves. ECR creates two grants on a customer managed key for the repository, for
its own principal in the Region and limited to the encryption context `aws:ecr:arn` with the repository's ARN, and
retires them when the repository is deleted.

A `kmsKey` with `AES256` is an `InvalidParameterException`. A key that is not an enabled symmetric encryption key of the
repository's Region is refused with a `KmsException`: `The Amazon ECR action failed due to a KMS exception: ` and what
AWS KMS answers, whose error code is also the exception's `kmsError`. No repository is stored then.

With IAM enforcement on, who creates the repository needs `kms:DescribeKey` and `kms:CreateGrant` on the key, and who
deletes it `kms:RetireGrant`, as the
[user guide](https://docs.aws.amazon.com/AmazonECR/latest/userguide/encryption-at-rest.html) says. A stack's repository
needs them of whoever the stack acts as. Each request carries `kms:ViaService` as `ecr.<region>.amazonaws.com`, and the
ones for the grants carry `kms:GrantIsForAWSResource`, the grant's principals and operations and its encryption context.
A refusal is a `KmsException` too, with the answer of AWS KMS. The key policy of `aws/ecr` lets every principal of the
account create a repository, so only the deletion needs a permission there.

- The guide lists `kms:RetireGrant` among the creator's permissions too. ECR retires nothing at the create, so Floci
  asks for it at the deletion alone.
- AWS lists condition keys on the retired grant for `kms:RetireGrant`, such as `kms:GrantConstraintType`, and no page
  gives their values on ECR's request. A condition on one is undecided: an `Allow` with it does not hold and a `Deny`
  does.
- ECR's grants on `aws/ecr` are not listed. AWS KMS in Floci takes none on an AWS managed key.
- Floci does not encrypt the images it stores, so a key disabled after the create stops no push or pull.
- A repository stored by an earlier Floci version keeps the key as it was given, without grants. Deleting it needs
  `kms:RetireGrant` where the key exists.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ECR_ENABLED` | `true` | Enable the ECR control plane and lazy registry start |
| `FLOCI_SERVICES_ECR_REGISTRY_IMAGE` | `registry:2@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373` | Backing OCI registry image. The default keeps the `registry:2` tag and pins the multi-architecture index digest (amd64 and arm64), so a newly created registry container never runs a moved tag or an older cached `registry:2`. A value you set is used as given. |
| `FLOCI_SERVICES_ECR_REGISTRY_MEMORY_MB` | _(unset)_ | Positive memory limit in MiB for the backing registry container; unset preserves the Docker daemon default |
| `FLOCI_SERVICES_ECR_REGISTRY_CPU_UNITS` | _(unset)_ | Positive hard CPU quota in 1/1024 CPU units for the backing registry container; 1024 is one CPU; unset preserves the Docker daemon default. A surviving registry whose limits differ from a configured one is recreated on its existing data volume; with no limit configured it is adopted as is. A CPU quota needs the daemon's CFS quota support; without it Docker refuses to create the container. |
| `FLOCI_SERVICES_ECR_REGISTRY_CONTAINER_NAME` | `floci-ecr-registry` | Container name used for idempotent reuse across restarts |
| `FLOCI_SERVICES_ECR_REGISTRY_VOLUME` | _(unset)_ | Docker volume for the registry's data in place of Floci's own; see [Images that outlive Floci](#images-that-outlive-floci) |
| `FLOCI_SERVICES_ECR_ACCEPT_LOCAL_IMAGES` | `false` | Let `PutImage` take the manifest of an image that the Docker daemon has, although the repository lacks its layers; see [Images that Docker has](#images-that-docker-has) |
| `FLOCI_SERVICES_ECR_REGISTRY_BASE_PORT` | `5100` | First private loopback port for the backing registry |
| `FLOCI_SERVICES_ECR_REGISTRY_MAX_PORT` | `5199` | Last private loopback port for the backing registry |
| `FLOCI_SERVICES_ECR_DATA_PATH` | `./data/ecr` | Bind-mount root for the registry data directory |
| `FLOCI_SERVICES_ECR_KEEP_RUNNING_ON_SHUTDOWN` | `true` | Leave the registry container running so the next Floci start adopts it |
| `FLOCI_SERVICES_ECR_DOCKER_NETWORK` | ECR's backend network | Docker network the backing registry joins instead of ECR's own backend network. The registry then sits beside every other container on that network, which can reach it past ECR's checks |
| `FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_ENABLED` | `true` | Apply repository lifecycle policies in the background (see [Lifecycle policies](#lifecycle-policies)) |
| `FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_INTERVAL_SECONDS` | `60` | How often the lifecycle sweep runs |
| `FLOCI_SERVICES_ECR_URI_STYLE` | `hostname` | `hostname` = `*.dkr.ecr.<region>.localhost`; `path` = `localhost:<port>/<account>/<region>/<repo>` |
| `FLOCI_SERVICES_ECR_TLS_URI` | `false` | Report `localhost.floci.io` registry addresses and an HTTPS login endpoint when global `FLOCI_TLS_ENABLED` is also `true` |
| `FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES` | `true` | Use an AWS-shaped ECR image URI as-is when the Docker daemon already has that image, instead of rewriting it to the loopback registry |
| `FLOCI_SERVICES_ECR_TLS_ENABLED` | `false` | Reserved for future ACM-backed TLS |

When Docker reports the chosen registry port as already in use, for example by another emulator on the same daemon, Floci tries the next free port in the range. When no port in the range is free, startup fails and the error names the ports Docker refused. Any other startup error, such as an unreachable Docker daemon or a failed image pull, fails at once.

### Images that outlive Floci

A Floci that starts with nothing each time, as in a CI job, needs all images pushed again at each start. `FLOCI_SERVICES_ECR_REGISTRY_VOLUME` names a Docker volume for the registry's data that stays instead:

```bash
docker run -d -p 4566:4566 -v /var/run/docker.sock:/var/run/docker.sock \
  -e FLOCI_SERVICES_ECR_REGISTRY_VOLUME=shared-images floci/floci
```

- The next Floci with the volume has the images, with their tags, as soon as a repository of the same name is created in the same account and Region. `docker push` then sends only what is new.
- Repositories themselves are not taken over from the volume. Until somebody creates one, `DescribeRepositories` does not list it, and a stack that creates it does not find it there already.
- Floci never removes the volume, also not in `memory` mode or with `prune-volumes-on-delete: true`. Remove it yourself when no Floci uses it: `docker volume rm shared-images`. Docker makes it again at the next start.
- Give it to one Floci at a time: what one deletes is gone for the others, too.

### Images that Docker has

An image that the Docker daemon has already pulled from elsewhere takes time and space again when it is pushed: Docker compresses each layer once more, and the registry keeps a second copy. With `FLOCI_SERVICES_ECR_ACCEPT_LOCAL_IMAGES=true` its manifest is enough:

```bash
docker pull "$SOURCE@$DIGEST"
aws ecr batch-get-image --repository-name "$SOURCE_REPOSITORY" --image-ids "imageDigest=$DIGEST" \
  --query 'images[0].imageManifest' --output text | head -c -1 > manifest.json
aws --endpoint-url http://localhost:4566 ecr put-image --repository-name app --image-tag v1 \
  --image-manifest file://manifest.json
```

- The daemon has the image if one of its image IDs is the digest of the configuration that the manifest names. That is so with Docker's classic image store, not with the containerd one. For any other manifest whose layers are missing `PutImage` answers `LayersNotFoundException`, as on AWS.
- `DescribeImages` and `BatchGetImage` report the image as on AWS. Tasks, functions and `docker pull` on this daemon get exactly this image, and ask the registry for no more than its manifest.
- The repository does not get the layers, and says so: `BatchCheckLayerAvailability` reports them as missing. So a daemon that lacks the image cannot pull it, nor can an EKS node. If you need that, use `docker push`, which sends them.
- Keep the image in Docker for as long as a repository has its manifest, also from one start to the next where the registry keeps its volume. Once `docker image prune` has removed it, `BatchGetImage` still finds it, and every pull of it fails until Docker has it again.
- Any account that knows an image's manifest can put it into a repository of its own and run the image, without a permission for the repository that the image came from. So leave the setting off where one account must not run the images of another.

### The backing registry

Only Floci talks to the backing registry: `docker login`, push and pull, the images Lambda, ECS and EMR Serverless pull,
and an EKS node's registry mirror all go to Floci's own port, where ECR's repository and tag checks apply. So the
registry joins ECR's own backend network, which only it and Floci are on, never the network Lambda functions, ECS
tasks, EC2 instances or EKS nodes share. With Floci in a container that network is internal and the registry
publishes no port; with Floci on the host it is a bridge of its own, and the registry's port is published on
`127.0.0.1` for Floci alone. A registry an earlier Floci left on another network is recreated on this one, keeping its
images.

The registry also takes only Floci's own requests: it authenticates each one with a credential Floci makes afresh each
time it starts and holds only in memory. A request that reaches the registry without it, by any path, is refused.
Because of that, when Floci starts and adopts a registry an earlier run left running, it restarts the registry first:
pushes and pulls through Floci wait a few seconds for it.

A push or pull sent straight to the backing registry's own port (`FLOCI_SERVICES_ECR_REGISTRY_BASE_PORT`, `5100` by
default), even with an ECR token, is refused with `401`. Address images by the `repositoryUri` ECR returns, and log
in to the `proxyEndpoint` that `GetAuthorizationToken` returns: both are on Floci's own port.

A Floci on another port or in another resource namespace never uses, restarts or removes this registry. One that finds
it under the container name it would give its own fails the start of its registry with an error that says so, and leaves
it as it is; its calls that need no image go on. Give each Floci on one Docker a `FLOCI_DOCKER_RESOURCE_NAMESPACE` of its
own to run a registry for each. See [Changing the API port](../configuration/docker.md#changing-the-api-port) for what
the port decides.

Floci uses the registry only once it refuses a request without the credential. A registry image that ignores the
authentication settings is not used, and the ECR start fails with an error that says so.

### Docker Compose port mapping

ECR uses Floci's existing `4566` listener. The backing registry binds a loopback-only implementation port, so no ECR range belongs in `docker-compose.yml`:

```yaml
# ECR uses the existing Floci API port
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "6379-6399:6379-6399"   # ElastiCache
      - "7001-7099:7001-7099"   # RDS
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

`docker login 000000000000.dkr.ecr.us-east-1.localhost:4566` works once Floci starts the registry sidecar.

When Floci runs in a container that publishes its port on another host port (for example `docker run -p 54321:4566`), the `repositoryUri`, the `GetAuthorizationToken` `proxyEndpoint` and the rewritten Lambda, ECS and EMR Serverless image URIs all name that host port (`000000000000.dkr.ecr.us-east-1.localhost:54321`, and `localhost:54321/...` for a rewrite, or `000000000000.dkr.ecr.us-east-1.localhost:54321/...` on Docker Desktop), because the Docker daemon performs login, push and pull through it. Floci reads the published port from its own container through the mounted Docker socket, and uses `floci.port` (`4566`) when it does not run in a container or the port is not published.

## Examples

```bash
export AWS_ENDPOINT=http://localhost:4566

# Create a repository
aws ecr create-repository \
  --repository-name floci-it/app \
  --endpoint-url $AWS_ENDPOINT
# {
#   "repository": {
#     "repositoryArn":  "arn:aws:ecr:us-east-1:000000000000:repository/floci-it/app",
#     "repositoryUri":  "000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app",
#     "imageTagMutability": "MUTABLE",
#     ...
#   }
# }

# Authenticate stock docker against the emulated registry
aws ecr get-login-password --endpoint-url $AWS_ENDPOINT \
  | docker login --username AWS --password-stdin \
        000000000000.dkr.ecr.us-east-1.localhost:4566

# Push an image
docker pull alpine:3.19
docker tag  alpine:3.19 \
            000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app:v1
docker push 000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app:v1

# Inspect via the AWS CLI
aws ecr list-images     --repository-name floci-it/app --endpoint-url $AWS_ENDPOINT
aws ecr describe-images --repository-name floci-it/app --endpoint-url $AWS_ENDPOINT

# Pull from a clean local image store
docker rmi  000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app:v1
docker pull 000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app:v1

# Use the image as a Lambda function
aws lambda create-function \
  --function-name my-image-fn \
  --package-type Image \
  --code ImageUri=000000000000.dkr.ecr.us-east-1.localhost:4566/floci-it/app:v1 \
  --role arn:aws:iam::000000000000:role/lambda-role \
  --endpoint-url $AWS_ENDPOINT

aws lambda invoke --function-name my-image-fn /tmp/out.json --endpoint-url $AWS_ENDPOINT

# Tear down
aws ecr batch-delete-image --repository-name floci-it/app \
    --image-ids imageTag=v1 --endpoint-url $AWS_ENDPOINT
aws ecr delete-repository  --repository-name floci-it/app --force \
    --endpoint-url $AWS_ENDPOINT
```

### Push and Pull over TLS

Start Floci with `FLOCI_TLS_ENABLED=true` and `FLOCI_SERVICES_ECR_TLS_URI=true`, then trust Floci's root CA and use the repository address returned by the API:

```bash
# 1. Download and trust Floci's root CA
curl -s http://localhost:4566/_floci/ca.pem -o floci-root-ca.pem
export AWS_CA_BUNDLE=$PWD/floci-root-ca.pem
export AWS_ENDPOINT=https://localhost:4566

# 2. Read the advertised repository and registry addresses
REPOSITORY_URI=$(aws ecr create-repository --repository-name floci-it/tls-app \
  --endpoint-url "$AWS_ENDPOINT" --query repository.repositoryUri --output text)
REGISTRY_HOST=${REPOSITORY_URI%%/*}

# 3. Trust the CA in Linux Docker Engine (separate from AWS_CA_BUNDLE)
sudo mkdir -p "/etc/docker/certs.d/$REGISTRY_HOST"
sudo cp floci-root-ca.pem "/etc/docker/certs.d/$REGISTRY_HOST/ca.crt"

# 4. Authenticate Docker against the TLS endpoint
aws ecr get-login-password --endpoint-url $AWS_ENDPOINT \
  | docker login --username AWS --password-stdin \
        "$REGISTRY_HOST"

# 5. Tag and push an image over TLS
docker pull alpine:3.19
docker tag alpine:3.19 "$REPOSITORY_URI:v1"
docker push "$REPOSITORY_URI:v1"

# 6. Pull over TLS
docker pull "$REPOSITORY_URI:v1"
```

For Docker Desktop, replace step 3 with installation of the Floci CA in the host trust store
and restart Docker Desktop, following [Docker's CA certificate instructions](https://docs.docker.com/engine/network/ca-certs/).
`AWS_CA_BUNDLE` affects the AWS CLI; it does not configure Docker's certificate trust.

!!! note "Pulling from other containers (EKS, same-network consumers)"
    The `localhost`-based repository URI only works from the host. [Floci EKS](eks.md#pulling-images-from-floci-ecr)
    configures a containerd mirror to reach Floci's data plane, so Helm charts can reference the
    pushed URI as-is, or the image by its AWS registry host
    (`<account>.dkr.ecr.<region>.amazonaws.com`) for the cluster's and the default account.

    When TLS URI advertising is enabled, newly configured EKS registry mirrors accept both
    the loopback and TLS names and forward them to the same internal HTTP endpoint. An existing
    cluster picks up a changed mirror set when Floci next starts, which replaces its node on its data
    volume. Automatic rewrites of
    AWS-shaped Lambda/ECS image references continue using the plain HTTP loopback address; an
    explicitly supplied TLS image reference is used as supplied.

## SDK Example (Java)

```java
EcrClient ecr = EcrClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Create a repository
Repository repo = ecr.createRepository(req -> req.repositoryName("floci-it/app"))
    .repository();

// Get a docker login token
GetAuthorizationTokenResponse auth = ecr.getAuthorizationToken();
AuthorizationData data = auth.authorizationData().get(0);
String decoded = new String(Base64.getDecoder().decode(data.authorizationToken()));
// decoded = "AWS:<issued-password>" → pipe the password to `docker login --username AWS --password-stdin <proxyEndpoint>`

// List images after a docker push
ListImagesResponse images = ecr.listImages(req -> req.repositoryName("floci-it/app"));
images.imageIds().forEach(System.out::println);

// Force-delete the repository
ecr.deleteRepository(req -> req.repositoryName("floci-it/app").force(true));
```

## Using with AWS CDK

CDK's `DockerImageFunction` works against Floci unchanged:

```typescript
import * as lambda from 'aws-cdk-lib/aws-lambda';

new lambda.DockerImageFunction(this, 'MyFn', {
  functionName: 'hello',
  code: lambda.DockerImageCode.fromImageAsset('./docker-fn'),  // local Dockerfile
});
```

`cdk bootstrap` creates the asset ECR repository (`cdk-hnb659fds-container-assets-…`) via Floci's CloudFormation provisioner; `cdk deploy` runs `docker build` + `docker push` against the emulated registry; `aws lambda invoke` then pulls the image from the loopback registry and runs the handler. See [`compatibility-tests/compat-cdk`](https://github.com/floci-io/floci/tree/main/compatibility-tests/compat-cdk) for a working end-to-end example.

## Not Implemented

The following ECR features are **not** implemented. Stored values for these policies round-trip via the API but are not enforced at runtime:

- Replication and registry scanning (the configurations are stored, but images are not copied or scanned)
- Pull-through cache image proxying and population. Rule configuration APIs are supported, but pulls are not routed to upstream registries
- Image scanning (`StartImageScan`, `DescribeImageScanFindings`)
- Image signing and notary attachments
- Applying repository creation templates (they are stored, but Floci never creates repositories through replication, pull through cache or create-on-push)
- TLS via emulated ACM

## Troubleshooting

**`Function.TimedOut` when invoking image-backed Lambdas on native Linux Docker.** Lambda containers reach Floci's Runtime API server via the docker bridge gateway. On Ubuntu / Pop!_OS / Debian with UFW enabled, the default `INPUT DROP` policy blocks this path. See [Quick Start → Lambda on native Linux Docker](../getting-started/quick-start.md#lambda-on-native-linux-docker-ufw) for the one-line `ufw allow in on docker0` fix.

**`docker login` fails with TLS errors.** When TLS URI advertising is enabled, Docker must trust the Floci CA independently of the AWS CLI, and the server certificate must cover the returned registry hostname. Follow the trust steps above; setting only `AWS_CA_BUNDLE` is insufficient. Default loopback URIs remain usable over HTTP without additional Docker trust configuration.

**Registry requests return `503 Service Unavailable`.** Floci could not start or connect to its
backing registry. Errors detected by Floci include a Distribution `errors` array with a network configuration
hint. Check Docker availability and the registry container's health. When Floci itself runs in
Docker, attach Floci and its registry to the same user-defined network. Docker's default `bridge`
does not resolve container names, which Floci uses to reach the registry. Create a network with
`docker network create floci-net`, start Floci with `--network floci-net`, and set
`FLOCI_SERVICES_ECR_DOCKER_NETWORK=floci-net` if selecting the registry network explicitly.
See [Docker's bridge network documentation](https://docs.docker.com/engine/network/drivers/bridge/).

**Disk not reclaimed after deleting images.** Deleting the last tag of an image, deleting by digest, or a lifecycle policy expiring an image removes its manifest, but blobs remain on disk until garbage collection runs. Trigger it with `curl -X POST http://localhost:4566/_floci/ecr/gc`. The endpoint runs `registry garbage-collect` inside the backing container and returns the reclaimed blob list. The operation is serialized: ECR API calls block for its duration (typically a few seconds).

**`*.localhost` does not resolve to loopback on this platform.** Set `floci.services.ecr.uri-style: path` to fall back to `localhost:<port>/<account>/<region>/<repo>` URIs. On Docker Desktop the rewrite of AWS-shaped Lambda, ECS and EMR Serverless images keeps `<account>.dkr.ecr.<region>.localhost`; with IAM enforcement disabled, building the image under the declared AWS-shaped URI also lets Floci use it as-is (`FLOCI_SERVICES_ECR_PREFER_LOCAL_IMAGES`). Enforced mode requires a registry pull.

### Native registry addresses

Set `FLOCI_SERVICES_ECR_NATIVE_URI=true` to return partition-aware AWS registry
hostnames for repository URIs and authorization proxy endpoints. The endpoint uses
HTTPS on port 443, matching native container-image references. This option changes
advertised addresses only: supply private DNS and a trusted TLS route from every
Docker client/daemon to Floci. It does not publish ports, install certificates,
change public DNS, or disable TLS verification. The default remains the existing
localhost registry addresses; native addresses take precedence over URI style.
`GetAuthorizationToken` returns an endpoint for each requested `registryIds` account
in the request region; omitting the list selects the caller's registry.

### Registry authentication and IAM enforcement

For authenticated operation, set both `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` and `FLOCI_AUTH_VALIDATE_SIGNATURES=true` (configuration keys `floci.services.iam.enforcement-enabled` and `floci.auth.validate-signatures`). Token issuance refuses an unverified caller even when global signature verification is disabled. The legacy `test` key and an account's 12-digit key, which act as the account root for every other API, log in as that account's root (the request's account for `test`).

With IAM enforcement enabled, every Distribution request requires a native ECR password obtained by a verified IAM caller through `GetAuthorizationToken`. Passwords are opaque, stored only as digests, expire within twelve hours and no later than the verified issuing session, and retain their issuing principal and Region. A password works only in its issuing Region. Stored credentials from versions that did not record a Region require a new login. Repository operations evaluate current identity policies, session policies, permissions boundaries, organization policies, and repository grants. Requesting another `registryId` does not grant access to that account. Client passwords are never forwarded to the backing registry.

Explicitly disabling IAM enforcement retains the existing unauthenticated emulator mode. Tokens issued in that mode are not accepted after enforcement is enabled. Internal image consumers in enforced mode must supply native issued credentials too; loopback addressing is not an authentication exemption. The check covers every reference shape the registry endpoint serves: AWS-shaped hosts with or without `:443`, `<account>.dkr.ecr.<region>.localhost[.floci.io]` with or without a port, the path style `<host>/<account>/<region>/<repo>` on loopback (`localhost[.floci.io]`, 127.0.0.0/8, `[::1]`), and the path style on a host Floci itself serves under: the `floci.base-url` host, `floci.hostname` and the Docker host override. The same path layout on any other registry is not an ECR image and never receives an ECR pull credential.

Enforced-mode upload initiation accepts ordinary binary uploads and authorized
query-string blob mounts. Form-encoded and multipart upload initiation is refused
before forwarding, because body fields could otherwise select an unchecked mount source.

Internal Lambda, ECS, Batch, SageMaker, CodeBuild, EMR Serverless and Lambda Web image retrieval uses short-lived, repository-scoped credentials that are revoked when retrieval finishes. Role-backed retrieval uses the workload's validated retrieval role; EMR Serverless uses its service repository grant and application source ARN, and a CodeBuild build with `CODEBUILD` credentials its service repository grant and project source ARN. These credentials are not stored as Docker registry configuration or issued to management clients. Retrieval checks permissions before cache access and refreshes its credential after the image lock is acquired and before each registry retry. Refresh rechecks the repository policy and tags, revokes the previous credential, and cannot issue another credential after retrieval finishes.

Scoped internal retrieval contacts the registry even when Docker already has the image layers. The registry checks the complete retrieval permissions before serving the manifest, so a cached layer cannot skip a permission denial. Transport and source-IP conditions use the observed registry request, rather than an invented network context at credential issuance. A denied scoped pull cannot fall back to a cached image. With enforcement enabled, AWS-shaped references are rewritten to the emulator registry even when `prefer-local-images` is on; this prevents an authorization refresh from reaching the real AWS registry. IAM-off operation and pulls using the ordinary configured registry credentials retain their existing cache behavior.

Upload-status queries and cancellation (`GET`, `HEAD`, or `DELETE` on `/blobs/uploads/`) and manifest deletion (`DELETE` on `/manifests/`) are explicitly unsupported in enforced mode; ordinary layer upload `POST`, `PATCH`, and `PUT` are supported. Catalog listing (`GET /v2/_catalog`) is refused when the request selects an ECR registry.

The underlying-session expiry cap is a conservative emulator constraint; it has not been validated against AWS in a differential test.

## Cross-account repository reads

`SetRepositoryPolicy` and `PutRegistryPolicy` take a [resource-based policy](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html)
alone, with and without IAM enforcement: a text that is none, such as one with an `Effect` other than `Allow` and `Deny`
or an element the policy language does not have, is an `InvalidParameterException` and leaves the stored policy as it is.
A statement of a repository policy names no `Resource`, one of a registry policy has to. An IAM role or user that a
repository policy names has to exist, in the account of its ARN; Floci takes every account to exist. A policy stored by
an earlier version stays in force, and the rollback of a stack puts one back unchecked.

Both policies keep each role, user or role session their `Principal` elements name by the principal's unique ID, as
[a queue's policy does](sqs.md#queue-policies-under-iam-enforcement): `GetRepositoryPolicy` and `GetRegistryPolicy` show
the ID once IAM holds the principal no more, and a role or user made again under the same name is neither granted nor
denied by what the policy said of the one before. A policy set by an earlier Floci version names its principals by their
ARNs until it is set again.

With IAM enforcement enabled, repository API requests use the account selected by `registryId`. Cross-account image pulls require both the caller identity permission and a repository policy granting that caller access to the target repository. An explicit deny in either policy takes precedence. Repository URI refreshes retain the owning account namespace. `GetAuthorizationToken` still requires its separate identity permission.
