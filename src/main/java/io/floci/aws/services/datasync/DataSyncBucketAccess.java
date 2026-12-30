package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides what DataSync may do in a bucket as the role its location names: the role trusts DataSync for the task, and
 * the S3 operation's action on the bucket or object is allowed to the role. Every role is allowed with IAM enforcement
 * off.
 */
@ApplicationScoped
public class DataSyncBucketAccess {

    private static final String DATASYNC_PRINCIPAL = ServicePrincipals.of("datasync");

    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final S3Service s3;

    @Inject
    public DataSyncBucketAccess(ServiceRoleAuthorizer serviceRoles, RoleResourceAccessAuthorizer roleAccess,
                                S3Service s3) {
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.s3 = s3;
    }

    /** Why the role may not be used for the task {@code taskArn} at all, or nothing when it may. */
    Optional<String> roleRefusal(String roleArn, String accountId, String taskArn) {
        return serviceRoles.refusal(roleArn, accountId, DATASYNC_PRINCIPAL, taskArn, List.of());
    }

    /**
     * Why the role may not make the S3 {@code operation} on {@code resourceArn}, or nothing when it may: for an object
     * read or written under an AWS KMS key, the use of that key S3 asks KMS for has to be allowed to the role as well.
     */
    Optional<String> refusal(String roleArn, String operation, String resourceArn, String region) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        return roleAccess.resourceRefusal(roleArn, IamAuthorizedActions.actionFor("s3", operation), resourceArn,
                region).or(() -> keyRefusal(roleArn, operation, AwsArnUtils.parse(resourceArn).resource(), region));
    }

    private Optional<String> keyRefusal(String roleArn, String operation, String object, String region) {
        String[] named = object.split("/", 2);
        S3Service.NamedKmsKey key = switch (operation) {
            case "GetObject" -> s3.objectKmsKey(named[0], named[1], null);
            case "PutObject" -> s3.creationKmsKey(named[0], named[1], null, null, false, null, null);
            default -> null;
        };
        if (key == null) {
            return Optional.empty();
        }
        String account = key.account() != null ? key.account() : AwsArnUtils.parse(roleArn).accountId();
        String keyRegion = key.region() != null ? key.region() : region;
        return IamAuthorizedActions.forwarded("s3:" + operation).stream()
                .map(use -> roleAccess.forwardedRefusal(roleArn, use, key.name(), account, keyRegion,
                        s3.forwardedKmsRequest(use.context(), key)))
                .flatMap(Optional::stream).findFirst();
    }
}
