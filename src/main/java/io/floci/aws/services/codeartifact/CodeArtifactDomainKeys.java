package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codeartifact.model.CodeArtifactDomain;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * The customer managed key a domain's assets are encrypted with. "CreateDomain, when providing a non-default encryption
 * key, requires both kms:DescribeKey and kms:CreateGrant on the KMS key"
 * (https://docs.aws.amazon.com/codeartifact/latest/ug/security_iam_service-with-iam.html): CodeArtifact looks at the
 * key and creates its grant on it as the caller, and uses the key by that grant from then on, until it retires it with
 * the domain. Which requests those are, and what the grant holds, comes from the generated table
 * ({@link IamAuthorizedActions#forwarded}).
 *
 * <p>The refusals are those AWS's evaluation suite records for CreateDomain. It relays AWS KMS's own only for the
 * request that looks at the key.
 */
@ApplicationScoped
public class CodeArtifactDomainKeys {

    private static final Logger LOG = Logger.getLogger(CodeArtifactDomainKeys.class);

    private static final String CREATE_DOMAIN = "codeartifact:CreateDomain";
    /** The AWS managed key of CodeArtifact, which a domain without a key of its own is encrypted with. */
    static final String DEFAULT_ALIAS = KmsResourceType.ALIAS.resource("aws/codeartifact");
    private static final String VALIDATION = "ValidationException";
    private static final String ENABLED = "Enabled";
    private static final String KMS_SDK_SERVICE = "AWSKMS";
    private static final int KMS_STATUS = 400;

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public CodeArtifactDomainKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /** The key a domain is encrypted with, by its ARN, and the ids of the grants CodeArtifact made on it. */
    record Granted(String keyArn, List<String> grantIds) {
    }

    /** Whether {@code encryptionKey} names the AWS managed key of CodeArtifact, as a request without one does. */
    static boolean isDefault(String encryptionKey, String domainArn) {
        return encryptionKey == null || arnOf(encryptionKey, domainArn).equals(arnOf(DEFAULT_ALIAS, domainArn));
    }

    /**
     * Has {@code caller} grant CodeArtifact the key {@code encryptionKey} names, by its ID, its ARN or an alias, for
     * the domain {@code domainArn}. An alias stands for the key it names now.
     *
     * @throws AwsException {@code AccessDeniedException} where the caller may not look at the key;
     *         {@code ValidationException} where the caller may not grant it, or for a key that does not exist in the
     *         domain's Region, is not a symmetric encryption key or is not enabled
     */
    Granted grant(String encryptionKey, String domainArn, Caller caller) {
        String named = arnOf(encryptionKey, domainArn);
        AwsArnUtils.Arn domain = AwsArnUtils.parse(domainArn);
        try {
            requests.authorize(uses(false), caller, named, domainArn, Map.of(),
                    missing -> notFound(encryptionKey));
        } catch (AwsException refusal) {
            throw VALIDATION.equals(refusal.getErrorCode()) ? refusal : relayed(refusal);
        }
        String keyArn = kms.findKeyArnOfAccount(named, domain.accountId(), domain.region())
                .filter(arn -> domain.region().equals(AwsArnUtils.parse(arn).region()))
                .orElseThrow(() -> notFound(encryptionKey));
        KmsKey key = kms.describeKeyOfAnyAccount(keyArn, domain.region());
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT) {
            throw refused("KMS key type not supported. The key must be symmetric");
        }
        try {
            requests.authorize(uses(true), caller, keyArn, domainArn, Map.of(), missing -> notFound(encryptionKey));
        } catch (AwsException refusal) {
            throw VALIDATION.equals(refusal.getErrorCode()) ? refusal
                    : refused("KMS key does not have permission to create a grant.");
        }
        if (!ENABLED.equals(key.getKeyState())) {
            throw unusable();
        }
        try {
            return new Granted(keyArn, requests.make(CREATE_DOMAIN, keyArn, domainArn, Map.of()));
        } catch (AwsException refusal) {
            LOG.debugv(refusal, "AWS KMS refuses CodeArtifact a grant on {0}", keyArn);
            throw unusable();
        }
    }

    /** Retires CodeArtifact's grants for {@code domain}. A key that is gone took them with it. */
    void retire(CodeArtifactDomain domain) {
        for (String grant : domain.getKmsGrantIds()) {
            try {
                requests.retire(List.of(grant), domain.getEncryptionKey(), domain.getArn());
            } catch (AwsException e) {
                LOG.warnv(e, "Could not retire grant {0} of CodeArtifact domain {1}", grant, domain.getArn());
            }
        }
    }

    /** The table's requests for the key: those that create a grant, which alone have members, or the others. */
    private static List<Forwarded> uses(boolean grants) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(CREATE_DOMAIN).stream()
                .filter(use -> use.members().isEmpty() != grants).toList();
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + CREATE_DOMAIN + " no request to AWS KMS "
                    + (grants ? "for a grant" : "beside its grant"));
        }
        return uses;
    }

    private static String arnOf(String encryptionKey, String domainArn) {
        if (AwsArnUtils.looksLikeArn(encryptionKey)) {
            return encryptionKey;
        }
        AwsArnUtils.Arn domain = AwsArnUtils.parse(domainArn);
        String resource = encryptionKey.startsWith(KmsResourceType.ALIAS.prefix()) ? encryptionKey
                : KmsResourceType.KEY.prefix() + encryptionKey;
        return AwsArnUtils.Arn.of("kms", domain.region(), domain.accountId(), resource).toString();
    }

    private static AwsException relayed(AwsException answer) {
        return new AwsException(answer.getErrorCode(), AwsErrorMessages.relayedBySdkV1(answer.getMessage(),
                KMS_SDK_SERVICE, KMS_STATUS, answer.getErrorCode()), answer.getHttpStatus());
    }

    private static AwsException notFound(String encryptionKey) {
        return refused("KMS key not found: " + encryptionKey);
    }

    private static AwsException unusable() {
        return refused("KMS key is invalid or lacks permission to create grants.");
    }

    private static AwsException refused(String message) {
        return new AwsException(VALIDATION, message, 400);
    }
}
