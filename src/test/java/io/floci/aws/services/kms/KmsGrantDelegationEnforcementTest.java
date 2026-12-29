package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A grantee's CreateGrant, decided as the enforcement filter decides it: the key's policy and the policies its grants
 * make, then the grants themselves ({@link ResourcePolicyProviders#withGrants}), then the caller's own policies. A
 * principal who gets CreateGrant from a grant "can only create grants that allow some or all of the operations in the
 * parent grant" (KMS developer guide, "Granting CreateGrant permission"), so neither a grant's policy nor two grants
 * together let it create a grant with an operation its CreateGrant grant lacks.
 */
class KmsGrantDelegationEnforcementTest {
    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String USER = "arn:aws:iam::" + ACCOUNT + ":user/delegate";
    private static final String OTHER = "arn:aws:iam::" + ACCOUNT + ":user/other";
    /** The caller's own policy, which allows it no KMS action, as the SDK test's user has. */
    private static final String OBJECTS_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";
    private static final String CREATE_GRANT_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:CreateGrant","Resource":"*"}]}""";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
    private final KmsService service = new KmsService(
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT),
            new AccountAwareStorageBackend<KmsAlias>(new InMemoryStorage<>(), null, ACCOUNT),
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT),
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final KmsResourcePolicyProvider provider = new KmsResourcePolicyProvider(service, mapper);

    /**
     * The SDK sequence of {@code childGrantCannotEscalateOperationsOrCombineParents}: a key keeping its default policy,
     * one grant giving the caller CreateGrant and Encrypt, another giving it Decrypt. A grant for Decrypt is refused,
     * whether it asks for Decrypt alone or beside Encrypt, and one for Encrypt is allowed.
     */
    @Test
    void aGrantedCreateGrantCannotEscalateOperationsOrCombineGrants() {
        KmsKey key = service.createKey("delegation", REGION);
        service.createGrant(key.getKeyId(), USER, List.of("CreateGrant", "Encrypt"), REGION);
        service.createGrant(key.getKeyId(), USER, List.of("Decrypt"), REGION);

        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Decrypt")));
        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Encrypt", "Decrypt")));
        assertEquals(Decision.ALLOW, createGrant(key.getArn(), List.of("Encrypt")));
        assertEquals(Decision.ALLOW, createGrant(key.getArn(), List.of("CreateGrant", "Encrypt")));
    }

    /** With a key policy that allows nothing, the grant alone decides, and still bounds what it delegates. */
    @Test
    void aGrantAloneDelegatesOnlyItsOwnOperations() {
        KmsKey key = service.createKey("delegation", REGION);
        key.setPolicy("{\"Version\":\"2012-10-17\",\"Statement\":[]}");
        service.createGrant(key.getKeyId(), USER, List.of("CreateGrant", "Encrypt"), REGION);

        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Decrypt")));
        assertEquals(Decision.ALLOW, createGrant(key.getArn(), List.of("Encrypt")));
    }

    /** A grant giving CreateGrant alone delegates CreateGrant alone. */
    @Test
    void aCreateGrantOnlyGrantDelegatesNoOtherOperation() {
        KmsKey key = service.createKey("delegation", REGION);
        service.createGrant(key.getKeyId(), USER, List.of("CreateGrant"), REGION);

        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Decrypt")));
        assertEquals(Decision.ALLOW, createGrant(key.getArn(), List.of("CreateGrant")));
    }

    /**
     * A constrained grant giving CreateGrant cannot delegate the operation an unconstrained grant gives, nor its own
     * without its constraint.
     */
    @Test
    void aConstrainedParentCannotDelegateAnotherGrantsOperationOrDropItsConstraint() {
        KmsKey key = service.createKey("delegation", REGION);
        service.createGrant(key.getKeyId(), USER, List.of("CreateGrant", "Encrypt"), null, null,
                Map.of("EncryptionContextSubset", Map.of("Department", "IT")), REGION);
        service.createGrant(key.getKeyId(), USER, List.of("Decrypt"), REGION);

        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Decrypt")));
        assertEquals(Decision.DENY, createGrant(key.getArn(), List.of("Encrypt")));
        assertEquals(Decision.ALLOW, createGrant(key.getArn(), List.of("Encrypt"),
                Map.of("EncryptionContextSubset", Map.of("Department", "IT"))));
    }

    /**
     * "These limitations don't apply to principals who get CreateGrant permission from a policy" (KMS developer guide,
     * "Granting CreateGrant permission"): an identity policy allowing CreateGrant, under the default key policy, is not
     * bounded by a grant the caller also holds.
     */
    @Test
    void createGrantAllowedByPolicyIsNotBoundedByAGrant() {
        KmsKey key = service.createKey("delegation", REGION);
        service.createGrant(key.getKeyId(), USER, List.of("CreateGrant", "Encrypt"), REGION);

        assertEquals(Decision.ALLOW, decide(CREATE_GRANT_POLICY, "kms:CreateGrant", key.getArn(),
                createGrantRequest(key.getArn(), List.of("Decrypt"), null)));
    }

    /**
     * "The grantee principal, if the grant includes the RetireGrant operation" can retire the grant (KMS developer
     * guide, "Retiring and revoking grants"), that grant only: a grant's RetireGrant operation lets its grantee retire it,
     * by its id or its token, and no other grant on the key, though the caller's own policies give no KMS action.
     */
    @Test
    void aGrantsRetireGrantOperationRetiresThatGrantOnly() {
        KmsKey key = service.createKey("retirement", REGION);
        KmsGrant retirable = service.createGrant(key.getKeyId(), USER, List.of("RetireGrant", "Encrypt"), REGION);
        KmsGrant other = service.createGrant(key.getKeyId(), OTHER, List.of("Decrypt"), REGION);

        assertEquals(Decision.DENY, retireGrant(key.getArn(), Map.of("KeyId", key.getArn(), "GrantId", other.getGrantId())));
        assertEquals(Decision.DENY, retireGrant(key.getArn(), Map.of("GrantToken", other.getGrantToken())));
        assertEquals(Decision.ALLOW,
                retireGrant(key.getArn(), Map.of("KeyId", key.getArn(), "GrantId", retirable.getGrantId())));
        assertEquals(Decision.ALLOW, retireGrant(key.getArn(), Map.of("GrantToken", retirable.getGrantToken())));
    }

    /**
     * The policies a key's grants make, as the authorizers that read a resource's policies without an action see them
     * ({@link ResourcePolicyProviders#policiesFor(Instance, String, String)}), give no CreateGrant or RetireGrant:
     * those operations are the grant's own to decide, for its own grants only.
     */
    @Test
    void grantPoliciesReadWithoutAnActionGiveNeitherCreateGrantNorRetireGrant() {
        KmsKey key = service.createKey("retirement", REGION);
        service.createGrant(key.getKeyId(), USER, List.of("RetireGrant", "CreateGrant", "Encrypt"), REGION);
        List<String> documents = ResourcePolicyProviders.policiesFor(providers(), "kms", key.getArn()).stream()
                .map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        Map<String, List<String>> context = Map.of("aws:PrincipalArn", List.of(USER),
                "aws:PrincipalAccount", List.of(ACCOUNT));
        for (String action : List.of("kms:RetireGrant", "kms:CreateGrant")) {
            assertNotEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicyFor(documents,
                    RequestPrincipal.iam(USER), action, key.getArn(), context), action);
        }
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicyFor(documents,
                RequestPrincipal.iam(USER), "kms:Encrypt", key.getArn(), context));
    }

    /** The decision on the caller's CreateGrant for a grant of {@code operations} on {@code keyArn} to itself. */
    private Decision createGrant(String keyArn, List<String> operations) {
        return createGrant(keyArn, operations, null);
    }

    private Decision createGrant(String keyArn, List<String> operations, Map<String, Object> constraints) {
        return decide(OBJECTS_ONLY, "kms:CreateGrant", keyArn, createGrantRequest(keyArn, operations, constraints));
    }

    private Map<String, Object> createGrantRequest(String keyArn, List<String> operations,
                                                   Map<String, Object> constraints) {
        Map<String, Object> request = new HashMap<>(Map.of("KeyId", keyArn, "GranteePrincipal", USER,
                "Operations", operations));
        if (constraints != null) {
            request.put("Constraints", constraints);
        }
        return request;
    }

    /** The decision on the caller's RetireGrant naming a grant on {@code keyArn} by the members {@code request}. */
    private Decision retireGrant(String keyArn, Map<String, Object> request) {
        return decide(OBJECTS_ONLY, "kms:RetireGrant", keyArn, request);
    }

    /**
     * The decision on {@code action} on {@code keyArn} with the JSON body {@code members}, for the caller whose own
     * policy is {@code identityPolicy}, made in the order the enforcement filter makes it.
     */
    private Decision decide(String identityPolicy, String action, String keyArn, Map<String, Object> members) {
        JsonNode body = mapper.valueToTree(members);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(body);
        Map<String, List<String>> resolved = contextResolver().resolve("kms", action, request);
        Map<String, List<String>> context = new HashMap<>(resolved == null ? Map.of() : resolved);
        context.put("aws:PrincipalArn", List.of(USER));
        context.put("aws:PrincipalAccount", List.of(ACCOUNT));

        Instance<ResourcePolicyProvider> providers = providers();
        List<ResourcePolicyProvider.ResourcePolicy> policies =
                ResourcePolicyProviders.policiesFor(providers, "kms", action, keyArn);
        List<String> documents = policies.stream().map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        List<String> effective = documents.isEmpty() ? null : documents;
        RequestPrincipal principal = RequestPrincipal.iam(USER);
        ResourcePolicyDecision decision = evaluator.evaluateResourcePolicyFor(effective, principal, action, keyArn,
                context);
        decision = ResourcePolicyProviders.withGrants(providers, evaluator,
                IamPolicyEvaluator.withRequirement(decision, effective != null, action, keyArn), principal, action,
                keyArn, context, () -> body);
        if (decision == ResourcePolicyDecision.NEUTRAL
                && policies.stream().anyMatch(ResourcePolicyProvider.ResourcePolicy::grantRequired)) {
            decision = ResourcePolicyDecision.EXPLICIT_DENY;
        }
        return evaluator.explain(CallerContext.of(List.of(identityPolicy)), decision,
                ResourceAccountRelationship.SAME_ACCOUNT, action, keyArn, context).decision();
    }

    @SuppressWarnings("unchecked")
    private Instance<ResourcePolicyProvider> providers() {
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.isUnsatisfied()).thenReturn(false);
        when(providers.iterator()).thenAnswer(invocation -> List.<ResourcePolicyProvider>of(provider).iterator());
        return providers;
    }

    /** The resolver the enforcement filter reads a KMS request's condition keys with, holding no other service. */
    @SuppressWarnings("unchecked")
    private static IamConditionContextResolver contextResolver() {
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        when(spellings.iterator()).thenAnswer(invocation -> List.<RequestConditionSpelling>of().iterator());
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion(REGION);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn(REGION);
        return new IamConditionContextResolver(null, null, null, null, null, spellings,
                (Instance<StoredResourceArns>) mock(Instance.class), null, requestContext,
                new RegionResolver(REGION, ACCOUNT), config, null, mock(ResolvedServiceCatalog.class));
    }
}
