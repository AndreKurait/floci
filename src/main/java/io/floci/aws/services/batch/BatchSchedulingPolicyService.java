package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/**
 * What IAM reads of a scheduling policy outside Batch's own handlers: the tags {@link BatchService}, which holds the
 * policies, holds on the one an ARN of the caller's partition, Region and account names, for an
 * {@code aws:ResourceTag} condition.
 */
@ApplicationScoped
public class BatchSchedulingPolicyService {

    private final BatchService batch;

    @Inject
    public BatchSchedulingPolicyService(BatchService batch) {
        this.batch = batch;
    }

    /** Uses the already resolved caller and never migrates or materializes a resource. */
    public Map<String, String> iamTags(String arn, String partition, String region, String account) {
        try {
            BatchSchedulingPolicyTarget.selectedName(arn, partition, region, account);
        } catch (AwsException invalidTarget) {
            return Map.of();
        }
        return batch.storedTags(arn);
    }
}
