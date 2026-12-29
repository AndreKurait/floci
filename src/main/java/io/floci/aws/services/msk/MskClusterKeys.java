package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The AWS KMS key a cluster's data at rest is encrypted with. AWS's handlers of {@code AWS::MSK::Cluster} call MSK as
 * whom the stack acts as and need permissions on the key for it, which the managed policy AmazonMSKFullAccess has too,
 * so with IAM enforcement on whoever creates a cluster is asked for them, by the generated table
 * ({@link IamAuthorizedActions#forwarded}).
 */
@ApplicationScoped
public class MskClusterKeys {

    private static final String MEMBER = "encryptionInfo.encryptionAtRest.dataVolumeKMSKeyId";

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;

    @Inject
    public MskClusterKeys(EmulatorConfig config, CallerKeyRequests requests) {
        this.config = config;
        this.requests = requests;
    }

    /**
     * Checks that {@code caller} may have the cluster {@code clusterArn} encrypted with the key {@code key} names, by
     * its ID, its ARN or an alias, and that AWS KMS can encrypt with it. The service's own AWS managed key needs
     * nothing of the caller. With enforcement off every key is taken: no AWS source gives MSK's answer for one it
     * cannot use.
     *
     * @param operation the request's operation, {@code CreateCluster} or {@code CreateClusterV2}
     * @throws AwsException {@code AccessDeniedException} where the caller may not use the key, and
     *         {@code BadRequestException} for a key AWS KMS does not hold or cannot use
     */
    void requireUsable(String operation, Caller caller, String key, String clusterArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        try {
            requests.requireDataKey("kafka:" + operation, "kafka", caller, key, clusterArn);
        } catch (AwsException refusal) {
            if ("AccessDeniedException".equals(refusal.getErrorCode())) {
                throw refusal;
            }
            throw MskService.badRequest(MEMBER, refusal.getMessage());
        }
    }
}
