package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.OidcIssuerKeyLookup;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The session that signs AssumeRole or AssumeRoot, up to the moment the new session is registered. */
class StsCallerSessionEndTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MEMBER = "222233334444";
    private static final String CALLER = "ASIACALLERSESSION001";
    private static final String CALLER_TOKEN = "caller-token";
    private static final String TASK_POLICY = "arn:aws:iam::aws:policy/root-task/IAMAuditRootUserCredentials";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},
            "Action":["sts:AssumeRole","sts:TagSession","sts:SetSourceIdentity"]}%s]}""";

    /** What the operations read of the calling session, one after the other. */
    private enum CallerRead {
        SOURCE_IDENTITY, TRANSITIVE_TAGS, TARGET_ROLE, ORGANIZATION
    }

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-31T10:00:00Z"));
    private final InMemoryStorage<String, SessionCredential> sessions = new InMemoryStorage<>();
    private final RegionResolver regions = new RegionResolver("us-east-1", ACCOUNT);
    private final IamService iam = spy(new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            sessions, regions, false, clock));
    private final CentralRootAccess centralRootAccess = mock(CentralRootAccess.class);
    private final WebIdentityTokenIssuer tokens = mock(WebIdentityTokenIssuer.class);

    private IamRole callerRole;

    @BeforeEach
    void aSessionThatLivesFifteenMinutes() {
        iam.seedAwsManagedPolicies();
        callerRole = iam.createRole("caller", "/", TRUST.formatted("Allow", ACCOUNT, ""), null, 3600, null);
        iam.registerAssumeRoleSession(CALLER, "secret", CALLER_TOKEN, callerRole.getArn(),
                clock.instant().plus(Duration.ofMinutes(15)), null, ACCOUNT, "work", callerRole.getRoleId() + ":work",
                false, null, Map.of("team", "blue"), Map.of("team", "blue"), "alice");
        when(centralRootAccess.privilegedSessionOrganization(ACCOUNT)).thenReturn(organization());
    }

    /** The role trusts its account and denies the caller's role: it lets the account's root in, not the caller. */
    @ParameterizedTest
    @CsvSource({"SOURCE_IDENTITY,true", "TRANSITIVE_TAGS,true", "TARGET_ROLE,true",
            "SOURCE_IDENTITY,false", "TRANSITIVE_TAGS,false", "TARGET_ROLE,false"})
    void assumeRoleOpensNoSessionForACallerWhoseSessionEndsMeanwhile(CallerRead read, boolean enforced) {
        String deniesTheCaller = ",{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"" + callerRole.getArn()
                + "\"},\"Action\":\"sts:AssumeRole\"}";
        IamRole target = iam.createRole("target", "/", TRUST.formatted("Allow", ACCOUNT, deniesTheCaller), null, 3600,
                null);
        endsAt(read);

        assertExpired(assumeRole(target, CALLER, enforced));
    }

    @ParameterizedTest
    @CsvSource({"ORGANIZATION,true", "SOURCE_IDENTITY,true", "ORGANIZATION,false", "SOURCE_IDENTITY,false"})
    void assumeRootOpensNoSessionForACallerWhoseSessionEndsMeanwhile(CallerRead read, boolean enforced) {
        endsAt(read);

        assertExpired(assumeRoot(enforced));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallerWhoseSessionLivesPassesItsSourceIdentityAndTagsOn(boolean enforced) {
        IamRole target = iam.createRole("target", "/", TRUST.formatted("Allow", callerRole.getArn(), ""), null, 3600,
                null);

        Response assumed = assumeRole(target, CALLER, enforced);

        assertEquals(200, assumed.getStatus(), String.valueOf(assumed.getEntity()));
        SessionCredential opened = openedSessions().getFirst();
        assertEquals("alice", opened.getSourceIdentity());
        assertEquals(Map.of("team", "blue"), opened.getTransitiveSessionTags());

        Response root = assumeRoot(enforced);

        assertEquals(200, root.getStatus(), String.valueOf(root.getEntity()));
        assertTrue(String.valueOf(root.getEntity()).contains("<SourceIdentity>alice</SourceIdentity>"),
                String.valueOf(root.getEntity()));
    }

    /** The token would name the account's root as its subject, which another service may trust with more. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void noWebIdentityTokenIsIssuedToACallerWhoseSessionEndsMeanwhile(boolean enforced) {
        iam.enableOutboundWebIdentityFederation();
        doAnswer(call -> {
            clock.advance(Duration.ofMinutes(16));
            return call.callRealMethod();
        }).when(iam).resolvePrincipalArn(any());
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Audience.member.1", "https://api.example.com");
        params.putSingle("SigningAlgorithm", "RS256");

        assertExpired(handler(CALLER, enforced).handle("GetWebIdentityToken", params));

        verifyNoInteractions(tokens);
    }

    /** A session with two keys whose value is not known opens sessions that are stored in the same form. */
    @Test
    void whatIsNotKnownOfTheCallerIsNotKnownOfTheSessionsItOpens() {
        IamRole target = iam.createRole("target", "/", TRUST.formatted("Allow", callerRole.getArn(), ""), null, 3600,
                null);
        doReturn(Optional.of(new PrincipalOrganization.OrganizationContext("o-example", Map.of(), null)))
                .when(iam).organizationContextOf(any());
        iam.recordUnknownKeys(CALLER, List.of("aws:SourceIdentity", IamConditionContextResolver.ORIGIN_IDENTITY_KEYS));
        Map<String, String> stored = sessions.get(CALLER).orElseThrow().getCarriedKeys();
        assertEquals("aws:*", stored.get(IamPolicyEvaluator.UNKNOWN_KEYS));

        for (Response opened : List.of(assumeRole(target, CALLER, true), assumeRoot(true))) {
            assertEquals(200, opened.getStatus(), String.valueOf(opened.getEntity()));
        }

        assertEquals(List.of(stored, stored),
                openedSessions().stream().map(SessionCredential::getCarriedKeys).toList());
    }

    /** Enforcement lets no temporary key in that names no session, so there one was a session's until just now. */
    @ParameterizedTest
    @CsvSource({"false,200", "true,403"})
    void aTemporaryKeyThatNamesNoSessionIsServedWithoutEnforcementAlone(boolean enforced, int status) {
        IamRole target = iam.createRole("target", "/", TRUST.formatted("Allow", ACCOUNT, ""), null, 3600, null);

        Response response = assumeRole(target, "ASIANOBODYSSESSION01", enforced);

        assertEquals(status, response.getStatus(), String.valueOf(response.getEntity()));
        assertEquals(enforced ? 0 : 1, openedSessions().size());
    }

    /** Lets the caller's session run out right before {@code read} is answered. */
    private void endsAt(CallerRead read) {
        Answer<Object> afterItsEnd = call -> {
            clock.advance(Duration.ofMinutes(16));
            return call.callRealMethod();
        };
        switch (read) {
            case SOURCE_IDENTITY -> doAnswer(afterItsEnd).when(iam).findSourceIdentity(any(), any());
            case TRANSITIVE_TAGS -> doAnswer(afterItsEnd).when(iam).callerTransitiveSessionTags(any());
            case TARGET_ROLE -> doAnswer(afterItsEnd).when(iam).findRole(any(), any());
            case ORGANIZATION -> when(centralRootAccess.privilegedSessionOrganization(ACCOUNT)).thenAnswer(call -> {
                clock.advance(Duration.ofMinutes(16));
                return organization();
            });
        }
    }

    private void assertExpired(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(403, response.getStatus(), body);
        assertTrue(body.contains("<Code>ExpiredTokenException</Code>"), body);
        assertEquals(List.of(), openedSessions());
    }

    private List<SessionCredential> openedSessions() {
        return sessions.scan(accessKeyId -> !CALLER.equals(accessKeyId));
    }

    private Response assumeRole(IamRole role, String accessKeyId, boolean enforced) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("RoleSessionName", "chained");
        return handler(accessKeyId, enforced).handle("AssumeRole", params);
    }

    private Response assumeRoot(boolean enforced) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("TargetPrincipal", MEMBER);
        params.putSingle("TaskPolicyArn.arn", TASK_POLICY);
        return handler(CALLER, enforced).handle("AssumeRoot", params);
    }

    private static RootAccessOrganization.Membership organization() {
        return new RootAccessOrganization.Membership("o-example", ACCOUNT, true, true, Set.of(),
                Set.of(ACCOUNT, MEMBER));
    }

    private StsQueryHandler handler(String accessKeyId, boolean enforced) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(enforced);
        // The caller's own policies allow what the trust policy does: the trust policy decides these cases.
        StsSessionTagAuthorizer ownPolicies = mock(StsSessionTagAuthorizer.class);
        when(ownPolicies.allows(any(), any(), any(), any(), any())).thenReturn(true);
        when(ownPolicies.allowsSourceIdentity(any(), any(), any(), any(), any())).thenReturn(true);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        StsQueryHandler handler = new StsQueryHandler(iam, new AccountResolver(ACCOUNT), regions, config,
                new AssumeRolePolicyEvaluator(mapper, new IamPolicyEvaluator(mapper)),
                mock(WebIdentityTrustPolicyEvaluator.class), mock(WebIdentityTokenVerifier.class),
                mock(OidcIssuerKeyLookup.class), mock(JwtSignatureVerifier.class), mock(SAMLProviderService.class),
                mock(SAMLTrustPolicyEvaluator.class), mock(DelegationRequestService.class), centralRootAccess,
                tokens, new RequestContext(), mock(CurrentVertxRequest.class), ownPolicies,
                mock(IdentityContexts.class), clock);
        handler.headers = mock(HttpHeaders.class);
        when(handler.headers.getHeaderString("Authorization")).thenReturn("AWS4-HMAC-SHA256 Credential=" + accessKeyId
                + "/20261231/us-east-1/sts/aws4_request, SignedHeaders=host, Signature=unused-in-unit-test");
        when(handler.headers.getHeaderString("X-Amz-Security-Token")).thenReturn(CALLER_TOKEN);
        return handler;
    }
}
