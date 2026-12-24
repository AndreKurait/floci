package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKeySpec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether a hosted zone may be signed with a customer managed KMS key: DNSSEC signing has to take the key
 * (<a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/dns-configuring-dnssec-cmk-requirements.html">its
 * requirements</a>), its policy has to let Route 53 use it for the zone, and whoever asks for it has to be allowed the
 * requests to AWS KMS that the generated table gives the operation.
 */
@ApplicationScoped
class Route53SigningKeyAuthorizer {

    /** The service principal that signs, which is not the one of Route 53's other calls. */
    private static final String SIGNER = "dnssec-route53";

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;
    private final RegionResolver regions;

    @Inject
    Route53SigningKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kms, RegionResolver regions) {
        this.forwarded = forwarded;
        this.kms = kms;
        this.regions = regions;
    }

    /**
     * The public key of {@code keyArn}, as AWS KMS gives it, once {@code caller} may have {@code operation} use the key
     * for the hosted zone.
     *
     * @throws AwsException {@code AccessDenied} when the caller may not, {@code InvalidKMSArn} for a key that Route 53
     *         can't sign the zone with
     */
    String requireUsable(Caller caller, String operation, String keyArn, String hostedZoneId) {
        requireSigningRegion(keyArn);
        List<Forwarded> uses = IamAuthorizedActions.forwarded("route53:" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " no request to AWS KMS");
        }
        switch (forwarded.decide(caller, uses, keyArn, holder(keyArn, hostedZoneId))) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw new AwsException("AccessDenied", refused.message(), 403);
            case Decision.NoSuchKey missing -> throw unusable(keyArn);
        }
        refusal(keyArn, hostedZoneId).ifPresent(reason -> {
            throw new AwsException("InvalidKMSArn", reason, 400);
        });
        return kms.findSigningPublicKey(keyArn, KmsKeySpec.ECC_NIST_P256).orElseThrow(() -> unusable(keyArn));
    }

    /** Why Route 53 can't sign the hosted zone with {@code keyArn}, empty when it can. */
    Optional<String> refusal(String keyArn, String hostedZoneId) {
        if (kms.findSigningPublicKey(keyArn, KmsKeySpec.ECC_NIST_P256).isEmpty()) {
            return Optional.of(unusable(keyArn).getMessage());
        }
        List<Forwarded> uses = IamAuthorizedActions.grantedTo(SIGNER, "kms").stream()
                .map(action -> new Forwarded(action, "key", null, null, false, null, null, null)).toList();
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives Route 53 no action on a signing key");
        }
        String zoneArn = regions.buildGlobalArn("route53", "", Route53ResourceType.HOSTED_ZONE.resource(hostedZoneId));
        return forwarded.decide(Caller.service(SIGNER, zoneArn, regions.getAccountId()), uses, keyArn,
                holder(keyArn, hostedZoneId)) instanceof Decision.Allowed ? Optional.empty()
                : Optional.of("The policy of the customer managed key " + keyArn
                        + " doesn't let Route 53 use it to sign the hosted zone " + hostedZoneId + ".");
    }

    /** The hosted zone with the account and Region its ARN leaves out, which the requests to AWS KMS are made in. */
    private String holder(String keyArn, String hostedZoneId) {
        String region = AwsArnUtils.parse(keyArn).region();
        return AwsArnUtils.Arn.of("route53", region, // partition-literal[global-arn-region]: where AWS KMS is asked
                regions.getAccountId(), Route53ResourceType.HOSTED_ZONE.resource(hostedZoneId)).toString();
    }

    /** "The customer managed key that you use with DNSSEC signing must be in the US East (N. Virginia) Region." */
    private static void requireSigningRegion(String keyArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(keyArn, () -> unusable(keyArn));
        if (!"kms".equals(arn.service()) || !arn.region().equals(AwsRegions.globalRegionFor(arn.region()))) {
            throw unusable(keyArn);
        }
    }

    private static AwsException unusable(String keyArn) {
        return new AwsException("InvalidKMSArn", "The KeyManagementServiceArn " + keyArn + " isn't valid to use with "
                + "DNSSEC signing. It must name an enabled customer managed key for signing with the key spec "
                + KmsKeySpec.ECC_NIST_P256 + " in the Region Route 53 signs from.", 400);
    }
}
