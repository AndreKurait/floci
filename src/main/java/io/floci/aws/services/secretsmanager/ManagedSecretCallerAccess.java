package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the caller of the current request to a service that manages a secret for it for the permissions that service
 * documents, as the service's own calls to Secrets Manager and KMS on the caller's behalf. {@link SecretKeyAuthorizer}
 * checks the use of the secret's key for its value. With IAM enforcement off, nothing is checked.
 */
@ApplicationScoped
public class ManagedSecretCallerAccess {

    /** An action on no secret in particular, which only a policy for every resource allows. */
    public static final String GET_RANDOM_PASSWORD = "secretsmanager:GetRandomPassword";

    private final IamEnforcementFilter enforcement;
    private final KmsService kms;
    private final RegionResolver regionResolver;

    @Inject
    public ManagedSecretCallerAccess(IamEnforcementFilter enforcement, KmsService kms, RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.kms = kms;
        this.regionResolver = regionResolver;
    }

    /** Whether callers are checked at all. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * Refuses a caller that may not have {@code service} perform one of {@code actions} on the secret {@code name} it
     * is about to create with {@code tags} under the key {@code kmsKeyId}, as the request names it, null for none.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks a permission
     */
    public void requireMayCreate(String service, List<String> actions, String name, List<Secret.Tag> tags,
                                 String kmsKeyId, String region) {
        // The secret's random suffix is not assigned yet, and a policy's -?????? matches this one.
        String secretArn = regionResolver.buildArn("secretsmanager", region,
                SecretsManagerResourceType.SECRET.prefix() + name + "-??????");
        for (String action : actions) {
            Map<String, List<String>> request = new HashMap<>();
            if (!tags.isEmpty()) {
                request.put("aws:TagKeys", tags.stream().map(Secret.Tag::key).toList());
                tags.forEach(tag -> request.put("aws:RequestTag/" + tag.key(), List.of(tag.value())));
            }
            if ("secretsmanager:CreateSecret".equals(action)) {
                request.put("secretsmanager:Name", List.of(name));
                putKmsKey(request, kmsKeyId, region);
            }
            requireMay(service, action, GET_RANDOM_PASSWORD.equals(action) ? "*" : secretArn, request);
        }
    }

    /**
     * Refuses a caller that may not have {@code service} perform {@code action} on the secret {@code secretArn}.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks the permission
     */
    public void requireMay(String service, String action, String secretArn) {
        requireMay(service, action, secretArn, (String) null);
    }

    /** As above, for a request that gives the secret the key {@code kmsKeyId}, as it names it, null for none. */
    public void requireMay(String service, String action, String secretArn, String kmsKeyId) {
        Map<String, List<String>> request = new HashMap<>();
        request.put("secretsmanager:SecretId", List.of(secretArn));
        putKmsKey(request, kmsKeyId, AwsArnUtils.parse(secretArn).region());
        requireMay(service, action, secretArn, request);
    }

    /** The key as the request names it, and its ARN, as a CreateSecret or UpdateSecret of the caller's carries them. */
    private void putKmsKey(Map<String, List<String>> request, String kmsKeyId, String region) {
        if (kmsKeyId != null) {
            request.put("secretsmanager:KmsKeyId", List.of(kmsKeyId));
            kms.findKeyArnOfAccount(kmsKeyId, regionResolver.getAccountId(), region)
                    .ifPresent(arn -> request.put("secretsmanager:KmsKeyArn", List.of(arn)));
        }
    }

    /**
     * Refuses a caller that may not have {@code service} perform one of {@code actions} on the key {@code kmsKeyId}
     * names. Its grants are checked for a customer managed key only: Secrets Manager uses its own for the account
     * without one.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks a permission, and what KMS answers when there is
     *         no such key
     */
    public void requireMayUseKey(String service, List<String> actions, String kmsKeyId, String region) {
        if (!enforces()) {
            return;
        }
        String keyArn = kms.describeKey(kmsKeyId, region).getArn();
        for (String action : actions) {
            if (action.endsWith("Grant") && kms.isAwsManagedKey(keyArn)) {
                continue;
            }
            Map<String, List<String>> request = new HashMap<>();
            request.put("kms:ViaService", List.of(service + "." + region + "." + AwsRegions.dnsSuffixFor(region)));
            request.put("kms:CallerAccount", List.of(regionResolver.getAccountId()));
            if ("kms:CreateGrant".equals(action)) {
                request.put("kms:GrantIsForAWSResource", List.of("true"));
            }
            requireMay(service, action, keyArn, request);
        }
    }

    private void requireMay(String service, String action, String resource, Map<String, List<String>> request) {
        if (enforces()) {
            enforcement.authorizeDelegatedResource(action, resource,
                    IamEnforcementFilter.withForwardedCall(request, ServicePrincipals.of(service)));
        }
    }
}
