package io.floci.aws.services.ssooidc;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssooidc.model.Assertion;
import io.floci.aws.services.ssooidc.model.AuthorizationCode;
import io.floci.aws.services.ssooidc.model.DeviceAuthorization;
import io.floci.aws.services.ssooidc.model.RegisteredClient;
import io.floci.aws.services.ssooidc.model.TokenSession;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SsoOidcServiceTest {
    private static final String USER = "11111111-1111-1111-1111-111111111111";
    /** An assertion with no {@code jti}. */
    private static final Assertion ASSERTION = new Assertion(USER, null, Long.MAX_VALUE);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IdentityStoreService identityStore = mock(IdentityStoreService.class);
    private final SsoAdminService ssoAdmin = mock(SsoAdminService.class);
    private final InMemoryStorage<String, Long> exchangedAssertions = new InMemoryStorage<>();
    private SsoOidcService service;

    @BeforeEach
    void setUp() {
        service = new SsoOidcService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), exchangedAssertions, identityStore, ssoAdmin, "http://localhost:4566/");
    }

    @Test
    void registerClientPersistsAwsOidcMetadata() {
        ObjectNode request = mapper.createObjectNode();
        request.put("clientName", "Floci CLI");
        request.put("clientType", "public");
        request.putArray("scopes").add("sso:account:access");
        request.putArray("redirectUris").add("http://127.0.0.1:8400/callback");
        request.putArray("grantTypes")
                .add("authorization_code")
                .add("refresh_token");

        RegisteredClient client = service.registerClient(request);

        assertNotNull(client.clientId());
        assertEquals(32, client.clientId().length());
        assertNotNull(client.clientSecret());
        assertEquals(64, client.clientSecret().length());
        assertTrue(client.clientSecretExpiresAt() > client.clientIdIssuedAt());
        assertEquals(client, service.requireClient(client.clientId()));
        assertEquals("http://localhost:4566/authorize", service.authorizationEndpoint());
        assertEquals("http://localhost:4566/token", service.tokenEndpoint());
    }

    @Test
    void startDeviceAuthorizationValidatesCredentialsAndPersistsChallenge() {
        ObjectNode register = mapper.createObjectNode();
        register.put("clientName", "Device Client");
        register.put("clientType", "public");
        register.putArray("grantTypes").add("urn:ietf:params:oauth:grant-type:device_code");
        RegisteredClient client = service.registerClient(register);

        ObjectNode request = mapper.createObjectNode();
        request.put("clientId", client.clientId());
        request.put("clientSecret", client.clientSecret());
        request.put("startUrl", "https://example.awsapps.com/start");
        DeviceAuthorization authorization = service.startDeviceAuthorization(request);

        assertEquals(client.clientId(), authorization.clientId());
        assertEquals(64, authorization.deviceCode().length());
        assertTrue(authorization.userCode().matches("[0-9A-F]{4}-[0-9A-F]{4}"));
        assertEquals(authorization, service.requireDeviceAuthorization(authorization.deviceCode()));
        assertEquals("http://localhost:4566/device", service.verificationUri());
        assertTrue(service.verificationUriComplete(authorization).endsWith("user_code=" + authorization.userCode()));

        ObjectNode wrongSecret = request.deepCopy().put("clientSecret", "wrong");
        assertOidcError("invalid_client", () -> service.startDeviceAuthorization(wrongSecret));
    }

    @Test
    void createTokenSupportsDeviceAndRefreshGrants() {
        ObjectNode register = mapper.createObjectNode();
        register.put("clientName", "Token Client");
        register.put("clientType", "public");
        register.putArray("grantTypes")
                .add("urn:ietf:params:oauth:grant-type:device_code")
                .add("refresh_token");
        RegisteredClient client = service.registerClient(register);
        ObjectNode start = mapper.createObjectNode();
        start.put("clientId", client.clientId());
        start.put("clientSecret", client.clientSecret());
        start.put("startUrl", "https://example.awsapps.com/start");
        DeviceAuthorization authorization = service.startDeviceAuthorization(start);

        ObjectNode token = mapper.createObjectNode();
        token.put("clientId", client.clientId());
        token.put("clientSecret", client.clientSecret());
        token.put("grantType", "urn:ietf:params:oauth:grant-type:device_code");
        token.put("deviceCode", authorization.deviceCode());
        assertOidcError("authorization_pending", () -> service.createToken(token));
        assertOidcError("slow_down", () -> service.createToken(token));

        DeviceAuthorization approvedAuthorization = service.startDeviceAuthorization(start);
        service.authorizeDevice(approvedAuthorization.userCode(), "11111111-1111-1111-1111-111111111111");
        token.put("deviceCode", approvedAuthorization.deviceCode());
        TokenSession session = service.createToken(token);
        assertEquals("Token Client", client.clientName());
        assertEquals(64, session.accessToken().length());
        assertEquals(64, session.refreshToken().length());

        ObjectNode refresh = mapper.createObjectNode();
        refresh.put("clientId", client.clientId());
        refresh.put("clientSecret", client.clientSecret());
        refresh.put("grantType", "refresh_token");
        refresh.put("refreshToken", session.refreshToken());
        assertEquals(client.clientId(), service.createToken(refresh).clientId());
    }

    @Test
    void createTokenSupportsAuthorizationCodePkce() {
        ObjectNode register = mapper.createObjectNode();
        register.put("clientName", "PKCE Client");
        register.put("clientType", "public");
        register.putArray("grantTypes").add("authorization_code");
        register.putArray("redirectUris").add("http://127.0.0.1:8400/callback");
        RegisteredClient client = service.registerClient(register);
        String verifier = "01234567890123456789012345678901234567890123456789";
        String challenge = Base64Url.encode(Digests.sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        AuthorizationCode code = service.createAuthorizationCode(client.clientId(),
                "http://127.0.0.1:8400/callback", challenge);

        ObjectNode token = mapper.createObjectNode();
        token.put("clientId", client.clientId());
        token.put("clientSecret", client.clientSecret());
        token.put("grantType", "authorization_code");
        token.put("code", code.code());
        token.put("codeVerifier", verifier);
        token.put("redirectUri", "http://127.0.0.1:8400/callback");
        assertEquals(client.clientId(), service.createToken(token).clientId());
        assertOidcError("invalid_grant", () -> service.createToken(token));
    }

    @Test
    void aUserWhoLostAccessGetsNoTokenAndUsesNoneTheyHave() {
        ObjectNode register = mapper.createObjectNode().put("clientName", "Lost").put("clientType", "public");
        register.putArray("redirectUris").add("http://127.0.0.1:8400/callback");
        RegisteredClient client = service.registerClient(register);
        ObjectNode start = mapper.createObjectNode().put("clientId", client.clientId())
                .put("clientSecret", client.clientSecret()).put("startUrl", "https://example.awsapps.com/start");
        String verifier = "01234567890123456789012345678901234567890123456789";
        String challenge = Base64Url.encode(Digests.sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        ObjectNode device = tokenRequest(client, "urn:ietf:params:oauth:grant-type:device_code")
                .put("deviceCode", approvedDevice(start));
        ObjectNode code = tokenRequest(client, "authorization_code").put("codeVerifier", verifier)
                .put("redirectUri", "http://127.0.0.1:8400/callback")
                .put("code", authorizationCode(client, challenge).code());
        TokenSession session = service.createToken(tokenRequest(client, "urn:ietf:params:oauth:grant-type:device_code")
                .put("deviceCode", approvedDevice(start)));
        String context = service.issueIdentityContext(session);
        String waiting = service.startDeviceAuthorization(start).userCode();
        assertTrue(service.issued(context));

        when(identityStore.lostAccess(USER)).thenReturn(true);

        assertOidcError("invalid_grant", () -> service.requireAccessToken(session.accessToken()));
        assertFalse(service.issued(context));
        assertOidcError("invalid_grant", () -> service.createToken(device));
        assertOidcError("invalid_grant", () -> service.createToken(code));
        assertOidcError("invalid_grant", () -> service.createToken(tokenRequest(client, "refresh_token")
                .put("refreshToken", session.refreshToken())));
        assertOidcError("access_denied", () -> service.authorizeDevice(waiting, USER));
        assertOidcError("access_denied", () -> authorizationCode(client, challenge));
    }

    private String approvedDevice(ObjectNode start) {
        DeviceAuthorization authorization = service.startDeviceAuthorization(start);
        service.authorizeDevice(authorization.userCode(), USER);
        return authorization.deviceCode();
    }

    private AuthorizationCode authorizationCode(RegisteredClient client, String challenge) {
        return service.createAuthorizationCodeForPrincipal(client.clientId(), "http://127.0.0.1:8400/callback",
                challenge, client.redirectUris(), USER);
    }

    private ObjectNode tokenRequest(RegisteredClient client, String grantType) {
        return mapper.createObjectNode().put("clientId", client.clientId())
                .put("clientSecret", client.clientSecret()).put("grantType", grantType);
    }

    @Test
    void createIamTokenSupportsRefreshJwtBearerAndTokenExchangeBranches() {
        String sourceApplication = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-1111111111111111";
        String targetApplication = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-2222222222222222";
        TokenSession source = service.issueIamToken(sourceApplication, List.of("api:read"), true);

        ObjectNode refresh = mapper.createObjectNode();
        refresh.put("grantType", "refresh_token");
        refresh.put("refreshToken", source.refreshToken());
        assertOidcError("invalid_scope",
                () -> service.createIamToken(refresh, sourceApplication, List.of("api:write"), null));
        assertEquals(sourceApplication,
                service.createIamToken(refresh, sourceApplication, List.of("api:read"), null).clientId());

        ObjectNode jwt = mapper.createObjectNode();
        jwt.put("grantType", "urn:ietf:params:oauth:grant-type:jwt-bearer");
        jwt.put("assertion", "header.payload.signature");
        when(ssoAdmin.mayUseApplication(targetApplication, USER)).thenReturn(true);
        assertEquals(targetApplication,
                service.createIamToken(jwt, targetApplication, List.of("openid"), ASSERTION).clientId());

        ObjectNode exchange = mapper.createObjectNode();
        exchange.put("grantType", "urn:ietf:params:oauth:grant-type:token-exchange");
        exchange.put("subjectToken", source.accessToken());
        exchange.put("subjectTokenType", "urn:ietf:params:oauth:token-type:access_token");
        exchange.put("requestedTokenType", "urn:ietf:params:oauth:token-type:access_token");
        TokenSession exchanged = service.createIamToken(exchange, targetApplication, List.of("openid"), null);
        assertEquals(targetApplication, exchanged.clientId());
        assertNull(exchanged.refreshToken());

        assertOidcError("invalid_grant",
                () -> service.createIamToken(exchange, sourceApplication, List.of("openid"), null));
    }

    @Test
    void anApplicationsTokensGoToTheUsersWhoMayUseIt() {
        String source = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-1111111111111111";
        String target = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-2222222222222222";
        ObjectNode jwt = mapper.createObjectNode().put("grantType", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .put("assertion", "header.payload.signature");
        assertOidcError("access_denied", () -> service.createIamToken(jwt, source, List.of("openid"), ASSERTION));
        assertOidcError("access_denied",
                () -> service.createIamToken(applicationCode(source), source, List.of(), null));

        when(ssoAdmin.mayUseApplication(source, USER)).thenReturn(true);
        TokenSession session = service.createIamToken(jwt, source, List.of("openid"), ASSERTION);
        assertEquals(USER, session.principalId());
        assertEquals(USER, service.createIamToken(applicationCode(source), source, List.of(), null).principalId());

        ObjectNode exchange = mapper.createObjectNode()
                .put("grantType", "urn:ietf:params:oauth:grant-type:token-exchange")
                .put("subjectToken", session.accessToken())
                .put("subjectTokenType", "urn:ietf:params:oauth:token-type:access_token");
        assertOidcError("access_denied", () -> service.createIamToken(exchange, target, List.of("openid"), null));
        when(ssoAdmin.mayUseApplication(target, USER)).thenReturn(true);
        assertEquals(USER, service.createIamToken(exchange, target, List.of("openid"), null).principalId());

        when(ssoAdmin.mayUseApplication(source, USER)).thenReturn(false);
        ObjectNode refresh = mapper.createObjectNode().put("grantType", "refresh_token")
                .put("refreshToken", session.refreshToken());
        assertOidcError("access_denied", () -> service.createIamToken(refresh, source, List.of("openid"), null));
    }

    @Test
    void anAssertionWithAnIdIsExchangedOnce() {
        String application = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-1111111111111111";
        String other = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-2222222222222222";
        ObjectNode jwt = mapper.createObjectNode().put("grantType", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .put("assertion", "header.payload.signature");
        long now = System.currentTimeMillis() / 1000L;
        Assertion first = new Assertion(USER, "issuer 1", now + 600);
        exchangedAssertions.put("just expired", now - 60);
        exchangedAssertions.put("long expired", now - 7200);

        assertOidcError("access_denied", () -> service.createIamToken(jwt, application, List.of(), first));
        when(ssoAdmin.mayUseApplication(application, USER)).thenReturn(true);
        when(ssoAdmin.mayUseApplication(other, USER)).thenReturn(true);
        assertEquals(USER, service.createIamToken(jwt, application, List.of(), first).principalId());

        assertOidcError("invalid_grant", () -> service.createIamToken(jwt, application, List.of(), first));
        assertOidcError("invalid_grant", () -> service.createIamToken(jwt, other, List.of(), first));
        assertEquals(Set.of("issuer 1", "just expired"), exchangedAssertions.keys());
        service.createIamToken(jwt, application, List.of(), new Assertion(USER, "issuer 2", now + 600));
        service.createIamToken(jwt, application, List.of(), ASSERTION);
        service.createIamToken(jwt, application, List.of(), ASSERTION);
    }

    private ObjectNode applicationCode(String application) {
        String verifier = "01234567890123456789012345678901234567890123456789";
        String callback = "http://127.0.0.1:8400/callback";
        String challenge = Base64Url.encode(Digests.sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        return mapper.createObjectNode().put("grantType", "authorization_code").put("codeVerifier", verifier)
                .put("redirectUri", callback)
                .put("code", service.createAuthorizationCodeForPrincipal(application, callback, challenge,
                        List.of(callback), USER).code());
    }

    @Test
    void anIdentityContextIsKnownForAsLongAsTheTokenItCameWith() {
        String application = "arn:aws:sso::123456789012:application/ssoins-7223b02a5d9f7c8e/apl-1111111111111111";
        TokenSession valid = service.issueIamToken(application, List.of("openid"), false);
        TokenSession expired = new TokenSession(
                valid.accessToken(), null, application, valid.scopes(), 1L, 0L, null);

        assertTrue(service.issued(service.issueIdentityContext(valid)));
        assertFalse(service.issued(service.issueIdentityContext(expired)));
        assertFalse(service.issued(valid.accessToken()));
        assertFalse(service.issued("another"));
    }

    @Test
    void registerClientValidatesPublicClientAndGrantType() {
        ObjectNode confidential = mapper.createObjectNode();
        confidential.put("clientName", "Bad Client");
        confidential.put("clientType", "confidential");
        assertOidcError("invalid_client_metadata", () -> service.registerClient(confidential));

        ObjectNode unsupportedGrant = mapper.createObjectNode();
        unsupportedGrant.put("clientName", "Bad Grant");
        unsupportedGrant.put("clientType", "public");
        unsupportedGrant.putArray("grantTypes").add("client_credentials");
        assertOidcError("unsupported_grant_type", () -> service.registerClient(unsupportedGrant));
    }

    @Test
    void registerClientValidatesRequestShapes() {
        ObjectNode missingName = mapper.createObjectNode().put("clientType", "public");
        assertOidcError("invalid_request", () -> service.registerClient(missingName));

        ObjectNode badScopes = mapper.createObjectNode();
        badScopes.put("clientName", "Bad Scope");
        badScopes.put("clientType", "public");
        badScopes.put("scopes", "not-an-array");
        assertOidcError("invalid_request", () -> service.registerClient(badScopes));

        ObjectNode badArn = mapper.createObjectNode();
        badArn.put("clientName", "Bad ARN");
        badArn.put("clientType", "public");
        badArn.put("entitledApplicationArn", "not-an-arn");
        assertOidcError("invalid_client_metadata", () -> service.registerClient(badArn));
    }

    private static void assertOidcError(String code, Runnable action) {
        SsoOidcException error = assertThrows(SsoOidcException.class, action::run);
        assertEquals(code, error.error());
    }
}
