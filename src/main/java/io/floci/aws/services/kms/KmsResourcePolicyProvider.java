package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.kms.model.KmsGrant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Supplies owner-scoped key policies and grants without changing request or storage state. */
@ApplicationScoped
public class KmsResourcePolicyProvider implements ResourcePolicyProvider {
    private static final String KEY_PREFIX = KmsResourceType.KEY.prefix();
    private final ObjectMapper mapper;
    private final KmsService service;
    private final KmsListedGranteeServicePrincipals listed;

    private static final String NAMESPACE = "kms:";
    private static final Set<String> GRANT_DECIDED_OPERATIONS = Set.of("creategrant", "retiregrant");
    /** The policy language version without policy variables, in which a grant constraint's values stay literal. */
    private static final String LITERAL_POLICY_VERSION = "2008-10-17";

    public KmsResourcePolicyProvider(KmsService service) {
        this(service, JacksonConfig.jsonMapper());
    }

    public KmsResourcePolicyProvider(KmsService service, ObjectMapper mapper) {
        this(service, mapper, new KmsListedGranteeServicePrincipals(List.of()));
    }

    @Inject
    public KmsResourcePolicyProvider(KmsService service, ObjectMapper mapper,
                                     KmsListedGranteeServicePrincipals listed) {
        this.mapper = mapper;
        this.service = service;
        this.listed = listed;
    }

    public KmsResourcePolicyProvider(KmsService service, RequestContext request, ObjectMapper mapper) {
        this(service, mapper);
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String scope, String resource) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resource, "kms");
        if (parsed.isEmpty()) {
            return List.of();
        }
        AwsArnUtils.Arn arn = parsed.get();
        if (!arn.resource().startsWith(KEY_PREFIX) || arn.resource().length() == KEY_PREFIX.length()
                || arn.resource().contains("*")) {
            return List.of();
        }
        Optional<KmsService.KeyPolicyMaterial> material = service.findKeyPolicyMaterial(resource);
        List<ResourcePolicy> policies = new ArrayList<>();
        // A key that does not exist has no key policy to grant anything. Its owner account is kept,
        // so a call on another account's missing key is still judged cross-account and refused, but
        // a call on the caller's own missing key is left to the caller's policies. The handler then
        // answers NotFoundException, as KMS does, instead of AccessDeniedException.
        policies.add(new ResourcePolicy(material.map(KmsService.KeyPolicyMaterial::policy).filter(policy -> !policy.isBlank()).orElse(null),
                arn.accountId(), material.isPresent()));
        material.ifPresent(key -> key.grants().forEach(grant -> policies.add(
                new ResourcePolicy(grantPolicy(grant, resource, key.symmetric()), arn.accountId(), true))));
        return List.copyOf(policies);
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String scope, String action, String resource) {
        if (action == null || !action.startsWith("kms:")) {
            return List.of();
        }
        List<ResourcePolicy> policies = new ArrayList<>(getResourcePolicies(scope, resource));
        if ("kms:CreateGrant".equals(action) && service.admitsManagedKeyGrant(resource)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
            // An explicit emulator exception delegates this one action to the owner's IAM policies.
            // It does not fabricate ViaService context or bypass identity-policy/explicit-deny evaluation.
            Map<String, Object> statement = Map.of(
                    "Sid", "FlociManagedKeyGrantOverride",
                    "Effect", "Allow",
                    "Principal", Map.of("AWS", AwsArnUtils.Arn.global(arn.partition(), "iam", arn.accountId(), IamResourceType.ROOT.prefix()).toString()),
                    "Action", "kms:CreateGrant",
                    "Resource", resource);
            String policy = mapper.valueToTree(Map.of("Version", "2012-10-17", "Statement", List.of(statement))).toString();
            policies.add(new ResourcePolicy(policy, arn.accountId(), true));
        }
        return List.copyOf(policies);
    }

    /**
     * The policy {@code grant} makes on {@code resource}: its grantee allowed its operations, under its constraints.
     * Grant constraint values are literal, not policy variables, so the policy is written in the version that gives
     * {@code ${...}} no meaning. Constraints giving one encryption context key, letter case aside, two values are met
     * by no request ({@link KmsGrantConditions#foldsConsistently}), so on a symmetric key such a grant's policy allows
     * nothing. Each value the request gives a constrained key, in any spelling, must hold the constraint's
     * ({@link KmsGrantConditions#putEncryptionContext}), and an {@code EncryptionContextEquals} constraint is not met
     * by a request repeating a key ({@link KmsGrantConditions#REPEATED_KEY}).
     *
     * <p>The policy gives no {@code kms:CreateGrant}. A principal that gets CreateGrant from a grant "can only create
     * grants that allow some or all of the operations in the parent grant", under constraints "at least as strict"
     * (KMS developer guide, "Granting CreateGrant permission"), which a policy statement cannot say about the grant a
     * request creates: an unconstrained grant's statement would let its grantee create a grant for any operation.
     * {@link #grantees} decides the grant's CreateGrant instead ({@link KmsGrantAuthorization#delegates}). Nor does it
     * give {@code kms:RetireGrant}: a grant's RetireGrant operation lets its grantee retire that grant ("The grantee
     * principal, if the grant includes the RetireGrant operation", "Retiring and revoking grants"), not every grant on
     * the key, which a statement on the key would allow. {@link #grantees} decides it by the grant the request names
     * ({@link KmsGrantAuthorization#retirers}).
     */
    private String grantPolicy(Map<?, ?> grant, String resource, boolean symmetric) {
        if (symmetric && grant.get("Constraints") instanceof Map<?, ?> stated
                && !KmsGrantConditions.foldsConsistently(pairsOf(stated, "EncryptionContextEquals"),
                        pairsOf(stated, "EncryptionContextSubset"))) {
            return noGrantPolicy();
        }
        List<String> actions = new ArrayList<>();
        if (grant.get("Operations") instanceof List<?> operations) {
            operations.stream().map(String::valueOf)
                    .filter(operation -> !GRANT_DECIDED_OPERATIONS.contains(operation.toLowerCase(Locale.ROOT)))
                    .forEach(operation -> actions.add(NAMESPACE + operation));
        }
        if (actions.isEmpty()) {
            return noGrantPolicy();
        }
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Effect", "Allow");
        statement.put("Principal", Map.of("AWS", grant.get("GranteePrincipal")));
        statement.put("Action", actions);
        statement.put("Resource", resource);
        Map<String, Object> conditions = new LinkedHashMap<>();
        Map<String, Object> equalities = new LinkedHashMap<>();
        // A folded key holds every value of a key the request spells more than one way, each of which must hold.
        Map<String, Object> everyValue = new LinkedHashMap<>();
        if (grant.get("Constraints") instanceof Map<?, ?> constraints) {
            for (String member : List.of("EncryptionContextSubset", "EncryptionContextEquals")) {
                if (symmetric && constraints.get(member) instanceof Map<?, ?> context) {
                    context.forEach((key, value) -> {
                        equalities.put(KmsGrantConditions.encryptionContextKey(key.toString()), value);
                        everyValue.put(KmsGrantConditions.encryptionContextKey(key.toString()), value);
                    });
                    if ("EncryptionContextEquals".equals(member)) {
                        if (context.isEmpty()) {
                            conditions.put("Null", Map.of("kms:EncryptionContextKeys", "true"));
                        } else {
                            conditions.put("ForAllValues:StringEqualsIgnoreCase", Map.of("kms:EncryptionContextKeys",
                                    context.keySet().stream().map(Object::toString).toList()));
                            conditions.put("Null", Map.of(KmsGrantConditions.REPEATED_KEY, "true"));
                        }
                    }
                }
            }
            if (constraints.get("SourceArn") instanceof String sourceArn) {
                equalities.put("aws:SourceArn", sourceArn);
            }
        }
        if (!equalities.isEmpty()) {
            conditions.put("StringEquals", equalities);
        }
        if (!everyValue.isEmpty()) {
            conditions.put("ForAllValues:StringEquals", everyValue);
        }
        if (!conditions.isEmpty()) {
            statement.put("Condition", conditions);
        }
        Map<String, Object> policy = Map.of("Version", LITERAL_POLICY_VERSION, "Statement", List.of(statement));
        return mapper.valueToTree(policy).toString();
    }

    /** A grant policy allowing nothing. */
    private String noGrantPolicy() {
        return mapper.valueToTree(Map.of("Version", LITERAL_POLICY_VERSION, "Statement", List.of())).toString();
    }

    /** The pairs of a stored grant's encryption context constraint {@code member}; null when it has none. */
    private static Map<?, ?> pairsOf(Map<?, ?> constraints, String member) {
        return constraints.get(member) instanceof Map<?, ?> pairs ? pairs : null;
    }


    /**
     * The grantees of the grants on the key {@code resourceArn} names that allow the request. A {@code RetireGrant} is
     * decided by the grant it names, on the key it is on or on none when the request names it by its token alone: the
     * principals that grant lets retire it. A request an AWS service makes on its own behalf is also allowed by a grant
     * to a principal that KMS lists as that service ({@link KmsListedGranteeServicePrincipals}).
     */
    @Override
    public List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                 Supplier<JsonNode> request) {
        if (action == null || !action.regionMatches(true, 0, NAMESPACE, 0, NAMESPACE.length())) {
            return List.of();
        }
        JsonNode body = request == null ? null : request.get();
        if (ResourcePolicyRequirements.givenByGrant(action)) {
            return retiredGrant(resourceArn, context, body)
                    .map(grant -> KmsGrantAuthorization.retirers(grant, action)).orElse(List.of());
        }
        return service.findKeyGrants(resourceArn).stream()
                .filter(grant -> KmsGrantAuthorization.allows(grant, action, context, body))
                .map(KmsGrant::getGranteePrincipal)
                .map(grantee -> madeByItself(context, listed.listed(grantee)) ? listed.listed(grantee) : grantee)
                .toList();
    }

    /** Whether the request is one {@code principal}, an AWS service, makes itself, and no IAM principal. */
    private static boolean madeByItself(Map<String, List<String>> context, String principal) {
        return values(context, ValueSource.PRINCIPAL_ARN).isEmpty()
                && values(context, ValueSource.SERVICE_PRINCIPAL_NAME).contains(principal);
    }

    private static List<String> values(Map<String, List<String>> context, ValueSource source) {
        return IamConditionContextResolver.conditionValues(context, IamGlobalConditionKeys.key(source));
    }

    /**
     * The grant a {@code RetireGrant} names, found as the retirement finds it, in the Region of the key it is decided
     * on, or the Region it was called in when it is decided on none; empty unless it is on that key.
     */
    private Optional<KmsGrant> retiredGrant(String resourceArn, Map<String, List<String>> context,
                                            JsonNode request) {
        if (request == null) {
            return Optional.empty();
        }
        Optional<AwsArnUtils.Arn> key = ResourcePolicyProvider.regionalArn(resourceArn, "kms");
        String region = key.map(AwsArnUtils.Arn::region).orElse(IamConditionContextResolver.regionCalled(context));
        if (region == null) {
            return Optional.empty();
        }
        return service.findNamedGrant(text(request, "GrantToken"), text(request, "GrantId"), region)
                .filter(grant -> key.isEmpty() || resourceArn.equals(grant.getKeyArn()));
    }

    private static String text(JsonNode request, String member) {
        JsonNode value = request.path(member);
        return value.isString() ? value.asString() : null;
    }
}
