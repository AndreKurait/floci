package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.VerifiedIdentityContext;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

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

    @ParameterizedTest
    @CsvSource({"000000000000,o-one,o-one,true", "000000000000,,,true", "111111111111,o-one,o-one,true",
            "111111111111,o-one,o-two,false", "111111111111,o-one,,false", "111111111111,,,false"})
    void unknownKeysAreReadOneByOneAndPassedOnWithoutTheTagsAndTheOriginIdentityInsideItsBoundary(
            String roleAccount, String callersOrganization, String rolesOrganization, boolean insideTheBoundary) {
        IamService service = spy(new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", "000000000000"), false,
                Clock.fixed(ISSUED, ZoneOffset.UTC)));
        doReturn(organization(rolesOrganization)).when(service).organizationContextOf(roleAccount);
        doReturn(organization(callersOrganization)).when(service).organizationContextOf("000000000000");
        for (String session : List.of("ASIACALLER", "ASIACHAINED", "ASIATAGSONLY", "ASIAOFTAGSONLY")) {
            service.registerSession(session, ROLE, ISSUED.plusSeconds(3600));
        }

        service.recordUnknownKeys("ASIACALLER", List.of("aws:PrincipalTag/x509Subject/*",
                IamConditionContextResolver.ORIGIN_IDENTITY_KEYS, "aws:SourceIdentity"));
        service.passUnknownKeys(service.unknownKeys("ASIACALLER"), "000000000000", "ASIACHAINED", roleAccount);
        assertTrue(service.hasUnknownSourceIdentity("ASIACHAINED"));
        assertEquals(insideTheBoundary
                        ? List.of("aws:SourceIdentity", IamConditionContextResolver.ORIGIN_IDENTITY_KEYS)
                        : List.of("aws:SourceIdentity"), unknownKeys(service, "ASIACHAINED"));

        service.recordUnknownKeys("ASIATAGSONLY", List.of("aws:PrincipalTag/x509Subject/*"));
        service.passUnknownKeys(service.unknownKeys("ASIATAGSONLY"), "000000000000", "ASIAOFTAGSONLY", roleAccount);
        assertFalse(service.hasUnknownSourceIdentity("ASIATAGSONLY"));
        assertEquals(List.of("aws:PrincipalTag/x509Subject/*"), unknownKeys(service, "ASIATAGSONLY"));
        assertNull(unknownKeys(service, "ASIAOFTAGSONLY"));
    }

    /**
     * An earlier version puts each member of a session's carried keys into the request as one value. It is to refuse
     * what depends on any of the session's unknown keys, so that going back to it lets nothing through, and it may
     * refuse more. This version reads the keys themselves, and one whose value is known is decided by its value.
     */
    @ParameterizedTest
    @ValueSource(strings = {"aws:SourceIdentity", "aws:OriginIdentity/Subject", "aws:PrincipalTag/x509Subject/CN"})
    void severalUnknownKeysAreUnknownToAnEarlierVersionToo(String key) {
        InMemoryStorage<String, SessionCredential> sessions = new InMemoryStorage<>();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), sessions,
                new RegionResolver("us-east-1", "000000000000"), false, Clock.fixed(ISSUED, ZoneOffset.UTC));
        service.registerSession("ASIACALLER", ROLE, ISSUED.plusSeconds(3600));
        service.recordUnknownKeys("ASIACALLER", List.of("aws:PrincipalTag/x509Subject/*",
                IamConditionContextResolver.ORIGIN_IDENTITY_KEYS, "aws:SourceIdentity"));
        service.registerSession("ASIACHAINED", ROLE, ISSUED.plusSeconds(3600));
        service.passUnknownKeys(service.unknownKeys("ASIACALLER"), "000000000000", "ASIACHAINED", "000000000000");
        boolean passedOn = !key.startsWith("aws:PrincipalTag/");

        for (String session : passedOn ? List.of("ASIACALLER", "ASIACHAINED") : List.of("ASIACALLER")) {
            Map<String, List<String>> earlier = new LinkedHashMap<>();
            sessions.get(session).orElseThrow().getCarriedKeys()
                    .forEach((name, value) -> earlier.put(name, List.of(value)));
            Map<String, List<String>> now = new LinkedHashMap<>();
            service.resolveCallerArns(session).orElseThrow().putPrincipalKeys(now);

            for (Map<String, List<String>> request : List.of(earlier, now)) {
                assertEquals(Decision.DENY, decide(request, "Deny", "StringEquals", key), key + request);
                assertEquals(Decision.DENY, decide(request, "Allow", "StringNotEquals", key), key + request);
            }
            assertEquals(Decision.ALLOW, decide(now, "Allow", "StringNotEquals", "aws:PrincipalOrgID"));
            assertEquals(Set.of(IamPolicyEvaluator.UNKNOWN_KEYS), now.keySet().stream()
                    .filter(name -> name.startsWith(IamPolicyEvaluator.UNKNOWN_KEYS)).collect(Collectors.toSet()));
        }
    }

    /** What a policy that allows everything and one statement on {@code key} decide; that one alone when it allows. */
    private static Decision decide(Map<String, List<String>> request, String effect, String operator, String key) {
        String conditional = """
                {"Effect":"%s","Action":"*","Resource":"*","Condition":{"%s":{"%s":"alice"}}}"""
                .formatted(effect, operator, key);
        String statements = "Deny".equals(effect)
                ? "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}," + conditional : conditional;
        return new IamPolicyEvaluator(JacksonConfig.jsonMapper()).evaluate(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}")), List.of(), "s3:GetObject",
                "arn:aws:s3:::bucket/key", request);
    }

    @Test
    void aSessionThatRunsOutWhileItAssumesARoleStillPassesItsUnknownKeysOn() {
        MutableClock clock = new MutableClock();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, clock);
        List<String> keys = List.of("aws:SourceIdentity", IamConditionContextResolver.ORIGIN_IDENTITY_KEYS);
        service.registerSession("ASIACALLER", ROLE, clock.instant().plusSeconds(900));
        service.recordUnknownKeys("ASIACALLER", keys);

        clock.advance(Duration.ofSeconds(901));

        assertTrue(service.hasUnknownSourceIdentity("ASIACALLER"));
        service.registerSession("ASIACHAINED", ROLE, clock.instant().plusSeconds(900));
        service.passUnknownKeys(service.unknownKeys("ASIACALLER"), "000000000000", "ASIACHAINED", "000000000000");
        assertEquals(keys, unknownKeys(service, "ASIACHAINED"));
    }

    private static Optional<PrincipalOrganization.OrganizationContext> organization(String id) {
        return Optional.ofNullable(id).map(of -> new PrincipalOrganization.OrganizationContext(of, Map.of(), null));
    }

    private static List<String> unknownKeys(IamService service, String accessKeyId) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        service.resolveCallerArns(accessKeyId).orElseThrow().putPrincipalKeys(context);
        return context.get(IamPolicyEvaluator.UNKNOWN_KEYS);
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
