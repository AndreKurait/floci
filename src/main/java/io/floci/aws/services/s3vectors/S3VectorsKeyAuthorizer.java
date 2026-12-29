package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The customer managed AWS KMS key a vector bucket or an index is encrypted with. The S3 user guide lists what it needs
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html">Required KMS
 * permissions</a>): the caller's {@code kms:GenerateDataKey} to create something under the key and {@code kms:Decrypt}
 * for every operation on vectors, and {@code kms:Decrypt} for the service principal that maintains an index, which the
 * key's policy or a grant gives. Both come from the generated table ({@link IamAuthorizedActions#forwarded},
 * {@link IamAuthorizedActions#grantedTo}). The guide names the keys of the requests' encryption context and not what
 * they hold, so a policy that limits a value of it refuses the request.
 *
 * <p>An index that names no key takes its bucket's. AWS refuses it, as its evaluation suite recorded, with what the
 * service principal lacks where it answers a named key with AWS KMS's own message, so of the caller nothing is asked
 * for a key the index only takes over.
 *
 * <p>A key AWS KMS does not hold or cannot use refuses a create with IAM enforcement on or off. An operation on vectors
 * is refused for a key that is not enabled; one AWS KMS holds nothing under, which an older Floci stored as given, is
 * refused there with enforcement on alone.
 */
@ApplicationScoped
public class S3VectorsKeyAuthorizer {

    private static final Logger LOG = Logger.getLogger(S3VectorsKeyAuthorizer.class);

    private static final String S3_VECTORS = "s3vectors";
    /** The service principal that maintains the indexes. */
    private static final String INDEXING = "indexing.s3vectors";
    /** The one operation on vectors whose model declares none of AWS KMS's errors. */
    private static final String LIST_VECTORS = "ListVectors";
    /** AWS's refusal of an index its service principal cannot maintain (recorded by its evaluation suite). */
    private static final String NOT_INDEXABLE = "Insufficient access to perform asynchronous indexing. Ensure that the "
            + "key used to encrypt the index still exists, is active, and has a resource policy granting access to the "
            + "S3 service principal '" + ServicePrincipals.of(INDEXING) + "'.";

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;

    @Inject
    public S3VectorsKeyAuthorizer(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded, KmsService kms) {
        this.requests = requests;
        this.forwarded = forwarded;
        this.kms = kms;
    }

    /** The key {@code encryptionConfiguration}, a request's or a stored one, names; empty for S3's own encryption. */
    static Optional<String> keyOf(Object encryptionConfiguration) {
        return encryptionConfiguration == null ? Optional.empty() : Optional.ofNullable(JsonNodes.asText(
                JacksonConfig.jsonMapper().valueToTree(encryptionConfiguration).path("kmsKeyArn"), null));
    }

    /**
     * Has {@code caller} use {@code key}, which its {@code operation} names, for the new vector bucket or index
     * {@code arn}.
     *
     * @throws AwsException {@code AccessDeniedException} where the caller may not or AWS KMS cannot use the key
     */
    void requireNamed(String operation, Caller caller, String key, String arn) {
        try {
            requests.requireDataKey(uses(operation), caller, key, arn);
        } catch (AwsException refusal) {
            throw denied(operation, arn, key, refusal.getMessage());
        }
    }

    /**
     * Requires that S3 Vectors can maintain the new index {@code indexArn} under {@code key}, its own or its bucket's:
     * AWS KMS has the key enabled, and its policy or a grant lets the service principal use it for the index.
     *
     * @throws AwsException {@code AccessDeniedException} otherwise
     */
    void requireIndexable(String key, String indexArn) {
        AwsArnUtils.Arn index = AwsArnUtils.parse(indexArn);
        if (kms.dataKeyRefusal(key, index.accountId(), index.region()).isPresent()
                || !(forwarded.decide(Caller.service(INDEXING, indexArn, index.accountId()), indexing(), key, indexArn)
                        instanceof Decision.Allowed)) {
            throw denied("CreateIndex", indexArn, key, NOT_INDEXABLE);
        }
    }

    /**
     * Checks {@code caller} for {@code operation} on the vectors of {@code index}, under the key it was created with;
     * nothing for an index without one.
     *
     * @throws AwsException {@code AccessDeniedException} where the caller may not use the key, and AWS KMS's reason
     *         where it cannot be used, as the error the operation's model has for that
     */
    void requireUsable(String operation, Caller caller, Object encryptionConfiguration, String indexArn) {
        Optional<String> named = keyOf(encryptionConfiguration);
        if (named.isEmpty()) {
            return;
        }
        String key = named.get();
        AwsArnUtils.Arn index = AwsArnUtils.parse(indexArn);
        switch (forwarded.decide(caller, uses(operation), key, indexArn)) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw denied(operation, indexArn, key, refused.message());
            case Decision.NoSuchKey missing -> throw unusable(operation, indexArn, key, "KmsNotFoundException",
                    "Key '" + key + "' does not exist");
        }
        kms.dataKeyRefusal(key, index.accountId(), index.region())
                .filter(refusal -> refusal.keyState() != null)
                .ifPresent(refusal -> {
                    throw unusable(operation, indexArn, key, "DisabledException".equals(refusal.error().getErrorCode())
                            ? "KmsDisabledException" : "KmsInvalidStateException", refusal.error().getMessage());
                });
    }

    /** What {@code operation} asks of KMS; a table giving one of these operations nothing would leave it unchecked. */
    private static List<Forwarded> uses(String operation) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(S3_VECTORS + ":" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }

    /** What the service principal asks of KMS: of the requests on vectors, those the guide's key policy allows. */
    private static List<Forwarded> indexing() {
        List<String> granted = IamAuthorizedActions.grantedTo(INDEXING, "kms");
        List<Forwarded> uses = uses(LIST_VECTORS).stream().filter(use -> granted.contains(use.action())).toList();
        if (uses.size() != granted.size() || uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + INDEXING + " the key actions " + granted
                    + ", which are not those of an operation on vectors");
        }
        return uses;
    }

    private static AwsException unusable(String operation, String arn, String key, String error, String reason) {
        return LIST_VECTORS.equals(operation) ? denied(operation, arn, key, reason)
                : new AwsException(error, relayed(reason), 400);
    }

    private static AwsException denied(String operation, String arn, String key, String reason) {
        LOG.infov("{0} of {1} may not use the KMS key {2}: {3}", operation, arn, key, reason);
        return new AwsException("AccessDeniedException", relayed(reason), 403);
    }

    /** {@code reason} with the ID of the request to AWS KMS, as S3 Vectors ends it (recorded by the suite). */
    private static String relayed(String reason) {
        return reason + " (kms_request_id=" + UUID.randomUUID() + ")";
    }
}
