# OpenSearch Service

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/2021-01-01/...`
**Credential scope:** `es`

## Implementation Modes

OpenSearch supports two modes controlled by `FLOCI_SERVICES_OPENSEARCH_MOCK`.

### Mock mode (`mock: true`)

Domain metadata is stored in-process. No Docker containers are started. Domains appear `Created: true` and `Processing: false` immediately. Use this in CI or whenever you only need the management API shape, not a real search cluster.

### Real mode (`mock: false`, default)

Floci starts an **OpenSearch** Docker container per domain, choosing the image based on the requested `EngineVersion` (e.g. `OpenSearch_3.6` → `opensearchproject/opensearch:3.6.0`, `Elasticsearch_7.10` → `docker.elastic.co/elasticsearch/elasticsearch-oss:7.10.2`). The container is exposed on a host port from the configured range (`9400–9499`), only as widely as Floci's own API is reachable: on `127.0.0.1` when Floci listens on loopback or its own port is published on loopback only (see [Ports Reference](../configuration/ports.md#which-host-interface-a-direct-binding-uses)). Once `/_cluster/health` returns `green` or `yellow`, the domain transitions to `Created: true` and the `Endpoint` field is populated with the container's address.

The returned `Endpoint` contains the host and port without a scheme. Use `http://` when connecting to the local data plane.

Floci also serves every domain on its own ports at the host AWS would give it, `search-<name>-<id>.<region>.es.amazonaws.com`, or `vpc-<name>-<id>.<region>.es.amazonaws.com` for a domain in a VPC, which answers workloads in its own VPC, in a VPC with a VPC endpoint to it, and in no VPC, such as on the host. Set `FLOCI_SERVICES_OPENSEARCH_ENDPOINT_STRATEGY=aws` to have `Endpoint` report that host, for clients that call `https://` and the endpoint they were given, or that compare or parse it. An address copied from AWS leads to the domain of that name too, while only one account has one in the Region, so a client can keep the address of the domain it uses there. Where two accounts have one, `FLOCI_SERVICES_OPENSEARCH_DOMAIN_IDS` gives each the id of its address, such as `111111111111/eu-west-1/logs=abcdefghijklmnopqrstuvwxyz`. A domain with such an id answers at that address only. An id that Floci gave, which begins with `00`, leads to its own domain only. The name has to lead to Floci: [`FLOCI_DNS_SPOOF_AWS_ENDPOINTS`](../configuration/environment-variables.md) resolves it for the containers Floci starts, and Floci's generated TLS certificate then names it. A request for a domain that is still starting, or for one in mock mode, gets `503`, and one with a body of more than 100 MiB, the limit of the node itself, `413`.

OpenSearch 2.12+ requires an initial admin password even when the security plugin is disabled; Floci sets `OPENSEARCH_INITIAL_ADMIN_PASSWORD=FlociAdmin1!` automatically for those versions. The security plugin itself stays disabled, unless fine-grained access control is opted in (below).

Floci disables the plugin with `DISABLE_SECURITY_PLUGIN=true`, or with `plugins.security.disabled=true` for the OpenSearch 1.0 images, which don't know that variable. Floci recognises those by an image name and tag of `opensearch:1.0.x`, in a registry mirror too. Floci also runs the node of a 1.0 image directly (`./bin/opensearch`, with its settings as `-E` options) instead of through the image's entrypoint, which stops a healthy node when its performance analyzer agent ends, and occasionally while the node starts. A 1.0 domain therefore runs without that agent. All of this applies when a container is created: an `OpenSearch_1.0` container kept running from an older Floci stays in `Processing` until the domain gets a new one, which opens the same data.

!!! note "Docker socket required"
    Real mode starts Docker containers. Mount the Docker socket and set the Docker network so containers can reach each other. For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

```yaml
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    ports:
      - "4566:4566"
    environment:
      FLOCI_DOCKER_NETWORK: my_project_default
```

### Fine-grained access control (opt-in)

Set `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_ENABLED=true` to run the OpenSearch Security plugin in the domains that enable fine-grained access control. It is off by default, and then a domain runs with the plugin disabled, as above, whatever its `AdvancedSecurityOptions` say.

With it on, a domain created with `AdvancedSecurityOptions` `Enabled` runs the plugin when it names a master: a `MasterUserOptions` user name and password with `InternalUserDatabaseEnabled`, or a `MasterUserARN` without it. That holds for every OpenSearch version, 1.x included.

- The domain's `Endpoint` names a front Floci serves for it, on a port from `9500–9599`. A request signed with SigV4 for the `es` service in the domain's Region, by a key Floci issued, reaches the plugin as the IAM identity that signed it, as AWS maps one: an IAM user by its user ARN, and a role's session by the role's ARN, as user and as backend role. An identity the domain hasn't mapped to a role gets the plugin's `403`.
- A domain with an internal master user also takes HTTP basic against the plugin's internal user database. A request with neither a valid signature nor valid credentials gets `401 Unauthorized`.
- The master is the only identity the domain starts with, mapped to the `all_access` and `security_manager` roles, as AWS maps a master: an internal user or an IAM user ARN as a user, an IAM role ARN as a backend role. The image's demo `admin` user isn't created.
- The plugin's own REST APIs manage internal users, roles and role mappings (for example `PUT /_plugins/_security/api/roles/{role}` and `/_plugins/_security/api/rolesmapping/{role}`), and the plugin enforces them. Map an IAM role by its ARN under `backend_roles`, and an IAM user by its ARN under `users`. The plugin checks the passwords of the users it creates against its own password rules.
- The domain keeps its users, roles and role mappings across restarts, on its data volume, and its front keeps its port, so the `Endpoint` stays the same.
- The endpoint stays plain HTTP.

The front listens in Floci itself. When Floci runs in a container, publish the range for clients outside it, for example `"9500-9599:9500-9599"` under `ports:`.

The plugin starts from the domain's settings at creation. A domain created while the setting was off keeps running without the plugin. A later `UpdateDomainConfig` doesn't change the master: the plugin keeps the user name and password, or the ARN, the domain was created with, even when `DescribeDomain` reports a master an update gave. A domain that runs the plugin keeps it whatever an update says of its `AdvancedSecurityOptions`, and when the setting is turned off later, as AWS doesn't let fine-grained access control be disabled once enabled. A domain created with fine-grained access control and an internal master user but no master password runs without the plugin, and Floci logs a warning. A domain created by a Floci that didn't serve the front yet keeps HTTP basic only, at its container's address. Elasticsearch domains never run the plugin, since their OSS images carry no Security plugin. Floci keeps only a bcrypt hash of the master password, and never answers it. It also keeps the key the front signs its tokens to the plugin with, which it never answers either.

### Security groups of a domain in a VPC

With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`, as under the [`aws` fidelity profile](../configuration/fidelity.md), and VPC networks, the security groups of a domain in a VPC decide which workloads in a VPC connect to it at its AWS host and at its front.

- An inbound rule for TCP 443 has to admit the workload, by a security group it is in or by its address in its VPC, whichever of Floci's ports it calls. A domain created without `SecurityGroupIds` has its VPC's default security group, which admits its own members until you add a rule. A workload that comes through a VPC endpoint to the domain is admitted by the endpoint's security groups instead.
- Floci knows the security groups of EC2 instances, `awsvpc` tasks and Lambda functions in a VPC, of EKS nodes and their pods, which are in the [cluster security group](eks.md#cluster-security-group), and of the collector of a [managed Prometheus scraper](managed-prometheus.md) with an OpenSearch exporter. It also knows the ones that Glue connections, MWAA environments, CodeBuild projects, AWS Batch compute environments, Managed Service for Apache Flink applications, SageMaker models and training jobs, EMR clusters and EMR Serverless applications name; EMR on EKS job runs and endpoints are in their cluster's security group. An EMR cluster's container has the groups of its primary and its core nodes. Any other workload in a VPC is admitted by a rule for its address alone, and so is one whose request names no group, such as an EMR cluster that leaves its groups to EMR. A client in no VPC, such as one on your host, isn't filtered.
- A refused connection is closed without an answer, and Floci logs the reason once for the workload and the domain. As in an instance's own firewall, a rule you add or remove counts for the next connection, and a connection that is open stays open.
- The workload's own outbound rules are checked by its firewall, against Floci's address and not the domain's security groups.

### Access policies under IAM enforcement

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a domain's `AccessPolicies` and its callers' own policies decide which requests the domain answers, at its AWS host on Floci's ports and at the front of a domain with fine-grained access control. With enforcement off, which is the default, the policy is stored and decides nothing.

- A request is authorized for `es:ESHttpDelete`, `es:ESHttpGet`, `es:ESHttpHead`, `es:ESHttpPatch`, `es:ESHttpPost` or `es:ESHttpPut`, by its method, on the domain's ARN and its path: `arn:aws:es:us-east-1:000000000000:domain/my-search/logs/_search`. Another method, `OPTIONS` say, has no action and is refused. The path is read as the domain's node reads it, with escapes decoded except `%2F`, and without a slash at its end.
- A request signed with SigV4 is its signer's. The outcomes are those the developer guide gives under "When policies collide" ([Identity and Access Management](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/ac.html)): an allow in the signer's own policies or in the access policy is enough, a deny in either refuses, and with neither the request is refused. A signer of another account needs an allow in both. The local `test` key acts as the root of the domain's account.
- A request with no signature is an anonymous caller's, and so is one with HTTP basic or a bearer token: only the access policy can allow it, with a principal of `*` and, for an IP-based policy, a condition on `aws:SourceIp`. Fine-grained access control then decides on what the access policy lets in.
- **A domain without an access policy** therefore answers the signers whose own policies allow the request, and nobody else: "By default, all requests are denied" (same page).
- A signature that doesn't hold, for another host, Region or service, with a wrong secret or too old, is refused and never taken for an anonymous request.
- A refused request gets `403` with the message AWS answers: `{"Message":"User: anonymous is not authorized to perform: es:ESHttpGet because no resource-based policy allows the es:ESHttpGet action"}`.
- The domain's tags are its subresources' `aws:ResourceTag` keys. An allow in the access policy grants nothing where the guide says the service doesn't read what it names: `NotPrincipal`, a condition on `aws:PrincipalTag`, and one on `aws:SourceIp` for a domain in a VPC, whose security groups control the addresses instead.
- As on AWS, the policy sees the URL alone, so a `_bulk`, `_mget` or `_msearch` request reaches the indexes its body names, and it decides nothing for the configuration API, which only identity-based policies allow.

The policy is checked at the domain's AWS host and at the front of a domain with fine-grained access control. With IAM enforcement on, set `FLOCI_SERVICES_OPENSEARCH_ENDPOINT_STRATEGY=aws`: the `Endpoint` clients are given is then the AWS host of every domain, and each request they send to it is checked. With `floci`, the default, `Endpoint` is the front of a domain that has one and the container of any other domain; clients of those can call the AWS host, which Floci serves whatever the strategy.

### KMS keys {#kms-keys}

`CreateDomain` and `UpdateDomainConfig`, and their names in the [legacy API](#legacy-elasticsearch-service-api), take the key that encrypts a domain's data at rest in `EncryptionAtRestOptions.KmsKeyId`, as a key ID, a key ARN, an alias or an alias ARN. Floci stores and returns it as the request gave it.

- **The key itself:** one that is asymmetric is refused with `ValidationException` (400): "[OpenSearch Service supports only symmetric encryption KMS keys](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html)". With IAM enforcement on, so is one that is disabled or pending deletion, or does not exist in the domain's Region. With enforcement off such a key is taken, since no AWS source gives an answer for it.
- **The caller's permission:** "[If you want to use a key other than the AWS owned key, you must also have permissions to create grants for the key](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html#permissions-ear)". With IAM enforcement on, the caller therefore also needs `kms:CreateGrant` on a customer managed key, and one who lacks it is answered `AccessDeniedException` (403). A domain of a stack needs it of whoever the stack acts as.
- **When it is asked for:** on a create that names a key, and on an update that names another one than the domain is encrypted with, a dry run included. A request that names no key, or the service's own AWS managed key, `aws/es`, asks for nothing.
- **Conditions:** the request carries `kms:ViaService` as `es.<region>.amazonaws.com` and `kms:GrantIsForAWSResource` as `true`, the two in the guide's example of a key policy's condition. The guide does not say what the grant holds, so a policy that limits it by anything else of it, such as `kms:GrantOperations`, refuses the request.

A refused request makes no domain and changes nothing. The guide does not give the answers to a key it cannot use or a missing permission: the error codes, and the messages, which are those of AWS KMS, are Floci's choice.

Floci creates no grant and does not encrypt what a domain stores, so a key disabled later does not make the domain inaccessible, as it does on AWS.

## Supported Operations

### Domain Lifecycle

| Operation | Method + Path | Description |
|---|---|---|
| `CreateDomain` | `POST /2021-01-01/opensearch/domain` | Create a new domain |
| `DescribeDomain` | `GET /2021-01-01/opensearch/domain/{name}` | Get domain details |
| `DescribeDomains` | `POST /2021-01-01/opensearch/domain-info` | Batch describe domains |
| `DescribeDomainConfig` | `GET /2021-01-01/opensearch/domain/{name}/config` | Get domain configuration |
| `UpdateDomainConfig` | `POST /2021-01-01/opensearch/domain/{name}/config` | Update cluster config, EBS options, engine version, access policies; with `DryRun` (here and on `UpdateElasticsearchDomainConfig`), answers with the configuration as it is after the same checks and `DryRunResults.DeploymentType` read from the developer guide's lists: `Blue/Green` (with its message) for a change that usually causes a blue/green deployment (instance type, engine version, advanced settings, dedicated masters turned on or off, zone awareness, a smaller volume or another volume type, VPC subnets or security groups, fine-grained access control or encryption turned on), `DynamicUpdate` for any other change, `None` for none; changing nothing |
| `DeleteDomain` | `DELETE /2021-01-01/opensearch/domain/{name}` | Delete a domain |
| `ListDomainNames` | `GET /2021-01-01/domain` | List the caller's Region's domains (supports `?engineType=` filter) |

`UpgradeDomain` and `StartServiceSoftwareUpdate` answer a request without a member they require, such as `DomainName`,
or with a null one, with `ValidationException`.

### Tags

| Operation | Method + Path | Description |
|---|---|---|
| `AddTags` | `POST /2021-01-01/tags` | Add tags to a domain by ARN |
| `ListTags` | `GET /2021-01-01/tags/?arn=` | List tags for a domain |
| `RemoveTags` | `POST /2021-01-01/tags-removal` | Remove tag keys from a domain |

Under IAM enforcement, a `CreateDomain` or `CreateElasticsearchDomain` that carries a `TagList` also needs `es:AddTags` on the domain it names, and its own action is checked with the tags as `aws:RequestTag/<key>` and `aws:TagKeys`: the Service Reference lists both keys for it, and the developer guide's policy for creating a domain only with a tag grants `es:CreateDomain` and `es:AddTags`. A `TagList` that is not a list of tags, each with a `Key` of 1 to 128 characters and a `Value` of up to 256, gets a `ValidationException`, on `AddTags` too, as the model requires both.

### VPC Endpoints

OpenSearch Service-managed VPC endpoints, which Terraform's `aws_opensearch_vpc_endpoint` manages.

| Operation | Method + Path | Description |
|---|---|---|
| `CreateVpcEndpoint` | `POST /2021-01-01/opensearch/vpcEndpoints` | Create an endpoint for a domain, idempotent on `ClientToken` |
| `DescribeVpcEndpoints` | `POST /2021-01-01/opensearch/vpcEndpoints/describe` | Describe endpoints by id; an unknown id is a `VpcEndpointErrors` entry |
| `UpdateVpcEndpoint` | `POST /2021-01-01/opensearch/vpcEndpoints/update` | Replace an endpoint's subnets and security groups |
| `DeleteVpcEndpoint` | `DELETE /2021-01-01/opensearch/vpcEndpoints/{id}` | Delete an endpoint |
| `ListVpcEndpoints` | `GET /2021-01-01/opensearch/vpcEndpoints` | List the Region's endpoints |
| `ListVpcEndpointsForDomain` | `GET /2021-01-01/opensearch/domain/{name}/vpcEndpoints` | List one domain's endpoints |
| `AuthorizeVpcEndpointAccess` | `POST /2021-01-01/opensearch/domain/{name}/authorizeVpcEndpointAccess` | Let an account or the OpenSearch UI service create endpoints for a domain in a VPC |
| `RevokeVpcEndpointAccess` | `POST /2021-01-01/opensearch/domain/{name}/revokeVpcEndpointAccess` | Take that access away |
| `ListVpcEndpointAccess` | `GET /2021-01-01/opensearch/domain/{name}/listVpcEndpointAccess` | List a domain's authorized principals |

### Cross-Cluster Connections

Connections for cross-cluster search, which Terraform's `aws_opensearch_outbound_connection` and `aws_opensearch_inbound_connection_accepter` manage.

| Operation | Method + Path | Description |
|---|---|---|
| `CreateOutboundConnection` | `POST /2021-01-01/opensearch/cc/outboundConnection` | Request a connection from a domain to another one |
| `DescribeOutboundConnections` | `POST /2021-01-01/opensearch/cc/outboundConnection/search` | List the connections that lead from the account's domains |
| `DeleteOutboundConnection` | `DELETE /2021-01-01/opensearch/cc/outboundConnection/{id}` | Remove a connection from its local domain |
| `DescribeInboundConnections` | `POST /2021-01-01/opensearch/cc/inboundConnection/search` | List the connections that lead to the account's domains |
| `AcceptInboundConnection` | `PUT /2021-01-01/opensearch/cc/inboundConnection/{id}/accept` | Accept a connection to a domain |
| `RejectInboundConnection` | `PUT /2021-01-01/opensearch/cc/inboundConnection/{id}/reject` | Reject a connection to a domain |
| `DeleteInboundConnection` | `DELETE /2021-01-01/opensearch/cc/inboundConnection/{id}` | Remove a connection from its remote domain |

### Packages

Dictionaries and plugins, which Terraform's `aws_opensearch_package` and `aws_opensearch_package_association` manage.

| Operation | Method + Path | Description |
|---|---|---|
| `CreatePackage` | `POST /2021-01-01/packages` | Import a package from a file in S3 |
| `UpdatePackage` | `POST /2021-01-01/packages/update` | Import a new version of a package |
| `DescribePackages` | `POST /2021-01-01/packages/describe` | List the packages of the account |
| `GetPackageVersionHistory` | `GET /2021-01-01/packages/{id}/history` | List the versions of a package, newest first |
| `DeletePackage` | `DELETE /2021-01-01/packages/{id}` | Delete a package that no domain uses |
| `AssociatePackage` | `POST /2021-01-01/packages/associate/{id}/{domain}` | Associate the current version of a package with a domain |
| `AssociatePackages` | `POST /2021-01-01/packages/associateMultiple` | Associate several packages with a domain, or none |
| `DissociatePackage` | `POST /2021-01-01/packages/dissociate/{id}/{domain}` | End the association of a package with a domain |
| `DissociatePackages` | `POST /2021-01-01/packages/dissociateMultiple` | End several associations with a domain, or none |
| `ListDomainsForPackage` | `GET /2021-01-01/packages/{id}/domains` | List the domains that use a package |
| `ListPackagesForDomain` | `GET /2021-01-01/domain/{domain}/packages` | List the packages a domain uses |
| `UpdatePackageScope` | `POST /2021-01-01/packages/updateScope` | Refused, as AWS refuses it to an account it has not enrolled |

### Legacy Elasticsearch Service API

The `2015-01-01` API used by `aws es` and Terraform's `aws_elasticsearch_domain` is served over the same domains. It differs only in spelling: `ElasticsearchVersion` (bare, e.g. `7.10`, stored as `Elasticsearch_7.10`; `OS_2.11` and `OpenSearch_2.11` both store and report as `OpenSearch_2.11`) for `EngineVersion`, `ElasticsearchClusterConfig` for `ClusterConfig`, and instance types ending in `.elasticsearch`, for `InstanceType` and `DedicatedMasterType` (`t3.small.elasticsearch` is stored, and reported by the 2021 API, as `t3.small.search`). A domain created without `ElasticsearchVersion` gets `7.10`.

| Operation | Method + Path |
|---|---|
| `CreateElasticsearchDomain` | `POST /2015-01-01/es/domain` |
| `DescribeElasticsearchDomain` | `GET /2015-01-01/es/domain/{name}` |
| `DescribeElasticsearchDomains` | `POST /2015-01-01/es/domain-info` |
| `DescribeElasticsearchDomainConfig` | `GET /2015-01-01/es/domain/{name}/config` |
| `UpdateElasticsearchDomainConfig` | `POST /2015-01-01/es/domain/{name}/config` |
| `DeleteElasticsearchDomain` | `DELETE /2015-01-01/es/domain/{name}` |
| `ListDomainNames` | `GET /2015-01-01/domain` |
| `AddTags` / `ListTags` / `RemoveTags` | `POST /2015-01-01/tags`, `GET /2015-01-01/tags/?arn=`, `POST /2015-01-01/tags-removal` |
| `CreateVpcEndpoint` / `ListVpcEndpoints` | `POST /2015-01-01/es/vpcEndpoints`, `GET /2015-01-01/es/vpcEndpoints` |
| `DescribeVpcEndpoints` / `UpdateVpcEndpoint` | `POST /2015-01-01/es/vpcEndpoints/describe`, `POST /2015-01-01/es/vpcEndpoints/update` |
| `DeleteVpcEndpoint` | `DELETE /2015-01-01/es/vpcEndpoints/{id}` |
| `ListVpcEndpointsForDomain` | `GET /2015-01-01/es/domain/{name}/vpcEndpoints` |
| `AuthorizeVpcEndpointAccess` / `RevokeVpcEndpointAccess` | `POST /2015-01-01/es/domain/{name}/authorizeVpcEndpointAccess`, `POST /2015-01-01/es/domain/{name}/revokeVpcEndpointAccess` |
| `ListVpcEndpointAccess` | `GET /2015-01-01/es/domain/{name}/listVpcEndpointAccess` |
| `CreateOutboundCrossClusterSearchConnection` / `DescribeOutboundCrossClusterSearchConnections` | `POST /2015-01-01/es/ccs/outboundConnection`, `POST /2015-01-01/es/ccs/outboundConnection/search` |
| `DescribeInboundCrossClusterSearchConnections` | `POST /2015-01-01/es/ccs/inboundConnection/search` |
| `AcceptInboundCrossClusterSearchConnection` / `RejectInboundCrossClusterSearchConnection` | `PUT /2015-01-01/es/ccs/inboundConnection/{id}/accept`, `PUT /2015-01-01/es/ccs/inboundConnection/{id}/reject` |
| `DeleteOutboundCrossClusterSearchConnection` / `DeleteInboundCrossClusterSearchConnection` | `DELETE /2015-01-01/es/ccs/outboundConnection/{id}`, `DELETE /2015-01-01/es/ccs/inboundConnection/{id}` |
| `CreatePackage` / `UpdatePackage` / `DescribePackages` | `POST /2015-01-01/packages`, `POST /2015-01-01/packages/update`, `POST /2015-01-01/packages/describe` |
| `GetPackageVersionHistory` / `DeletePackage` | `GET /2015-01-01/packages/{id}/history`, `DELETE /2015-01-01/packages/{id}` |
| `AssociatePackage` / `DissociatePackage` | `POST /2015-01-01/packages/associate/{id}/{domain}`, `POST /2015-01-01/packages/dissociate/{id}/{domain}` |
| `ListDomainsForPackage` / `ListPackagesForDomain` | `GET /2015-01-01/packages/{id}/domains`, `GET /2015-01-01/domain/{domain}/packages` |
| `ListElasticsearchVersions` | `GET /2015-01-01/es/versions` |
| `GetCompatibleElasticsearchVersions` | `GET /2015-01-01/es/compatibleVersions` |
| `ListElasticsearchInstanceTypes` | `GET /2015-01-01/es/instanceTypes/{version}` |
| `DescribeElasticsearchInstanceTypeLimits` | `GET /2015-01-01/es/instanceTypeLimits/{version}/{type}` |
| `UpgradeElasticsearchDomain` | `POST /2015-01-01/es/upgradeDomain` |
| `GetUpgradeHistory` / `GetUpgradeStatus` | `GET /2015-01-01/es/upgradeDomain/{name}/history`, `GET /2015-01-01/es/upgradeDomain/{name}/status` |
| `DescribeDomainChangeProgress` / `DescribeDomainAutoTunes` | `GET /2015-01-01/es/domain/{name}/progress`, `GET /2015-01-01/es/domain/{name}/autoTunes` |
| `CancelDomainConfigChange` | `POST /2015-01-01/es/domain/{name}/config/cancel` |
| `StartElasticsearchServiceSoftwareUpdate` / `CancelElasticsearchServiceSoftwareUpdate` | `POST /2015-01-01/es/serviceSoftwareUpdate/start`, `POST /2015-01-01/es/serviceSoftwareUpdate/cancel` |
| `UpdateClone` | `POST /2015-01-01/es/domain/{name}/clone` |
| `DeleteElasticsearchServiceRole` | `DELETE /2015-01-01/es/role` |
| `DescribeReservedElasticsearchInstanceOfferings` | `GET /2015-01-01/es/reservedInstanceOfferings` |
| `PurchaseReservedElasticsearchInstanceOffering` | `POST /2015-01-01/es/purchaseReservedInstanceOffering` |
| `DescribeReservedElasticsearchInstances` | `GET /2015-01-01/es/reservedInstances` |

The change progress, auto-tune, upgrade history and status, cancel and software update operations answer as their [2021 stubs](#stubs-sdk-compatible-no-op-responses) do. An upgrade finishes at once, so a domain never has a cloned cluster: `UpdateClone` validates its request, then answers `ResourceNotFoundException`. `DeleteElasticsearchServiceRole` answers `ValidationException` while a domain of the account uses a VPC, and `200` otherwise. VPC endpoints have no `EgressEnabled` here, and only accounts can be authorized to create them.

#### Reserved Instances

The legacy API lists Reserved Instance offerings and keeps the reservations an account buys of them, in each Region by itself. A reservation is a billing record: no domain depends on one.

- **Offerings:** `m5.large`, `m5.xlarge`, `r5.large`, `r5.xlarge`, `c5.large` and `c5.xlarge`, each for one year (`Duration` `31536000`) and three years (`94608000`) with the `NO_UPFRONT`, `PARTIAL_UPFRONT` and `ALL_UPFRONT` payment options: 36 offerings. The prices are the `us-east-1` ones of the AWS Price List as published on 2026-12-10, in `USD`, in every Region. `FixedPrice` is the upfront fee of one instance, `RecurringCharges` its hourly rate, and `UsagePrice` is always `0.0`.
- **Offering IDs:** Floci's own, not the ones AWS lists. An offering keeps its ID across restarts, and the same offering has another ID in another Region.
- **Purchase:** `ReservationName` has to be unique among the account's reservations in the Region (`ResourceAlreadyExistsException` otherwise), and `InstanceCount` defaults to `1`. An offering ID that Floci doesn't list in the Region gets a `ResourceNotFoundException`. A reservation takes the prices of its offering and is `active` at once, without the `payment-pending` state AWS reports first. It is `retired` once its term is over. It can't be cancelled, as on AWS.
- **Describe:** `offeringId` or `reservationId` narrows the answer to one entry, and an ID that names none gets a `ResourceNotFoundException`. Without one, the answer is paged by `maxResults` (up to 100) and `nextToken`.

### Versions & Instance Types

| Operation | Method + Path | Description |
|---|---|---|
| `ListVersions` | `GET /2021-01-01/opensearch/versions` | List supported engine versions |
| `GetCompatibleVersions` | `GET /2021-01-01/opensearch/compatibleVersions` | List valid upgrade paths |
| `ListInstanceTypeDetails` | `GET /2021-01-01/opensearch/instanceTypeDetails/{version}` | List available instance types |
| `DescribeInstanceTypeLimits` | `GET /2021-01-01/opensearch/instanceTypeLimits/{version}/{type}` | Get limits for an instance type |

### Stubs (SDK-compatible, no-op responses)

| Operation | Notes |
|---|---|
| `DescribeDomainChangeProgress` | Returns empty `ChangeProgressStatus` |
| `DescribeDomainAutoTunes` | Returns empty `AutoTunes` list |
| `DescribeDryRunProgress` | Returns empty `DryRunProgressStatus` |
| `DescribeDomainHealth` | Returns `ClusterHealth: Green` |
| `GetUpgradeHistory` | Returns empty list |
| `GetUpgradeStatus` | Returns `StepStatus: SUCCEEDED` |
| `UpgradeDomain` | Stores new engine version, returns immediately with a generated `UpgradeId`; with `PerformCheckOnly`, only checks that the domain can be upgraded to it |
| `CancelDomainConfigChange` | Returns empty `CancelledChangeIds` |
| `StartServiceSoftwareUpdate` | Returns no-op `ServiceSoftwareOptions` |
| `CancelServiceSoftwareUpdate` | Returns no-op `ServiceSoftwareOptions` |

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_OPENSEARCH_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_SERVICES_OPENSEARCH_MOCK` | `false` | `true` = metadata only (no Docker) |
| `FLOCI_SERVICES_OPENSEARCH_ENDPOINT_STRATEGY` | `floci` | Shape of the `Endpoint` a domain reports. `floci` gives `<host>:<port>` of the domain's container or SigV4 front, over plain HTTP; `aws` gives the AWS form `search-<name>-<id>.<region>.es.<dns-suffix>` (`vpc-<name>-<id>…` for a domain in a VPC) |
| `FLOCI_SERVICES_OPENSEARCH_DOMAIN_IDS` | *(unset)* | Ids in the hosts of single domains, as comma-separated `ACCOUNT/REGION/DOMAIN_NAME=ID` entries. An id has the 26 characters of AWS's, `a` to `z` and `2` to `7`, and is for one domain only, which gets it when it is created. Floci does not start with an id of another form or one given twice |
| `FLOCI_SERVICES_OPENSEARCH_DEFAULT_IMAGE` | *(unset)* | Optional fixed image used for every domain regardless of `EngineVersion`. Useful for private registry mirrors. When unset, images resolve per-version from the built-in version map. |
| `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` | *(unset)* | Data volume for the spawned domain containers. An absolute path bind-mounts `<path>/<account-id>/<region>/<domain-name>` (nested under a `<namespace>` subdirectory when `FLOCI_DOCKER_RESOURCE_NAMESPACE` is set); any other value is a Docker volume name and each domain gets its own `<name>-<account-id>-<region>-<domain-name>` volume of it (`<name>-<namespace>-<account-id>-<region>-<domain-name>` when a resource namespace is set), so no two domains or namespaced deployments sharing a Docker daemon share a data directory. Storage named here is never removed on domain delete. When unset, each domain gets a Floci-managed volume. |
| `FLOCI_SERVICES_OPENSEARCH_PROXY_BASE_PORT` | `9400` | Port range start for real mode |
| `FLOCI_SERVICES_OPENSEARCH_PROXY_MAX_PORT` | `9499` | Port range end for real mode |
| `FLOCI_SERVICES_OPENSEARCH_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Leave containers running after Floci stops |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_ENABLED` | `false` | Run the OpenSearch Security plugin in domains created with fine-grained access control, with an internal master user or an IAM master ARN (see [Fine-grained access control](#fine-grained-access-control-opt-in)) |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_BASE_PORT` | `9500` | Port range start for the SigV4 fronts of fine-grained domains, which Floci serves itself |
| `FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_MAX_PORT` | `9599` | Port range end for the SigV4 fronts of fine-grained domains |
| `FLOCI_DOCKER_NETWORK` | *(unset)* | Shared Docker network for all container-based services including OpenSearch |
| `FLOCI_STORAGE_SERVICES_OPENSEARCH_FLUSH_INTERVAL_MS` | `5000` | Flush interval (ms) |

### Mock mode (CI / tests)

Use `FLOCI_SERVICES_OPENSEARCH_MOCK=true` when you only need the API shape:

```yaml
# docker-compose.yml — CI / test environment
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_SERVICES_OPENSEARCH_MOCK: "true"
```

## Emulation Behaviour

- **Domain name validation:** 3–28 characters, must start with a lowercase letter, only lowercase letters, digits, and hyphens.
- **Regional scoping:** a domain name is unique within one account and one Region, exactly as AWS scopes it. Describe, update, delete, upgrade and list resolve only in the Region the request is signed for, so the same name can exist in two Regions and one Region's requests never see, change or delete another Region's domain. Domain records persisted before regional scoping are migrated onto their Region on first use, taking it from the domain's ARN, which has always carried it.
- **ARN format:** `arn:aws:es:{region}:{accountId}:domain/{domainName}`
- **Domains in a VPC:** a domain created with `VPCOptions` reports its address under `Endpoints.vpc` and has no `Endpoint`, as AWS answers and as the Terraform AWS provider requires. In mock mode the address is `vpc-<domain>-<suffix>.<region>.es.amazonaws.com`; in real mode it is the container's address. `Endpoints` is left out until the address is known.
- **VPC endpoints:**
    - An id reads `aos-` followed by 12 hexadecimal digits, and endpoints are scoped to an account and a Region like domains.
    - `CreateVpcEndpoint`, `UpdateVpcEndpoint` and `DeleteVpcEndpoint` answer `CREATING`, `UPDATING` and `DELETING`, and the next read sees the endpoint `ACTIVE` or gone: the change takes effect at once.
    - `VPCId` and `AvailabilityZones` are filled from the EC2 subnets the request names; a subnet EC2 does not know stays unresolved. Without `SecurityGroupIds` the endpoint takes the VPC's default security group, as in AWS.
    - `Endpoint` is the domain's own address, since Floci serves a domain at one address; no network interface is created.
    - A list returns every endpoint in one page, without `NextToken`. A domain name that names no domain lists nothing.
    - An unknown domain ARN on `CreateVpcEndpoint`, or the ARN of a domain in another Region, is a `ValidationException`, and an unknown id on `UpdateVpcEndpoint` or `DeleteVpcEndpoint` a `ResourceNotFoundException`, as the API reference lists for each operation. Deleting a domain does not delete its VPC endpoints.
    - An account that a domain's owner authorized can create endpoints for that domain with its ARN. The endpoint belongs to the account that created it, and the owner sees it in `ListVpcEndpointsForDomain`. A domain takes up to 10 principals, and `PrincipalType` reads `AWS Account` or `AWS Service`, as AWS answers. Only a domain in a VPC can be authorized for.
    - Revoking an account leaves the endpoints it has created, but under VPC networks they no longer let their VPCs reach the domain until the account is authorized again. Revoking the service removes it whole, whatever `ServiceOptions` names. An authorized service is only listed: Floci has no OpenSearch UI application to use it.
- **Cross-cluster connections:**
    - The two domains can be in different accounts and Regions. The account of the local domain sees the connection as outbound, the account of the remote one as inbound.
    - A new connection is `PENDING_ACCEPTANCE` at the next read, or `VALIDATION_FAILED` when a domain does not exist, lacks fine-grained access control or node-to-node encryption, runs an older version than the remote one, or runs the other engine. AWS's limitation to larger instance types is not checked.
    - Accepting makes both sides `ACTIVE` and rejecting makes both `REJECTED`. The answers carry `VALIDATING`, `APPROVED`, `REJECTING` and `DELETING`, as in AWS, and the change has taken effect by the next read.
    - A deleted connection stays listed as `DELETED` for 15 days. A domain with a pending or active connection cannot be deleted, upgraded to a version that does not fit the connection, or have its node-to-node encryption or fine-grained access control turned off, and has at most 20 connections in each direction.
    - No connection is opened between the domains' containers, so a search of `<alias>:<index>` finds no such cluster.
- **Packages:**
    - The file is read from a bucket of the calling account in the same Region, and Floci keeps its own copy. With IAM enforcement the caller also needs `s3:GetObject` on the file, by a policy of its own or the bucket's, and is refused as for a file that is not there.
    - An associated dictionary is in the domain's container at `analyzers/<package-id>`, so an analyzer can name it, for example as `synonyms_path`. It is placed again when the container is replaced.
    - A domain keeps the version it was associated with until the package is associated with it again. Floci then refreshes the domain's updateable search analyzers, except on a domain that runs the Security plugin and on Elasticsearch, where `_plugins/_refresh_search_analyzers`, or closing and opening the index, does it.
    - Dissociating a package also dissociates the packages that name it as a prerequisite.
    - Upgrading a domain that uses a custom plugin needs a package of the same name for the new engine version, which then replaces the old one on the domain. Such a domain cannot have its encryption or `EnforceHTTPS` turned off.
    - A dissociated dictionary stays in the container until the container is replaced.
    - A plugin's details come from the `plugin-descriptor.properties` in its archive, and an archive for another engine version ends as `VALIDATION_FAILED`. Plugins, licenses and configuration files are recorded and associated but not installed on the node.
    - AWS's own packages, the pre-packaged plugins, are not listed.
    - Deleting a domain ends its associations.
- **Read by an AMP scraper:** an Amazon Managed Service for Prometheus scraper with an `openSearchConfiguration` source reads a domain's node with elasticsearch_exporter and sends its metrics to the scraper's destination under the user guide's `opensearch_` names, as the [Managed Prometheus](managed-prometheus.md#the-managed-opensearch-exporter) page describes.
- **Domain ID format:** `{accountId}/{domainName}`
- **`Created` flag:** `true` immediately in mock mode; set to `true` by the readiness poller in real mode once `/_cluster/health` reports `green` or `yellow`, or, for a domain running the Security plugin, once the plugin's `/_plugins/_security/health` reports `UP`.
- **`Processing` flag:** `false` immediately in mock mode; `true` until the container is ready in real mode.
- **`DomainProcessingStatus`:** `Creating` while `Processing` is `true`, `Active` once it is `false`, and `Deleting` for a deleted domain.
- **Engine version default:** `OpenSearch_2.19`
- **Supported engine versions:** `OpenSearch_3.7`, `OpenSearch_3.6`, `OpenSearch_3.5`, `OpenSearch_3.4`, `OpenSearch_3.3`, `OpenSearch_3.2`, `OpenSearch_3.1`, `OpenSearch_3.0`, `OpenSearch_2.19`, `OpenSearch_2.17`, `OpenSearch_2.15`, `OpenSearch_2.13`, `OpenSearch_2.11`, `OpenSearch_2.9`, `OpenSearch_2.7`, `OpenSearch_2.5`, `OpenSearch_2.3`, `OpenSearch_1.3`, `OpenSearch_1.2`, `OpenSearch_1.1`, `OpenSearch_1.0`, `Elasticsearch_7.10`, `Elasticsearch_7.9`, `Elasticsearch_7.8`, `Elasticsearch_7.7`, `Elasticsearch_7.4`, `Elasticsearch_7.1`
- **OpenSearch 1.0 and Elasticsearch 7.1, 7.4 and 7.7 images:** published for amd64 only, so on arm64 hosts Docker runs them under emulation (slower; emulation must be enabled).
- **Pinned images:** every image in the built-in version map carries the digest of its tag, so a version always starts the image Floci was tested with. `FLOCI_SERVICES_OPENSEARCH_DEFAULT_IMAGE` replaces them as you set it.
- **Elasticsearch data:** an Elasticsearch domain keeps its data on its volume or directory across restarts as an OpenSearch domain does, mounted at `/usr/share/elasticsearch/data`. In legacy host-path mode Floci gives the domain's directory the owner the image's data directory has, as it does for a configured one, because the Elasticsearch node exits when it can't write there. An upgrade to OpenSearch 1.x takes effect with the domain's next container, which opens the same data. Older Floci versions mounted the storage where Elasticsearch doesn't look, so its indexes were lost with each container: such a domain starts empty once and keeps its data from then on. A container kept from an older Floci still holds its data only in itself, so take a copy of what you need before it is removed. With `FLOCI_SERVICES_OPENSEARCH_DEFAULT_IMAGE` set, the image decides the path: one whose name (after the last `/`) contains `elasticsearch` gets the Elasticsearch one.
- **Version validation:** `CreateDomain`, `UpdateDomainConfig`, and `UpgradeDomain` reject unknown engine versions with `ValidationException`. `UpgradeDomain` also rejects targets that aren't reachable from the current version per AWS's documented upgrade matrix.
- **Cluster defaults:** `m5.large.search`, 1 instance, EBS enabled with 10 GiB `gp2` volume.
- **Shards:** a domain runs on one container whatever its `InstanceCount`, and that container takes the shards all of the domain's data nodes would hold: its `cluster.max_shards_per_node` is 1000 for each of them, as the count was when the container started. Replicas stay unassigned, so an index with replicas leaves the cluster's health `yellow`.
- **Stored settings:** `CreateDomain` and `UpdateDomainConfig` keep, and `DescribeDomain` and `DescribeDomainConfig` report, `ClusterConfig.ZoneAwarenessConfig`, `DedicatedMasterType` and `DedicatedMasterCount`, EBS `Iops` and `Throughput`, `AdvancedOptions`, `IPAddressType`, `OffPeakWindowOptions`, `SoftwareUpdateOptions`, `LogPublishingOptions`, `CognitoOptions`, `SnapshotOptions`, `AutomatedSnapshotPauseOptions`, `AIMLOptions`, `DeploymentStrategyOptions`, `UseCase` and `EngineMode`. An update changes only the members it gives, and in `LogPublishingOptions` only the log types it names; `AdvancedOptions` and `AutomatedSnapshotPauseOptions` are replaced whole. `EngineMode` cannot change after the domain is created. None of them changes how the domain's container runs.
- **Log publishing:** Floci keeps the setting and writes no domain logs to CloudWatch Logs. Turning a log type on needs a log group of the domain's account that exists. With IAM enforcement on, a CloudWatch Logs resource policy also has to let `es.amazonaws.com` do `logs:PutLogEvents` and `logs:CreateLogStream` there, and `aws:SourceArn` and `aws:SourceAccount` are the domain's ARN and account.
- **Cognito authentication:** Floci keeps the setting and does not ask for a Cognito sign-in at the domain's endpoint. Turning it on needs a user pool with a domain, an identity pool and a role. With IAM enforcement on, the role also has to be in the domain's account and trust `opensearchservice.amazonaws.com` or `es.amazonaws.com`, and the caller needs `iam:PassRole` on it.
- **Defaults for those settings:** a domain created without them reports `IPAddressType` `ipv4`, an empty `AdvancedOptions`, automatic software updates off, and an enabled off-peak window starting at 22:00, as AWS does for a new domain. AWS reads 10:00 P.M. in the Region's local time; Floci keeps no time zone per Region and reports 22:00 UTC. A window enabled without a start time gets the same default.
- **Instance type families:** `t3.*` / `m5/m6g/m7g.*` / `r5/r6g/r7g.*` / `c5/c6g/c7g.*` are EBS-backed (3584 GiB max). `i3.*` are local-NVMe instance-store. `or1.*` are S3-backed and surface a much larger volume ceiling on `DescribeInstanceTypeLimits` (8–36 TiB depending on size). `or1.*` need OpenSearch 2.11 or later: the instance type listings leave them out for an older version or an Elasticsearch one, and their limits are refused with `InvalidTypeException` there. Floci still boots one Docker container per domain regardless of family — the metadata fidelity matters for SDK clients that introspect, not for runtime data placement.
- **Container identity:** containers are named `floci-aws-opensearch-<account-id>-<region>-<domain-name>`, or `floci-aws-<namespace>-opensearch-<account-id>-<region>-<domain-name>` when `FLOCI_DOCKER_RESOURCE_NAMESPACE` is set. Account and Region come from the domain's stored ARN and are also recorded in its container labels. Restarts remove older containers by their persisted container ID and preserve the stored volume name. Legacy names that omit account and Region are never removed solely by name, because another domain may own them.
- **First create:** when the engine's image is not on the Docker host yet, `CreateDomain` answers at once with `Processing` `true`, and Floci downloads the image in the background. If the image cannot be downloaded or its container does not start, Floci logs why and removes the domain, so `DescribeDomain` answers `ResourceNotFoundException` and the name can be used again. A create whose container was coming up when Floci shut down is refused, and its record goes with it so the name is free again, while its storage follows the same rules as after `DeleteDomain`; when Docker keeps the container, the record stays `Deleted` `true`, naming it and its volume for the next Floci start to finish off. A create whose image was still downloading had already answered, so its record is kept and its container comes up when Floci starts again. A record kept for a later start only says something when OpenSearch's records outlive the process, which needs persistent storage: `FLOCI_STORAGE_MODE`, or its `FLOCI_STORAGE_SERVICES_OPENSEARCH_MODE` override, set to `persistent`, `hybrid` or `wal`, since the default `memory` keeps nothing, and a container and volume left behind then are named by no record, so no start finishes them off.
- **Restarts:** with persistent storage, each domain's container comes back when Floci starts again. Shutdown removes the containers unless `FLOCI_SERVICES_OPENSEARCH_KEEP_RUNNING_ON_SHUTDOWN` keeps them, so each domain goes back to `Processing` at once and its container comes back in the background, without Floci waiting for it to report itself ready. A container that outlived Floci, kept running or left behind when Floci was killed, is kept: it is found by the container ID the domain's record names, started again if it stopped, and its host port is reserved again. Otherwise the domain gets a new container on the data it kept, its Docker volume or data directory, so its indices are back. A domain keeps the storage it was created with: the volume or directory `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` named then, even once that setting changes or is gone, or its own Floci-managed volume, even once one is configured. A domain recorded by an older Floci on a bind-mounted directory, whose path its record does not keep, is not started while that setting is gone, rather than started on empty storage. `Processing` turns `false` once the container answers `/_cluster/health`, as after `CreateDomain`. With no Docker daemon reachable, a domain reports `Processing` `false` and an AWS-shaped endpoint, as one created then does. A domain deleted while its container comes back reads `Deleted` `true`, as AWS reports a domain being deleted, and keeps its name until its container is up and removed with its data; one still `Deleted` when Floci stops is removed at the next start.
- **State reset:** `POST /_floci/state/reset` removes the containers of every account's domains, and their volumes as a delete does, before the domains go, and frees their ports. While it runs, `CreateDomain` and `DeleteDomain` answer `ServiceUnavailable` (503). It waits up to 15 seconds for those under way, a first start that downloads its image and domains coming back after a restart included, and answers 503 when they take longer. When a container or volume cannot be removed the reset fails, keeps that domain and the rest of the state, and can be sent again. The container and volume of an earlier run of Floci are left behind, with a warning in the log, when no Docker daemon answers. Storage `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` named is never removed. Closing an account with Organizations removes its domains' containers and volumes the same way.
- **Container storage:** each domain gets a named Docker volume (`floci-aws-opensearch-{volumeId}`) created automatically. In memory mode the volume is removed on domain delete; in persistent modes it is retained unless `FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE=true`. Set `FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME` to choose the storage yourself: an absolute path bind-mounts `<path>/<account-id>/<region>/<domain-name>` (a directory on the Docker daemon's host), and any other value is a Docker volume name the domain gets its own `<name>-<account-id>-<region>-<domain-name>` volume of. When `FLOCI_DOCKER_RESOURCE_NAMESPACE` is set, the namespace is inserted into both forms, so two namespaced deployments sharing a Docker daemon never converge on one data directory through the same configured base. Linux daemon paths starting with `/` retain Linux path syntax when Floci runs on Windows; native Windows absolute paths retain their native handling. Before a configured bind directory is mounted, a temporary root container using the selected OpenSearch image copies ownership from the image's data directory and grants the owner write access. Only the directory itself is adjusted; existing files retain their ownership and permissions. Preparation failures abort domain startup. Storage named that way is never removed on domain delete, and a volume created when absent carries no Floci label, so neither a floci-scoped volume prune nor a testcontainers run's labelled-children sweep collects it: the operator named it, so its lifecycle is theirs. Legacy host-path mode (`FLOCI_STORAGE_HOST_PERSISTENT_PATH` set to an absolute path) gives each domain its own `<host-path>/[<namespace>/]opensearch/floci-aws[-<namespace>]-opensearch-<account-id>-<region>-<domain-name>` directory, so two domains sharing a name across Regions or accounts never share one data directory; a domain whose record predates regional scoping keeps the bare `<domain-name>` directory while it still exists, since that is where its data lives.
- **Disk space:** a domain's data lies on the disk of the machine that runs Docker, and `VolumeSize` is stored and reported but not enforced. Floci starts each domain's engine with its disk watermarks (`cluster.routing.allocation.disk.watermark.low`, `high` and `flood_stage`) at `100%`, so a nearly full Docker host doesn't make a domain refuse new indexes or writes. A domain doesn't refuse them when its data outgrows its `VolumeSize` either, where AWS starts to when free storage runs low; only a Docker host with no space left stops it. The watermarks are set when a container is created: a container kept from an older Floci runs without them until the domain gets a new one. An OpenSearch domain's new container opens the same data and lifts the block from the indexes blocked before. An Elasticsearch domain kept from an older Floci, where its indexes are only in the container and not on its volume or directory, loses them with that container, so don't replace it to clear a block. Free space on the Docker host instead: Elasticsearch 7.4 and later then lifts the block by itself, and on 7.1 clear it with `PUT /_all/_settings` and `{"index.blocks.read_only_allow_delete": null}`.

## CloudFormation

`AWS::OpenSearchService::Domain` creates, updates and deletes a domain through the same code as the API. The stack waits until the domain has stopped processing, which is once its container answers, and fails if the container does not start. `Ref` returns the domain's name, and `Fn::GetAtt` gives `Id`, `Arn`, `DomainArn` and `DomainEndpoint`, the address `DescribeDomain` reports as `Endpoint`; a domain in a VPC also has `DomainEndpoints`, with its address under `vpc`.

A new `DomainName` replaces the domain, and so does a new `EngineVersion`, unless the resource's `UpdatePolicy` turns `EnableVersionUpgrade` on: then the domain is upgraded in place, to a version `UpgradeDomain` accepts. A version is new when it is not the one of the stack's previous template, so a domain you upgrade with `UpgradeDomain` stays as it is. The other settings and the tags update in place. A setting the template drops stays as it is, and a tag added outside the stack is kept. An update that fails puts the settings and the tags back, and a setting it gave a domain that had none, such as an access policy, is gone again.

`AcceptedWarnings`, `IdentityCenterOptions` and `SkipShardMigrationWait` are accepted and ignored: Floci gives no warnings, a domain takes no sign-in through IAM Identity Center, and an update moves no shards.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a domain
aws opensearch create-domain \
  --domain-name my-search \
  --engine-version "OpenSearch_2.11" \
  --cluster-config InstanceType=m5.large.search,InstanceCount=1 \
  --ebs-options EBSEnabled=true,VolumeType=gp2,VolumeSize=10

# Describe the domain
aws opensearch describe-domain --domain-name my-search

# List all domains
aws opensearch list-domain-names

# Update cluster config
aws opensearch update-domain-config \
  --domain-name my-search \
  --cluster-config InstanceCount=3

# Add tags
aws opensearch add-tags \
  --arn arn:aws:es:us-east-1:000000000000:domain/my-search \
  --tag-list Key=env,Value=dev

# List tags
aws opensearch list-tags \
  --arn arn:aws:es:us-east-1:000000000000:domain/my-search

# Delete domain
aws opensearch delete-domain --domain-name my-search
```

## SDK Example (Java)

```java
OpenSearchClient os = OpenSearchClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Create a domain
CreateDomainResponse created = os.createDomain(req -> req
    .domainName("my-search")
    .engineVersion("OpenSearch_2.11")
    .clusterConfig(c -> c
        .instanceType(OpenSearchPartitionInstanceType.M5_LARGE_SEARCH)
        .instanceCount(1))
    .ebsOptions(e -> e
        .ebsEnabled(true)
        .volumeType(VolumeType.GP2)
        .volumeSize(10)));

System.out.println("ARN: " + created.domainStatus().arn());

// Wait for domain to be ready (real mode)
// created.domainStatus().created() == true when ready

// Describe the domain
DescribeDomainResponse desc = os.describeDomain(req -> req
    .domainName("my-search"));

System.out.println("Version: " + desc.domainStatus().engineVersion());
System.out.println("Endpoint: " + desc.domainStatus().endpoint());

// List domains
os.listDomainNames(req -> req.build())
    .domainNames()
    .forEach(d -> System.out.println(d.domainName()));

// Delete
os.deleteDomain(req -> req.domainName("my-search"));
```

## SDK Example (Python)

```python
import boto3

os_client = boto3.client(
    "opensearch",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
    aws_access_key_id="test",
    aws_secret_access_key="test"
)

# Create a domain
response = os_client.create_domain(
    DomainName="my-search",
    EngineVersion="OpenSearch_2.11",
    ClusterConfig={"InstanceType": "m5.large.search", "InstanceCount": 1},
    EBSOptions={"EBSEnabled": True, "VolumeType": "gp2", "VolumeSize": 10}
)
print(response["DomainStatus"]["ARN"])

# List domains
domains = os_client.list_domain_names()
for d in domains["DomainNames"]:
    print(d["DomainName"])

# Delete
os_client.delete_domain(DomainName="my-search")
```

## Limitations

- In mock mode, no data-plane endpoints (`/_search`, `/_index`, etc.) are served — only the management API is emulated.
- `AccessPolicies`, `VPCOptions`, `AdvancedSecurityOptions`, `EncryptionAtRestOptions`, `NodeToNodeEncryptionOptions`, and `DomainEndpointOptions` round-trip on `CreateDomain` / `UpdateDomainConfig` / `DescribeDomain` / `DescribeDomainConfig`, but are not enforced by the running container. Floci serves the domain over plain HTTP with the security plugin disabled, unless [fine-grained access control](#fine-grained-access-control-opt-in) is opted in, and `AccessPolicies` decides only under [IAM enforcement](#access-policies-under-iam-enforcement). The key in `EncryptionAtRestOptions` is [checked](#kms-keys). Round-tripping is enough for SDK clients (Terraform, CDK, Pulumi) to detect drift correctly.
- Master passwords for `AdvancedSecurityOptions.MasterUserOptions` are accepted but never echoed back, matching AWS behavior.
- Applications and data sources are not supported and return `UnsupportedOperationException`.
- `DeleteElasticsearchServiceRole` leaves the service-linked role in IAM. Reserved Instances are served by the legacy API only: the `2021-01-01` API has no `DescribeReservedInstanceOfferings`, `PurchaseReservedInstanceOffering` or `DescribeReservedInstances` yet.
