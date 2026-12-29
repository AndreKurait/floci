package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Whether whoever creates a cache or a backup may have it encrypted with the AWS KMS key the request names. AWS's
 * create handlers of ElastiCache's stack types call ElastiCache as whom the stack acts as and all need permissions on
 * the key for it, so with IAM enforcement on the caller of an operation is asked for them, by the generated table
 * ({@link IamAuthorizedActions#forwarded}). The two query handlers and the stack types ask here before they create.
 */
@ApplicationScoped
public class ElastiCacheKeyAccess {

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;
    private final RegionResolver regions;

    @Inject
    public ElastiCacheKeyAccess(EmulatorConfig config, CallerKeyRequests requests, RegionResolver regions) {
        this.config = config;
        this.requests = requests;
        this.regions = regions;
    }

    /**
     * Checks that {@code caller} may have what the request makes, the {@code type} named {@code name}, encrypted with
     * the key {@code key} names, by its ID, its ARN or an alias, and that AWS KMS can encrypt with it. A request that
     * names no key needs nothing. Nothing is checked with enforcement off.
     *
     * @param operation the request's operation, {@code CreateServerlessCache}
     * @throws AwsException {@code AccessDenied} where the caller may not use the key, and {@code InvalidParameterValue}
     *         for a key AWS KMS does not hold or cannot use
     */
    public void require(String operation, Caller caller, String key, ElastiCacheResourceType type, String name,
                        String region) {
        if (key == null || key.isBlank() || !config.services().iam().enforcementEnabled()) {
            return;
        }
        try {
            requests.requireDataKey("elasticache:" + operation, caller, key,
                    regions.buildArn("elasticache", region, type.resource(name)));
        } catch (AwsException refusal) {
            throw "AccessDeniedException".equals(refusal.getErrorCode())
                    ? new AwsException("AccessDenied", refusal.getMessage(), 403)
                    : ElastiCacheService.kmsKeyNotAccessible(key);
        }
    }
}
