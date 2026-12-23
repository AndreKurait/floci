package io.floci.aws.services.acm.model;

import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A certificate's id is the end of its ARN in every partition, and a bare id is taken as itself. */
class CertificateIdFromArnTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void theIdIsTheEndOfTheArn(PartitionCase partitionCase) {
        assertEquals("12345678-aaaa-bbbb-cccc-1234567890ab", Certificate.idFromArn("arn:" + partitionCase.partition()
                + ":acm:" + partitionCase.region() + ":123456789012:certificate/12345678-aaaa-bbbb-cccc-1234567890ab"));
    }

    @Test
    void aBareIdIsTheIdItself() {
        assertEquals("12345678-aaaa", Certificate.idFromArn("12345678-aaaa"));
    }
}
