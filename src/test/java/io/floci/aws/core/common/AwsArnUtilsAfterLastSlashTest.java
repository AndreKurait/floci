package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link AwsArnUtils#afterLastSlash} is the cut the services made by hand to name a role, user, instance or task from
 * its ARN, or from the bare name a parameter allows in its place. The cut names no partition, so every partition's
 * ARN gives the same name.
 */
class AwsArnUtilsAfterLastSlashTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void anArnGivesItsLastSegmentInEveryPartition(PartitionCase partitionCase) {
        String partition = partitionCase.partition();
        assertEquals("app", AwsArnUtils.afterLastSlash("arn:" + partition + ":iam::123456789012:role/app"));
        assertEquals("app", AwsArnUtils.afterLastSlash(
                "arn:" + partition + ":iam::123456789012:role/service-role/app"));
        assertEquals("jane", AwsArnUtils.afterLastSlash("arn:" + partition + ":iam::123456789012:user/eng/jane"));
        assertEquals("ssoins-1234", AwsArnUtils.afterLastSlash("arn:" + partition + ":sso:::instance/ssoins-1234"));
        assertEquals("0a1b2c", AwsArnUtils.afterLastSlash(
                "arn:" + partition + ":ecs:us-east-1:123456789012:task/cluster/0a1b2c"));
    }

    @Test
    void aBareNameOrAValueWithoutASlashIsReturnedWhole() {
        assertEquals("app", AwsArnUtils.afterLastSlash("app"));
        assertEquals("arn:aws:sns:us-east-1:123456789012:topic", AwsArnUtils.afterLastSlash(
                "arn:aws:sns:us-east-1:123456789012:topic"));
        assertEquals("", AwsArnUtils.afterLastSlash(""));
    }

    @Test
    void aTrailingSlashGivesAnEmptySegment() {
        assertEquals("", AwsArnUtils.afterLastSlash("arn:aws:iam::123456789012:role/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::123456789012:role/a/b/c", "arn:aws-cn:iam::123456789012:user/x"})
    void itIsTheCutItReplaces(String value) {
        assertEquals(value.substring(value.lastIndexOf('/') + 1), AwsArnUtils.afterLastSlash(value));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void afterLastColonGivesTheVersionOrTheBucketInEveryPartition(PartitionCase partitionCase) {
        String partition = partitionCase.partition();
        assertEquals("3", AwsArnUtils.afterLastColon("arn:" + partition + ":lambda:" + partitionCase.region()
                + ":123456789012:connector:net:3"));
        assertEquals("my-bucket", AwsArnUtils.afterLastColon("arn:" + partition + ":s3:::my-bucket"));
        assertEquals("1700000000", AwsArnUtils.afterLastColon("arn:" + partition + ":rds:" + partitionCase.region()
                + ":123456789012:integration:1700000000"));
    }

    @Test
    void afterLastColonOfAValueWithoutAColonIsTheValue() {
        assertEquals("my-bucket", AwsArnUtils.afterLastColon("my-bucket"));
        assertEquals("", AwsArnUtils.afterLastColon("arn:aws:s3:::"));
    }
}
