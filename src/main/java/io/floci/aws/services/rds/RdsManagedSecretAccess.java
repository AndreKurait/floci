package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerResourceType;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the caller of an RDS request needs for the secret RDS manages its master password in, with IAM enforcement on
 * (RDS user guide, "Password management with Amazon RDS and AWS Secrets Manager"): "the user who specifies that Amazon
 * RDS manages the master user password in Secrets Manager must have permissions" for {@code kms:DescribeKey},
 * {@code secretsmanager:CreateSecret} and {@code secretsmanager:TagResource}, the one "who specifies the customer
 * managed key" for {@code kms:Decrypt}, {@code kms:GenerateDataKey} and {@code kms:CreateGrant}, and the one "who
 * rotates the master user password" for {@code secretsmanager:RotateSecret}. With enforcement off, nothing is checked.
 */
@ApplicationScoped
public class RdsManagedSecretAccess {

    private static final String RDS_PRINCIPAL = ServicePrincipals.of("rds");
    private static final String DEFAULT_KEY = KmsResourceType.ALIAS.resource("aws/secretsmanager");
    private static final Set<String> KEY_REFUSALS = Set.of("AccessDenied", "AccessDeniedException", "EncryptionFailure");

    private final IamEnforcementFilter enforcement;
    private final SecretKeyAuthorizer secretKeys;
    private final SecretsManagerService secrets;
    private final KmsService kms;
    private final RegionResolver regionResolver;

    @Inject
    public RdsManagedSecretAccess(IamEnforcementFilter enforcement, SecretKeyAuthorizer secretKeys,
                                  SecretsManagerService secrets, KmsService kms, RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.secretKeys = secretKeys;
        this.secrets = secrets;
        this.kms = kms;
        this.regionResolver = regionResolver;
    }

    /**
     * Refuses a caller that may not have RDS create the secret {@code name}, before RDS makes anything of the request.
     * {@link #create} checks the use of the key for the value.
     *
     * @throws AwsException {@code AccessDenied} for Secrets Manager's permissions, {@code KMSKeyNotAccessibleFault}
     *         for the key's
     */
    void requireCallerMayCreate(String name, List<Secret.Tag> tags, String kmsKeyId, String region) {
        if (!enforcement.enforces()) {
            return;
        }
        // The secret's random suffix is not assigned yet, and a policy's -?????? matches this one.
        String secretArn = regionResolver.buildArn("secretsmanager", region,
                SecretsManagerResourceType.SECRET.prefix() + name + "-??????");
        Map<String, List<String>> request = new HashMap<>();
        request.put("aws:TagKeys", tags.stream().map(Secret.Tag::key).toList());
        tags.forEach(tag -> request.put("aws:RequestTag/" + tag.key(), List.of(tag.value())));
        requireCallerMay("secretsmanager:TagResource", secretArn, request);
        request.put("secretsmanager:Name", List.of(name));
        requireCallerMay("secretsmanager:CreateSecret", secretArn, request);
        requireCallerMayGiveKey(kmsKeyId, region);
    }

    /** Refuses a caller that may not rotate the secret {@code secretArn}, with {@code AccessDenied}. */
    void requireCallerMayRotate(String secretArn) {
        if (enforcement.enforces()) {
            requireCallerMay("secretsmanager:RotateSecret", secretArn,
                    Map.of("secretsmanager:SecretId", List.of(secretArn)));
        }
    }

    /**
     * Creates the secret for {@code caller}, which needs {@code kms:GenerateDataKey} and {@code kms:Decrypt} on its key.
     *
     * @throws AwsException {@code KMSKeyNotAccessibleFault} when the caller may not use the key; nothing is stored then
     */
    Secret create(Caller caller, String name, String value, String description, String kmsKeyId,
                  List<Secret.Tag> tags, String owningService, String region) {
        if (!enforcement.enforces()) {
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
        if (!enforcement.enforces()) {
            secrets.updateManagedSecretKey(secretArn, kmsKeyId, region, storeOwner);
            return;
        }
        requireCallerMayGiveKey(kmsKeyId, region);
        try {
            secretKeys.updateManagedSecretKey(caller, secretArn, kmsKeyId, region, storeOwner);
        } catch (AwsException e) {
            throw keyRefusal(e, kmsKeyId);
        }
    }

    /**
     * Checks what RDS itself asks of KMS for the caller: to describe the key, the default one when null, and to be
     * granted a customer managed one, which it rotates the secret with later.
     */
    private void requireCallerMayGiveKey(String kmsKeyId, String region) {
        String named = kmsKeyId == null ? DEFAULT_KEY : kmsKeyId;
        String keyArn;
        try {
            keyArn = kms.describeKey(named, region).getArn();
        } catch (AwsException e) {
            throw RdsService.kmsKeyNotAccessible(named);
        }
        Map<String, List<String>> request = new HashMap<>();
        request.put("kms:ViaService", List.of("rds." + region + "." + AwsRegions.dnsSuffixFor(region)));
        request.put("kms:CallerAccount", List.of(regionResolver.getAccountId()));
        try {
            requireCallerMay("kms:DescribeKey", keyArn, request);
            if (!kms.isAwsManagedKey(keyArn)) {
                request.put("kms:GrantIsForAWSResource", List.of("true"));
                requireCallerMay("kms:CreateGrant", keyArn, request);
            }
        } catch (AwsException e) {
            throw keyRefusal(e, named);
        }
    }

    private void requireCallerMay(String action, String resource, Map<String, List<String>> request) {
        enforcement.authorizeDelegatedResource(action, resource,
                IamEnforcementFilter.withForwardedCall(request, RDS_PRINCIPAL));
    }

    /** RDS's answer for a key the caller may not use or KMS no longer encrypts with; any other error is itself. */
    private static AwsException keyRefusal(AwsException e, String kmsKeyId) {
        return KEY_REFUSALS.contains(e.getErrorCode())
                ? RdsService.kmsKeyNotAccessible(kmsKeyId == null ? DEFAULT_KEY : kmsKeyId) : e;
    }
}
