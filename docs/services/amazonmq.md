# Amazon MQ (RabbitMQ)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/`

Floci emulates Amazon MQ by orchestrating **RabbitMQ** containers. Each broker is
backed by a real `rabbitmq:3-management` container, so AMQP clients and the RabbitMQ
management console work against the published endpoints.

Only the **RabbitMQ** engine and the `SINGLE_INSTANCE` deployment mode are supported;
`CreateBroker` rejects `ACTIVEMQ` and the multi-AZ deployment modes.

Brokers are Regional, as on AWS: a broker is listed, described, rebooted and deleted only in the
Region it was created in. Its name is unique in the account, across its Regions, so `CreateBroker`
refuses a name another Region of the account already uses with a `ConflictException`.

## Supported Actions

| Action | Description |
|---|---|
| `CreateBroker` | Provisions a RabbitMQ container and seeds the admin user |
| `DescribeBroker` | Get broker metadata, state, and connection endpoints; echoes the `CreateBroker` settings (security groups, subnets, maintenance window, storage type, authentication strategy, encryption options, and the configuration as `Configurations.Current`), and logs as a `LogsSummary` with the general log group |
| `ListBrokers` | List all emulated brokers |
| `DeleteBroker` | Stops and removes the RabbitMQ container |
| `RebootBroker` | Reboots the broker |
| `DescribeSharedResources` | Returns an empty `sharedResources` list for an existing broker (always empty, since Floci has no `UpdateBroker` to associate a resource share with the broker) |

### Standalone configurations

The configuration API stores RabbitMQ configuration revisions without starting a broker:

| Action | Description |
|---|---|
| `CreateConfiguration` | Creates a separate identity and revision 1, whose data is absent |
| `DescribeConfiguration` | Returns typed engine/authentication metadata, creation tags, and the latest revision |
| `UpdateConfiguration` | Appends an immutable base64 document and description |
| `DeleteConfiguration` | Removes the configuration and all its revisions |
| `DescribeConfigurationRevision` | Reads one retained revision |
| `ListConfigurationRevisions` | Pages through revision metadata in numeric order |
| `ListConfigurations` | Pages through configuration metadata in identity order |

Configuration names may repeat. Requests and responses use `RABBITMQ` and `SIMPLE`.
The default engine version is `3.13`; a supplied version is stored as metadata. Documents
are stored after base64 validation and are not sanitized, interpreted, or applied to brokers.
Existing broker configuration fields remain pass-through metadata; attachment validation
and protection against deleting an attached configuration are not implemented.

Configuration state is isolated by partition, account, and Region. Each scope mutation is
published atomically through the configured storage backend. Hybrid storage retains its
usual asynchronous flush durability. Reset closes admission during storage clearing and
invalidates paging tokens; an aborted reset reopens admission. Tokens also expire on restart.

Lists default to 20 results and accept 5 through 100. Tokens bind the operation, scope,
parent, and page size. They resume after the last returned identity or revision, and do not
provide a snapshot across mutations.

IAM checks the dispatched configuration action. Create and list use `*`; the remaining
five actions use the exact configuration ARN and its tags, which only a stack changes once it is created. Tagged creates
also require `mq:CreateTags` on the newly allocated ARN before publishing state. Request tag
conditions apply to the tags that will be stored, as does `aws:ResourceTag/<key>` on `mq:CreateTags`: a new
configuration has them as its own. Tag mutation/list endpoints are not provided.

The revision limit is 300. Additional local limits are 50 active configurations per scope,
64 KiB decoded per revision, 8 MiB decoded documents per scope, 50 tags (128-byte keys and
256-byte values), 1,024-byte descriptions, and 64-byte engine version labels. The most recent
1,000 deleted identities are retained so update returns `ConflictException` (409); older
retired identities may return `NotFoundException` (404). This bounded retirement behavior is
a compatibility choice, not a promise of indefinite AWS tombstone retention.

### User management

Amazon MQ's user API (`CreateUser`, `DescribeUser`, `ListUsers`, `UpdateUser`,
`DeleteUser`) applies **only to ActiveMQ** brokers. As on real AWS, Floci rejects these
operations for RabbitMQ brokers with a `BadRequestException`. Manage RabbitMQ users
through the RabbitMQ management console. The broker's initial administrator is supplied
in the `CreateBroker` `Users` list (exactly one user is required) and seeded into the
container.

## CloudFormation

A stack makes `AWS::AmazonMQ::Broker` and `AWS::AmazonMQ::Configuration` with the limits above. It waits until the
broker is `RUNNING`, and fails when the configuration that a broker names does not exist. An update keeps other values
of the version, instance type, logs, maintenance window, security groups, configuration and tags on the broker without
restarting its container; the administrator in `Users` stays the one that the broker was created with. Other `Data` of
a configuration becomes its next revision, and a `Description` is kept only together with `Data`.
`AWS::AmazonMQ::ConfigurationAssociation` does nothing yet.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_AMAZONMQ_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_AMAZONMQ_MOCK` | `false` | `true` = metadata-only CRUD, no Docker containers |
| `FLOCI_SERVICES_AMAZONMQ_DEFAULT_IMAGE` | `rabbitmq:3-management@sha256:e582c0bc7766f3342496d8485efb5a1df782b5ce3886ad017e2eaae442311f69` | Docker image for RabbitMQ broker containers |
| `FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_BASE` | `5672` | First host port in the range the AMQP listener (5672) is published on |
| `FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_MAX` | `5699` | Last host port in the AMQP range |
| `FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_BASE` | `15672` | First host port in the range the management console (15672) is published on |
| `FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_MAX` | `15699` | Last host port in the console range |

## How it works

When `mock` is set to `false` (default), Floci uses the Docker API to start a RabbitMQ
container for each created broker. For Docker socket setup, private registry
authentication, and other Docker settings see [Docker Configuration](../configuration/docker.md).

- **Port Mapping**: The AMQP port (5672) and the management UI (15672) are each bound
  directly on the Docker host to the next free port in their configured ranges
  (`5672–5699` and `15672–15699` by default), so the first broker is normally reachable
  at `amqp://localhost:5672` and `http://localhost:15672`. This binding is made whether
  Floci runs natively or inside Docker: no Floci-internal proxy fronts the broker, so it is
  the only way a client on the host can reach a broker started by a containerized Floci
  (no `ports:` entry on the `floci` service is needed, or should be added, for these ranges).
  `DescribeBroker` reports the address Floci itself uses: `localhost:<hostPort>` when Floci
  runs natively, or the broker container's Docker-network IP when Floci runs inside Docker.
  In that second case, use `docker ps` to see the host port a given broker container is
  published on.
- **Admin user**: The `CreateBroker` user is seeded via `RABBITMQ_DEFAULT_USER` /
  `RABBITMQ_DEFAULT_PASS`. Unlike the built-in `guest` user (which RabbitMQ restricts to
  loopback connections), this user can authenticate over the mapped port.
- **Persistence**: Each broker gets a named Docker volume. In memory mode the volume is
  removed on broker delete; in persistent modes it is retained unless
  `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`.
- **Readiness**: The broker state transitions to `RUNNING` once the RabbitMQ management
  API answers on its port.
- **Restarts**: Floci removes broker containers when it shuts down. With persistent storage,
  each broker that was `RUNNING`, or still starting, goes back to `CREATION_IN_PROGRESS` when
  Floci starts again, and its container starts in the background, so Floci reports itself
  ready without waiting for it. A container that outlived Floci, as when Floci is killed
  rather than shut down, is kept when it still answers. Otherwise the broker gets a new
  container on its volume, published on the host ports it had when they are still free, and
  turns `RUNNING` once the management API answers. Broker containers run as the fixed
  RabbitMQ node name `rabbit@localhost`, which names the node's data directory, so the new
  container keeps the broker's users, vhosts and messages. The admin password Floci never
  stores isn't needed. A broker whose container can't be started is reported
  `CREATION_FAILED` and tried again the next time Floci starts. A broker created before node
  names were fixed kept its data under its old container's hostname, which no new container
  can find, so with no surviving container it is reported `CREATION_FAILED`; delete and
  create it again. A broker `CreateBroker` failed for stays as it is, and one a crash left
  `DELETION_IN_PROGRESS` is deleted with its container and volume.
- **State reset**: `POST /_floci/state/reset` removes the containers of every account's brokers,
  and their volumes as a delete does, before the brokers go. While it runs, `CreateBroker` and
  `DeleteBroker` answer `ServiceUnavailable` (503). It waits up to 15 seconds for containers
  still starting or being removed and answers 503 when they take longer. When a container or
  volume cannot be removed the reset fails, keeps that broker and the rest of the state, and can
  be sent again. The container and volume of an earlier run of Floci are left behind, with a
  warning in the log, when no Docker daemon answers. Closing an account with Organizations
  removes its brokers' containers and volumes the same way.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a broker (exactly one admin user is required for RabbitMQ)
aws mq create-broker \
  --broker-name my-broker \
  --engine-type RABBITMQ \
  --engine-version "3.13" \
  --deployment-mode SINGLE_INSTANCE \
  --host-instance-type mq.t3.micro \
  --no-publicly-accessible \
  --auto-minor-version-upgrade \
  --users '[{"Username":"admin","Password":"AdminPass123","ConsoleAccess":true}]' \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe a broker (poll until BrokerState is RUNNING)
BROKER_ID=$(aws mq list-brokers --query 'BrokerSummaries[0].BrokerId' --output text --endpoint-url $AWS_ENDPOINT_URL)
aws mq describe-broker --broker-id $BROKER_ID --endpoint-url $AWS_ENDPOINT_URL

# Delete a broker
aws mq delete-broker --broker-id $BROKER_ID --endpoint-url $AWS_ENDPOINT_URL
```
