package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.kms.model.KmsGrant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A grant that lists CreateGrant lets its grantee create child grants no wider than itself: the grant's operations
 * and encryption context constraints, whichever of the grant checks the request, bound what a child may do.
 */
class KmsGrantDelegationTest {
    private static final List<String> OPERATIONS = List.of("CreateGrant", "Decrypt");

    @Test
    void childOperationsAreBoundedByTheParent() {
        KmsGrant parent = grant(null);
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), null));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt", "CreateGrant"), null));
        assertFalse(KmsService.derivesFrom(parent, List.of("Encrypt"), null));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt", "Encrypt"), null));
        assertFalse(KmsService.derivesFrom(parent, null, null));
        assertTrue(KmsGrantAuthorization.allows(parent, "kms:CreateGrant", Map.of(), child("[\"Decrypt\"]", null)));
        assertFalse(KmsGrantAuthorization.allows(parent, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\",\"Encrypt\"]", null)));
    }

    /** A child whose operations are not known, as a request a service makes may leave them, could grant any. */
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"EncryptionContext\":{\"Department\":\"IT\"}}",
            "{\"Constraints\":{\"EncryptionContextSubset\":{\"Department\":\"IT\"}}}",
            "{\"Operations\":[]}", "{\"Operations\":\"Decrypt\"}", "{\"Operations\":null}"})
    void aChildThatDoesNotGiveItsOperationsIsNotDelegated(String request) {
        JsonNode body = JacksonConfig.jsonMapper().readTree(request);
        assertFalse(KmsGrantAuthorization.allows(grant(null), "kms:CreateGrant", Map.of(), body));
        assertFalse(KmsGrantAuthorization.allows(grant(Map.of("EncryptionContextSubset", Map.of("Department", "IT"))),
                "kms:CreateGrant", Map.of(), body));
    }

    @Test
    void aSubsetParentAllowsStrengtheningButNotDroppingOrChangingPairs() {
        Map<String, Object> constraints = Map.of("EncryptionContextSubset", Map.of("Department", "IT"));
        KmsGrant parent = grant(constraints);
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), constraints));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("EncryptionContextEquals",
                Map.of("Department", "IT", "Purpose", "Test"))));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("EncryptionContextSubset",
                Map.of("Department", "IT", "Purpose", "Test"))));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), null));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of()));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"),
                Map.of("EncryptionContextSubset", Map.of("department", "IT"))));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"),
                Map.of("EncryptionContextEquals", Map.of("Department", "it"))));

        assertTrue(allowsChild(parent, "{\"EncryptionContextSubset\":{\"Department\":\"IT\",\"Purpose\":\"Test\"}}"));
        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Department\":\"IT\",\"Purpose\":\"Test\"}}"));
        assertFalse(allowsChild(parent, null));
        assertFalse(allowsChild(parent, "{\"EncryptionContextSubset\":{\"department\":\"IT\"}}"));
        assertFalse(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Department\":\"it\"}}"));
    }

    @Test
    void anEqualsParentCannotBecomeASubsetOrGainPairs() {
        Map<String, Object> constraints = Map.of("EncryptionContextEquals", Map.of("Department", "IT"));
        KmsGrant parent = grant(constraints);
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), constraints));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"),
                Map.of("EncryptionContextSubset", Map.of("Department", "IT"))));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("EncryptionContextEquals",
                Map.of("Department", "IT", "Purpose", "Test"))));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), null));

        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Department\":\"IT\"}}"));
        assertFalse(allowsChild(parent, "{\"EncryptionContextSubset\":{\"Department\":\"IT\"}}"));
        assertFalse(allowsChild(parent,
                "{\"EncryptionContextEquals\":{\"Department\":\"IT\",\"Purpose\":\"Test\"}}"));
        assertFalse(allowsChild(parent, null));
    }

    @Test
    void anEmptyEqualsParentStillRequiresAnEmptyEqualsChild() {
        KmsGrant parent = grant(Map.of("EncryptionContextEquals", Map.of()));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("EncryptionContextEquals", Map.of())));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), null));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("EncryptionContextSubset", Map.of())));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"),
                Map.of("EncryptionContextEquals", Map.of("x", "y"))));

        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{}}"));
        assertFalse(allowsChild(parent, null));
        assertFalse(allowsChild(parent, "{\"EncryptionContextSubset\":{}}"));
        assertFalse(allowsChild(parent, "{\"EncryptionContextEquals\":{\"x\":\"y\"}}"));
    }

    @Test
    void parentConstraintsHeldTogetherKeepTheEquality() {
        KmsGrant parent = grant(Map.of("EncryptionContextEquals", Map.of("Tenant", "A"),
                "EncryptionContextSubset", Map.of("Tenant", "A")));
        assertFalse(allowsChild(parent, "{\"EncryptionContextSubset\":{\"Tenant\":\"A\"}}"));
        assertFalse(allowsChild(parent,
                "{\"EncryptionContextEquals\":{\"Tenant\":\"A\",\"Purpose\":\"B\"}}"));
        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Tenant\":\"A\"}}"));
        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Tenant\":\"A\"},"
                + "\"EncryptionContextSubset\":{\"Tenant\":\"A\"}}"));
    }

    @Test
    void childConstraintsHeldTogetherAreJudgedByTheirEquality() {
        KmsGrant parent = grant(Map.of("EncryptionContextEquals", Map.of("Tenant", "A")));
        assertTrue(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Tenant\":\"A\"},"
                + "\"EncryptionContextSubset\":{\"Tenant\":\"A\"}}"));
        assertFalse(allowsChild(parent, "{\"EncryptionContextEquals\":{\"Tenant\":\"A\",\"Purpose\":\"B\"},"
                + "\"EncryptionContextSubset\":{\"Tenant\":\"A\"}}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"B", "a"})
    void aChildCannotUseACaseFoldedKeyToReplaceTheParentsValue(String value) {
        KmsGrant child = grant(Map.of("EncryptionContextSubset", Map.of("Tenant", "A"),
                "EncryptionContextEquals", Map.of("tenant", value)));
        // Whatever the parent lets it be created with, the child admits no request: the key's case is kept exactly.
        for (Map<String, String> request : List.of(Map.of("tenant", value), Map.of("Tenant", "A"),
                Map.of("Tenant", "A", "tenant", value))) {
            assertFalse(KmsGrantAuthorization.allows(child, "kms:Decrypt", context(request), null),
                    request.toString());
            assertFalse(KmsService.satisfiesConstraints(child.getConstraints(), request), request.toString());
        }
    }

    /**
     * Grant constraint keys match without regard to case (GrantConstraints: "in a grant constraint, the key in each
     * key-value pair is not case sensitive, but the value is case sensitive"), so a child naming the parent's pair
     * cannot give the same key, spelled another way, a second value: whichever constraint holds it, the child is
     * not delegated, on either derivation check.
     */
    @Test
    void aChildCannotGiveACaseFoldedKeyASecondValue() {
        KmsGrant subsetParent = grant(Map.of("EncryptionContextSubset", Map.of("Tenant", "A")));
        Map<String, Object> replaced = new LinkedHashMap<>();
        replaced.put("EncryptionContextSubset", Map.of("Tenant", "A"));
        replaced.put("EncryptionContextEquals", Map.of("tenant", "B"));
        assertFalse(KmsService.derivesFrom(subsetParent, List.of("Decrypt"), replaced));
        assertFalse(allowsChild(subsetParent,
                "{\"EncryptionContextSubset\":{\"Tenant\":\"A\"},\"EncryptionContextEquals\":{\"tenant\":\"B\"}}"));
        Map<String, String> spelledTwice = new LinkedHashMap<>();
        spelledTwice.put("Tenant", "A");
        spelledTwice.put("tenant", "B");
        assertFalse(KmsService.derivesFrom(subsetParent, List.of("Decrypt"),
                Map.of("EncryptionContextEquals", spelledTwice)));
        assertFalse(allowsChild(subsetParent, "{\"EncryptionContextEquals\":{\"Tenant\":\"A\",\"tenant\":\"B\"}}"));

        KmsGrant equalsParent = grant(Map.of("EncryptionContextEquals", Map.of("Tenant", "A")));
        Map<String, Object> widened = new LinkedHashMap<>();
        widened.put("EncryptionContextEquals", Map.of("Tenant", "A"));
        widened.put("EncryptionContextSubset", Map.of("tenant", "B"));
        assertFalse(KmsService.derivesFrom(equalsParent, List.of("Decrypt"), widened));
        assertFalse(allowsChild(equalsParent,
                "{\"EncryptionContextEquals\":{\"Tenant\":\"A\"},\"EncryptionContextSubset\":{\"tenant\":\"B\"}}"));
    }

    /** A child naming the parent's pair and the same key spelled another way with the same value is delegated. */
    @Test
    void aChildNamingACaseFoldedKeyWithTheParentsValueIsDelegated() {
        KmsGrant parent = grant(Map.of("EncryptionContextSubset", Map.of("Tenant", "A")));
        Map<String, Object> equivalent = new LinkedHashMap<>();
        equivalent.put("EncryptionContextSubset", Map.of("Tenant", "A"));
        equivalent.put("EncryptionContextEquals", Map.of("tenant", "A"));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), equivalent));
        assertTrue(allowsChild(parent,
                "{\"EncryptionContextSubset\":{\"Tenant\":\"A\"},\"EncryptionContextEquals\":{\"tenant\":\"A\"}}"));
    }

    @Test
    void aChildKeepsItsParentsSourceArnOnBothDerivationChecks() {
        String table = "arn:aws:dynamodb:us-east-1:111122223333:table/Services";
        KmsGrant parent = grant(Map.of("SourceArn", table));
        assertTrue(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("SourceArn", table)));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), null));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of()));
        assertFalse(KmsService.derivesFrom(parent, List.of("Decrypt"), Map.of("SourceArn", table + "-other")));
        assertTrue(allowsChild(parent, "{\"SourceArn\":\"" + table + "\"}"));
        assertFalse(allowsChild(parent, null));
        assertFalse(allowsChild(parent, "{\"SourceArn\":\"" + table + "-other\"}"));

        KmsGrant strict = grant(Map.of("SourceArn", table, "EncryptionContextEquals", Map.of("a", "1")));
        assertTrue(KmsService.derivesFrom(strict, List.of("Decrypt"),
                Map.of("SourceArn", table, "EncryptionContextEquals", Map.of("a", "1"))));
        assertFalse(KmsService.derivesFrom(strict, List.of("Decrypt"),
                Map.of("EncryptionContextEquals", Map.of("a", "1"))));
        KmsGrant subset = grant(Map.of("SourceArn", table, "EncryptionContextSubset", Map.of("a", "1")));
        assertFalse(KmsService.derivesFrom(subset, List.of("Decrypt"),
                Map.of("EncryptionContextSubset", Map.of("a", "1", "b", "2"))));
        assertTrue(KmsService.derivesFrom(subset, List.of("Decrypt"),
                Map.of("SourceArn", table, "EncryptionContextSubset", Map.of("a", "1", "b", "2"))));
    }

    @Test
    void constraintVariablesAndSpecialKeysRemainLiteral() {
        Map<String, Object> constraints = Map.of("EncryptionContextEquals",
                Map.of("Department:*é", "${aws:username}"));
        KmsGrant grant = grant(constraints);
        assertTrue(KmsGrantAuthorization.allows(grant, "kms:Decrypt",
                context(Map.of("Department:*é", "${aws:username}")), null));
        assertFalse(KmsGrantAuthorization.allows(grant, "kms:Decrypt",
                context(Map.of("Department:*é", "Alice")), null));
        assertTrue(KmsService.derivesFrom(grant, List.of("Decrypt"), constraints));
        assertFalse(KmsService.derivesFrom(grant, List.of("Decrypt"),
                Map.of("EncryptionContextEquals", Map.of("Department:*é", "Alice"))));
    }

    @Test
    void constraintsAreSatisfiedByTheRequestsOwnPairs() {
        Map<String, Object> subset = Map.of("EncryptionContextSubset", Map.of("Department", "IT"));
        Map<String, Object> equals = Map.of("EncryptionContextEquals", Map.of("Department", "IT"));
        assertTrue(KmsService.satisfiesConstraints(null, null));
        assertTrue(KmsService.satisfiesConstraints(subset, Map.of("Department", "IT", "Purpose", "Test")));
        assertFalse(KmsService.satisfiesConstraints(subset, null));
        assertTrue(KmsService.satisfiesConstraints(subset, Map.of("department", "IT")));
        assertFalse(KmsService.satisfiesConstraints(subset, Map.of("department", "it")));
        assertTrue(KmsService.satisfiesConstraints(equals, Map.of("Department", "IT")));
        assertFalse(KmsService.satisfiesConstraints(equals, Map.of("Department", "IT", "Purpose", "Test")));
        assertFalse(KmsService.satisfiesConstraints(equals, Map.of("Department", "it")));
        assertTrue(KmsService.satisfiesConstraints(Map.of("EncryptionContextEquals", Map.of()), Map.of()));
        assertFalse(KmsService.satisfiesConstraints(Map.of("EncryptionContextEquals", Map.of()), Map.of("a", "b")));
    }

    /**
     * A request giving a constrained key, letter case aside, a second pair meets the constraint only where every such
     * pair holds the constraint's value, whatever their order: on the grant's own check and on the one KMS makes for
     * another account's key.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyPairOfAKeyTheRequestSpellsTwiceMustHoldTheConstrainedValue(boolean constrainedSpellingLast) {
        for (String type : List.of("EncryptionContextSubset", "EncryptionContextEquals")) {
            Map<String, Object> constraints = Map.of(type, Map.of("Purpose", "a"));
            KmsGrant grant = grant(constraints);
            for (String other : List.of("x", "a")) {
                Map<String, String> request = new LinkedHashMap<>();
                if (constrainedSpellingLast) {
                    request.put("purpose", other);
                    request.put("Purpose", "a");
                } else {
                    request.put("Purpose", "a");
                    request.put("purpose", other);
                }
                boolean met = "EncryptionContextSubset".equals(type) && "a".equals(other);
                assertEquals(met, KmsGrantAuthorization.allows(grant, "kms:Decrypt", context(request), null),
                        type + " " + request);
                assertEquals(met, KmsService.satisfiesConstraints(constraints, request), type + " " + request);
            }
        }
    }

    private static boolean allowsChild(KmsGrant parent, String constraints) {
        return KmsGrantAuthorization.allows(parent, "kms:CreateGrant", Map.of(), child("[\"Decrypt\"]", constraints));
    }

    private static KmsGrant grant(Map<String, Object> constraints) {
        KmsGrant grant = new KmsGrant();
        grant.setGranteePrincipal("arn:aws:iam::111122223333:role/App");
        grant.setOperations(OPERATIONS);
        grant.setConstraints(constraints);
        return grant;
    }

    private static JsonNode child(String operations, String constraints) {
        return JacksonConfig.jsonMapper().readTree("{\"Operations\":" + operations
                + (constraints == null ? "" : ",\"Constraints\":" + constraints) + "}");
    }

    /** The condition keys a request with the encryption context {@code pairs} carries. */
    private static Map<String, List<String>> context(Map<String, String> pairs) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        context.put("kms:EncryptionContextKeys", List.copyOf(pairs.keySet()));
        pairs.forEach((key, value) -> context.put("kms:EncryptionContext:" + key, List.of(value)));
        return context;
    }
}
