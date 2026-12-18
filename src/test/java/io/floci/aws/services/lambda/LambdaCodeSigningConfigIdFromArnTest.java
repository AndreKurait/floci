package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A code signing configuration's id is the end of its ARN in every partition. */
class LambdaCodeSigningConfigIdFromArnTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void theIdIsTheEndOfTheArn(PartitionCase partitionCase) {
        assertEquals("csc-0123456789abcdef0", LambdaCodeSigningConfigService.idFromArn("arn:"
                + partitionCase.partition() + ":lambda:" + partitionCase.region()
                + ":123456789012:code-signing-config:csc-0123456789abcdef0"));
    }

    @Test
    void aBareIdIsTheIdItselfAndABlankValueIsRefused() {
        assertEquals("csc-0123", LambdaCodeSigningConfigService.idFromArn("csc-0123"));
        assertThrows(AwsException.class, () -> LambdaCodeSigningConfigService.idFromArn(" "));
    }
}
