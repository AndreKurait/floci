package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * The KMS key a new file system is encrypted with. EFS "uses a Forward Access Session (FAS) to make KMS calls using the
 * caller's credentials" when one is created, for itself or as the destination of a replication
 * (https://docs.aws.amazon.com/efs/latest/ug/encryption-at-rest.html#encryption-atrest-process). Which calls those are,
 * and what each sends, comes from the generated table ({@link IamAuthorizedActions#forwarded}). The guide doesn't say
 * what the grant of one of them holds, so Floci makes none on the key, and a policy that limits one by it refuses it.
 */
@ApplicationScoped
public class EfsFileSystemKeys {

    /** The name the table gives EFS's operations under, and the one of its AWS managed key, after {@code aws/}. */
    private static final String EFS = "elasticfilesystem";

    private final CallerKeyRequests requests;

    @Inject
    public EfsFileSystemKeys(CallerKeyRequests requests) {
        this.requests = requests;
    }

    /**
     * Has {@code caller} use the key {@code named} names, by its ID, its ARN or an alias, for the new file system
     * {@code fileSystemArn}. The AWS managed key of EFS needs nothing of the caller.
     *
     * @param operation the request's operation, {@code CreateFileSystem}
     * @param caller    null for a file system made for no request, whose key is looked up alone
     * @return the ARN of the key itself, null where {@code named} names none
     * @throws AwsException {@code AccessDeniedException} where the caller may not, and {@code BadRequest} for a key
     *         that cannot encrypt a file system
     */
    String use(String operation, Caller caller, String named, String fileSystemArn) {
        if (named == null || named.isBlank()) {
            return null;
        }
        try {
            return caller == null ? requests.requireDataKey(List.of(), null, named, fileSystemArn)
                    : requests.requireDataKey(EFS + ":" + operation, EFS, caller, named, fileSystemArn);
        } catch (AwsException refusal) {
            if ("AccessDeniedException".equals(refusal.getErrorCode())) {
                throw refusal;
            }
            throw EfsException.badRequest(refusal.getMessage());
        }
    }
}
