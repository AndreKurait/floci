package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Objects;

/**
 * Decides whether an AWS service may read the content of an object encrypted with an AWS KMS key as itself, for
 * {@link S3Service#openObjectForService}. S3 asks AWS KMS for the key as whoever reads, here a service principal,
 * which no identity policy is of: the key's own policy decides alone, with the encryption context S3 sends. With IAM
 * enforcement off nothing is checked. {@link ServiceWriterKeyAccess} decides what a service writes.
 */
@ApplicationScoped
public class ServiceReaderKeyAccess {

    private static final String GET_OBJECT = "s3:GetObject";

    private final S3Service s3;
    private final KmsService kms;
    private final ServiceCallAuthorizer serviceCalls;
    private final IamConditionContextResolver conditions;

    @Inject
    public ServiceReaderKeyAccess(S3Service s3, KmsService kms, ServiceCallAuthorizer serviceCalls,
                                  IamConditionContextResolver conditions) {
        this.s3 = s3;
        this.kms = kms;
        this.serviceCalls = Objects.requireNonNull(serviceCalls);
        this.conditions = conditions;
    }

    /**
     * Whether the policy of the key {@code object} is encrypted with, if any, lets {@code service} have it decrypted.
     *
     * @param service   the service, as {@link io.floci.aws.core.common.ServicePrincipals#of} names its principal by
     * @param sourceArn the resource the service reads for, its {@code aws:SourceArn}; null where it sends none
     * @param account   the account the service reads for
     */
    public boolean mayDecrypt(S3Object object, String service, String sourceArn, String account) {
        S3Service.NamedKmsKey key = s3.objectKmsKey(object);
        if (key == null) {
            return true;
        }
        String keyArn = kms.findKeyArnOfAccount(key.name(), key.account(), key.region()).orElse(key.name());
        String partition = s3.bucketPartition(object.getBucketName());
        return IamAuthorizedActions.forwarded(GET_OBJECT).stream().allMatch(use -> serviceCalls.authorize(service,
                use.action(), keyArn, sourceArn, null, conditions.forwardedConditions(use, keyArn, key.region(),
                        partition, account, s3.forwardedKmsRequest(use.context(), key))) == Decision.ALLOW);
    }
}
