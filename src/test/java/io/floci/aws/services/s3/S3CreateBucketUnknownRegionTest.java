package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CreateBucket with a LocationConstraint that is no Region a partition publishes is an {@code InvalidLocationConstraint}
 * in AWS's words (measured on us-east-1, 2026-12-17); the legacy {@code EU} and every published Region are accepted.
 */
class S3CreateBucketUnknownRegionTest {

    @ParameterizedTest
    @ValueSource(strings = {"local-1", "foo"})
    void anUnknownConstraintIsRefusedAsAwsRefusesIt(String constraint) {
        AwsException refused = assertThrows(AwsException.class,
                () -> S3Controller.requireValidLocationConstraint(constraint));

        assertEquals("InvalidLocationConstraint", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("The specified location-constraint is not valid", refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"EU", "eu", "eu-west-1", "cn-north-1", "us-gov-west-1"})
    void theLegacyEuAndEveryPublishedRegionAreAccepted(String constraint) {
        assertDoesNotThrow(() -> S3Controller.requireValidLocationConstraint(constraint));
    }

    @Test
    void theConstraintNamesTheBucketsRegionAndTheLegacyEuNamesEuWest1() {
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("eu-west-1", "us-east-1"));
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("EU", "us-east-1"));
    }
}
