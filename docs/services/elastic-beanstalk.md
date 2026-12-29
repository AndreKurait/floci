# Elastic Beanstalk

Floci implements the AWS Elastic Beanstalk management API as a Query-protocol service with stored application, application version, configuration template, and environment state.

**Protocol:** Query — `POST /` with `Action=` form parameter, credential scope `elasticbeanstalk`

The handler also accepts Elastic Beanstalk's documented `Operation=` parameter alias.

## Supported Operations (24 total)

| Operation | Notes |
|---|---|
| `CreateApplication` | Creates an application, with its `ResourceLifecycleConfig` if given |
| `DescribeApplications` | Lists all applications or filters by `ApplicationNames.member.N` |
| `UpdateApplication` | Updates application description |
| `UpdateApplicationResourceLifecycle` | Changes the parts of the version lifecycle that the request gives |
| `DeleteApplication` | Deletes an application with its versions and configuration templates; `TerminateEnvByForce=true` terminates active environments first |
| `CreateApplicationVersion` | Stores version metadata and optional `SourceBundle.S3Bucket` / `SourceBundle.S3Key`, a [bundle the caller may read](#source-bundles) |
| `DescribeApplicationVersions` | Lists versions, optionally filtered by application and version labels |
| `UpdateApplicationVersion` | Updates the description |
| `DeleteApplicationVersion` | Removes a stored application version, and with `DeleteSourceBundle=true` its source bundle in S3; a label that names no version is no error, and a version that a running environment uses is refused |
| `CreateConfigurationTemplate` | Takes the settings of a platform, of another template (`SourceConfiguration`) or of an environment (`EnvironmentId`), with `OptionSettings` over them |
| `UpdateConfigurationTemplate` | Updates the description and the options in `OptionSettings`, and removes those in `OptionsToRemove` |
| `DeleteConfigurationTemplate` | Removes a configuration template; environments made from it keep their settings |
| `CreateEnvironment` | Creates an environment in immediate `Ready` / `Green` state, with the platform and options of its `TemplateName`; the name of a terminated environment can be used again |
| `DescribeEnvironments` | Lists environments by application, name, ID, version, and `IncludeDeleted` |
| `UpdateEnvironment` | Updates description, version label, platform fields, and option settings; `TemplateName` replaces the options and the platform with the template's; a `Tier` other than the environment's is refused |
| `TerminateEnvironment` | Marks an environment as `Terminated` |
| `AssociateEnvironmentOperationsRole` | Keeps the role with the environment; Floci does nothing with it |
| `DisassociateEnvironmentOperationsRole` | Takes the role off the environment |
| `DescribeConfigurationSettings` | Returns the settings of an environment or a configuration template |
| `CreateStorageLocation` | Creates the account's S3 bucket for the Region, once |
| `CheckDNSAvailability` | Checks CNAME availability against stored environments |
| `ListAvailableSolutionStacks` | Returns a small built-in platform list |
| `ListTagsForResource` | Lists the tags of an application, a version, a configuration template or an environment |
| `UpdateTagsForResource` | Adds, changes and removes tags, up to 50 on a resource |

### Configuration templates

A template keeps a platform and the option settings it was given. An environment created with `TemplateName` takes a
copy of both, so later changes to the template leave it alone; settings in the request go over the template's. An
`UpdateEnvironment` with `TemplateName` replaces the environment's settings with the template's, and its platform too
unless the request names one.

`DescribeConfigurationSettings` returns the settings that were stored, while AWS adds the platform's default for every
other option. Values are not checked: AWS refuses a key pair or a security group that does not exist, for example.
A `SolutionStackName` outside the list `ListAvailableSolutionStacks` returns is accepted, as that list is short.

### Version lifecycle

The rules of `ResourceLifecycleConfig` are applied each time a version is created, as the
[developer guide](https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/applications-lifecycle.html) describes: the new
version is not counted, up to 100 of the oldest go at once, and a version an environment uses, or used until less than
ten weeks ago, stays. `DeleteSourceFromS3` deletes the source bundle too; a bundle that cannot be deleted is logged and
stays. A bundle that several of the account's versions were created from is deleted with the last of them. The guide
does not describe that case: Floci keeps the bundle, so that no version is left without its source.

With IAM enforcement on:

- `CreateApplication` and `UpdateApplicationResourceLifecycle` need `iam:PassRole` for `elasticbeanstalk.amazonaws.com` on
  the `ServiceRole` they name. An update that names none keeps the application's role and passes none.
- Old versions are deleted as that role, "the service role under which the application version is deleted". It has to
  trust `elasticbeanstalk.amazonaws.com`, which assumes it with the external ID `elasticbeanstalk`, as the
  [default service role](https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/iam-servicerole.html) asks for. A version
  needs `elasticbeanstalk:DeleteApplicationVersion` and its source bundle `s3:DeleteObject`; what the role may not delete
  is logged and stays, and creating the new version still succeeds. A call that names a role which does not trust Elastic
  Beanstalk is accepted.

Settings that an earlier version of Floci stored without a valid `ServiceRole`, or with a limit below 1, delete nothing.

### Source bundles

With IAM enforcement on, a version is created only for who may read its source bundle: the signer of a
`CreateApplicationVersion`, or the identity a CloudFormation stack acts as, needs `s3:GetObject` on the object, and the
bucket's policy decides beside its own policies. Otherwise the answer is the one AWS gives,
`InvalidParameterCombination` with "Unable to download from S3 location" and "Reason: Forbidden", and neither the
version nor the application of `AutoCreateApplication` is made. A bundle that is not there is accepted, which AWS
refuses with "Reason: Not Found".

### Deleting a version

"You cannot delete an application version that is associated with a running environment", says
[AWS's page](https://docs.aws.amazon.com/elasticbeanstalk/latest/api/API_DeleteApplicationVersion.html): Floci answers
`InvalidParameterValue` and deletes nothing until the environment is terminated or runs another version. The page names
no error for it, so the code and the text are Floci's choice.

`DeleteApplicationVersion` with `DeleteSourceBundle=true` deletes the version first and then its source bundle, also one
that another version was created from. A bundle that is not there, or that the caller may not delete, ends in
`SourceBundleDeletionFailure`, and the version is deleted all the same. With IAM enforcement on, the caller needs
`s3:GetObject` and `s3:DeleteObject` on the object: Elastic Beanstalk asks S3 for the object before it deletes it.

### Storage bucket

`CreateStorageLocation` creates `elasticbeanstalk-<region>-<account>` with ACLs enabled. AWS also puts a bucket policy on
it that prevents its deletion, which Floci does not.

### Names

An application name and a version label may hold any characters, `:` included: botocore's model gives each a length of
1 to 100 and no pattern. A version belongs to its application and its label alone, so application `a::b`'s version `c`
and application `a`'s version `b::c` are two versions, and deleting application `a` leaves the other's. A version that
an older Floci stored under the key such names shared moves to its own key when Floci starts.

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), each request is checked as the action AWS checks
for its operation, on the resources it names, from the generated tables: an application by its name, an application
version or a configuration template by its application's name and its own, and an environment by its application's
name and its own. An environment a request names by its name alone is checked under the ARN Floci stores for it,
which carries its application's name, and so is one it names by its `EnvironmentId` alone, its name left out
(`SourceEnvironmentId` for `SwapEnvironmentCNAMEs`); an id no environment of the caller's has is checked on any
environment. An `aws:ResourceTag` condition reads the tags Floci keeps on an application, an application version, a
configuration template or an environment, and `elasticbeanstalk:InApplication`, which the developer guide says
"Specifies the application that contains the resource that the action operates on", holds the ARN of the application an application version, a
configuration template or an environment is in, read from the resource's ARN. Where names holding a `/` let the ARN
be read more than one way (version `c/d` of application `a/b`, or `b/c/d` of `a`), it is the application Floci holds
the resource in or, for one not made yet, the one of those Floci holds; none where Floci holds neither. On an
`UpdateEnvironment`,
`elasticbeanstalk:FromApplicationVersion` holds the ARN of the application version its `VersionLabel` names and
`elasticbeanstalk:FromConfigurationTemplate` that of the configuration template its `TemplateName` names, as the
developer guide says "The FromApplicationVersion condition constrains the VersionLabel parameter", each in the
application the request names or, where it names the environment alone, the environment's application, read the
same way; on a
`CreateConfigurationTemplate` or a `CreateEnvironment`, `elasticbeanstalk:FromSolutionStack` holds the ARN of the
solution stack its `SolutionStackName` names. The other `From` keys, and these on the other actions the Service
Reference lists them on, are not read: no source names the member they are read from (see [IAM](iam.md)).

A request giving an `EnvironmentName` acts on that environment: an `EnvironmentId` of another environment beside it
is refused with `InvalidParameterValue`, as is a name of spaces, which names no environment rather than leaving the
environment to the id, and `DescribeConfigurationSettings` reads an environment's settings only under its own
`ApplicationName`.

`ListAvailableSolutionStacks` answers the solution stacks the caller's policies allow, each checked on
`arn:aws:elasticbeanstalk:<region>::solutionstack/<name>`, as the
[Developer Guide](https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/AWSHowTo.iam.policies.actions.html) scopes
it, and is refused when they allow none, which no AWS source describes.

`UpdateTagsForResource` needs `elasticbeanstalk:AddTags` for the tags it adds and `elasticbeanstalk:RemoveTags` for
those it removes, as the
[Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_elasticbeanstalk.html)
says.

A `CreateEnvironment` or an `AssociateEnvironmentOperationsRole` that names an `OperationsRole` needs `iam:PassRole` on
that role for `elasticbeanstalk.amazonaws.com`. The
[API reference](https://docs.aws.amazon.com/elasticbeanstalk/latest/api/API_CreateEnvironment.html) says "To specify an
operations role, you must have the iam:PassRole permission for the role." Taking the role off needs none. Whether the
role exists is not checked.

## CloudFormation

A stack makes `AWS::ElasticBeanstalk::Application`, `ApplicationVersion`, `ConfigurationTemplate` and `Environment`.
`Ref` is the name of each, and the environment has the attribute `EndpointURL`. The names of versions and
configuration templates are generated.

- [Options that a template drops](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticbeanstalk-environment.html)
  keep their value. Another `TemplateName` replaces the options with the new template's.
- An environment that drops its `OperationsRole` loses it.
- With IAM enforcement on, the stack's caller needs `iam:PassRole` for an environment's `OperationsRole` and for the
  `ServiceRole` of an application's `ResourceLifecycleConfig`. An update that leaves the property as it was needs none.
  A role that an option names, as `ServiceRole` of `aws:elasticbeanstalk:environment`, is not checked.
- `BuildConfiguration`, `ImageConfiguration` and `Process` of an application version are ignored.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELASTICBEANSTALK_ENABLED` | `true` | Enable or disable the service |

## Usage Example

```bash
aws elasticbeanstalk create-application \
  --application-name sample-app

aws elasticbeanstalk create-application-version \
  --application-name sample-app \
  --version-label v1 \
  --source-bundle S3Bucket=source-bucket,S3Key=app-v1.zip

aws elasticbeanstalk create-environment \
  --application-name sample-app \
  --environment-name sample-env \
  --version-label v1 \
  --solution-stack-name "64bit Amazon Linux 2023 v4.3.0 running Docker"

aws elasticbeanstalk describe-environments \
  --application-name sample-app
```
