# Fidelity profile

`floci.fidelity` selects how closely a workload sees public-AWS behaviour.

| Value | Meaning |
|-------|---------|
| `default` | Floci's own defaults, which favour a quick local setup. |
| `aws` | The options below take the values that give a workload public-AWS semantics. |

Set it with `FLOCI_FIDELITY=aws` or `-Dfloci.fidelity=aws`. It has to be known before the configuration is built, so
`application.yml` cannot select it. A key set in `config/application.yml`, `.env`, an environment variable or a system
property still wins over the profile, so a profile can be adopted and then adjusted one key at a time.

The profile sets:

| Property | Environment variable | Value under `aws` |
|----------|----------------------|-------------------|
| `floci.network.security-group-enforcement.enabled` | `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED` | `true` |
| `floci.network.vpc-routing.enabled` | `FLOCI_NETWORK_VPC_ROUTING_ENABLED` | `true` |
| `floci.network.vpc-routing.public-aws-api` | `FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API` | `true` |
| `floci.dns.spoof-aws-endpoints` | `FLOCI_DNS_SPOOF_AWS_ENDPOINTS` | `true` |
| `floci.dns.resolver-cache` | `FLOCI_DNS_RESOLVER_CACHE` | `true` |
| `floci.tls.enabled` | `FLOCI_TLS_ENABLED` | `true` |
| `floci.services.iam.enforcement-enabled` | `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED` | `true` |
| `floci.services.iam.issued-session-verification-enabled` | `FLOCI_SERVICES_IAM_ISSUED_SESSION_VERIFICATION_ENABLED` | `true` |
| `floci.services.iam.lambda-identity-verification-enabled` | `FLOCI_SERVICES_IAM_LAMBDA_IDENTITY_VERIFICATION_ENABLED` | `true` |
| `floci.services.ec2.aws-faithful-private-ip` | `FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP` | `true` |
| `floci.services.ec2.vpc-networks.isolate-address-spaces` | `FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES` | `true` |
| `floci.services.ec2.guest-tls-endpoint` | `FLOCI_SERVICES_EC2_GUEST_TLS_ENDPOINT` | `true` |
| `floci.services.ec2.publish-security-group-ports` | `FLOCI_SERVICES_EC2_PUBLISH_SECURITY_GROUP_PORTS` | `false` |
| `floci.services.ec2.privileged` | `FLOCI_SERVICES_EC2_PRIVILEGED` | `false` |
| `floci.services.elb.vpc-frontends` | `FLOCI_SERVICES_ELB_VPC_FRONTENDS` | `true` |
| `floci.services.elbv2.dns-name-strategy` | `FLOCI_SERVICES_ELBV2_DNS_NAME_STRATEGY` | `aws` |
| `floci.services.elbv2.alb-zone-rule` | `FLOCI_SERVICES_ELBV2_ALB_ZONE_RULE` | `aws` |
| `floci.services.dynamodb.table-key-refresh-seconds` | `FLOCI_SERVICES_DYNAMODB_TABLE_KEY_REFRESH_SECONDS` | `300` |
| `floci.services.sqs.endpoint-strategy` | `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY` | `aws` |
| `floci.services.opensearch.endpoint-strategy` | `FLOCI_SERVICES_OPENSEARCH_ENDPOINT_STRATEGY` | `aws` |
| `floci.services.cloudformation.allow-stub-unsupported-resource-types` | `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_UNSUPPORTED_RESOURCE_TYPES` | `false` |
| `floci.services.cloudformation.allow-stub-lambda-code` | `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_LAMBDA_CODE` | `false` |
| `floci.services.acm.expiry-sweep-enabled` | `FLOCI_SERVICES_ACM_EXPIRY_SWEEP_ENABLED` | `true` |
| `floci.services.ecs.task-role-credentials.enabled` | `FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_ENABLED` | `true` |
| `floci.services.s3.global-bucket-namespace` | `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE` | `true` |
| `floci.services.lambda.honour-architectures` | `FLOCI_SERVICES_LAMBDA_HONOUR_ARCHITECTURES` | `true` |

`GET /_floci/health` reports `fidelity.profile` and, in `fidelity.overrides`, which of these keys were set in
`config/application.yml`, `.env`, an environment variable or a system property, so a client can assert the profile it
expects and that nothing overrides it. It names the keys only, not the values they resolved to:

```json
{"fidelity": {"profile": "aws", "overrides": ["floci.tls.enabled"]}}
```

With the profile on, no `AWS_ENDPOINT_URL`, `FLOCI_ENDPOINT` or `FLOCI_HOSTNAME` is put into a Lambda function, ECS task
or EC2 guest that resolves names through Floci's own resolver and carries no host credentials or mounted AWS config: the
SDK reaches the regional endpoint by name, as it does on AWS. Any other workload keeps Floci's endpoint, and Floci logs
at INFO, once per launcher and reason, why. See [Transparent endpoints](./environment-variables.md#transparent-endpoints)
for the rule.
