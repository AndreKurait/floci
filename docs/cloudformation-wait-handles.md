# CloudFormation wait handles

New `AWS::CloudFormation::WaitConditionHandle` resources use signed S3 PUT URLs by
default. Each PUT creates a separate version of the signal object. A wait condition
counts unique successful signals and returns their data through `Fn::GetAtt Data`.

The HTTP handle transport remains available for environments that use Floci's
persisted HTTP signals:

```yaml
floci:
  services:
    cloudformation:
      wait-condition-handle-transport: http
```

The environment variable is
`FLOCI_SERVICES_CLOUDFORMATION_WAIT_CONDITION_HANDLE_TRANSPORT`. Its values are `s3`
and `http`; the default is `s3`.

Changing this setting affects new handles. Existing handles retain their transport
and signals during updates. Both transports support stack cancellation. HTTP wait
conditions use handles belonging to their account and Region.

A wait condition without a handle uses its `CreationPolicy` and the CloudFormation
`SignalResource` operation. It does not bypass the signal collector.
