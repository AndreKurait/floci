package io.floci.aws.services.eks;

import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An EKS access policy's ARN is regionless, carries the AWS-managed account, and names the partition it is read in. */
class EksAccessPolicyArnPartitionTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void theArnNamesThePartitionAndNoRegion(PartitionCase partitionCase) {
        assertEquals("arn:" + partitionCase.partition() + ":eks::aws:cluster-access-policy/AmazonEKSViewPolicy",
                EksAccessEntryService.accessPolicyArn(partitionCase.partition(), "AmazonEKSViewPolicy"));
    }
}
