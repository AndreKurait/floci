package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * The AWS KMS key a new vault is encrypted with. The developer guide lists what its creator needs on the key
 * (https://docs.aws.amazon.com/aws-backup/latest/devguide/access-control.html#backup-api-permissions-ref, and for a
 * logically air-gapped vault logicallyairgappedvault.html#key-policy-lag-vault-creation), which comes from the
 * generated table ({@link IamAuthorizedActions#forwarded}). Of the requests it gives {@code kms:ViaService} and the key
 * of the grant's encryption context alone, so Floci makes no grant on the key, and a policy that limits one of them by
 * anything else refuses it.
 */
@ApplicationScoped
public class BackupVaultKeys {

    private static final Logger LOG = Logger.getLogger(BackupVaultKeys.class);

    /** The name the table gives AWS Backup's operations under, and the one of its AWS managed key, after aws/. */
    private static final String BACKUP = "backup";
    /** "By default, AWS Backup creates a KMS key with the alias aws/backup for you." */
    static final String DEFAULT_ALIAS = KmsResourceType.ALIAS.resource("aws/backup");

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public BackupVaultKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /**
     * Has {@code caller} use the key {@code named} names for the new vault {@code vaultArn}. The AWS managed key of AWS
     * Backup needs nothing of the caller.
     *
     * @param operation the request's operation, {@code CreateBackupVault}
     * @param caller    null for a vault made for no request, whose key is looked up alone
     * @return the ARN of the key itself
     * @throws AwsException {@code AccessDeniedException} where the caller may not, and
     *         {@code InvalidParameterValueException} for a key that cannot encrypt a vault
     */
    String use(String operation, Caller caller, String named, String vaultArn) {
        try {
            return caller == null ? requests.requireDataKey(List.of(), null, named, vaultArn)
                    : requests.requireDataKey(BACKUP + ":" + operation, BACKUP, caller, named, vaultArn);
        } catch (AwsException refusal) {
            LOG.infov("{0} of {1} may not use the KMS key {2}: {3}", operation, vaultArn, named, refusal.getMessage());
            throw switch (refusal.getErrorCode()) {
                case "AccessDeniedException" -> new AwsException("AccessDeniedException",
                        "Insufficient privileges to perform this action.", 403);
                case "InvalidKeyUsageException" -> invalidKey("CustomerMasterKeySpec of type "
                        + kms.describeKeyOfAnyAccount(named, AwsArnUtils.parse(vaultArn).region()).getKeySpec()
                        + " is not supported. Please use type of SYMMETRIC_DEFAULT.");
                default -> invalidKey(refusal.getMessage());
            };
        }
    }

    private static AwsException invalidKey(String reason) {
        return new AwsException("InvalidParameterValueException", "Invalid Key provided by the user. " + reason, 400);
    }
}
