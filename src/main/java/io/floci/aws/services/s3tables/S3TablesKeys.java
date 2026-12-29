package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.ServiceWriter;
import io.floci.aws.services.s3tables.model.S3Table;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The customer managed AWS KMS key a table bucket's new tables, or one table, are encrypted with. Naming it for a table
 * bucket takes the caller's {@code kms:DescribeKey} on it ({@link IamAuthorizedActions#forwarded(String)}). Creating a
 * table under it takes nothing of the caller there, but the key has to let the service principal use it that maintains
 * the tables ({@link IamAuthorizedActions#principalKey}): "If the KMS key you specified for encryption doesn't have
 * maintenance access the createTable operation will fail"
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html">user guide</a>).
 */
@ApplicationScoped
public class S3TablesKeys {

    private static final Logger LOG = Logger.getLogger(S3TablesKeys.class);
    static final String SSE_KMS = "aws:kms";
    private static final String MAINTENANCE = "maintenance.s3tables";
    private static final String CREATE_TABLE = "CreateTable";
    /**
     * Something in a table, below the table's ARN. S3 Tables sends the ARN of an object it doesn't name, so the guide's
     * example key policy has a wildcard there.
     */
    private static final String IN_TABLE = "/metadata";

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;

    @Inject
    public S3TablesKeys(ForwardedRequestAuthorizer forwarded, KmsService kms) {
        this.forwarded = forwarded;
        this.kms = kms;
    }

    /** The key an encryption configuration, a request's or a stored one, names; empty for S3's own encryption. */
    static Optional<String> keyOf(Object encryptionConfiguration) {
        return encryptionConfiguration instanceof Map<?, ?> configuration
                && SSE_KMS.equals(configuration.get("sseAlgorithm"))
                ? Optional.of(String.valueOf(configuration.get("kmsKeyArn"))) : Optional.empty();
    }

    /**
     * Has {@code caller} describe {@code key}, which its {@code operation} names for the table bucket
     * {@code bucketArn}. AWS answers a key that is not there as it does one the caller may not describe (recorded by its
     * evaluation suite), so that is refused with IAM enforcement off too. DescribeKey answers for a key in any state.
     *
     * @param operation {@code CreateTableBucket} or {@code PutTableBucketEncryption}
     * @throws AwsException {@code ForbiddenException}
     */
    void requireDescribable(String operation, Caller caller, String key, String bucketArn) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded("s3tables:" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " no request to AWS KMS");
        }
        String reason = switch (forwarded.decide(caller, uses, key, bucketArn)) {
            case Decision.Allowed allowed -> isInItsRegion(key, bucketArn) ? null : "no such key in the Region";
            case Decision.Refused refused -> refused.message();
            case Decision.NoSuchKey missing -> "no such key";
        };
        if (reason != null) {
            LOG.infov("{0} of {1} may not use the KMS key {2}: {3}", operation, bucketArn, key, reason);
            throw forbidden((caller == null ? "The caller" : "User: " + forwarded.callerArn(caller))
                    + " is not authorized to perform: " + actions(uses) + " on this resource because the resource does "
                    + "not exist in this Region, no resource-based policies allow access, or a resource-based policy "
                    + "explicitly denies access");
        }
    }

    /**
     * Requires that S3 Tables can maintain the new table {@code tableArn} under {@code key}, its own or its table
     * bucket's: AWS KMS can encrypt with the key, and the key's policy lets the service principal use it for the table.
     *
     * @throws AwsException {@code ForbiddenException} otherwise
     */
    void requireMaintainable(String key, String tableArn) {
        List<Forwarded> uses = IamAuthorizedActions.principalKey(MAINTENANCE, CREATE_TABLE);
        AwsArnUtils.Arn table = AwsArnUtils.parse(tableArn);
        String reason = switch (forwarded.decide(Caller.service(MAINTENANCE, null, null), uses, key,
                tableArn + IN_TABLE)) {
            case Decision.Allowed allowed -> isInItsRegion(key, tableArn)
                    ? kms.dataKeyRefusal(key, table.accountId(), table.region())
                            .map(refusal -> refusal.error().getMessage()).orElse(null)
                    : "no such key in the Region";
            case Decision.Refused refused -> refused.message();
            case Decision.NoSuchKey missing -> "no such key";
        };
        if (reason != null) {
            LOG.infov("A table of {0} may not use the KMS key {1}: {2}", tableArn, key, reason);
            throw forbidden("The S3 Tables maintenance service principal " + ServicePrincipals.of(MAINTENANCE)
                    + " cannot use the KMS key " + key + ". The key has to be enabled, symmetric and in the table "
                    + "bucket's Region, and its policy has to allow the principal " + actions(uses) + ".");
        }
    }

    /** The service principal that maintains {@code table}, writing one of its files. */
    static ServiceWriter maintenanceOf(S3Table table) {
        return new ServiceWriter(MAINTENANCE, table.getArn(), AwsArnUtils.parse(table.getArn()).accountId());
    }

    /** Whether AWS KMS has the key in the Region of {@code holderArn}, the only one S3 Tables asks there. */
    private boolean isInItsRegion(String key, String holderArn) {
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        return AwsArnUtils.isArnFor(key, "kms") && holder.region().equals(AwsArnUtils.parse(key).region())
                && kms.findKeyArnOfAccount(key, holder.accountId(), holder.region()).isPresent();
    }

    private static String actions(List<Forwarded> uses) {
        return uses.stream().map(Forwarded::action).collect(Collectors.joining(" and "));
    }

    private static AwsException forbidden(String message) {
        return new AwsException("ForbiddenException", message, 403);
    }
}
