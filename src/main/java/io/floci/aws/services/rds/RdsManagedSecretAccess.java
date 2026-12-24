package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Set;

/**
 * What the caller of an RDS request needs for the secret RDS manages its master password in, with IAM enforcement on
 * (RDS user guide, "Password management with Amazon RDS and AWS Secrets Manager"): "the user who specifies that Amazon
 * RDS manages the master user password in Secrets Manager must have permissions" for {@code kms:DescribeKey},
 * {@code secretsmanager:CreateSecret} and {@code secretsmanager:TagResource}, the one "who specifies the customer
 * managed key" for {@code kms:Decrypt}, {@code kms:GenerateDataKey} and {@code kms:CreateGrant}, and the one "who
 * rotates the master user password" for {@code secretsmanager:RotateSecret}. Whoever names the key of a snapshot
 * export is asked for {@code kms:DescribeKey} and {@code kms:CreateGrant} in the same way. With enforcement off,
 * nothing is checked.
 */
@ApplicationScoped
public class RdsManagedSecretAccess {

    private static final String RDS = "rds";
    private static final List<String> CREATE_ACTIONS =
            List.of("secretsmanager:TagResource", "secretsmanager:CreateSecret");
    /** {@link SecretKeyAuthorizer} checks the use of the key as the value is stored. */
    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:CreateGrant");
    private static final String DEFAULT_KEY = KmsResourceType.ALIAS.resource("aws/secretsmanager");
    private static final Set<String> KEY_REFUSALS = Set.of("AccessDenied", "AccessDeniedException", "EncryptionFailure");

    private final ManagedSecretCallerAccess callerAccess;
    private final SecretKeyAuthorizer secretKeys;
    private final SecretsManagerService secrets;

    @Inject
    public RdsManagedSecretAccess(ManagedSecretCallerAccess callerAccess, SecretKeyAuthorizer secretKeys,
                                  SecretsManagerService secrets) {
        this.callerAccess = callerAccess;
        this.secretKeys = secretKeys;
        this.secrets = secrets;
    }

    /**
     * Refuses a {@code caller} that may not have RDS create the secret {@code name}, before RDS makes anything of the request.
     * {@link #create} checks the use of the key for the value.
     *
     * @throws AwsException {@code AccessDenied} for Secrets Manager's permissions, {@code KMSKeyNotAccessibleFault}
     *         for the key's
     */
    void requireCallerMayCreate(Caller caller, String name, List<Secret.Tag> tags, String kmsKeyId, String region) {
        callerAccess.requireMayCreate(caller, RDS, CREATE_ACTIONS, name, tags, kmsKeyId, region);
        requireCallerMayGiveKey(caller, kmsKeyId, region);
    }

    /** Refuses a {@code caller} that may not rotate the secret {@code secretArn}, with {@code AccessDenied}. */
    void requireCallerMayRotate(Caller caller, String secretArn) {
        callerAccess.requireMay(caller, RDS, "secretsmanager:RotateSecret", secretArn);
    }

    /**
     * Creates the secret for {@code caller}, which needs {@code kms:GenerateDataKey} and {@code kms:Decrypt} on its key.
     *
     * @throws AwsException {@code KMSKeyNotAccessibleFault} when the caller may not use the key; nothing is stored then
     */
    Secret create(Caller caller, String name, String value, String description, String kmsKeyId,
                  List<Secret.Tag> tags, String owningService, String region) {
        if (!callerAccess.enforces()) {
            return secrets.createSecret(name, value, null, description, kmsKeyId, tags, owningService, region);
        }
        try {
            return secretKeys.createManagedSecret(caller, name, value, description, kmsKeyId, tags, owningService,
                    region);
        } catch (AwsException e) {
            throw keyRefusal(e, kmsKeyId);
        }
    }

    /**
     * Moves the secret {@code secretArn} to the key {@code kmsKeyId} for {@code caller}, which needs the permissions
     * naming that key at first takes. {@code storeOwner} records the key; the secret keeps its old one when it fails.
     *
     * @throws AwsException {@code KMSKeyNotAccessibleFault} when the caller may not use the key; nothing changes then
     */
    void changeKey(Caller caller, String secretArn, String kmsKeyId, String region, Runnable storeOwner) {
        if (!callerAccess.enforces()) {
            secrets.updateManagedSecretKey(secretArn, kmsKeyId, region, storeOwner);
            return;
        }
        requireCallerMayGiveKey(caller, kmsKeyId, region);
        try {
            secretKeys.updateManagedSecretKey(caller, secretArn, kmsKeyId, region, storeOwner);
        } catch (AwsException e) {
            throw keyRefusal(e, kmsKeyId);
        }
    }

    /**
     * Checks what RDS itself asks of KMS for the caller: to describe the key, the default one when null, and to be
     * granted a customer managed one, which it rotates the secret, or encrypts a snapshot export, with later.
     */
    void requireCallerMayGiveKey(Caller caller, String kmsKeyId, String region) {
        String named = kmsKeyId == null ? DEFAULT_KEY : kmsKeyId;
        try {
            callerAccess.requireMayUseKey(caller, RDS, KEY_ACTIONS, named, region);
        } catch (AwsException e) {
            throw RdsService.kmsKeyNotAccessible(named);
        }
    }

    /** RDS's answer for a key the caller may not use or KMS no longer encrypts with; any other error is itself. */
    private static AwsException keyRefusal(AwsException e, String kmsKeyId) {
        return KEY_REFUSALS.contains(e.getErrorCode())
                ? RdsService.kmsKeyNotAccessible(kmsKeyId == null ? DEFAULT_KEY : kmsKeyId) : e;
    }
}
