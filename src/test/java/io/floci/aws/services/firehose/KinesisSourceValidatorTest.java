package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KinesisStreamSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KinesisSourceValidatorTest {

    private static KinesisStreamSource source(String streamArn, String roleArn) {
        KinesisStreamSource source = new KinesisStreamSource();
        source.setKinesisStreamArn(streamArn);
        source.setRoleArn(roleArn);
        return source;
    }

    private static String messageOf(KinesisStreamSource source) {
        AwsException e = assertThrows(AwsException.class, () -> KinesisSourceValidator.validateConfiguration(source));
        return e.getMessage();
    }

    @Test
    void aSourceWithAStreamAndARoleOfTheModelsShapePasses() {
        assertDoesNotThrow(() -> KinesisSourceValidator.validateConfiguration(
                source("arn:aws:kinesis:us-east-1:111122223333:stream/orders-in",
                        "arn:aws:iam::111122223333:role/firehose-source")));
    }

    @Test
    void aSourceInAnotherPartitionPasses() {
        assertDoesNotThrow(() -> KinesisSourceValidator.validateConfiguration(
                source("arn:aws-us-gov:kinesis:us-gov-west-1:111122223333:stream/orders-in",
                        "arn:aws-us-gov:iam::111122223333:role/service-role/firehose-source")));
    }

    @Test
    void aSourceWithNoRoleIsRefusedNamingTheMember() {
        String message = messageOf(source("arn:aws:kinesis:us-east-1:111122223333:stream/orders-in", null));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.roleARN"), message);
        assertTrue(message.contains("Member must not be null"), message);
    }

    @Test
    void aSourceWithNoStreamIsRefusedNamingTheMember() {
        String message = messageOf(source(null, "arn:aws:iam::111122223333:role/firehose-source"));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.kinesisStreamARN"), message);
        assertTrue(message.contains("Member must not be null"), message);
    }

    @Test
    void aSourceWithNeitherReportsBothMembers() {
        String message = messageOf(source(null, null));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.kinesisStreamARN"), message);
        assertTrue(message.contains("kinesisStreamSourceConfiguration.roleARN"), message);
    }

    @Test
    void aBlankRoleOrStreamViolatesTheLengthLimit() {
        String message = messageOf(source("", ""));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.kinesisStreamARN"), message);
        assertTrue(message.contains("kinesisStreamSourceConfiguration.roleARN"), message);
        assertTrue(message.contains("length greater than or equal to 1"), message);
    }

    @Test
    void aStreamNameThatIsNotAKinesisStreamArnViolatesThePattern() {
        String message = messageOf(source("orders-in", "arn:aws:iam::111122223333:role/firehose-source"));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.kinesisStreamARN"), message);
        assertTrue(message.contains("regular expression pattern"), message);
    }

    @Test
    void aRoleThatIsNotAnIamRoleArnViolatesThePattern() {
        String message = messageOf(source("arn:aws:kinesis:us-east-1:111122223333:stream/orders-in",
                "arn:aws:iam::111122223333:user/someone"));

        assertTrue(message.contains("kinesisStreamSourceConfiguration.roleARN"), message);
        assertTrue(message.contains("regular expression pattern"), message);
    }

    @Test
    void aStreamThatDoesNotExistOrARoleWithoutPermissionsIsNotLookedAtWhenTheSourceIsCreated() {
        assertDoesNotThrow(() -> KinesisSourceValidator.validateConfiguration(
                source("arn:aws:kinesis:eu-west-1:999988887777:stream/not-there",
                        "arn:aws:iam::111122223333:role/no-such-role")));
    }
}
