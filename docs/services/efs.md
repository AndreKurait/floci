# Elastic File System (EFS)

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/2015-02-01/...`

The EFS emulator provides a metadata control plane for file systems, mount targets, access points, and policies across the `2015-02-01` API. 

## Supported Operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateFileSystem` | - |
| `DescribeFileSystems` | - |
| `UpdateFileSystem` | - |
| `UpdateFileSystemProtection` | - |
| `DeleteFileSystem` | - |
| `CreateTags` | - |
| `DescribeTags` | - |
| `DeleteTags` | - |
| `TagResource` | - |
| `UntagResource` | - |
| `ListTagsForResource` | - |
| `CreateMountTarget` | - |
| `DescribeMountTargets` | - |
| `DeleteMountTarget` | - |
| `DescribeMountTargetSecurityGroups` | - |
| `ModifyMountTargetSecurityGroups` | - |
| `CreateAccessPoint` | - |
| `DescribeAccessPoints` | - |
| `DeleteAccessPoint` | - |
| `CreateReplicationConfiguration` | - |
| `DescribeReplicationConfigurations` | - |
| `DeleteReplicationConfiguration` | - |
| `PutFileSystemPolicy` | - |
| `DescribeFileSystemPolicy` | - |
| `DeleteFileSystemPolicy` | - |
| `PutBackupPolicy` | - |
| `DescribeBackupPolicy` | - |
| `PutLifecycleConfiguration` | - |
| `DescribeLifecycleConfiguration` | - |
| `CreateMountSession` | - |
| `DescribeAccountPreferences` | - |
| `PutAccountPreferences` | - |
<!-- floci:actions:end -->

### Replication

A replication configuration names one source and one destination file system, and a file system is part of only one. The destination is an existing file system whose replication overwrite protection is `DISABLED`, or, when `CreateReplicationConfiguration` names none, a new file system in the destination Region, which is encrypted with the Region's default key unless the request names one. The destination goes to `REPLICATING` and its status is `ENABLED` at once; floci copies no data. `DeleteReplicationConfiguration` (and deleting either file system) ends the configuration and puts the destination's protection back to `ENABLED`; while it is a destination, `UpdateFileSystemProtection` refuses to change its protection with `ReplicationAlreadyExists`. A file system is named by its ID or by its ARN, which must be of this account and Region. `DescribeReplicationConfigurations` finds a configuration through its source or its destination.

### KMS keys {#kms-keys}

`CreateFileSystem` takes the key a file system is encrypted with in `KmsKeyId`, and `CreateReplicationConfiguration` that of a new destination, as a key ID, a key ARN, an alias or an alias ARN. The ARN of the key it names at the time is stored and returned, and stays when an alias moves. "[Amazon EFS accepts only symmetric customer managed keys](https://docs.aws.amazon.com/efs/latest/ug/EFSKMS.html)": a key that is asymmetric, is not enabled or does not exist in the Region of the file system is refused, and no file system is made. EFS's API reference names no error for it, so that it is `BadRequest` (400) with the message of AWS KMS is Floci's choice.

EFS makes its requests to AWS KMS for a new file system "[using the caller's credentials](https://docs.aws.amazon.com/efs/latest/ug/encryption-at-rest.html)". With IAM enforcement on, the caller therefore also needs `kms:DescribeKey`, `kms:GenerateDataKeyWithoutPlaintext` and `kms:CreateGrant` on a customer managed key: the ones the create handler of `AWS::EFS::FileSystem` calls for in its [resource schema](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/resource-type-schemas.html), each of which the user guide lists as required. The one it requires beside them, `kms:Decrypt`, is for the reads EFS makes later under its grant, so Floci does not ask the caller for it. One who lacks any is answered `AccessDeniedException` (403) with the message of AWS KMS, which is Floci's choice too. A file system of a stack needs them of whoever the stack acts as.

Each request carries `kms:ViaService` as `elasticfilesystem.<region>.amazonaws.com`, with the Region of the new file system, and the one for a data key the [encryption context](https://docs.aws.amazon.com/efs/latest/ug/logging-using-cloudtrail.html) `aws:elasticfilesystem:filesystem:id`, the ID of the new file system. The guide doesn't say what the grant holds, so a policy that limits `kms:CreateGrant` by it, such as with `kms:GranteePrincipal`, refuses the request, and Floci creates no grant on the key. The AWS managed key `aws/elasticfilesystem`, the default of an encrypted file system, needs none of the permissions, and a request that names no key asks for none.

Floci does not encrypt the files it stores, so a key disabled later does not stop a file system. A file system stored by an earlier Floci version keeps its key as the request gave it.

### Mount sessions and account preferences

`CreateMountSession` returns one endpoint, in the preferred Availability Zone when the Region has it, or in the file system's own zone for a One Zone file system. It refuses a file system that is not `available` or uses the Max I/O performance mode, a zone of another Region and the `EXTERNAL_NETWORK` origin. Floci runs no NFS server, so the endpoint's addresses are ones reserved for documentation and its token opens nothing.

Account preferences are always `LONG_ID`: `PutAccountPreferences` refuses `SHORT_ID`, as AWS has since October 2021.

### File system policies under IAM enforcement

With IAM enforcement on, a file system policy takes part in the decision on every EFS API call on its file system, beside the caller's own policies. A policy that denies what is not sent over TLS (`aws:SecureTransport` `false`) therefore refuses calls to Floci's plain HTTP endpoint too. With `BypassPolicyLockoutSafetyCheck`, a policy can lock every caller out of the file system, the account's root user too.

A file system's policy keeps each role, user or role session its `Principal` elements name by the principal's unique ID, as [a queue's policy does](sqs.md#queue-policies-under-iam-enforcement): `DescribeFileSystemPolicy` shows the ID once IAM holds the principal no more, and a role or user made again under the same name is neither granted nor denied by what the policy said of the one before. A policy put by an earlier Floci version names its principals by their ARNs until it is put again.

It also decides which ECS tasks, AWS Batch jobs and Lambda functions may mount the file system and write to it. See [EFS mounts under IAM enforcement](ecs.md#efs-mounts-under-iam-enforcement).

### Policy lockout

`PutFileSystemPolicy` refuses with `InvalidPolicyException` a policy that is missing, longer than 20,000 characters, no JSON object, or has a statement without an `Effect`, a principal or an action. With IAM enforcement on or off, it also refuses one that denies its caller `elasticfilesystem:PutFileSystemPolicy`, unless the request sets `BypassPolicyLockoutSafetyCheck` to `true`, as [AWS's page](https://docs.aws.amazon.com/efs/latest/ug/API_PutFileSystemPolicy.html) describes. A `Deny` with a condition on a key whose value Floci doesn't know when the policy is set, such as `aws:SourceIp`, isn't counted. Nor is one that denies calls without TLS, as AWS's endpoint takes none.

## CloudFormation

A template can create `AWS::EFS::FileSystem`, `AWS::EFS::MountTarget` and `AWS::EFS::AccessPoint`. They go through the same metadata control plane as the API, so a stack and a direct call see the same file systems.

| Type | `Ref` | `Fn::GetAtt` | Updates in place | Replaces |
| --- | --- | --- | --- | --- |
| `AWS::EFS::FileSystem` | `FileSystemId` | `Arn`, `FileSystemId` | `ThroughputMode`, `ProvisionedThroughputInMibps`, `BackupPolicy`, `LifecyclePolicies`, `FileSystemPolicy`, `FileSystemProtection`, `ReplicationConfiguration`, `FileSystemTags` | `Encrypted`, `KmsKeyId`, `PerformanceMode`, `AvailabilityZoneName` |
| `AWS::EFS::MountTarget` | mount target id | `Id`, `IpAddress` | `SecurityGroups` | `FileSystemId`, `SubnetId`, `IpAddress`, `IpAddressType`, `Ipv6Address` |
| `AWS::EFS::AccessPoint` | `AccessPointId` | `AccessPointId`, `Arn` | `AccessPointTags` | `FileSystemId`, `ClientToken`, `PosixUser`, `RootDirectory` |

- **Replacement**: the new resource is created first and the displaced one is deleted once the stack update commits. A failed update deletes the new one and keeps the old.
- **Replacement that collides**: because the new resource exists before the old one is deleted, a replacement that keeps the old one's key is refused. A mount target is keyed by file system and subnet, so changing only `IpAddress`, `IpAddressType` or `Ipv6Address` fails with `Mount target already exists in this subnet`; changing `SubnetId` to another subnet in the same Availability Zone fails with `Mount target already exists in this Availability Zone`, as a file system has one mount target per zone. An access point that keeps an explicit `ClientToken` fails the same way when `PosixUser` or `RootDirectory` changes. The update then rolls back and the old resource stays as it was. To change those properties, also change the subnet, or change the `ClientToken` or leave it out so a new one is generated.
- **Rollback**: a failed stack update puts back what it changed in place (throughput, backup and lifecycle settings, policy, protection, replication, tags, security groups).
- **Unchanged properties**: an update changes only the properties that the template changed. A setting that was changed outside the stack, such as the backup policy, stays as it is until the template changes that property.
- **Key**: a `KmsKeyId` that names a key by an alias or an ID keeps the file system as long as the template keeps the name. Another one replaces it.
- **Dropped properties**: removing a property the previous template declared resets it to the AWS default. A setting made outside the stack is left alone, a tag too.
- **Backup**: a file system that leaves `BackupPolicy` out is created with automatic backups off, or on when `AvailabilityZoneName` is set (One Zone). Dropping a declared `BackupPolicy` resets it to that same default.
- **Provisioned throughput**: `ThroughputMode: provisioned` requires `ProvisionedThroughputInMibps`, and `ProvisionedThroughputInMibps` is refused in any other mode.
- **Delete order**: a file system that still has mount targets fails with `FileSystemInUse`, as on AWS, so list the file system in the mount target's `FileSystemId` with `Ref` and let the stack delete the mount target first.
- **Replication**: `ReplicationConfiguration` makes the [replication](#replication) of its one destination: a new file system in `Region`, or the one `FileSystemId` names, whose `FileSystemProtection` has to be `DISABLED`. An update to another destination ends the replication and starts the new one, and an update that drops the property ends it, with `DeleteReplicationConfiguration`, which the [resource schema](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/resource-type-schemas.html) lists among the calls of an update. A file system EFS made as a destination is not part of the stack and stays, after a failed update and after the stack is deleted too. A replacement of the source that keeps the `FileSystemId` of its destination is refused, as a file system is part of only one replication. With IAM enforcement on, a `RoleArn` needs [`iam:PassRole`](cloudformation.md#permissions-for-a-stacks-resources), and the `KmsKeyId` of a new destination the [permissions on the key](#kms-keys).
- **Policy lockout**: a `FileSystemPolicy` that locks out the principal the stack operation runs as fails the resource, unless the template sets `BypassPolicyLockoutSafetyCheck`. See [Policy lockout](#policy-lockout). A rollback puts the former policy back without the check.

## Limitations
- **Metadata Only**: Floci provides an EFS API simulation (the control plane) so you can provision file systems for your ECS tasks, AWS Batch jobs and Lambda functions, which share the files of a file system through local Docker volumes. It does not provide an actual NFSv4.1 data plane endpoint. Reading or writing files via standard file-system mounts will fail.
- **Lifecycle Evaluation**: Lifecycle policies are saved but no background worker evaluates them to move data across storage classes. Transition fields will remain static.
- **Backup**: Backup policies are recorded, but Floci does not currently interface with the AWS Backup emulator to generate real snapshot resources.
