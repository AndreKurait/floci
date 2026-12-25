# Amazon Lightsail

Floci exposes Amazon Lightsail through the AWS JSON 1.1 protocol:

- Endpoint: `POST /`
- Target prefix: `Lightsail_20161128.*`
- Signing name: `lightsail`

The local implementation keeps Lightsail state in Floci storage and is designed for SDK and AWS CLI compatibility on common development workflows.

## Supported local workflows

- Instances: create, get, list, start, stop, reboot, delete, state lookup, and public port management
- Disks: create, get, list, attach, detach, and delete
- Static IPs: allocate, get, list, attach, detach, and release
- Key pairs: create, import, get, list, delete, and download default key pair
- Discovery: regions, blueprints, bundles, active names, operations, and operations for resource
- Tags: tag and untag local Lightsail resources, by `resourceName` or `resourceArn`

Each resource's ARN carries an id Floci mints for it, as AWS's do
(`arn:aws:lightsail:us-east-1:000000000000:Instance/244ad76f-8aad-4741-809f-12345EXAMPLE`), not its
name; a resource stored before keeps the ARN it was made with.

An instance or static IP gets a public address no other one of its account and Region has, from
`203.0.113.0/24` and, once those are held, `100.64.0.0/10`. The address is only shown: nothing answers there.

A disk has a `path` only while it is attached, as in
[AWS's example of `get-disks`](https://docs.aws.amazon.com/cli/latest/reference/lightsail/get-disks.html).

Read-only list operations for cloud-side Lightsail resource families that are not locally implemented yet return empty AWS-shaped lists. Cloud-only provisioning workflows such as container services, distributions, managed databases, load balancers, buckets, and snapshots are recognized from the AWS Lightsail API model and return an explicit `UnsupportedOperation` error instead of a custom endpoint or non-AWS response shape.

## CloudFormation

Stacks create, update and delete `AWS::Lightsail::Instance`, `AWS::Lightsail::Disk`,
`AWS::Lightsail::StaticIp` and `AWS::Lightsail::KeyPair`; `Ref` returns the name of each. The other
`AWS::Lightsail::*` types belong to operations Floci does not have and are stubs.

- An instance's `Networking.Ports` and `Hardware.Disks` update in place, as do the tags of every type
  that has them. Without `Ports` an instance keeps the ports it has open; a disk the template no
  longer names is detached. Each step needs its own right: `lightsail:PutInstancePublicPorts`,
  `lightsail:AttachDisk`, `lightsail:DetachDisk`.
- A static IP follows `AttachedTo`: a change detaches it from one instance and attaches it to the
  other (`lightsail:DetachStaticIp`, `lightsail:AttachStaticIp`), and without `AttachedTo` it is
  detached.
- A rollback needs the right to each request it makes: `lightsail:AttachDisk` for a disk the update
  detached, `lightsail:DetachDisk` for one it attached, and the same for a static IP. All are asked
  for before the first, and where one is refused the stack ends in `UPDATE_ROLLBACK_FAILED`.
- Every name is given in the template, so a change that needs another resource, such as another
  `BundleId`, fails unless the name changes too.
- An instance or disk without an `AvailabilityZone` gets the first one of the Region.
- `AddOns` is accepted and ignored, as is a changed `KeyPairName` or `UserData` of an instance.
- The private key of a key pair is given out by neither the stack nor its attributes.

## IAM

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: an instance, disk, static IP or key pair a request
names by its name (`instanceName`, `diskName`, `staticIpName`, `keyPairName`) is checked on the ARN
Lightsail stores for it, `arn:aws:lightsail:<region>:<account>:Instance/<id>`, and a tag call on its
`resourceArn`. A request that names a resource by its `resourceName`, such as a tag call with no
`resourceArn`, `GetSetupHistory` or `GetCostEstimate`, is checked on the ARN of the resource of that
name whose type the action acts on, and on both when an instance and a disk share the name. The reads
(`GetInstance`, `GetDisk` and the like) and the creates are checked on `*`, as the generated table
reads them, or, where AWS is recorded to refuse them on it (`GetInstances`, `GetDisks`, `CreateInstances`,
`CreateKeyPair` and others), on `arn:aws:lightsail:<region>:<account>:*`. An
`aws:ResourceTag` condition reads the tags Floci keeps on the instance, disk, static IP or key pair.

## Examples

```bash
aws --endpoint-url http://localhost:4566 lightsail get-blueprints
```

```bash
aws --endpoint-url http://localhost:4566 lightsail create-instances \
  --instance-names web-a \
  --availability-zone us-east-1a \
  --blueprint-id ubuntu_22_04 \
  --bundle-id nano_3_0
```

```bash
aws --endpoint-url http://localhost:4566 lightsail allocate-static-ip \
  --static-ip-name web-ip

aws --endpoint-url http://localhost:4566 lightsail attach-static-ip \
  --static-ip-name web-ip \
  --instance-name web-a
```

## Persistence

Lightsail resources use `StorageFactory` and follow the global storage mode by default. Configure the service with:

```yaml
floci:
  services:
    lightsail:
      enabled: true
  storage:
    services:
      lightsail:
        flush-interval-ms: 5000
```
