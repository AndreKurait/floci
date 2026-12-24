package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.mwaa.model.Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * The customer managed KMS key of an environment, and the requests Amazon MWAA makes to AWS KMS for it as the
 * environment's creator: "To use a customer managed key, the IAM principal must have permission to access AWS KMS
 * resources using the key stored in your account", says the user guide. They and the four grants among them come from
 * the generated table, by way of {@link CallerKeyRequests}.
 */
@ApplicationScoped
public class MwaaKmsKey {

    private static final Logger LOG = Logger.getLogger(MwaaKmsKey.class);
    private static final String KEY = KmsResourceType.KEY.prefix();
    private static final String CREATE_ENVIRONMENT = "airflow:CreateEnvironment";
    /** What the table writes for the environment's name in the name of a grant. */
    private static final String NAME = "<Name>";

    private final CallerKeyRequests requests;
    private final KmsService kmsService;
    private final RegionResolver regionResolver;

    @Inject
    public MwaaKmsKey(CallerKeyRequests requests, KmsService kmsService, RegionResolver regionResolver) {
        this.requests = requests;
        this.kmsService = kmsService;
        this.regionResolver = regionResolver;
    }

    /**
     * Checks the caller {@code authorization} names for each request made to AWS KMS for {@code kmsKey}, as
     * {@link #authorize(String, String, Caller)} does.
     */
    void authorize(String kmsKey, String environmentArn, String authorization) {
        authorize(kmsKey, environmentArn, Caller.signer(authorization));
    }

    /**
     * Refuses the creation of the environment {@code environmentArn} names to a {@code caller} whose policies or the
     * key's do not allow each request made to AWS KMS for {@code kmsKey}. Nothing for a request naming no key, and
     * nothing with IAM enforcement off. No page names the error Amazon MWAA answers such a caller with, so it is the
     * {@code AccessDeniedException} that AWS KMS's own refusal carries, which the model does not list for
     * CreateEnvironment: unmeasured against AWS.
     *
     * @param kmsKey the {@code KmsKey} member as the request gives it, read in the environment's account and Region
     * @param caller who creates the environment: the signer of a request, or for a stack the role it runs as or the
     *               caller of the stack operation
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where one of the requests is refused
     *         or IAM cannot tell the caller; {@code ValidationException} for an alias, or where AWS KMS holds nothing
     *         under the key, so that no environment is created on a key nobody could decide
     */
    public void authorize(String kmsKey, String environmentArn, Caller caller) {
        if (kmsKey == null) {
            return;
        }
        String id = keyOf(kmsKey);
        refuseAlias(kmsKey, id);
        requests.authorize(CREATE_ENVIRONMENT, caller, id, environmentArn, named(environmentArn),
                error -> invalid(kmsKey, "cannot be used: " + error.getMessage()));
    }

    private static Map<String, String> named(String environmentArn) {
        return Map.of(NAME, AwsArnUtils.parse(environmentArn).resourceAfterType());
    }

    private static void refuseAlias(String kmsKey, String id) {
        String resource = AwsArnUtils.isArn(id) ? AwsArnUtils.parse(id).resource() : id;
        if (resource.startsWith(KmsResourceType.ALIAS.prefix())) {
            throw invalid(kmsKey, "is an alias, which Amazon MWAA does not support: name the key by its ID or ARN");
        }
    }

    /**
     * Refuses a key Amazon MWAA cannot encrypt an environment with: an alias, which the model lets through and the
     * guide does not support, and one that is not a customer's enabled symmetric key in {@code region}. The model
     * refuses a multi-Region key's id itself.
     */
    void check(String kmsKey, String region) {
        if (kmsKey == null) {
            return;
        }
        String id = keyOf(kmsKey);
        refuseAlias(kmsKey, id);
        KmsKey key;
        try {
            key = kmsService.describeKey(id, region);
        } catch (AwsException e) {
            throw invalid(kmsKey, "cannot be used: " + e.getMessage());
        }
        if (AwsArnUtils.isArn(id) && !id.equals(key.getArn())) {
            throw invalid(kmsKey, "cannot be used: the key's ARN is " + key.getArn());
        }
        if (!"CUSTOMER".equals(key.getKeyManager())) {
            throw invalid(kmsKey, "is not a customer managed key");
        }
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT) {
            throw invalid(kmsKey, "is not a symmetric encryption key");
        }
        if (!"Enabled".equals(key.getKeyState())) {
            throw invalid(kmsKey, "is not enabled: it is " + key.getKeyState());
        }
    }

    /**
     * Attaches the environment's grants to its key, if it has one, and returns their IDs: KMS lets another grant have
     * the same name. When one cannot be made, the ones before it are taken off again.
     */
    List<String> attachGrants(Environment environment) {
        String kmsKey = environment.getKmsKey();
        if (kmsKey == null) {
            return List.of();
        }
        return requests.make(CREATE_ENVIRONMENT, keyOf(kmsKey), environment.getArn(), named(environment.getArn()));
    }

    /** Takes the environment's grants, {@code grantIds}, off its key. A key that is gone took them with it. */
    void retireGrants(Environment environment, List<String> grantIds) {
        if (grantIds.isEmpty()) {
            return;
        }
        String region = regionResolver.regionOf(environment.getArn());
        asService(environment, region, () -> {
            for (KmsGrant grant : kmsService.findKeyGrants(arnOf(environment))) {
                if (!grantIds.contains(grant.getGrantId())) {
                    continue;
                }
                try {
                    kmsService.retireGrant(grant.getGrantToken(), null, null, region);
                } catch (AwsException e) {
                    LOG.warnv(e, "Could not retire grant {0} of MWAA environment {1}", grant.getName(),
                            environment.getName());
                }
            }
        });
    }

    /** The ARN of the environment's key, which it can name by its ID alone, or null when it has none. */
    static String arnOf(Environment environment) {
        String kmsKey = environment.getKmsKey();
        if (kmsKey == null || AwsArnUtils.isArn(kmsKey)) {
            return kmsKey;
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(environment.getArn());
        return AwsArnUtils.Arn.of("kms", owner.region(), owner.accountId(), KEY + keyOf(kmsKey)).toString();
    }

    /** The key as KMS takes it: the model also lets {@code key/<id>} through. */
    private static String keyOf(String kmsKey) {
        return kmsKey.startsWith(KEY) ? kmsKey.substring(KEY.length()) : kmsKey;
    }

    /** A delete can finish on a thread that serves no request. */
    private static void asService(Environment environment, String region, Runnable body) {
        RequestScopes.callAsService(MwaaEnvironmentManager.environmentAccount(environment), region, () -> {
            body.run();
            return null;
        });
    }

    static AwsException invalid(String kmsKey, String reason) {
        return new AwsException("ValidationException", "KmsKey " + kmsKey + " " + reason, 400);
    }
}
