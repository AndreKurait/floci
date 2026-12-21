package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The user name an IAM-authorised AppSync request carries comes from the user ARN of any partition. */
class IamAuthValidatorUsernameTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void theNameIsTheLastSegmentOfTheUserArn(PartitionCase partitionCase) {
        assertEquals("jane", IamAuthValidator.usernameFromArn(
                "arn:" + partitionCase.partition() + ":iam::123456789012:user/eng/jane", "AKIDKEY"));
    }

    @Test
    void anArnWithoutANameFallsBackToTheAccessKey() {
        assertEquals("AKIDKEY", IamAuthValidator.usernameFromArn("arn:aws:iam::123456789012:root", "AKIDKEY"));
        assertEquals("AKIDKEY", IamAuthValidator.usernameFromArn("arn:aws:iam::123456789012:user/", "AKIDKEY"));
        assertEquals("AKIDKEY", IamAuthValidator.usernameFromArn(null, "AKIDKEY"));
    }
}
