package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.VerifiedIdentityContext;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IamCarriedSessionKeysTest {
    private static final String ROLE = "arn:aws:iam::000000000000:role/example";
    private static final String SESSION = "arn:aws:sts::000000000000:assumed-role/example/session";
    private static final Instant ISSUED = Instant.parse("2026-12-07T00:00:00Z");
    private static final Map<String, String> KEYS = Map.of("aws:SourceIdentity", "source",
            "aws:CalledViaFirst", "example.amazonaws.com");

    @Test
    void everyCallerCopyRetainsCarriedKeysBesideForkIdentityFields() {
        CallerArns caller = caller().withCarriedKeys(KEYS);
        VerifiedIdentityContext verified = new VerifiedIdentityContext(Map.of("aud", List.of("verified")));
        PrincipalOrganization.OrganizationContext organization =
                new PrincipalOrganization.OrganizationContext("o-example",
                        Map.of("Organization", Map.of("MasterAccountId", "000000000000")), "o-example/r-root/");
        for (CallerArns copy : List.of(caller.withPrincipalTags(Map.of("team", "example")),
                caller.withSessionMfa(new CallerArns.SessionMfa(true, 12)),
                caller.withOrganization(organization), caller.withTokenIssueTime(ISSUED),
                caller.withVerifiedIdentityContext(verified))) {
            assertEquals(KEYS, copy.carriedKeys());
            assertEquals("source", copy.sourceIdentity());
            Map<String, List<String>> context = new LinkedHashMap<>();
            copy.putPrincipalKeys(context);
            assertEquals(List.of("source"), context.get("aws:SourceIdentity"));
            assertEquals(List.of("example.amazonaws.com"), context.get("aws:CalledViaFirst"));
        }
    }

    @Test
    void upstreamAndForkConstructorsAgreeAndSourceIdentityCanBeClearedWithoutLosingOtherKeys() {
        CallerArns upstream = new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE,
                "role:session", null, false, Map.of(), null, null, ISSUED, KEYS);
        CallerArns fork = new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE,
                "role:session", null, false, Map.of(), null, null, ISSUED, "source", null);
        assertEquals("source", upstream.sourceIdentity());
        assertEquals("source", fork.carriedKeys().get("aws:SourceIdentity"));
        CallerArns cleared = upstream.withSourceIdentity(null);
        assertNull(cleared.sourceIdentity());
        assertEquals(Map.of("aws:CalledViaFirst", "example.amazonaws.com"), cleared.carriedKeys());
        assertEquals("replacement", upstream.withSourceIdentity("replacement").carriedKeys().get("aws:SourceIdentity"));
        Map<String, String> mutable = new LinkedHashMap<>(KEYS);
        CallerArns copied = caller().withCarriedKeys(mutable);
        mutable.clear();
        assertEquals(KEYS, copied.carriedKeys());
        assertThrows(UnsupportedOperationException.class, () -> copied.carriedKeys().clear());
    }

    @Test
    void sessionResolutionRetainsBothStoredRepresentationsOfSourceIdentityAndAllCarriedKeys() {
        InMemoryStorage<String, SessionCredential> sessions = new InMemoryStorage<>();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), sessions,
                new RegionResolver("us-east-1", "000000000000"), false, Clock.fixed(ISSUED, ZoneOffset.UTC));
        IamRole role = service.createRole("example", "/", "{\"Statement\":[]}", null, 3600, null);
        service.registerSession("ASIASOURCE", "secret", "token", role.getArn(), ISSUED.plusSeconds(900), null,
                "000000000000");
        SessionCredential stored = sessions.get("ASIASOURCE").orElseThrow();
        stored.setCarriedKeys(KEYS);
        CallerArns fromMap = service.resolveCallerArns("ASIASOURCE").orElseThrow();
        assertEquals(KEYS, fromMap.carriedKeys());
        assertEquals("source", fromMap.sourceIdentity());
        stored.setSourceIdentity("legacy");
        CallerArns fromLegacy = service.resolveCallerArns("ASIASOURCE").orElseThrow();
        assertEquals("legacy", fromLegacy.sourceIdentity());
        assertEquals("legacy", fromLegacy.carriedKeys().get("aws:SourceIdentity"));
        assertEquals("example.amazonaws.com", fromLegacy.carriedKeys().get("aws:CalledViaFirst"));
    }

    @Test
    void carriedKeysCannotReplaceVerifiedCognitoFacts() {
        CallerArns caller = caller().withCarriedKeys(Map.of("cognito-identity.amazonaws.com:aud", "spoofed"))
                .withVerifiedIdentityContext(new VerifiedIdentityContext(Map.of("aud", List.of("verified"))));
        Map<String, List<String>> context = new LinkedHashMap<>();
        caller.putPrincipalKeys(context);
        assertEquals(List.of("verified"), context.get("cognito-identity.amazonaws.com:aud"));
        CallerArns absent = caller.withVerifiedIdentityContext(new VerifiedIdentityContext(Map.of()));
        context.clear();
        absent.putPrincipalKeys(context);
        assertFalse(context.containsKey("cognito-identity.amazonaws.com:aud"));
    }

    private static CallerArns caller() {
        return new CallerArns(SESSION, ROLE, CallerArns.TYPE_ASSUMED_ROLE, "role:session", null, false);
    }
}
