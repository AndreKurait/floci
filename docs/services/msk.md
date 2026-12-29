# MSK (Managed Streaming for Kafka)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/`

Floci emulates Amazon MSK by orchestrating **Redpanda** containers. This provides high compatibility with the Kafka API while maintaining a low footprint.

## Supported Actions

| Action | Description |
|---|---|
| `CreateCluster` | Spawns a new Redpanda container for the cluster |
| `CreateClusterV2` | Create a provisioned or serverless cluster |
| `ListClusters` | List all emulated clusters |
| `ListClustersV2` | List all emulated clusters using V2 API |
| `DescribeCluster` | Get cluster metadata and state |
| `DescribeClusterV2` | Get cluster metadata and state using V2 API |
| `DeleteCluster` | Stops and removes the Redpanda container |
| `GetBootstrapBrokers` | Get the connection strings for the cluster |
| `ListNodes` | List the cluster's brokers, each with its client subnet and DNS name |
| `BatchAssociateScramSecret` | Associate secret SCRAM credential with cluster |
| `ListScramSecrets` | List the secret ARNs associated with a cluster |
| `BatchDisassociateScramSecret` | Remove secret SCRAM credential associated with cluster |
| `PutClusterPolicy` | Attach or replace the cluster's resource policy |
| `GetClusterPolicy` | Get the cluster's policy and its version |
| `DeleteClusterPolicy` | Remove the cluster's policy |
| `CreateConfiguration` | Create a broker configuration (`server.properties`) |
| `ListConfigurations` | List all configurations |
| `DescribeConfiguration` | Get configuration metadata and latest revision |
| `DeleteConfiguration` | Delete a configuration |
| `UpdateConfiguration` | Create a new revision of a configuration |
| `ListConfigurationRevisions` | List all revisions of a configuration |
| `DescribeConfigurationRevision` | Get a specific revision, including its `server.properties` |
| `ListTagsForResource` | List the tags on a cluster |
| `TagResource` | Add tags to a cluster |
| `UntagResource` | Remove tags from a cluster |

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MSK_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_MSK_MOCK` | `false` | `true` = metadata-only CRUD, no Docker containers |
| `FLOCI_SERVICES_MSK_DEFAULT_IMAGE` | `redpandadata/redpanda:v26.3.1@sha256:260532f70fd840bf2159106bd4ef900f199c1f5ca2a23cb362642320513b90f5` | Docker image for Redpanda (Kafka) containers |
| `FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE` | `prom/node-exporter:v1.13.1@sha256:7296504d4ada44b7d7ab4431e27e9f9900d8488f8d55842f4b12ae2704e16dfe` | Docker image of the node exporter served on port 11002 when a cluster's open monitoring enables it; see [Open monitoring](#open-monitoring) |
| `FLOCI_SERVICES_MSK_KAFKA_HOST_PORT_BASE` | `9300` | First host port a broker's Kafka listener can be published on |
| `FLOCI_SERVICES_MSK_KAFKA_HOST_PORT_MAX` | `9399` | Last host port a broker's Kafka listener can be published on |
| `FLOCI_SERVICES_MSK_SCRAM_RECONCILIATION_INTERVAL_MS` | `5000` | SCRAM secret reconciliation interval (ms) |
| `FLOCI_SERVICES_MSK_CONFIGURATION_TAGS` | `false` | AWS tags no configuration and refuses its ARN on the tag operations (`BadRequestException`, "Invalid input resource arn"), as Floci does by default; `true` keeps Floci's earlier tagging of configurations |
| `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` | _(unset)_ | Floci in a container only: hostname the host listener advertises. When set, every broker has a host listener, and `GetBootstrapBrokers` lists it, `<hostname>:<host port>`, after the brokers' names in their VPC. Read [who reaches it](#how-it-works) first |
| `FLOCI_SERVICES_MSK_DOCKER_NETWORK` | `floci-aws-backend-msk`, made for them | Docker network for the brokers and the Kafka REST bridges in front of them. Every container on a network named here reaches the brokers directly, from outside their VPCs too; see [Backend networks](../configuration/docker.md#backend-networks) |
| `FLOCI_SERVICES_MSK_ENDPOINTS_IN_VPC` | _(unset)_ | Whether a provisioned cluster's brokers are served at addresses in its client subnets; see [Brokers in their VPC](#brokers-in-their-vpc). Unset serves them wherever they can be; `true` does the same and logs a warning for a cluster whose brokers cannot be; `false` serves none there |

## How it works

When `mock` is set to `false` (default), Floci uses the Docker API to start a Redpanda container for each created cluster. For Docker socket setup, private registry authentication, and other Docker settings see [Docker Configuration](../configuration/docker.md).

- **Networking**: brokers are on a Docker network of MSK's own, `floci-aws-backend-msk`, which no container Floci starts for a workload joins; see [Backend networks](../configuration/docker.md#backend-networks). Kafka clients connect to whatever address the broker advertises, so a broker has one listener for each kind of client, and a client is answered with the address of the listener it connected through:
    - `vpc`: `b-<n>.<cluster DNS name>:9092`, for clients in the cluster's VPC; see [Brokers in their VPC](#brokers-in-their-vpc). Clients that sign in with IAM use port 9098 there, which Floci itself answers; see [IAM access control](#iam-access-control).
    - `host` (9093): published on a host port from the `kafka-host-port` range, for clients on the Docker host. Floci on the host advertises it as `localhost:<port>` (or the address Docker publishes ports on, when that is one specific address), and Floci in a container as `<bootstrap-hostname or localhost>:<port>`. With Floci in a container, a cluster whose brokers are [served in their VPC](#brokers-in-their-vpc) has no host listener, unless `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` asks for one. The backend network carries no published port then, so a relay container on EC2's socat image publishes this one port and forwards it to the broker.

        The port is published as widely as Floci's own port is: with that port mapped as `"4566:4566"`, on every interface, so other machines that reach the Docker host can connect to it, and so can every container on it, whatever its account or VPC. To keep it on loopback, map Floci's port as `"127.0.0.1:4566:4566"` or set `FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS=127.0.0.1`; see [Published Port Address](../configuration/docker.md#published-port-address).
    - `internal` (9092): `<container-name>:9092`, for the containers on the backend network, such as the Kafka REST bridge of a pipe that reads the cluster.
- **Bootstrap brokers**: a client connects through whichever entry of `GetBootstrapBrokers` it can reach. The entries are listeners of one broker.
    - Floci on the host: the host listener, then the brokers' names in their VPC.
    - Floci in a container: the brokers' names in their VPC, then the host listener when `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` is set. A cluster whose brokers are not served in a VPC, a serverless cluster among them, reports the host listener.
    - Brokers on a network you chose (`FLOCI_SERVICES_MSK_DOCKER_NETWORK`, or `FLOCI_DOCKER_NETWORK` with `FLOCI_DOCKER_BACKENDS_ON_DOCKER_NETWORK`) and Floci in a container: `<container-name>:9092`, then the host listener when `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` is set, then the brokers' names in their VPC.
- **Persistence**: Each cluster gets a named Docker volume (`floci-aws-msk-{volumeId}`). In memory mode the volume is removed on cluster delete; in persistent modes it is retained unless `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`.
- **First create**: when an image the cluster runs on is not on the Docker host yet (the broker's, its relays', or the node exporter's with open monitoring), `CreateCluster` answers at once and Floci downloads it in the background. The cluster is `CREATING` meanwhile, and `FAILED` if the broker image cannot be downloaded. Until a broker address is available, `GetBootstrapBrokers` returns HTTP 400 (`BadRequestException`) with the cluster state. Once the address is available, the call succeeds even if the cluster is still `CREATING`.
- **Restarts**: with persistent storage, each cluster's broker comes back when Floci starts again, on the volume it kept, so its topics and records are still there. The cluster reports `REBOOTING_BROKER` until the broker answers, then `ACTIVE`. The broker may get another host port, so read the address from `GetBootstrapBrokers` again. If the broker does not start, the cluster enters `FAILED`. In this state, `GetBootstrapBrokers` returns HTTP 400 (`BadRequestException`) even if the cluster still has its previous address. Floci tries to start the broker again at the next start.
- **Readiness**: The cluster state transitions to `ACTIVE` once the Redpanda `/ready` endpoint is reachable.

!!! note "Changed: brokers left the shared Docker network"
    Brokers, and the Kafka REST bridges that front them for EventBridge Pipes and Amazon Redshift, used to be on the Docker network that Floci's containers share, and accepted connections from any container on it, whatever its account or VPC. They are now on MSK's own backend network, and clients reach a broker at its address in its VPC or through its host listener.

    - `GetBootstrapBrokers` returns the brokers' DNS names, where it returned `<container-name>:9092` with Floci in a container. The names resolve through Floci's DNS server and are reachable from the cluster's VPC. Read the address from it again rather than keep one from an earlier version.
    - With Floci on the host the names follow `localhost:<port>`, so the string holds several entries where it held one.
    - With Floci in a container, a serverless cluster, or one whose subnets EC2 does not have, returns `localhost:<port>`. Inside a client's container that is the client itself: set `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` to a name of the Docker host the client resolves.
    - With Floci in a container, a cluster served in its VPC no longer has a port on the Docker host. `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME=localhost` publishes it again, for a client on the host.
    - A client container outside the cluster's VPC that used the container name can run in the VPC (as an EC2 instance, an ECS task in `awsvpc` mode or a Lambda function with a VPC configuration does), or use the host listener.
    - `FLOCI_SERVICES_MSK_DOCKER_NETWORK`, set to the network Floci's containers share, keeps the earlier layout for MSK alone. `FLOCI_DOCKER_BACKENDS_ON_DOCKER_NETWORK=true` with `FLOCI_DOCKER_NETWORK` keeps it for every service that has a backend network and no `docker-network` setting of its own; read [Backend networks](../configuration/docker.md#backend-networks) first.
    - A Floci container with a `hostname:` of its own cannot join MSK's backend network, as Floci finds its container by the ID that hostname replaces. Remove the `hostname:`, or set `FLOCI_SERVICES_MSK_DOCKER_NETWORK` to a network Floci is on. Until then `CreateCluster` fails, and stored clusters are `FAILED`.
    - Each broker of a provisioned cluster in client subnets that EC2 has now holds an address there, with or without open monitoring, so `DeleteSubnet` and `DeleteVpc` refuse to remove them until the cluster is deleted. `FLOCI_SERVICES_MSK_ENDPOINTS_IN_VPC=false` turns this off.

## Brokers in their VPC

With Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED`, on by default), each
broker of a provisioned cluster gets an address in a client subnet, the subnets taken in turn, as MSK
"distributes the broker nodes evenly over the subnets that you specify". A relay container on EC2's
socat image holds that address and forwards port 9092 to the broker's VPC listener, port 9098 to Floci
when the cluster has [IAM access control](#iam-access-control) on, port 11002 to the node exporter when
[open monitoring](#open-monitoring) enables it, and nothing else. Floci runs one
Redpanda broker per cluster, so every broker address reaches the same broker. A cluster whose client
subnets EC2 does not have, and a serverless cluster, are not served in a VPC. No container reaches
such a cluster by the broker's container name any more. Two ways are left:

- **The host listener.** A container on the host's network connects to it as a program on the Docker
  host does. For any other, run Floci in a container and set `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME`
  to a name of the Docker host that the client's container resolves, such as `host.docker.internal`.
  The port must be published on an address that container reaches, which on Linux a loopback publish
  is not; see [Published Port Address](../configuration/docker.md#published-port-address).
- **A shared network.** `FLOCI_SERVICES_MSK_DOCKER_NETWORK` puts the brokers on the network it names,
  where every container reaches `<container-name>:9092`; read
  [Backend networks](../configuration/docker.md#backend-networks) first.

For a cluster served in its VPC:

- **Names.** `ListNodes` reports each broker with its client subnet, the address it is served at
  (`clientVpcIpAddress`) and its DNS name, `b-<n>.<clusterName>.<id>.c1.kafka.<region>.amazonaws.com`,
  the shape of the names in the MSK developer guide. The id is six letters and digits that follow
  from the cluster's ARN; no source says what the `c` label stands for, and Floci uses `c1`. A
  cluster name of 64 characters, one more than a DNS label holds, is cut to its first 63. Floci's
  DNS server answers a served broker's name with its address, and the cluster's own name, the
  broker's without `b-<n>.`, with the address of every broker, so an Amazon Managed Service for
  Prometheus scraper in the VPC finds them through `dns_sd_configs` of type `A` as the AMP user guide
  describes (only a scraper with a `vpcConfiguration` source may use `dns_sd_configs`, and only with
  Floci in a container that joins the VPC's network). That scraper's collector is answered these
  names only for a cluster in its own VPC, and no other name.
  MSK documents no time to live for these names, so the answers live 60 seconds, Floci's default.
- **Lifecycle.** While a broker's relay holds its address, `DeleteSubnet` and `DeleteVpc` refuse to
  remove its subnet and VPC. A relay forwards only while the broker container it was started for
  runs: once that container exits, each relay keeps its address and its name and forwards nothing.
  Deleting the cluster, `/state/reset` and Floci's exit remove its relays before its broker, and so
  does a `CreateCluster` that fails. A relay Docker does not confirm removed is stopped, so that it
  forwards nothing, and removed when the next cluster is created or Floci stops. With
  Floci in a container the VPC is the only way to the brokers, unless
  `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` is set: when the first broker gets no address, as in a subnet
  with none left, `CreateCluster` fails.
- **Limit.** Floci serves the first 60 brokers of a cluster, MSK's
  [quota for a KRaft-based cluster](https://docs.aws.amazon.com/msk/latest/developerguide/limits.html).
  `ListNodes` reports the rest without an address.
- **Restarts.** With persistent storage, a cluster's relays come back with its broker when Floci
  starts again. A Floci that is killed removes nothing as it goes. The next one removes its relays,
  and the old broker of each stored cluster. With memory storage it knows no cluster, so remove the
  containers labelled `io.floci.service=msk` yourself.
- **Not yet.** The brokers' security groups do not filter traffic to these addresses, as with RDS and
  ELBv2 addresses in a VPC. `ListNodes` reports no `nodeARN`, whose format AWS does not publish, and
  no `attachedENIId`, as the relays have no EC2 network interface.

## Cluster metadata

`CreateCluster` and `CreateClusterV2` persist the metadata you pass — broker node group
(instance type, subnets, security groups, storage, connectivity), number of broker nodes,
encryption, client authentication, enhanced monitoring, open monitoring, logging,
configuration, storage mode, rebalancing and tags —
and echo it back from `DescribeCluster`/`DescribeClusterV2` and the matching `List` calls.

The two API versions return different shapes, matching AWS:

- **v1** (`DescribeCluster`) returns a flat `ClusterInfo`: `brokerNodeGroupInfo`,
  `encryptionInfo`, `clientAuthentication`, `enhancedMonitoring`, `loggingInfo`,
  `openMonitoring`, `storageMode`, `rebalancing`, `numberOfBrokerNodes` and
  `zookeeperConnectString` all sit directly on the cluster.
- **v2** (`DescribeClusterV2`) nests all of those under `ClusterInfo.Provisioned`, alongside a
  top-level `ClusterType` of `PROVISIONED`. `ClusterArn`, `ClusterName`, `State`,
  `CreationTime`, `CurrentVersion` and `Tags` stay top-level.

Two details worth knowing:

- `configurationInfo` is a *request-only* member. The configuration a cluster was created
  with is reported back on `currentBrokerSoftwareInfo` as `configurationArn` and
  `configurationRevision`, which is where the Terraform AWS provider reads it from.
- Members AWS defaults server-side are defaulted here too, so a `terraform plan` converges:
  `enhancedMonitoring` becomes `DEFAULT`, and `encryptionInfo.encryptionInTransit` becomes
  `clientBroker: TLS` / `inCluster: true` when the request omits them.

### Serverless clusters

`CreateClusterV2` accepts a `serverless` member as well as `provisioned` — exactly one of the
two, as on AWS. A serverless cluster stores its `vpcConfigs` and `clientAuthentication`, reports
`clusterType: SERVERLESS`, and comes back from `DescribeClusterV2` under a `serverless` envelope
rather than a `provisioned` one. It is backed by the same emulated Kafka endpoint, so
`GetBootstrapBrokers` works normally.

The v1 API predates serverless and its `ClusterInfo` cannot represent one, so — as on AWS —
`DescribeCluster` on a serverless cluster returns `BadRequestException` pointing you at
`DescribeClusterV2`, and `ListClusters` omits serverless clusters entirely.

### Validation

`CreateCluster`/`CreateClusterV2` reject the values AWS rejects: a missing or over-64-character
`clusterName`, a `numberOfBrokerNodes` below 1, an EBS `volumeSize` outside 1–16384, a
`configurationInfo.revision` below 1, and any unrecognised `enhancedMonitoring`, `storageMode`,
`rebalancing.status` or `encryptionInTransit.clientBroker` value. Each 400 names the offending
member in `invalidParameter`, as MSK's `Error` schema does.

There is deliberately **no** upper bound on `numberOfBrokerNodes`. The SDK model caps it at 15,
but the REST API reference documents no maximum for it — on a page that gives ranges for its
neighbours — and the quota page allows 30 brokers per ZooKeeper cluster and 60 per KRaft
cluster, both adjustable. A 30-broker cluster is an ordinary thing to have.

Unlike AWS, the *presence* of `kafkaVersion`, `numberOfBrokerNodes` and `brokerNodeGroupInfo` is
not required — the emulator defaults them so that a minimal create request still works.

### KMS keys {#kms-keys}

`CreateCluster` and `CreateClusterV2` store the key that encrypts a cluster's data at rest,
`encryptionInfo.encryptionAtRest.dataVolumeKMSKeyId`, as the request gives it. The
[API Reference](https://docs.aws.amazon.com/msk/1.0/apireference/clusters.html) calls it the key's ARN; Floci
takes a key ID, an alias or an alias ARN too.

- **The caller's permissions.** With IAM enforcement on, a caller who names a customer managed key also
  needs `kms:CreateGrant` and `kms:DescribeKey` on it, and one who lacks either is answered
  `AccessDeniedException` (403). The create and update handlers of
  [`AWS::MSK::Cluster`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-msk-cluster.html)
  need both, and the managed policy
  [AmazonMSKFullAccess](https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonMSKFullAccess.html)
  allows them. A cluster of a stack needs them of whoever the stack acts as. A request that names no key, or
  MSK's own AWS managed key, `alias/aws/kafka`, asks for nothing.
- **The key itself.** With IAM enforcement on, a key that is disabled, pending deletion or asymmetric, or that
  does not exist in the cluster's Region, is refused with `BadRequestException` (400), and so no cluster is
  made. With enforcement off every key is taken: AWS documents no answer for one MSK cannot use.
- **Conditions.** Both requests carry `kms:ViaService` as `kafka.<region>.amazonaws.com`, and the grant
  carries `kms:GrantIsForAWSResource` as `true`. AWS does not document what the grant holds, so a policy that
  limits it by anything else, such as `kms:GrantOperations`, refuses the request.

The error codes, and the messages, which are those of AWS KMS, are Floci's choice. Floci creates no grant and
does not encrypt what a cluster stores.

### Tags

Cluster and configuration tags are managed through `/v1/tags/{resourceArn}`
(`ListTagsForResource`, `TagResource`, `UntagResource`). Cluster tags also round-trip through
`DescribeCluster`/`DescribeClusterV2`, so a tag change is visible to a refresh either way.
Configuration tags are reachable only through the tag endpoints, because AWS's
`DescribeConfiguration` response has no tags member.

### Client authentication

A cluster created with `clientAuthentication.sasl.scram.enabled` set to `true` takes only clients that
sign in with SASL/SCRAM, unless `clientAuthentication.unauthenticated.enabled` is `true` too. That
follows AWS: with SASL on, "if you choose `TLS_PLAINTEXT`, then you must also set `unauthenticated` to
true" (MSK API reference), so a cluster that does not ask for unauthenticated access has none.

- **What is refused.** The broker asks for SASL at its addresses in the VPC and on its host listener,
  where it has one. A client without credentials, or with wrong ones, is refused. Until a secret is
  associated with the cluster, no client gets in.
- **How to connect.** Mechanism `SCRAM-SHA-512`, the only one MSK has, with the user name and password of
  an [associated secret](#scram-secrets-association). Set the client's security protocol to
  `SASL_PLAINTEXT`: AWS turns on TLS for these clients, on port 9096, and Floci has no TLS listener.
  `GetBootstrapBrokers` returns the brokers as `bootstrapBrokerStringSaslScram`, and no
  `bootstrapBrokerString`.
- **Pipes.** A pipe signs in as it does on AWS, which
  [picks the method](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-msk.html) by the
  pipe's secret and the cluster's settings. It names an associated secret in
  `SourceParameters.ManagedStreamingKafkaParameters.Credentials.SaslScram512Auth`, which its role may read.
  Without a secret it reads the cluster only where IAM authentication is on too, as its role. IAM
  permissions count while IAM enforcement is on. A pipe that cannot sign in is created, but reads nothing:
  each attempt logs the reason. Floci checks this when a pipe starts to read, not again while it reads. A
  secret that holds the same user name and password but is not associated with the cluster is refused.
- **Streaming views.** "Amazon Redshift
  [does not support SASL/SCRAM](https://docs.aws.amazon.com/redshift/latest/dg/materialized-view-streaming-ingestion-getting-started-MSK.html)",
  so creating or refreshing a view over such a cluster fails, unless the external schema has
  `AUTHENTICATION iam` and the cluster has IAM authentication on.
- **The bridge.** Pipes and streaming views read the cluster through Floci's Kafka REST bridge, on a
  listener only the containers on MSK's backend network reach. With
  `FLOCI_SERVICES_MSK_DOCKER_NETWORK` or `FLOCI_DOCKER_BACKENDS_ON_DOCKER_NETWORK` workloads reach that
  listener, so it asks for SASL too, and pipes and streaming views cannot read the cluster.
- **What asks for no credentials.** A broker with SCRAM on keeps its admin API, which manages its users, on
  its container's loopback, with Redpanda's HTTP proxy, schema registry and internal RPC, whichever network
  it is on. Floci calls the admin API with `docker exec`, so an image set in
  `FLOCI_SERVICES_MSK_DEFAULT_IMAGE` needs `sh` and `curl`, as Redpanda's own has.
- **Not yet.** A cluster with both SCRAM and unauthenticated access on serves clients without credentials
  only. `UpdateSecurity` is not implemented, so authentication is set when the cluster is created.

#### IAM access control

A provisioned cluster created with `clientAuthentication.sasl.iam.enabled` set to `true` takes clients that
sign in with IAM on port 9098 of its brokers' addresses [in its VPC](#brokers-in-their-vpc).
`GetBootstrapBrokers` returns them as `bootstrapBrokerStringSaslIam`. Without SCRAM and with
`clientAuthentication.unauthenticated.enabled` off or unset, that is the only way in from the VPC: port 9092
is not served there.

- **How to connect.** Security protocol `SASL_SSL`, with the mechanism `AWS_MSK_IAM` of
  [aws-msk-iam-auth](https://github.com/aws/aws-msk-iam-auth) or `OAUTHBEARER` with a token of one of AWS's
  [signers for other languages](https://docs.aws.amazon.com/msk/latest/developerguide/iam-access-control.html).
  The certificate names the brokers and is signed by Floci's CA, so the client has to trust that CA:
  `GET /_floci/ca.pem` returns it, with Floci's own TLS off too; see [TLS](../configuration/tls.md). A Java
  client needs it in a trust store of its own (`ssl.truststore.location`, or `ssl.truststore.type=PEM`).
- **Who gets in.** The signature has to be made with an active access key or session of the cluster's account,
  for the cluster's Region and, with `AWS_MSK_IAM`, one of its brokers. With IAM enforcement on
  (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`) the caller also needs `kafka-cluster:Connect`, and every request is
  checked against the
  [action AWS lists for it](https://docs.aws.amazon.com/msk/latest/developerguide/kafka-actions.html) on
  the cluster, topic, group or transactional ID it names. The caller's key and policies, and
  `kafka-cluster:Connect` with them, are checked again for each request, so a change counts on open
  connections too. When a policy cannot be read the request is refused. The default `test` key is not limited
  by policies, as elsewhere in Floci.
- **Conditions on the client's address.** Floci does not know the client's address behind the relay, so
  `aws:SourceIp` is missing from these requests, and IAM decides them as it does
  [whenever a key is missing](https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_elements_condition_operators.html).
  With `IpAddress`, an `Allow` allows nobody, and a `Deny` denies nobody: do not rely on one to keep a client
  out here. With `NotIpAddress`, both apply to every client.
- **What a refused client sees.** Kafka's own errors: a failed sign-in, or
  `TOPIC_AUTHORIZATION_FAILED`, `GROUP_AUTHORIZATION_FAILED`, `CLUSTER_AUTHORIZATION_FAILED` or
  `TRANSACTIONAL_ID_AUTHORIZATION_FAILED` for the one topic, group, cluster or transactional ID.
- **How it works.** The broker cannot check a signature, so the relay at a broker's address forwards port 9098
  to a listener in Floci, which ends the TLS connection, checks the client and passes on what it may do. The
  listener is bound to Floci's address on MSK's backend network, or, with Floci on the host, to that network's
  gateway (loopback on Docker Desktop). It takes connections from that network only and publishes no port.
- **Pipes and streaming views.** They read a cluster that takes only IAM clients through Floci's Kafka REST
  bridge, once Floci has checked them. A pipe needs a role with the
  [permissions AWS lists](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes-msk.html), which
  count while IAM enforcement is on, and is checked when it starts to read. One that names a SASL/SCRAM secret is
  refused, associated or not, as the cluster has SCRAM off. A streaming view needs an external
  schema with `AUTHENTICATION iam`.
- **Kafka versions.** Floci offers these clients the requests it can check, in the versions before the encoding
  Kafka 2.4 introduced. A client picks them by itself, and Kafka 4's still can. Not offered are the new consumer
  group protocol (`group.protocol=consumer`), share groups, and managing Kafka ACLs, SCRAM users, quotas or
  partition reassignments. A request that lists more than 100,000 topics, partitions and other entries, all
  counted together, ends the connection.
- **Not yet.** A caller of another account is refused. A cluster that is not served in its VPC has no port 9098.
  Nor does one that requires SCRAM too and whose brokers are on a network you chose
  (`FLOCI_SERVICES_MSK_DOCKER_NETWORK`).

!!! warning "The host listener does not check IAM clients"
    A cluster with IAM access control on and SCRAM off still answers clients without credentials on its
    [host listener](#how-it-works), where it has one: always with Floci on the host, and with Floci in a
    container when `FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME` is set or the cluster is not served in its VPC. So do
    the brokers' addresses on a network you chose. `GetBootstrapBrokers` lists those as `bootstrapBrokerString`.

!!! warning "Clusters with mutual TLS alone, and serverless clusters, check nobody"
    Floci cannot check client certificates on a Kafka connection, and does not serve a serverless cluster in
    its VPC. A cluster that turns on mutual TLS without SCRAM or IAM, and a serverless cluster, which on AWS always
    [requires IAM access control](https://docs.aws.amazon.com/msk/latest/developerguide/serverless.html),
    accept every client that reaches a listener, without credentials. AWS refuses those clients.
    `GetBootstrapBrokers` returns their brokers as `bootstrapBrokerString`, where AWS returns
    `bootstrapBrokerStringTls` or `bootstrapBrokerStringSaslIam`. In Floci
    only the network keeps them out: the broker's address is in the cluster's VPC, and a
    [host listener](#how-it-works), where the broker has one, answers whoever reaches its port. Do not take
    a client that works here as proof that its certificate or IAM policy is right.

!!! note "Changed: IAM clusters ask for a signature in their VPC"
    Clusters with IAM access control on, and SCRAM and unauthenticated access off, used to take clients without
    credentials on port 9092 of their brokers' addresses in the VPC. They now take only IAM clients there, on
    port 9098. With persistent storage this applies to existing clusters too, once Floci starts their brokers
    again. `GetBootstrapBrokers` returns `bootstrapBrokerStringSaslIam`, and with Floci in a container no
    `bootstrapBrokerString`. A pipe that reads one now needs a role that may, while IAM enforcement is on, and a
    streaming view an external schema with `AUTHENTICATION iam`. To keep taking clients without credentials,
    create the cluster with `clientAuthentication.unauthenticated.enabled` set to `true`.

!!! note "Changed: SCRAM clusters ask for credentials"
    Clusters with SCRAM on and unauthenticated access off used to take clients without credentials.
    With persistent storage this applies to existing clusters too, once Floci starts their brokers
    again. `GetBootstrapBrokers` returns their brokers as `bootstrapBrokerStringSaslScram`. A pipe that
    reads one now needs an associated secret, and a streaming view can no longer read one. To keep
    taking clients without credentials, create the cluster with
    `clientAuthentication.unauthenticated.enabled` set to `true`.

### SCRAM Secrets Association

`BatchAssociateScramSecret` accepts up to 10 Secrets Manager ARNs and creates kafka
`SCRAM-SHA-512` users.
Secrets must belong to the cluster's account, region and partition, use the `AmazonMSK_`
name prefix and a customer-managed symmetric KMS key ID, not an `alias/...` reference.
The secrets must contain JSON such as `{"username":"alice","password":"pw"}`.

`ListScramSecrets` supports pagination. `BatchDisassociateScramSecret` removes up to
10 associations. Item failures appear in
`unprocessedScramSecrets`; reassociation and removal of an unassociated ARN return
`InvalidSecretArn`.

Floci schedules SCRAM reconciliation jobs every five seconds by default, measured as
a delay after each scheduling sweep. Sweeps do not wait for broker operations to finish,
and clusters with queued or running jobs are skipped. Set
`FLOCI_SERVICES_MSK_SCRAM_RECONCILIATION_INTERVAL_MS` to change this delay in milliseconds.
This is Floci's timing, not an AWS synchronization guarantee.

When an associated secret is scheduled for deletion or permanently deleted, reconciliation
revokes its broker user but retains the association in `ListScramSecrets`. Restoring a secret
whose deletion was scheduled causes reconciliation to recreate its broker user using the
current credentials, without requiring reassociation. Permanently deleted secrets cannot
be restored; creating a secret with the same name produces a different ARN and requires
a new association.

#### Reading the secret under IAM enforcement

Amazon MSK reads an associated secret by the secret's resource policy, not with a role of the customer's: "When you
associate a secret with a cluster, Amazon MSK attaches a resource policy to the secret that allows your cluster to access
and read the secret values" ([developer guide](https://docs.aws.amazon.com/msk/latest/developerguide/msk-password-tutorial.html)).
With IAM enforcement on, Floci does the same. An association adds to the secret's policy a statement that allows
`kafka.amazonaws.com` `secretsmanager:GetSecretValue`, beside the statements already there, and every later read is
decided by the policy. An association whose secret the policy denies to MSK is returned in `unprocessedScramSecrets` with
`InvalidSecretArn`. If the statement is removed or overruled by a `Deny` later, a rotated secret is no longer applied to
the cluster, whose users keep the credentials applied last. A disassociation leaves the statement in place. With
enforcement off, no policy is attached or checked.

### Cluster policy

`PutClusterPolicy` keeps the cluster's resource policy and answers a new `currentVersion`. Replacing a policy takes the
`currentVersion` it replaces: a put without one, or with one that is no longer current, is refused with a 400 naming
`currentVersion`, as is an empty one, which the API reference's minimum length of 1 rules out, and one given when the
cluster has no policy, so a put naming a policy deleted since it was read does not bring it back. `GetClusterPolicy` and
`DeleteClusterPolicy` answer `NotFoundException` when the cluster has no policy, and deleting a cluster deletes its
policy.

A policy over 20 KB, one that is not a JSON policy document, and one naming a role ARN with a wildcard as a principal
are refused with a 400 naming `policy`. A document is a policy when each of its statements is an object with an
`Effect` of `Allow` or `Deny`, an `Action` or `NotAction`, and a `Principal` or `NotPrincipal`, as the IAM User Guide's
policy elements require of a resource-based policy. A role ARN with a wildcard answers AWS's `The cluster policy is
not valid`, and so does a document that is not a policy; the other refusals' text is Floci's, as no AWS source gives
it.

With IAM enforcement on, the policy takes part in deciding a request on the cluster, read in the cluster's account,
as other services' resource-based policies do (see [IAM](iam.md#resource-based-policies)): its explicit `Deny` refuses
a caller of the cluster's own account. MSK's operations still find a cluster only in the caller's account, so a call
of another account that the policy allows, such as the multi-VPC connectivity calls the MSK Developer Guide grants
that way, answers `NotFoundException`. A topic or consumer group of the cluster,
`topic/<cluster name>/<cluster uuid>/<topic>` or `group/<cluster name>/<cluster uuid>/<group>`, is decided by the
cluster's policy too, where the Amazon Managed Service for Prometheus user guide has it grant a scraper's role
`kafka-cluster` actions on them, and so is a transactional ID,
`transactional-id/<cluster name>/<cluster uuid>/<transactional ID>`: the MSK Developer Guide has the policy "define Kafka
data plane permissions on a granular basis for the connecting clients".

A client that signs in with IAM (see [IAM access control](#iam-access-control)) is decided with the policy as well, its
connection and what it does on a topic, a consumer group or a transactional ID: the policy's explicit `Deny` refuses it,
and an `Allow` naming its user or role grants it what its own policies do not. Clients that sign in otherwise, or not at
all, are not decided with it. What an AMP scraper's managed Kafka exporter reads, once Floci runs one, is decided with
it too, as the [Amazon Managed Service for Prometheus](managed-prometheus.md#vpc-source-and-the-managed-kafka-exporter)
page describes.

A serverless cluster refuses a policy with `kafka-cluster` actions, as that guide says: "Serverless clusters do not
accept cluster policies with kafka-cluster actions". A statement whose `Action` names or matches one, `*` included and
whatever the case of its letters, or whose `NotAction` leaves one out, is refused with a 400 naming `policy`, whose
text is Floci's.

## Open monitoring

A cluster created with `openMonitoring.prometheus.nodeExporter.enabledInBroker` set to `true` runs
the Prometheus node exporter (`FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE`) beside its broker, in the
broker's network namespace, on port 11002, where "Amazon MSK uses ... port 11002 for the Node
Exporter". It reports the CPU, memory and disks of the Docker host as its container sees them. It is
served at each broker's address [in its VPC](#brokers-in-their-vpc), where every address reaches the
same node exporter.

- **Lifecycle.** Deleting the cluster removes its relays, then its node exporter, then its broker. A
  node exporter that cannot start is logged, and the cluster serves Kafka without it. With persistent
  storage, it comes back with its broker when Floci starts again.
- **Not yet.** The JMX exporter on port 11001: Redpanda has no JVM, so a cluster that enables only
  it runs nothing. `UpdateMonitoring` is not implemented, so open monitoring is set when the cluster
  is created.

## CloudFormation

A stack makes `AWS::MSK::Cluster`, `ServerlessCluster`, `Configuration`, `ClusterPolicy` and `BatchScramSecret`, and is
complete once its clusters are `ACTIVE`. A cluster changes in place, which the API cannot do yet: its broker stops, gets
the new settings and starts again with its topics, so it never takes a client by rules the cluster no longer has. The settings the
template drops stay. `ServerProperties` is the text of the properties, and another text is another revision.
`BatchScramSecret` adds the secrets in its list to those the cluster has, and a changed list becomes all the cluster
has. Its delete takes every secret off the cluster, while a rollback puts back those the cluster had. With IAM enforcement
on, the stack's role, or who runs the stack operation, needs `kafka:BatchAssociateScramSecret` and
`kafka:BatchDisassociateScramSecret` for the secrets it adds and takes away, in a rollback too, as in the direct calls.
A `ClusterPolicy` is refused for a cluster that has a policy, and its delete takes the policy off. It needs
`kafka:PutClusterPolicy` and `kafka:DeleteClusterPolicy` on the cluster.
The key a cluster names is checked as in `CreateCluster`, see [KMS keys](#kms-keys). The other `AWS::MSK` types do
nothing yet.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a cluster
aws kafka create-cluster \
  --cluster-name my-cluster \
  --kafka-version "3.6.1" \
  --number-of-broker-nodes 1 \
  --broker-node-group-info '{"InstanceType":"kafka.m5.large","ClientSubnets":["subnet-1"]}' \
  --endpoint-url $AWS_ENDPOINT_URL

# List clusters
aws kafka list-clusters --endpoint-url $AWS_ENDPOINT_URL

# Get bootstrap brokers
CLUSTER_ARN=$(aws kafka list-clusters --query 'ClusterInfoList[0].ClusterArn' --output text --endpoint-url $AWS_ENDPOINT_URL)
aws kafka get-bootstrap-brokers --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL

# List the cluster's brokers and their DNS names
aws kafka list-nodes --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL

# Associate an existing secret
aws kafka batch-associate-scram-secret \
  --cluster-arn "$CLUSTER_ARN" \
  --secret-arn-list "arn:aws:secretsmanager:us-east-1:000000000000:secret:AmazonMSK_my-user" \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a cluster
aws kafka delete-cluster --cluster-arn $CLUSTER_ARN --endpoint-url $AWS_ENDPOINT_URL
```
