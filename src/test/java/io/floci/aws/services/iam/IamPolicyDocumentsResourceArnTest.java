package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A policy's Resource is an ARN of any partition, or the wildcard; anything else is a malformed document. */
class IamPolicyDocumentsResourceArnTest {

    private static String policy(String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"" + resource + "\"}]}";
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void aResourceArnOfEveryPartitionIsAccepted(PartitionCase partitionCase) {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(
                policy("arn:" + partitionCase.partition() + ":s3:::bucket/*")));
    }

    @Test
    void theWildcardIsAcceptedAndAnythingElseIsMalformed() {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(policy("*")));
        AwsException refused = assertThrows(AwsException.class,
                () -> IamPolicyDocuments.checkManagedPolicy(policy("bucket/*")));
        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
    }
}
