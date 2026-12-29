# Amazon MQ (RabbitMQ)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/`

Floci emulates Amazon MQ by orchestrating **RabbitMQ** containers. Each broker is
backed by a real `rabbitmq:3-management` container, so AMQP clients and the RabbitMQ
management console work against the published endpoints.

Only the **RabbitMQ** engine and the `SINGLE_INSTANCE` deployment mode are supported;
`CreateBroker` rejects `ACTIVEMQ` and the multi-AZ deployment modes. Configurations are kept for both engines.

Brokers are Regional, as on AWS: a broker is listed, described, rebooted and deleted only in the
Region it was created in. Its name is unique in the account, across its Regions, so `CreateBroker`
refuses a name another Region of the account already uses with a `ConflictException`.

## Supported Actions

| Action | Description |
|---|---|
| `CreateBroker` | Provisions a RabbitMQ container and seeds the admin user |
| `DescribeBroker` | Get broker metadata, state, and connection endpoints; echoes the `CreateBroker` settings (security groups, subnets, maintenance window, storage type, authentication strategy, encryption options, and the configuration and revision it took as `Configurations.Current`), and logs as a `LogsSummary` with the general log group |
| `ListBrokers` | List all emulated brokers |
| `DeleteBroker` | Stops and removes the RabbitMQ container |
| `RebootBroker` | Reboots the broker |
| `DescribeSharedResources` | Returns an empty `sharedResources` list for an existing broker (always empty, since Floci has no `UpdateBroker` to associate a resource share with the broker) |
| `CreateConfiguration` | Creates a configuration for either engine, with a first revision holding the engine's defaults |
| `DescribeConfiguration` | Get a configuration with its latest revision and tags |
| `ListConfigurations` | List the configurations of the Region, 5 to 100 a page |
| `UpdateConfiguration` | Adds a revision, after checking its data (see [Configurations](#configurations)) |
| `DeleteConfiguration` | Deletes a configuration, unless a broker holds it |
| `ListConfigurationRevisions` | List the revisions of a configuration, 5 to 100 a page |
| `DescribeConfigurationRevision` | Get the data of one revision |
| `CreateTags` | Adds tags to a broker or a configuration |
| `DeleteTags` | Removes tags from a broker or a configuration |
| `ListTags` | List the tags of a broker or a configuration |

### Configurations

Amazon MSK has the same `/v1/configurations` paths, so a request reaches Amazon MQ when it is signed for `mq`, as the
AWS SDKs and CLI sign it.

`CreateConfiguration` takes the engine versions Amazon MQ offers: ActiveMQ 5.19 and 5.18, and RabbitMQ 4.3, 4.2 and
3.13, the newest by default. `UpdateConfiguration` checks the data for the engine and adds a revision, up to 300:

- **ActiveMQ**: the data is XML with a `broker` root. As on AWS, elements and attributes the developer guide does not
  permit are left out of the revision, each named in `Warnings`, and so are attribute values that are not static
  (Spring expressions, placeholders and bean references). The rest is stored laid out anew. Where the guide lists no
  attributes for an element, every attribute is kept, and where an element stands in the document is not checked.
- **RabbitMQ**: the data is `key = value` lines with `#` comments. A line that is neither is refused with its number.
  Sections (`{{m7g.large.3}}`) take the mode 1 or 3 and the resource limits the guide permits in them. The names and
  values of settings are not checked.

A broker names a configuration in `CreateBroker`, and takes its latest revision unless it names one. A configuration
that does not exist, is for ActiveMQ, or has sections on a RabbitMQ 3 broker is refused, and one a broker holds cannot
be deleted. The configuration is recorded only: the RabbitMQ container runs with its image's own settings. A broker
created without a configuration reports none, where AWS creates a default one for it. The first revision of an ActiveMQ
configuration holds an empty `broker` element, as AWS does not publish the default it starts one with.

IAM decides a request for a configuration by its ARN and by the tags it has. A `CreateConfiguration` with tags also
needs `mq:CreateTags` on the ARN the configuration gets, before anything is stored. The new configuration has these
tags as its own where a policy looks at `aws:ResourceTag/<key>`.

The rollback of a stack's update takes the revision the update added off again. When someone else has added one since,
every revision stays, and the data from before the update comes back as a new revision.

Configurations stored by an earlier Floci keep their revisions and tags. Their first revision had no data and now holds
the engine's defaults. If the record of an account and Region can't be read, it stays in `amazonmq-configurations.json`
as it is, Floci's log names it, and requests for configurations of that account and Region fail with a 500.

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
