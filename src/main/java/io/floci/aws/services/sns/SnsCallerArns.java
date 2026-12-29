package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.services.iam.CallerIdentityArn;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** The ARN of the identity that sends an SNS request, which a subscription reports as its principal. */
@ApplicationScoped
class SnsCallerArns {

    private final IamService iamService;
    private final RegionResolver regionResolver;

    @Inject
    SnsCallerArns(IamService iamService, RegionResolver regionResolver) {
        this.iamService = iamService;
        this.regionResolver = regionResolver;
    }

    /**
     * What GetCallerIdentity answers the signer of the request, or null for a request a service makes as a role, whose
     * session has no ARN here.
     */
    String of(Caller caller) {
        return caller instanceof Caller.Signer signer
                ? CallerIdentityArn.of(iamService, regionResolver,
                        SigV4CredentialScope.accessKeyId(signer.authorization()).orElse(null), regionResolver.getAccountId())
                : null;
    }
}
