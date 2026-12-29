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
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KmsResourcePolicyProviderTest {
    private static final String OWNER = "111122223333";
    private static final String CALLER = "444455556666";
    private static final String REGION = "us-east-1";
    private static final String KEY_ID = "12345678-1234-1234-1234-123456789abc";
    private static final String ARN = "arn:aws:kms:" + REGION + ":" + OWNER + ":key/" + KEY_ID;
    private final InMemoryStorage<String, KmsKey> keys = new InMemoryStorage<>();
    private final InMemoryStorage<String, KmsGrant> grants = new InMemoryStorage<>();
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RequestContext request = mock(RequestContext.class);
    private final KmsService service = new KmsService(
            new AccountAwareStorageBackend<>(keys, null, OWNER),
            new AccountAwareStorageBackend<KmsAlias>(new InMemoryStorage<>(), null, OWNER),
            new AccountAwareStorageBackend<>(grants, null, OWNER),
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER), new RegionResolver(REGION, CALLER));
    private final KmsResourcePolicyProvider provider = new KmsResourcePolicyProvider(service, request, mapper);

    private KmsKey storeKey() {
        KmsKey key = new KmsKey();
        key.setKeyId(KEY_ID);
        key.setArn(ARN);
        key.setKeySpec(KmsKeySpec.SYMMETRIC_DEFAULT);
        key.setPolicy("{\"Version\":\"2012-10-17\",\"Statement\":[]}");
        keys.put(REGION + "::" + KEY_ID, key);
        return key;
    }

    private KmsGrant grant(String id, Map<String, Object> constraints) {
        KmsGrant grant = new KmsGrant();
        grant.setGrantId(id);
        grant.setKeyId(KEY_ID);
        grant.setKeyArn(ARN);
        grant.setGranteePrincipal("arn:aws:iam::" + CALLER + ":role/reader");
        grant.setOperations(List.of("Decrypt", "GenerateDataKey"));
        grant.setConstraints(constraints);
        return grant;
    }

    @Test
    void readsOwnerGrantsWithoutMigrationOrCallerMutationAcrossCredentialScopes() throws Exception {
        storeKey();
        grants.put(REGION + "::legacy", grant("legacy", Map.of("EncryptionContextEquals", Map.of("Team", "blue"))));
        grants.put(CALLER + "/" + REGION + "::foreign", grant("foreign", Map.of()));
        Set<String> keyNames = keys.keys();
        Set<String> grantNames = grants.keys();

        List<ResourcePolicy> policies = provider.getResourcePolicies("redshift-serverless", "kms:Decrypt", ARN);

        assertEquals(2, policies.size());
        assertTrue(policies.stream().allMatch(ResourcePolicy::grantRequired));
        assertTrue(policies.stream().allMatch(policy -> OWNER.equals(policy.ownerAccountId())));
        JsonNode statement = mapper.readTree(policies.get(1).policyDocument()).path("Statement").get(0);
        assertEquals("arn:aws:iam::" + CALLER + ":role/reader", statement.path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Decrypt", "kms:GenerateDataKey"),
                mapper.convertValue(statement.path("Action"), List.class));
        assertEquals("blue", statement.path("Condition").path("StringEquals")
                .path(KmsGrantConditions.encryptionContextKey("Team")).asString());
        assertEquals("Team", statement.path("Condition").path("ForAllValues:StringEqualsIgnoreCase")
                .path("kms:EncryptionContextKeys").get(0).asString());
        assertEquals(keyNames, keys.keys());
        assertEquals(grantNames, grants.keys());
        verifyNoInteractions(request);
        assertTrue(provider.getResourcePolicies("kms", "s3:GetObject", ARN).isEmpty());
    }

    @Test
    void keepsEmptyContextAndSourceConstraintsAndIgnoresContextForAsymmetricKeys() throws Exception {
        KmsKey key = storeKey();
        String source = "arn:aws:s3:::source";
        grants.put(REGION + "::grant", grant("grant", Map.of("EncryptionContextEquals", Map.of(), "SourceArn", source)));
        JsonNode symmetric = mapper.readTree(provider.getResourcePolicies("kms", ARN).get(1).policyDocument())
                .path("Statement").get(0).path("Condition");
        assertEquals("true", symmetric.path("Null").path("kms:EncryptionContextKeys").asString());
        assertEquals(source, symmetric.path("StringEquals").path("aws:SourceArn").asString());

        key.setKeySpec(KmsKeySpec.RSA_2048);
        JsonNode asymmetric = mapper.readTree(provider.getResourcePolicies("kms", ARN).get(1).policyDocument())
                .path("Statement").get(0).path("Condition");
        assertFalse(asymmetric.has("Null"));
        assertEquals(source, asymmetric.path("StringEquals").path("aws:SourceArn").asString());
    }

    @Test
    void readsAllGrantsAndPrefersAnAccountRowOverItsLegacyDuplicate() {
        storeKey();
        for (int i = 0; i < 105; i++) {
            String id = "grant-" + i;
            grants.put(REGION + "::" + id, grant(id, Map.of()));
        }
        grants.put(OWNER + "/" + REGION + "::grant-0", grant("grant-0", Map.of()));
        assertEquals(106, provider.getResourcePolicies("kms", ARN).size());
        assertEquals(106, grants.keys().size());
    }

    @Test
    void aBlankKeyPolicyStillRequiresAResourceGrant() {
        KmsKey key = storeKey();
        for (String policy : new String[]{null, "", "  "}) {
            key.setPolicy(policy);
            assertEquals(List.of(new ResourcePolicy(null, OWNER, true)), provider.getResourcePolicies("kms", ARN));
        }
    }

    @Test
    void missingOrWrongPartitionKeysRetainOwnerWithoutExposingPoliciesOrGrants() {
        storeKey();
        grants.put(REGION + "::grant", grant("grant", Map.of()));
        String foreign = ARN.replace(OWNER, CALLER);
        assertEquals(List.of(new ResourcePolicy(null, CALLER, false)), provider.getResourcePolicies("kms", foreign));
        assertEquals(List.of(new ResourcePolicy(null, OWNER, false)),
                provider.getResourcePolicies("kms", ARN.replace("arn:aws:", "arn:aws-cn:")));
        assertTrue(provider.getResourcePolicies("kms", ARN.replace("key/" + KEY_ID, "alias/test")).isEmpty());
        verifyNoInteractions(request);
    }

    /**
     * A grant constraint's values are literal: "${aws:PrincipalAccount}" in one is that text, not the caller's account,
     * so the policy a grant makes for a request admits only a request carrying that text.
     */
    @Test
    void aGrantsConstraintValuesAreLiteralNotPolicyVariables() {
        storeKey();
        grants.put(REGION + "::literal", grant("literal",
                Map.of("EncryptionContextEquals", Map.of("purpose", "${aws:PrincipalAccount}"))));
        assertNotEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("purpose", CALLER)));
        assertEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("purpose", "${aws:PrincipalAccount}")));
    }

    /**
     * Grant constraint keys match without regard to case ("in a grant constraint, the key in each key-value pair is not
     * case sensitive, but the value is case sensitive", GrantConstraints), so constraints that give one key, letter
     * case aside, two values are met by no request: the grant's policy admits neither value, whichever constraint
     * names it last.
     */
    @Test
    void constraintsGivingOneCaseFoldedKeyTwoValuesAdmitNoRequest() {
        storeKey();
        Map<String, Object> constraints = new LinkedHashMap<>();
        constraints.put("EncryptionContextSubset", Map.of("Tenant", "A"));
        constraints.put("EncryptionContextEquals", Map.of("tenant", "B"));
        grants.put(REGION + "::conflict", grant("conflict", constraints));
        for (Map<String, String> pairs : List.of(Map.of("tenant", "B"), Map.of("Tenant", "A"), Map.of("tenant", "A"))) {
            assertNotEquals(ResourcePolicyDecision.ALLOW, decide(pairs), pairs.toString());
        }

        grants.delete(REGION + "::conflict");
        Map<String, String> spelledTwice = new LinkedHashMap<>();
        spelledTwice.put("Tenant", "A");
        spelledTwice.put("tenant", "B");
        grants.put(REGION + "::twice", grant("twice", Map.of("EncryptionContextEquals", spelledTwice)));
        for (Map<String, String> pairs : List.of(Map.of("tenant", "B"), Map.of("Tenant", "A"))) {
            assertNotEquals(ResourcePolicyDecision.ALLOW, decide(pairs), pairs.toString());
        }
    }

    /** Constraints naming one key in two spellings with the same value admit that value in either spelling. */
    @Test
    void constraintsGivingOneCaseFoldedKeyOneValueAdmitItInEitherSpelling() {
        storeKey();
        Map<String, Object> constraints = new LinkedHashMap<>();
        constraints.put("EncryptionContextSubset", Map.of("Tenant", "A"));
        constraints.put("EncryptionContextEquals", Map.of("tenant", "A"));
        grants.put(REGION + "::equivalent", grant("equivalent", constraints));
        assertEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("tenant", "A")));
        assertEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("Tenant", "A")));
        assertNotEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("tenant", "B")));
        assertNotEquals(ResourcePolicyDecision.ALLOW, decide(Map.of("tenant", "a")));
    }

    /**
     * The decision the key's policies, its grants' among them, give the grantee's GenerateDataKey with the encryption
     * context {@code pairs}, its condition keys as the request's own resolver gives them.
     */
    private ResourcePolicyDecision decide(Map<String, String> pairs) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        context.put("aws:PrincipalAccount", List.of(CALLER));
        context.put("kms:EncryptionContextKeys", List.copyOf(pairs.keySet()));
        pairs.forEach((key, value) -> {
            context.put("kms:EncryptionContext:" + key, List.of(value));
            context.put(KmsGrantConditions.encryptionContextKey(key), List.of(value));
        });
        List<String> documents = provider.getResourcePolicies("kms", "kms:GenerateDataKey", ARN).stream()
                .map(ResourcePolicy::policyDocument).filter(document -> document != null).toList();
        return new IamPolicyEvaluator(mapper).evaluateResourcePolicy(documents,
                "arn:aws:iam::" + CALLER + ":role/reader", "kms:GenerateDataKey", ARN, context);
    }

    /**
     * A request whose encryption context gives one key, letter case aside, two pairs is read with both, whatever their
     * order in its JSON: grant constraint keys match without regard to case, so under {@code EncryptionContextEquals}
     * the second pair is one more pair than the constraint has, and under {@code EncryptionContextSubset} each pair of
     * the key must hold the constraint's value. The grant's policy and the grant itself agree, read from the condition
     * keys the request's own resolver gives.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aKeyTheRequestSpellsTwiceIsCheckedOnEveryPairWhateverTheirOrder(boolean constrainedSpellingLast) {
        storeKey();
        grants.put(REGION + "::equals", grant("equals", Map.of("EncryptionContextEquals", Map.of("Purpose", "a"))));
        assertTrue(admits("{\"Purpose\":\"a\"}"));
        assertTrue(admits("{\"purpose\":\"a\"}"));
        assertFalse(admits(spelledTwice("x", "a", constrainedSpellingLast)));
        assertFalse(admits(spelledTwice("a", "a", constrainedSpellingLast)));
        assertFalse(admits("{\"Purpose\":\"a\",\"Other\":\"z\"}"));

        grants.delete(REGION + "::equals");
        grants.put(REGION + "::subset", grant("subset", Map.of("EncryptionContextSubset", Map.of("Purpose", "a"))));
        assertTrue(admits("{\"Purpose\":\"a\",\"Other\":\"z\"}"));
        assertFalse(admits(spelledTwice("x", "a", constrainedSpellingLast)));
        assertTrue(admits(spelledTwice("a", "a", constrainedSpellingLast)));
        assertTrue(admits(constrainedSpellingLast ? "{\"Other\":\"z\",\"other\":\"y\",\"Purpose\":\"a\"}"
                : "{\"Purpose\":\"a\",\"other\":\"y\",\"Other\":\"z\"}"));
    }

    /**
     * A grant created through a parent's CreateGrant, here after the parent is revoked, is held to the same reading: its
     * strengthened constraint is not met by a request adding the constrained key spelled another way.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDerivedGrantChecksEveryPairOfAKeyTheRequestSpellsTwice(boolean constrainedSpellingLast) {
        storeKey();
        KmsGrant parent = grant("parent", Map.of("EncryptionContextSubset", Map.of("Purpose", "a")));
        parent.setOperations(List.of("CreateGrant", "GenerateDataKey"));
        Map<String, Object> strengthened = new LinkedHashMap<>();
        strengthened.put("EncryptionContextSubset", Map.of("Purpose", "a"));
        strengthened.put("EncryptionContextEquals", Map.of("Purpose", "a", "Team", "t"));
        assertTrue(KmsGrantAuthorization.allows(parent, "kms:CreateGrant", Map.of(), mapper.valueToTree(Map.of(
                "Operations", List.of("GenerateDataKey"), "Constraints", strengthened))));
        grants.put(REGION + "::child", grant("child", strengthened));
        assertTrue(admits("{\"Purpose\":\"a\",\"Team\":\"t\"}"));
        for (String other : List.of("x", "a")) {
            String twice = spelledTwice(other, "a", constrainedSpellingLast);
            assertFalse(admits(twice.substring(0, twice.length() - 1) + ",\"Team\":\"t\"}"), other);
        }
    }

    /** {@code {"purpose":<other>,"Purpose":<constrained>}}, or the two pairs the other way round. */
    private static String spelledTwice(String other, String constrained, boolean constrainedSpellingLast) {
        String first = "\"purpose\":\"" + other + "\"";
        String second = "\"Purpose\":\"" + constrained + "\"";
        return constrainedSpellingLast ? "{" + first + "," + second + "}" : "{" + second + "," + first + "}";
    }

    /**
     * Whether a GenerateDataKey by the grants' grantee with the encryption context {@code encryptionContext}, as JSON,
     * is admitted by the key's grants on either path the enforcement filter reads: their policies, or the grants
     * themselves ({@link KmsResourcePolicyProvider#grantees}). The key's own policy allows nothing.
     */
    private boolean admits(String encryptionContext) {
        JsonNode body = mapper.readTree("{\"KeyId\":\"" + ARN + "\",\"KeySpec\":\"AES_256\",\"EncryptionContext\":"
                + encryptionContext + "}");
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(body);
        Map<String, List<String>> context = contextResolver().resolve("kms", "kms:GenerateDataKey", request);
        String grantee = "arn:aws:iam::" + CALLER + ":role/reader";
        List<String> documents = provider.getResourcePolicies("kms", "kms:GenerateDataKey", ARN).stream()
                .map(ResourcePolicy::policyDocument).filter(document -> document != null).toList();
        ResourcePolicyDecision decision = new IamPolicyEvaluator(mapper).evaluateResourcePolicy(documents, grantee,
                "kms:GenerateDataKey", ARN, context);
        return decision == ResourcePolicyDecision.ALLOW || decision == ResourcePolicyDecision.ALLOW_DIRECT
                || provider.grantees(ARN, "kms:GenerateDataKey", context, () -> body).contains(grantee);
    }

    /** The resolver the enforcement filter reads a KMS request's condition keys with, holding no other service. */
    @SuppressWarnings("unchecked")
    private IamConditionContextResolver contextResolver() {
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        when(spellings.iterator()).thenAnswer(invocation -> List.<RequestConditionSpelling>of().iterator());
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(CALLER);
        requestContext.setRegion(REGION);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn(REGION);
        return new IamConditionContextResolver(null, null, null, null, null, spellings,
                (Instance<StoredResourceArns>) mock(Instance.class), null, requestContext,
                new RegionResolver(REGION, CALLER), config, null, mock(ResolvedServiceCatalog.class));
    }
}
