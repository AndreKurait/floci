package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognitoidentity.CognitoIdentityCredentials;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityTokens;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        CognitoIdentityService identities = new CognitoIdentityService(factory, new RegionResolver(region, owner));
        CognitoIdentityTokens tokens = new CognitoIdentityTokens(
                factory, mapper, new WebIdentityTokenVerifier(mapper), identities);
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("public_tagged");
        spec.setDeveloperProviderName(developer);
        spec.setAllowClassicFlow(true);
        IdentityPool pool = identities.createIdentityPool(spec, region);
        CognitoIdentityService.DeveloperOpenIdToken issued = identities.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of(developer, "user"), Map.of("environment", "test"), 900L, region);
        String roleArn = "arn:aws:iam::" + owner + ":role/tagged";
        String trust = "{\"Statement\":{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Federated\":\"cognito-identity.amazonaws.com\"},"
                + "\"Action\":[\"sts:AssumeRoleWithWebIdentity\",\"sts:TagSession\"]}}";
        IamRole role = new IamRole("AROATAGGED", "tagged", "/", roleArn, trust);
        roles.putAllAtomicallyForAccount(owner, Map.of("tagged", role));
        CognitoIdentityCredentials credentials = new CognitoIdentityCredentials(identities, tokens, iam,
                new WebIdentityTrustPolicyEvaluator(mapper), mapper);

        CognitoIdentityCredentials.Credentials issuedSession = credentials.assumeRole(
                issued.token(), roleArn, "tagged", 900, null, 0, Map.of());
        List<SessionCredential> owned = sessions.scanForAccount(owner, value -> true);
        assertEquals(1, owned.size());
        SessionCredential stored = owned.getFirst();
        assertEquals(issuedSession.accessKeyId(), stored.getAccessKeyId());
        assertEquals(Map.of("environment", "test"), stored.getSessionTags());
        assertEquals(pool.getIdentityPoolId(), stored.getCognitoIdentityClaims().get("aud").getFirst());
        assertTrue(sessions.scanForAccount(caller, value -> true).isEmpty());

        pool.setRoles(Map.of("authenticated", roleArn));
        CognitoIdentityCredentials.Credentials enhanced = credentials.enhanced(issued.identityId(),
                Map.of("cognito-identity.amazonaws.com", issued.token()), null, region);
        List<SessionCredential> afterEnhanced = sessions.scanForAccount(owner, value -> true);
        assertEquals(2, afterEnhanced.size());
        SessionCredential enhancedStored = afterEnhanced.stream()
                .filter(session -> session.getAccessKeyId().equals(enhanced.accessKeyId())).findFirst().orElseThrow();
        assertEquals(Map.of("environment", "test"), enhancedStored.getSessionTags());
        assertEquals(pool.getIdentityPoolId(), enhancedStored.getCognitoIdentityClaims().get("aud").getFirst());
        assertTrue(sessions.scanForAccount(caller, value -> true).isEmpty());
    }
}
