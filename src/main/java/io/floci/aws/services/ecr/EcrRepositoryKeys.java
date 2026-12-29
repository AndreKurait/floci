package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * The AWS KMS key a repository's images are encrypted with
 * (https://docs.aws.amazon.com/AmazonECR/latest/userguide/encryption-at-rest.html). ECR looks at the key and creates
 * its grants on it as the caller who creates the repository, and retires them as the caller who deletes it. Which
 * requests those are, and what each grant holds, comes from the generated table
 * ({@link IamAuthorizedActions#forwarded}).
 *
 * <p>ECR relays what AWS KMS answers as a {@code KmsException}, with the AWS SDK for Java's description of the call
 * after AWS KMS's own text, as AWS's evaluation suite records for a key of another Region.
 */
@ApplicationScoped
public class EcrRepositoryKeys {

    private static final Logger LOG = Logger.getLogger(EcrRepositoryKeys.class);

    private static final String CREATE_REPOSITORY = "ecr:CreateRepository";
    private static final String DELETE_REPOSITORY = "ecr:DeleteRepository";
    /** The AWS managed key of ECR, which a repository of the type KMS without a key of its own is encrypted with. */
    private static final String DEFAULT_ALIAS = KmsResourceType.ALIAS.resource("aws/ecr");
    /** Every encryption type but this one, ECR's default, encrypts with an AWS KMS key. */
    private static final String S3_MANAGED = "AES256";
    private static final String KMS_SDK_SERVICE = "AWSKMS";
    private static final int KMS_STATUS = 400;

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public EcrRepositoryKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /** Whether a repository of {@code encryptionType}, null for ECR's default, is encrypted with an AWS KMS key. */
    static boolean uses(String encryptionType) {
        return encryptionType != null && !encryptionType.isBlank() && !S3_MANAGED.equals(encryptionType);
    }

    /**
     * Has {@code caller} grant ECR the key {@code repository} names, by its ID, its ARN or an alias, or the AWS managed
     * key where it names none, and gives the repository the ARN of the key itself, which it keeps whatever the alias
     * names later. None is made on the AWS managed key, whose grants Floci's AWS KMS refuses to anybody: its key policy
     * lets ECR use it for the account.
     *
     * @throws AwsException {@code KmsException} where the caller may not, or the key cannot be used
     */
    void grant(Repository repository, Caller caller) {
        String arn = repository.getRepositoryArn();
        String named = repository.getKmsKey() == null ? DEFAULT_ALIAS : repository.getKmsKey();
        try {
            List<Forwarded> uses = IamAuthorizedActions.forwarded(CREATE_REPOSITORY);
            String keyArn = requests.requireDataKey(uses, caller, named, arn);
            repository.setKmsKey(keyArn);
            repository.setKmsGrantIds(kms.isAwsManagedKey(keyArn) ? List.of()
                    : requests.make(CREATE_REPOSITORY, keyArn, arn, Map.of()));
        } catch (AwsException refusal) {
            throw relayed(refusal);
        }
    }

    /**
     * Refuses {@code caller} the deletion of {@code repository}, one encrypted with an AWS KMS key, where it may not
     * retire ECR's grants on the key, the AWS managed one included. A key AWS KMS holds no more took its grants with
     * it, and nobody is asked for it.
     *
     * @throws AwsException {@code KmsException} where the caller may not
     */
    void requireRetirable(Repository repository, Caller caller) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(repository.getRepositoryArn());
        String named = repository.getKmsKey() == null ? DEFAULT_ALIAS : repository.getKmsKey();
        if (kms.findKeyArnOfAccount(named, arn.accountId(), arn.region()).isEmpty()) {
            return;
        }
        try {
            requests.authorize(DELETE_REPOSITORY, caller, named, arn.toString(), Map.of(), missing -> missing);
        } catch (AwsException refusal) {
            throw relayed(refusal);
        }
    }

    /** Retires ECR's grants for {@code repository}, which is gone: one that can't be retired does not bring it back. */
    void retire(Repository repository) {
        for (String grant : repository.getKmsGrantIds()) {
            try {
                requests.retire(List.of(grant), repository.getKmsKey(), repository.getRepositoryArn());
            } catch (AwsException e) {
                LOG.warnv(e, "Could not retire grant {0} of ECR repository {1}", grant, repository.getRepositoryArn());
            }
        }
    }

    private static AwsException relayed(AwsException answer) {
        return new AwsException("KmsException", "The Amazon ECR action failed due to a KMS exception: "
                + AwsErrorMessages.relayedBySdkV1(answer.getMessage(), KMS_SDK_SERVICE, KMS_STATUS,
                answer.getErrorCode()), 400, Map.of("kmsError", answer.getErrorCode()));
    }
}
