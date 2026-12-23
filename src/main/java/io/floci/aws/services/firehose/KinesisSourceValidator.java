package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KinesisStreamSource;
import io.floci.aws.services.kinesis.KinesisResourceType;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Validates a Kinesis stream source against the Firehose API model: both the stream and the role are required, with the
 * model's length and pattern limits. CreateDeliveryStream checks nothing more about the source, so neither the role's
 * permissions nor the stream's existence are looked at here; the role is checked when a poll reads the stream.
 */
final class KinesisSourceValidator {

    static final String SHAPE = "kinesisStreamSourceConfiguration";

    private static final String STREAM_ARN_REGEX =
            "arn:.*:kinesis:[a-zA-Z0-9\\-]+:\\d{12}:" // partition-literal[arn-regex]: accepts any partition id
                    + KinesisResourceType.STREAM.prefix() + "[a-zA-Z0-9_.-]+";
    private static final Pattern STREAM_ARN = Pattern.compile(STREAM_ARN_REGEX);

    private KinesisSourceValidator() {}

    static void validateConfiguration(KinesisStreamSource source) {
        List<String> violations = new ArrayList<>();
        RedshiftDestinationValidator.require(source.getKinesisStreamArn(), SHAPE, "kinesisStreamARN", violations);
        if (source.getKinesisStreamArn() != null) {
            RedshiftDestinationValidator.checkLength(source.getKinesisStreamArn(), 1, 512, SHAPE, "kinesisStreamARN",
                    violations);
            RedshiftDestinationValidator.checkPattern(source.getKinesisStreamArn(), STREAM_ARN, STREAM_ARN_REGEX, SHAPE,
                    "kinesisStreamARN", violations);
        }
        RedshiftDestinationValidator.require(source.getRoleArn(), SHAPE, "roleARN", violations);
        RedshiftDestinationValidator.collectRoleViolations(source.getRoleArn(), SHAPE, "roleARN", violations);
        RedshiftDestinationValidator.throwIfAny(violations);
    }
}
