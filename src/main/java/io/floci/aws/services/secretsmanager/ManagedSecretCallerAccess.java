package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the caller of a service that manages a secret for it for the permissions that service documents, as the
 * service's own calls to Secrets Manager and KMS on the caller's behalf: the caller of the current request, or the
 * execution role or caller a CloudFormation stack acts as. One that is neither is refused. {@link SecretKeyAuthorizer}
 * checks the use of the secret's key for its value. With IAM enforcement off, nothing is checked.
 */
@ApplicationScoped
public class ManagedSecretCallerAccess {

    /** An action on no secret in particular, which only a policy for every resource allows. */
    public static final String GET_RANDOM_PASSWORD = "secretsmanager:GetRandomPassword";
    private static final String CREATE_SECRET = "secretsmanager:CreateSecret";
    private static final String ACCESS_DENIED = "AccessDenied";
    /** EKS user guide: "The condition kms:GrantIsForAWSResource is not supported for the CreateCluster action". */
    private static final String GRANTS_WITHOUT_AWS_RESOURCE = "eks";

    private final IamEnforcementFilter enforcement;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final KmsService kms;
    private final RegionResolver regionResolver;

    @Inject
    public ManagedSecretCallerAccess(IamEnforcementFilter enforcement, RoleResourceAccessAuthorizer roleAccess,
                                     IamConditionContextResolver conditions, KmsService kms,
                                     RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.kms = kms;
        this.regionResolver = regionResolver;
    }

    /** Whether callers are checked at all. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * Refuses a {@code caller} that may not have {@code service} perform one of {@code actions} on the secret
     * {@code name} it is about to create with {@code tags}, which are its own as they are checked, under the key
     * {@code kmsKeyId}, as the request names it, null for none.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks a permission
     */
    public void requireMayCreate(Caller caller, String service, List<String> actions, String name,
                                 List<Secret.Tag> tags, String kmsKeyId, String region) {
        // The secret's random suffix is not assigned yet, and a policy's -?????? matches this one.
        String secretArn = regionResolver.buildArn("secretsmanager", region,
                SecretsManagerResourceType.SECRET.prefix() + name + "-??????");
        Map<String, String> secretTags = new LinkedHashMap<>();
        tags.forEach(tag -> secretTags.put(tag.key(), tag.value()));
        for (String action : actions) {
            String resource = GET_RANDOM_PASSWORD.equals(action) ? "*" : secretArn;
            for (Map<String, List<String>> tagKeys : IamConditionContextResolver.madeTagKeys(CREATE_SECRET, action,
                    resource, secretTags)) {
                Map<String, List<String>> request = new HashMap<>(tagKeys);
                if (CREATE_SECRET.equals(action)) {
                    request.put("secretsmanager:Name", List.of(name));
                    putKmsKey(request, kmsKeyId, region);
                }
                requireMay(caller, service, action, resource, region, request);
            }
        }
    }

    /**
     * Refuses a {@code caller} that may not have {@code service} perform {@code action} on the secret
     * {@code secretArn}.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks the permission
     */
    public void requireMay(Caller caller, String service, String action, String secretArn) {
        requireMay(caller, service, action, secretArn, null);
    }

    /** As above, for a request that gives the secret the key {@code kmsKeyId}, as it names it, null for none. */
    public void requireMay(Caller caller, String service, String action, String secretArn, String kmsKeyId) {
        String region = AwsArnUtils.parse(secretArn).region();
        Map<String, List<String>> request = new HashMap<>();
        request.put("secretsmanager:SecretId", List.of(secretArn));
        putKmsKey(request, kmsKeyId, region);
        requireMay(caller, service, action, secretArn, region, request);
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
     * Refuses a {@code caller} that may not have {@code service} perform one of {@code actions} on the key
     * {@code kmsKeyId} names. Its grants are checked for a customer managed key only: Secrets Manager uses its own for
     * the account without one.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks a permission, and what KMS answers when there is
     *         no such key
     */
    public void requireMayUseKey(Caller caller, String service, List<String> actions, String kmsKeyId,
                                 String region) {
        if (!enforces()) {
            return;
        }
        String keyArn = kms.describeKeyOfAnyAccount(kmsKeyId, region).getArn();
        for (String action : actions) {
            if (action.endsWith("Grant") && kms.isAwsManagedKey(keyArn)) {
                continue;
            }
            Map<String, List<String>> request = new HashMap<>();
            request.put("kms:ViaService", List.of(service + "." + region + "." + AwsRegions.dnsSuffixFor(region)));
            request.put("kms:CallerAccount", List.of(accountOf(caller)));
            if ("kms:CreateGrant".equals(action) && !GRANTS_WITHOUT_AWS_RESOURCE.equals(service)) {
                request.put("kms:GrantIsForAWSResource", List.of("true"));
            }
            requireMay(caller, service, action, keyArn, region, request);
        }
    }

    /**
     * Refuses a {@code caller} that may not have {@code service} perform one of {@code actions} on the S3 bucket
     * {@code bucketArn}.
     *
     * @throws AwsException {@code AccessDenied} when the caller lacks a permission
     */
    public void requireMayReadBucket(Caller caller, String service, List<String> actions, String bucketArn,
                                     String region) {
        actions.forEach(action -> requireMay(caller, service, action, bucketArn, region, Map.of()));
    }

    private void requireMay(Caller caller, String service, String action, String resource, String region,
                            Map<String, List<String>> request) {
        if (!enforces()) {
            return;
        }
        Map<String, List<String>> call = IamEnforcementFilter.withForwardedCall(request, ServicePrincipals.of(service));
        switch (caller) {
            case Caller.Signer signer -> enforcement.authorizeDelegatedResource(action, resource, call);
            case Caller.Session session when namesOne(session) -> roleAccess.sessionRefusal(session.policies(),
                    session.session(), action, resource, region,
                    conditions.withResourceContext(call, action, resource), null).ifPresent(refusal -> {
                        throw new AwsException(ACCESS_DENIED, refusal, 403);
                    });
            case null, default -> throw new AwsException(ACCESS_DENIED, "The request names no caller.", 403);
        }
    }

    /** The account a request of {@code caller} is made from, which a stack set's caller has in another. */
    private String accountOf(Caller caller) {
        return caller instanceof Caller.Session session && namesOne(session)
                ? AwsArnUtils.parse(session.session().principalArn()).accountId() : regionResolver.getAccountId();
    }

    private static boolean namesOne(Caller.Session session) {
        return session.policies() != null && session.session() != null;
    }
}
