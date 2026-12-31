package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.FederatedLogins;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityCredentials;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityTokens;
import io.floci.aws.services.cognitoidentity.ExchangedPoolSessions;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CognitoIdentitySessionOwnershipTest {
    @Test
    void publicExchangeStoresTagsWithThePoolOwnersSessionRatherThanTheCallerAccount() {
        String owner = "123456789012";
        String caller = "999999999999";
        String region = "us-east-1";
        String developer = "login.example.test";
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AccountAwareStorageBackend<IamRole> roles = AccountAwareStorageBackend.inMemory(caller);
        AccountAwareStorageBackend<SessionCredential> sessions = AccountAwareStorageBackend.inMemory(caller);
        IamService iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), roles,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                sessions, new RegionResolver(region, caller));
        InMemoryStorageFactory factory = new InMemoryStorageFactory(owner);
        AtomicReference<CognitoIdentityCredentials> exchange = new AtomicReference<>();
        CognitoService userPools = mock(CognitoService.class);
        when(userPools.getIssuer(anyString())).thenAnswer(call -> "http://floci.test:4566/" + call.getArgument(0));
        CognitoIdentityService identities = new CognitoIdentityService(factory, new RegionResolver(region, owner),
                mapper, userPools, mock(FederatedLogins.class), new ExchangedPoolSessions(exchange::get),
                new WebIdentityTokenVerifier(mapper), Clock.systemUTC());
        CognitoIdentityTokens tokens = new CognitoIdentityTokens(mapper, new WebIdentityTokenVerifier(mapper),
                identities);
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("public_tagged");
        spec.setDeveloperProviderName(developer);
        spec.setAllowClassicFlow(true);
        IdentityPool pool = identities.createIdentityPool(spec, region);
        CognitoIdentityService.OpenIdToken issued = identities.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of(developer, "user"), Map.of("environment", "test"), 900L, region);
        String roleArn = "arn:aws:iam::" + owner + ":role/tagged";
        String trust = "{\"Statement\":{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Federated\":\"cognito-identity.amazonaws.com\"},"
                + "\"Action\":[\"sts:AssumeRoleWithWebIdentity\",\"sts:TagSession\"]}}";
        IamRole role = new IamRole("AROATAGGED", "tagged", "/", roleArn, trust);
        roles.putAllAtomicallyForAccount(owner, Map.of("tagged", role));
        CognitoIdentityCredentials credentials = new CognitoIdentityCredentials(identities, tokens, iam,
                new WebIdentityTrustPolicyEvaluator(mapper), mapper);
        exchange.set(credentials);

        CognitoIdentityCredentials.Credentials issuedSession = credentials.assumeRole(
                issued.token(), roleArn, "tagged", 900, null, List.of(), 0, Map.of(), false);
        List<SessionCredential> owned = sessions.scanForAccount(owner, value -> true);
        assertEquals(1, owned.size());
        SessionCredential stored = owned.getFirst();
        assertEquals(issuedSession.accessKeyId(), stored.getAccessKeyId());
        assertEquals(Map.of("environment", "test"), stored.getSessionTags());
        assertEquals(pool.getIdentityPoolId(), stored.getCognitoIdentityClaims().get("aud").getFirst());
        assertEquals("cognito-identity.amazonaws.com", stored.getWebIdentityProvider());
        assertTrue(sessions.scanForAccount(caller, value -> true).isEmpty());

        pool.setRoles(Map.of("authenticated", roleArn));
        IdentityPoolSessions.Session enhanced = identities.getCredentialsForIdentity(issued.identityId(),
                Map.of("cognito-identity.amazonaws.com", issued.token()), null, region).session();
        List<SessionCredential> afterEnhanced = sessions.scanForAccount(owner, value -> true);
        assertEquals(2, afterEnhanced.size());
        SessionCredential enhancedStored = afterEnhanced.stream()
                .filter(session -> session.getAccessKeyId().equals(enhanced.accessKeyId())).findFirst().orElseThrow();
        assertEquals(Map.of("environment", "test"), enhancedStored.getSessionTags());
        assertEquals(pool.getIdentityPoolId(), enhancedStored.getCognitoIdentityClaims().get("aud").getFirst());
        assertTrue(sessions.scanForAccount(caller, value -> true).isEmpty());
    }

    // Catches: a session of the enhanced flow, one stored before among them, taken for its role's own; and a session of
    // the basic flow or of an EKS pod taken for one.
    @Test
    void theSessionGetCredentialsForIdentityGaveIsKnownByItsClaimsAndName() {
        String account = "123456789012";
        AccountAwareStorageBackend<SessionCredential> sessions = AccountAwareStorageBackend.inMemory(account);
        IamService iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                sessions, new RegionResolver("us-east-1", account));
        store(sessions, account, "ASIAENHANCED", "CognitoIdentityCredentials", "sub");
        store(sessions, account, "ASIABASIC", "web", "sub");
        store(sessions, account, "ASIAPOD", "CognitoIdentityCredentials", "oidc.eks.us-east-1.amazonaws.com/id/1:sub");
        StsIdentityPoolSessions pools = new StsIdentityPoolSessions(null, null, iam, null);

        assertEquals(List.of("ASIAENHANCED"),
                Stream.of("ASIAENHANCED", "ASIABASIC", "ASIAPOD", "ASIAUNKNOWN").filter(pools::opened).toList());
    }

    // Catches: a session removed as ended taken for one no identity pool opened, which may call the pool's operations.
    @Test
    void aSessionThatHasEndedIsRefusedAndNotTakenForAnApplicationsOwn() {
        IamService iam = mock(IamService.class);
        doThrow(new AwsException("ExpiredTokenException", "expired", 403)).when(iam).refuseEndedSession("ASIAENDED");
        StsIdentityPoolSessions pools = new StsIdentityPoolSessions(null, null, iam, null);

        assertEquals("ExpiredTokenException",
                assertThrows(AwsException.class, () -> pools.opened("ASIAENDED")).getErrorCode());
    }

    private static void store(AccountAwareStorageBackend<SessionCredential> sessions, String account, String key,
                              String name, String claim) {
        SessionCredential session = new SessionCredential(key, "dummy-secret", "dummy-token",
                "arn:aws:iam::" + account + ":role/member", Instant.now().plusSeconds(3600), null, account);
        session.setRoleSessionName(name);
        session.setCognitoIdentityClaims(Map.of(claim, List.of("subject")));
        sessions.putAllAtomicallyForAccount(account, Map.of(key, session));
    }
}
