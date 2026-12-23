package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What the caller of a Redshift or Redshift Serverless request needs for the secret Redshift manages the admin
 * password in, with IAM enforcement on (Redshift management guide, "Permissions required for AWS Secrets Manager
 * integration"): "the user who specifies that Amazon Redshift manages the admin password" must have the Secrets
 * Manager permissions it lists, and the one who "wants to pass a KMS key" also {@code kms:Decrypt},
 * {@code kms:GenerateDataKey}, {@code kms:CreateGrant} and {@code kms:RetireGrant}. With enforcement off, nothing is
 * checked. Every refusal is an {@code AccessDeniedException} (403).
 */
@ApplicationScoped
public class RedshiftManagedSecretAccess {

    static final String ACCESS_DENIED = "AccessDeniedException";
    /** Provisioned Redshift, and the owning service of the secret of either. */
    static final String REDSHIFT = "redshift";
    private static final String UPDATE_SECRET = "secretsmanager:UpdateSecret";
    private static final String DELETE_SECRET = "secretsmanager:DeleteSecret";
    private static final List<String> SECRET_ACTIONS = List.of("secretsmanager:CreateSecret",
            "secretsmanager:TagResource", "secretsmanager:RotateSecret", "secretsmanager:DescribeSecret",
            UPDATE_SECRET, DELETE_SECRET, ManagedSecretCallerAccess.GET_RANDOM_PASSWORD);
    /** {@link SecretKeyAuthorizer} checks the other two as the value is stored. */
    private static final List<String> GRANT_ACTIONS = List.of("kms:CreateGrant", "kms:RetireGrant");
    /** What Secrets Manager and KMS answer for a permission or a key the caller does not have. */
    private static final Set<String> REFUSALS =
            Set.of("AccessDenied", ACCESS_DENIED, "EncryptionFailure", "NotFoundException");

    private final ManagedSecretCallerAccess callerAccess;
    private final SecretKeyAuthorizer secretKeys;
    private final SecretsManagerService secrets;

    @Inject
    public RedshiftManagedSecretAccess(ManagedSecretCallerAccess callerAccess, SecretKeyAuthorizer secretKeys,
                                       SecretsManagerService secrets) {
        this.callerAccess = callerAccess;
        this.secretKeys = secretKeys;
        this.secrets = secrets;
    }

    /**
     * The name of a secret Redshift manages, {@code redshift!...}, as its service-linked role's policy names them
     * (Redshift Management Guide, "Using service-linked roles for Amazon Redshift"). No page says what the rest is:
     * {@code owner}, a cluster's identifier or a serverless namespace's ID, is Floci's own. Earlier versions named them
     * {@code redshift/...} and {@code redshift-serverless/...}; the ARN their cluster or namespace has finds those.
     */
    public static String secretName(String owner) {
        return SecretsManagerService.managedSecretName(REDSHIFT, owner);
    }

    /** Whether {@code caller} is checked: with enforcement on, and null for a request made for none. */
    public boolean checks(Caller caller) {
        return caller != null && callerAccess.enforces();
    }

    /**
     * Refuses a caller that may not have {@code service} create the secret {@code name} under the key {@code kmsKeyId},
     * null for the default one, before it makes anything of the request. {@link #create} checks the use of the key.
     */
    public void requireCallerMayCreate(Caller caller, String service, String name, String kmsKeyId, String region) {
        if (checks(caller)) {
            refusedAsRedshift(() -> {
                callerAccess.requireMayCreate(caller, service, SECRET_ACTIONS, name, List.of(), kmsKeyId, region);
                requireMayGiveKey(caller, service, kmsKeyId, region);
                return null;
            });
        }
    }

    /**
     * Refuses a caller that may not have {@code service} update the secret {@code secretArn}, or give it the key
     * {@code kmsKeyId}, null for the one it has, before it makes anything of the request.
     */
    public void requireCallerMayUpdate(Caller caller, String service, String secretArn, String kmsKeyId,
                                       String region) {
        if (checks(caller)) {
            refusedAsRedshift(() -> {
                callerAccess.requireMay(caller, service, UPDATE_SECRET, secretArn, kmsKeyId);
                requireMayGiveKey(caller, service, kmsKeyId, region);
                return null;
            });
        }
    }

    /**
     * Refuses a caller that may not have {@code service} delete the secret {@code secretArn} of a password it gives up
     * having managed. A namespace's secret is checked too, by the delete that removes the namespace; a cluster's goes
     * with the cluster unchecked.
     */
    public void requireCallerMayDelete(Caller caller, String service, String secretArn) {
        if (checks(caller)) {
            refusedAsRedshift(() -> {
                callerAccess.requireMay(caller, service, DELETE_SECRET, secretArn);
                return null;
            });
        }
    }

    /**
     * Creates the secret for {@code caller}, which needs {@code kms:GenerateDataKey} and {@code kms:Decrypt} on its
     * key. Nothing is stored when it is refused.
     */
    public Secret create(Caller caller, String name, String value, String description, String kmsKeyId,
                         String region) {
        return checks(caller)
                ? refusedAsRedshift(() -> secretKeys.createManagedSecret(caller, name, value, description, kmsKeyId,
                        List.of(), REDSHIFT, region))
                : secrets.createSecret(name, value, null, description, kmsKeyId, List.of(), REDSHIFT, region);
    }

    /**
     * Replaces the value of the secret {@code secretArn} with what {@code changePassword} gives, for a {@code caller}
     * that is checked. It needs {@code secretsmanager:UpdateSecret}, and {@code kms:GenerateDataKey} on the secret's
     * key; {@code changePassword} does not run when it is refused.
     */
    public void replaceValue(Caller caller, String service, String secretArn, String region,
                             Supplier<String> changePassword, Runnable restorePassword) {
        refusedAsRedshift(() -> {
            callerAccess.requireMay(caller, service, UPDATE_SECRET, secretArn);
            secretKeys.rotateManagedSecretAfter(caller, secretArn, REDSHIFT, region, changePassword, restorePassword);
            return null;
        });
    }

    /**
     * Moves the secret {@code secretArn} to the key {@code kmsKeyId}, null for the default one, for a {@code caller}
     * that is checked, which needs the permissions passing that key at first takes. {@code thenChange} runs once the
     * key may be used, and the secret keeps its key when that fails.
     */
    public void changeKey(Caller caller, String service, String secretArn, String kmsKeyId, String region,
                          Runnable thenChange) {
        String named = kmsKeyId == null ? "" : kmsKeyId;
        refusedAsRedshift(() -> {
            callerAccess.requireMay(caller, service, UPDATE_SECRET, secretArn, named);
            requireMayGiveKey(caller, service, kmsKeyId, region);
            secretKeys.updateManagedSecretKey(caller, secretArn, named, region, thenChange);
            return null;
        });
    }

    private void requireMayGiveKey(Caller caller, String service, String kmsKeyId, String region) {
        if (kmsKeyId != null && !kmsKeyId.isEmpty()) {
            callerAccess.requireMayUseKey(caller, service, GRANT_ACTIONS, kmsKeyId, region);
        }
    }

    private static <T> T refusedAsRedshift(Supplier<T> request) {
        try {
            return request.get();
        } catch (AwsException e) {
            throw REFUSALS.contains(e.getErrorCode()) ? new AwsException(ACCESS_DENIED, e.getMessage(), 403) : e;
        }
    }
}
