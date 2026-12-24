# Kinesis Video Streams

Floci implements the REST JSON control plane of Amazon Kinesis Video Streams for the stream lifecycle: creating, describing, listing, updating, tagging and deleting video streams. Requests are signed for `kinesisvideo` and served at the same endpoint as every other service.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateStream` | Creates a video stream and returns its ARN. |
| `DeleteStream` | Deletes a stream by ARN, checking `CurrentVersion` when it is given. |
| `DescribeStream` | Returns a stream's `StreamInfo`, by `StreamName` or `StreamARN`. |
| `UpdateStream` | Changes a stream's device name and media type, checking `CurrentVersion`. |
| `UpdateDataRetention` | Increases or decreases a stream's retention period, checking `CurrentVersion`. |
| `TagStream` | Adds tags to a stream or replaces their values, up to 50 in all. |
| `UntagStream` | Removes tags from a stream by key. |
| `ListTagsForStream` | Returns a stream's tags. |
| `ListStreams` | Lists the streams of the Region, filtered by `StreamNameCondition` and paginated. |
<!-- floci:actions:end -->

## Behavior

- A stream is `ACTIVE` as soon as `CreateStream` returns. AWS passes through `CREATING` first.
- `DeleteStream` removes the stream at once, so `DescribeStream` returns `ResourceNotFoundException` right after it. AWS passes through `DELETING` first.
- The stream ARN has the AWS shape `arn:<partition>:kinesisvideo:<region>:<account>:stream/<name>/<creation time in milliseconds>`. An ARN of a deleted stream does not match a stream later created with the same name.
- Without `KmsKeyId`, `StreamInfo.KmsKeyId` is the ARN of the AWS managed key alias `alias/aws/kinesisvideo`.
- `DataRetentionInHours` defaults to `0`, which AWS reads as no retention.
- `Version` is generated at creation and anew by `UpdateStream` and `UpdateDataRetention`; tags leave it. Both and `DeleteStream` return `VersionMismatchException` when `CurrentVersion` differs from it.
- `UpdateDataRetention` adds `DataRetentionChangeInHours` to the retention period or takes it off. As the [API page](https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/API_UpdateDataRetention.html) says, a period lies between 0 and 87600 hours; a change past either fails with `InvalidArgumentException` and changes nothing.
- `UntagStream` ignores a key the stream does not have, as the [API page](https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/API_UntagStream.html) says. `ListTagsForStream` returns all tags at once.
- Creating a stream whose name exists in the account and Region returns `ResourceInUseException`.
- Requests are checked by `RequestConstraintCheck` against the member types, required members, lengths, patterns and enum values generated from botocore's Kinesis Video model, such as the `StreamName` and `DeviceName` pattern (`[a-zA-Z0-9_.-]+`), the `MediaType` pattern, the `Version` pattern of `CurrentVersion`, the `ResourceARN` pattern of `StreamARN`, the 1 to 10000 range of `MaxResults` and the `BEGINS_WITH` value of `ComparisonOperator`. `tools/aws/regen_kinesisvideo_shapes.py` vendors them; `make aws-data-sync` regenerates them and `make aws-data-check` checks for drift. A member of the wrong JSON type fails with `SerializationException`, more than the 50 tags the model allows with `TagsPerResourceExceededLimitException`, and any other violation with `InvalidArgumentException`. A request naming neither `StreamName` nor `StreamARN`, or both even when they agree, and a `NextToken` that `ListStreams` did not return, also fail with `InvalidArgumentException`, in the wording AWS uses.

## IAM

Under IAM enforcement (`floci.services.iam.enforcement-enabled`), each request is checked as its `kinesisvideo:` action, from the routes and request resources generated from botocore and the AWS Service Reference. A call on a stream is checked on the stream it names, by `StreamName` on the ARN the stream is stored under, creation time included, and `aws:ResourceTag/<key>` reads the tags the stream has; `ListStreams` acts on no resource type and is checked on `*`, and a `CreateStream` with `Tags` also needs `kinesisvideo:TagStream`, with its tags as `aws:RequestTag/<key>` and `aws:TagKeys`. A refusal is `AccessDeniedException` with the 401 status the model declares for the service.

## CloudFormation

A stack makes `AWS::KinesisVideo::Stream`. A changed `Name` replaces the stream; `DeviceName`, `MediaType`, `DataRetentionInHours` and `Tags` change in place. A changed `KmsKeyId` is ignored, as no API changes a stream's key, and so is `StreamStorageConfiguration`.

## Not implemented

Media ingestion and playback (`GetDataEndpoint` and the `kinesis-video-media` and `kinesis-video-archived-media` data planes), signaling channels and their tagging actions (`TagResource`, `UntagResource` and `ListTagsForResource`), and the image generation, notification, edge and storage configuration actions are not emulated yet.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws kinesisvideo create-stream --stream-name camera-1 --media-type video/h264 --data-retention-in-hours 24
aws kinesisvideo describe-stream --stream-name camera-1
aws kinesisvideo list-streams
aws kinesisvideo tag-stream --stream-name camera-1 --tags team=video
aws kinesisvideo delete-stream --stream-arn "$(aws kinesisvideo describe-stream --stream-name camera-1 \
    --query StreamInfo.StreamARN --output text)"
```

See the [Kinesis Video Streams API Reference](https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/API_Operations_Amazon_Kinesis_Video_Streams.html).
