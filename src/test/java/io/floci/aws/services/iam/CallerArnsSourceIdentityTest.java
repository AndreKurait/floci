package io.floci.aws.services.iam;

import io.floci.aws.services.iam.IamService.CallerArns;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A role session's source identity reaches its principal keys as {@code aws:SourceIdentity}, whether the caller was
 * built with it as its source identity or finds it only among the keys its session carries: "after a source identity
 * is set, the aws:SourceIdentity key is present in all subsequent requests made during the role session".
 */
class CallerArnsSourceIdentityTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/example";
    private static final String SESSION = "arn:aws:sts::000000000000:assumed-role/example/session";
    private static final Instant ISSUED = Instant.parse("2026-12-07T00:00:00Z");

    @Test
    void aSourceIdentityGivenAsSuchIsAPrincipalKey() {
        CallerArns caller = new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:session", null,
                false, Map.of(), null, null, ISSUED, "alice");

        assertEquals(List.of("alice"), principalKeys(caller).get("aws:SourceIdentity"));
    }

    @Test
    void aSourceIdentityOnlyAmongTheCarriedKeysIsAPrincipalKey() {
        CallerArns caller = new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:session", null,
                false, Map.of(), null, null, ISSUED, Map.of("aws:SourceIdentity", "alice"));

        assertEquals(List.of("alice"), principalKeys(caller).get("aws:SourceIdentity"));
    }

    @Test
    void aSourceIdentityThatIsNotKnownIsListedBesideTheRequestsUnknownKeys() {
        CallerArns caller = new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:session", null,
                false, Map.of(), null, null, ISSUED,
                Map.of(IamPolicyEvaluator.UNKNOWN_KEYS, "aws:SourceIdentity"));
        Map<String, List<String>> context = new LinkedHashMap<>(
                Map.of(IamPolicyEvaluator.UNKNOWN_KEYS, List.of("aws:CalledVia")));

        caller.putPrincipalKeys(context);
        caller.putPrincipalKeys(context);

        assertEquals(List.of("aws:CalledVia", "aws:SourceIdentity"), context.get(IamPolicyEvaluator.UNKNOWN_KEYS));
        assertNull(context.get("aws:SourceIdentity"));
    }

    private static Map<String, List<String>> principalKeys(CallerArns caller) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        caller.putPrincipalKeys(context);
        return context;
    }
}
