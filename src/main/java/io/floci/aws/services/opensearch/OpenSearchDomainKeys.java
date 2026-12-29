package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The AWS KMS key a domain's data at rest is encrypted with. "If you want to use a key other than the AWS owned key,
 * you must also have permissions to create grants for the key" (Amazon OpenSearch Service Developer Guide,
 * https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html#permissions-ear), so
 * with IAM enforcement on whoever creates or updates the domain is asked for that, by the generated table
 * ({@link IamAuthorizedActions#forwarded}).
 */
@ApplicationScoped
public class OpenSearchDomainKeys {

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;

    @Inject
    public OpenSearchDomainKeys(EmulatorConfig config, CallerKeyRequests requests) {
        this.config = config;
        this.requests = requests;
    }

    /**
     * Checks that {@code caller} may have the domain {@code domainArn} encrypted with the key {@code key} names, by its
     * ID, its ARN or an alias, and that AWS KMS can encrypt with it. The service's own AWS managed key needs nothing of
     * the caller. With enforcement off, a key that AWS KMS does not hold or that is not enabled is taken: no AWS source
     * gives the answer for one.
     *
     * @param operation the request's operation, {@code CreateDomain} or {@code UpdateDomainConfig}
     * @throws AwsException {@code AccessDeniedException} where the caller may not create a grant for the key, and
     *         {@code ValidationException} for a key AWS KMS does not hold or cannot use
     */
    void requireUsable(String operation, Caller caller, String key, String domainArn) {
        try {
            requests.requireKey("es:" + operation, "es", caller, key, domainArn);
        } catch (AwsException refusal) {
            switch (refusal.getErrorCode()) {
                case "AccessDeniedException" -> throw refusal;
                case "NotFoundException" -> {
                    if (config.services().iam().enforcementEnabled()) {
                        throw unusable(refusal);
                    }
                }
                default -> throw unusable(refusal);
            }
        }
    }

    private static AwsException unusable(AwsException refusal) {
        return new AwsException("ValidationException", refusal.getMessage(), 400);
    }
}
