# Lake Formation

The `lakeformation` service allows you to manage data lake settings, resources, permissions, and LF-Tags, serving as the permission layer over the Glue Data Catalog.

## Configuration

| Key | Default | Description |
|---|---|---|
| `floci.services.lakeformation.enabled` | `true` | Enable or disable the Lake Formation service. |
| `floci.storage.services.lakeformation.mode` | *inherited* | Storage backend for Lake Formation settings and permissions: `memory`, `persistent`. |
| `floci.storage.services.lakeformation.flush-interval-ms` | `5000` | How often to flush state to disk when using persistent storage. |

## Supported Operations

### Data Lake Settings
*   `PutDataLakeSettings`
*   `GetDataLakeSettings`

### Resource Registration
*   `RegisterResource`
*   `UpdateResource`
*   `DeregisterResource`
*   `ListResources`
*   `DescribeResource`

### Permissions
*   `GrantPermissions`
*   `RevokePermissions`
*   `ListPermissions`

### LF-Tags
*   `CreateLFTag`
*   `GetLFTag`
*   `UpdateLFTag`
*   `DeleteLFTag`
*   `ListLFTags`
*   `AddLFTagsToResource`
*   `RemoveLFTagsFromResource`

`GrantPermissions` and `RevokePermissions` refuse a null in `Permissions`, and `CreateLFTag` a request without
`TagValues` or with a null among them, with `InvalidInputException`.

## CloudFormation

A stack makes `AWS::LakeFormation::DataLakeSettings`, `Resource`, `Tag`, `TagAssociation`, `PrincipalPermissions` and
`Permissions`. `AWS::LakeFormation::DataCellsFilter` makes nothing.

- [`PrincipalPermissions`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-lakeformation-principalpermissions.html)
  is all that a principal may do with a resource: a delete revokes "all permissions (even manually granted ones)". A
  `SELECT` on a table, or any grant on columns, fails when the principal has a permission on the resource already.
- `Permissions` revokes what its stack granted, and leaves what others granted.
- `DataLakeSettings` changes the settings of the account. `MutationType` is `APPEND` when it is not given, as AWS's page
  names no default. What the stack added is taken off again when the template drops it or the stack is deleted, but
  not while another `DataLakeSettings` of the stack declares it too, as after an update that renames one;
  `REPLACE` does not bring the earlier settings back. Settings stored without `CreateTableDefaultPermissions` hand new
  tables to Lake Formation.
- A location that is registered already, and an LF-Tag that exists, are refused.
- A `TagAssociation` gives an LF-Tag that is on its resource already its own values, and its rollback puts the former
  ones back. An LF-Tag that several associations of a stack put on one resource stays there until the last of them
  drops it. So it stays when an update renames an association or moves the LF-Tag to another one. That is Floci's own
  reading: AWS's page names only the calls that
  [a create and a delete make](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-lakeformation-tagassociation.html).
- With IAM enforcement on, the stack's caller needs `iam:PassRole` for the `RoleArn` of a `Resource`, and
  `lakeformation:AddLFTagsToResource` and `lakeformation:RemoveLFTagsFromResource` for the LF-Tags a `TagAssociation`
  puts on a resource and takes off it. The rollback of an update needs the first for the LF-Tags it puts back and the
  second for those the update added.

## Implementation Details
Floci currently supports basic CRUD operations for Lake Formation resources, permissions, and tags. This state is persisted and, apart from the Redshift Spectrum enforcement below and an S3 table bucket registered with a role, where grants and data lake administrators decide what [a request to Glue on its catalog](glue.md#permissions-on-a-table-buckets-catalog) and [a statement in Athena](athena.md#s3-tables-permissions-under-iam-enforcement) may do under IAM enforcement, not consulted by other data-plane emulators.

**Redshift Spectrum enforcement.** Set `floci.services.redshift.spectrum-lake-formation-enforcement=true` (`FLOCI_SERVICES_REDSHIFT_SPECTRUM_LAKE_FORMATION_ENFORCEMENT`, default `false`) to make Spectrum queries honor the grants stored here. The IAM role of the external schema must hold `SELECT` (or `ALL`) on the table, on a `TableWildcard` of its database, or on a column wildcard without exclusions, or the query fails with SQLSTATE `42501`. A grant to `IAM_ALLOWED_PRINCIPALS` leaves the table to IAM, and so does a catalog with no data lake settings stored or whose `CreateTableDefaultPermissions` names `IAM_ALLOWED_PRINCIPALS`; store settings with that list empty to hand tables to Lake Formation. A schema without a Glue database (the legacy catalog) is refused. Column grants, LF-Tags, data cells filters and grants under a condition are not evaluated. A local view over an external table is not followed, so only a query that names the table is checked. See [Redshift](redshift.md).

A grant is one grant however a request spells its database, table and catalog: Glue resolves both names ignoring case, and a resource without a `CatalogId` is in the [caller's account](https://docs.aws.amazon.com/lake-formation/latest/APIReference/API_TableResource.html). `RevokePermissions` and `ListPermissions` find it in any spelling. A `TableWildcard` is a grant of its own on every table of the database, and only revoking the wildcard takes it away. So is a grant with a `Condition`, which `ListPermissions` returns with it and only a revoke naming the same condition takes away. `GrantPermissions` requires a table's `Name` or a `TableWildcard`, as [AWS does](https://docs.aws.amazon.com/lake-formation/latest/APIReference/API_TableResource.html). AWS does not document what a grant with both means, so Floci answers it with `InvalidInputException`, unless the name is `ALL_TABLES`, which the Terraform AWS provider expects beside a listed wildcard.

Permissions retrieval via `ListPermissions` currently lists all explicitly granted permissions to satisfy Terraform state expectations without strict caller permission filtering.
