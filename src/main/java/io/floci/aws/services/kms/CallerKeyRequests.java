package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The requests a service makes to AWS KMS as the caller of its own operation, for the customer managed key the operation
 * or its catalog names: AMP's for a workspace, Amazon MWAA's for an environment, AWS Glue's for a connection's
 * password, EMR Serverless's for a job run, X-Ray's for its traces. Which requests those are, and the members each
 * sends, come from the generated table ({@link IamAuthorizedActions#forwarded},
 * {@link IamAuthorizedActions#jobRunKey}); only the key is the service's to name. The holder, the workspace,
 * environment, connection, application or setting the key is for, gives the Region the requests are sent from and the
 * account and Region a key named by its ID is read in.
 */
@ApplicationScoped
public class CallerKeyRequests {

    private static final Logger LOG = Logger.getLogger(CallerKeyRequests.class);

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;
    private final KmsJsonHandler kmsHandler;

    @Inject
    public CallerKeyRequests(ForwardedRequestAuthorizer forwarded, KmsService kms, KmsJsonHandler kmsHandler) {
        this.forwarded = forwarded;
        this.kms = kms;
        this.kmsHandler = kmsHandler;
    }

    /**
     * Checks {@code caller} for each request {@code operation} makes for {@code key}, in the order the table gives
     * them. Nothing is checked with IAM enforcement off; with it on, a caller nobody can tell is refused.
     *
     * @param operation the service's operation, {@code aps:CreateWorkspace}
     * @param key       the key's ID or ARN
     * @param values    what the table leaves to the service, by the name it gives it ({@link Forwarded#given})
     * @param unusable  the service's own error for a key AWS KMS holds nothing under, from AWS KMS's
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse one of the requests; what {@code unusable} gives for a key nobody could decide
     */
    public void authorize(String operation, Caller caller, String key, String holderArn, Map<String, String> values,
                          UnaryOperator<AwsException> unusable) {
        authorize(uses(operation), caller, key, holderArn, values, unusable);
    }

    /**
     * As {@link #authorize(String, Caller, String, String, Map, UnaryOperator)}, for the requests {@code uses}, which
     * the table gives by something else than the operation.
     */
    public void authorize(List<Forwarded> uses, Caller caller, String key, String holderArn,
                          Map<String, String> values, UnaryOperator<AwsException> unusable) {
        require(forwarded.decide(caller, uses, key, holderArn, values), unusable);
    }

    private static void require(Decision decision, UnaryOperator<AwsException> unusable) {
        switch (decision) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw new AwsException("AccessDeniedException", refused.message(), 403);
            case Decision.NoSuchKey missing -> throw unusable.apply(new AwsException("NotFoundException",
                    "Key '" + missing.name() + "' does not exist", 400));
        }
    }

    /**
     * Has {@code caller} use the key {@code key} names for {@code holderArn}, encrypting with a data key: checks each
     * of {@code uses} as {@link #authorize(List, Caller, String, String, Map, UnaryOperator)} does, and refuses a key
     * AWS KMS generates no data key under. A key of another Region is one the endpoint of the holder's does not serve.
     *
     * @param key the key's ID or ARN, or an alias or its ARN
     * @return the ARN of the key itself
     * @throws AwsException what AWS KMS answers the service with
     */
    public String requireDataKey(List<Forwarded> uses, Caller caller, String key, String holderArn) {
        return requireDataKey(uses, caller, key, holderArn, AwsArnUtils.parse(holderArn).region(), Map.of());
    }

    /**
     * As {@link #requireDataKey(List, Caller, String, String)}, for a holder in {@code region} whose ARN names no
     * Region, as a policy store's doesn't.
     *
     * @param values what the table leaves to the service, by the name it gives it ({@link Forwarded#given})
     */
    public String requireDataKey(List<Forwarded> uses, Caller caller, String key, String holderArn, String region,
                                 Map<String, String> values) {
        return requireDataKey(uses, caller, key, holderArn, region, values, refusal -> true);
    }

    /**
     * As {@link #requireDataKey(List, Caller, String, String)}, for a service whose answer to a key that is not
     * enabled no AWS source gives. With IAM enforcement on AWS KMS refuses the requests for such a key, whoever may
     * make them. With it off no request is made, and the key is taken.
     */
    public String requireKey(List<Forwarded> uses, Caller caller, String key, String holderArn) {
        return requireDataKey(uses, caller, key, holderArn, AwsArnUtils.parse(holderArn).region(), Map.of(),
                refusal -> forwarded.enforces() || !isOfItsState(refusal));
    }

    /**
     * As {@link #requireKey(List, Caller, String, String)}, with the requests the table gives {@code operation}.
     *
     * @param operation the service's operation, {@code dsql:CreateCluster}
     */
    public String requireKey(String operation, Caller caller, String key, String holderArn) {
        return requireKey(uses(operation), caller, key, holderArn);
    }

    private String requireDataKey(List<Forwarded> uses, Caller caller, String key, String holderArn, String region,
                                  Map<String, String> values, Predicate<KeyRefusal> counts) {
        String account = AwsArnUtils.parse(holderArn).accountId();
        String keyRegion = AwsArnUtils.isArnFor(key, "kms") ? AwsArnUtils.parse(key).region() : region;
        if (!region.equals(keyRegion)) {
            throw new AwsException("NotFoundException", "Invalid arn " + keyRegion, 400);
        }
        Optional<AwsException> refused = kms.dataKeyRefusal(key, account, region)
                .filter(counts).map(KeyRefusal::error);
        require(forwarded.decide(caller, uses, key, holderArn, region, values), refused::orElse);
        if (refused.isPresent()) {
            throw refused.get();
        }
        return kms.findKeyArnOfAccount(key, account, region).orElseThrow(() ->
                new IllegalStateException("AWS KMS accepts the key " + key + " and holds none under it"));
    }

    /**
     * As {@link #requireDataKey(List, Caller, String, String)}, with the requests the table gives {@code operation}.
     *
     * @param operation the service's operation, {@code dsql:CreateCluster}
     */
    public String requireDataKey(String operation, Caller caller, String key, String holderArn) {
        return requireDataKey(uses(operation), caller, key, holderArn);
    }

    /**
     * As {@link #requireDataKey(List, Caller, String, String)}, with the requests the table gives {@code operation}.
     * The AWS managed key of the holder's service in the holder's own account needs none of them of the caller: its
     * key policy lets everybody the account authorizes for the service use it through that.
     *
     * @param operation the service's operation, {@code rds:CreateDBInstance}
     * @param service   the service the AWS managed key is named after, {@code rds} for {@code aws/rds}
     */
    public String requireDataKey(String operation, String service, Caller caller, String key, String holderArn) {
        List<Forwarded> uses = uses(operation);
        Optional<String> managed = managedKey(service, key, holderArn);
        return requireDataKey(managed.isPresent() ? List.of() : uses, caller, managed.orElse(key), holderArn);
    }

    /**
     * As {@link #requireDataKey(String, String, Caller, String, String)}, for a service whose answer to a key that is
     * not enabled no AWS source gives ({@link #requireKey(List, Caller, String, String)}).
     */
    public String requireKey(String operation, String service, Caller caller, String key, String holderArn) {
        List<Forwarded> uses = uses(operation);
        Optional<String> managed = managedKey(service, key, holderArn);
        return requireKey(managed.isPresent() ? List.of() : uses, caller, managed.orElse(key), holderArn);
    }

    /** The ARN of the key {@code key} names if it is the AWS managed key of {@code service} in the holder's account. */
    private Optional<String> managedKey(String service, String key, String holderArn) {
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        return kms.findKeyArnOfAccount(key, holder.accountId(), holder.region())
                .filter(arn -> kms.isAwsManagedKeyOf(arn, service, holder.accountId()));
    }

    /** Whether AWS KMS refuses the key for not being enabled, and not for its kind or for not being there. */
    private static boolean isOfItsState(KeyRefusal refusal) {
        return switch (refusal.error().getErrorCode()) {
            case "DisabledException", "KMSInvalidStateException" -> true;
            default -> false;
        };
    }

    /**
     * Makes each request {@code operation} makes for {@code key}, in the key's account, as the service, with none of
     * the caller's credentials, once {@link #authorize} has passed.
     *
     * @return the ids of the grants made
     * @throws AwsException AWS KMS's, where it refuses a request, the grants made before it retired
     */
    public List<String> make(String operation, String key, String holderArn, Map<String, String> values) {
        String region = AwsArnUtils.parse(holderArn).region();
        List<String> grants = new ArrayList<>();
        try {
            for (Forwarded use : uses(operation)) {
                JsonNode request = KmsJsonHandler.requestForKey(kmsOperation(use), key,
                        use.request(holderArn, values));
                Response made = RequestScopes.callAsService(accountOf(key, holderArn), region,
                        () -> kmsHandler.handle(kmsOperation(use), request, region));
                // The grant a CreateGrant answers with, by the id its response gives it.
                if (made.getEntity() instanceof JsonNode answer && answer.path("GrantId").isString()) {
                    grants.add(answer.path("GrantId").asString());
                }
            }
        } catch (RuntimeException e) {
            undo(grants, key, holderArn);
            throw e;
        }
        return grants;
    }

    /** Retires each of the grants it can: the caller gets the error that stopped the rest, not one of these. */
    private void undo(List<String> grants, String key, String holderArn) {
        for (String grant : grants) {
            try {
                retire(List.of(grant), key, holderArn);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not retire grant {0} on KMS key {1}", grant, key);
            }
        }
    }

    /** Retires, as the service, the grants {@link #make} made. */
    public void retire(List<String> grants, String key, String holderArn) {
        String region = AwsArnUtils.parse(holderArn).region();
        grants.forEach(grant -> RequestScopes.callAsService(accountOf(key, holderArn), region, () -> {
            // RetireGrant names a key by its ARN alone.
            String arn = AwsArnUtils.isArn(key) ? key : kms.describeKey(key, region).getArn();
            kms.retireGrant(null, arn, grant, region);
            return null;
        }));
    }

    private static String accountOf(String key, String holderArn) {
        return AwsArnUtils.parse(AwsArnUtils.isArn(key) ? key : holderArn).accountId();
    }

    private static String kmsOperation(Forwarded use) {
        return use.action().substring(use.action().indexOf(':') + 1);
    }

    /** What {@code operation} asks of AWS KMS; a table giving it nothing would leave the key unchecked. */
    private static List<Forwarded> uses(String operation) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " no request to AWS KMS");
        }
        return uses;
    }
}
