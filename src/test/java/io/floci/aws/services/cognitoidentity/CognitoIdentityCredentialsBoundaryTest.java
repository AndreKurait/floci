package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CognitoIdentityCredentialsBoundaryTest {
    private static final String ACCOUNT = "123456789012";
    private static final String FOREIGN = "999999999999";
    private static final String POOL = "us-east-1:12345678-1234-1234-1234-123456789012";
    private static final String IDENTITY = "us-east-1:aaaaaaaa-1234-1234-1234-123456789012";
    private static final String PRINCIPAL = "cognito-identity.amazonaws.com";
    private static final String DEVELOPER = "login.developer.test";
    private final ObjectMapper mapper = new ObjectMapper();
    private final IamService iam = mock(IamService.class);
    private final CognitoIdentityService identities = mock(CognitoIdentityService.class);
    private final CognitoIdentityTokens tokens = new CognitoIdentityTokens(AccountAwareStorageBackend.inMemory(ACCOUNT),
            mapper, new WebIdentityTokenVerifier(mapper));
    private final CognitoIdentityCredentials credentials = new CognitoIdentityCredentials(identities, tokens, iam,
            new WebIdentityTrustPolicyEvaluator(mapper), mapper);

    @Test
    void enhancedRefusesForeignRoleButClassicRequiresAudienceConstrainedCrossAccountTrust() {
        IdentityPool pool = pool();
        CognitoIdentity identity = identity();
        String foreignArn = "arn:aws:iam::" + FOREIGN + ":role/foreign";
        IamRole role = new IamRole("AROAEXAMPLE", "foreign", "/", foreignArn, trust(false));
        when(iam.findRole(FOREIGN, "foreign")).thenReturn(Optional.of(role));
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(identity);
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);
        pool.setRoles(Map.of("unauthenticated", foreignArn));
        assertEquals("InvalidIdentityPoolConfigurationException", assertThrows(AwsException.class,
                () -> credentials.enhanced(IDENTITY, Map.of(), null, "us-east-1")).getErrorCode());
        String token = tokens.mint(pool, identity, 600);
        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> credentials.assumeRole(token, foreignArn, "classic", 3600, null, 200, Map.of())).getErrorCode());
        role.setAssumeRolePolicyDocument(trust(true));
        CognitoIdentityCredentials.Credentials session = credentials.assumeRole(token, foreignArn, "classic", 3600,
                null, 512, Map.of());
        assertEquals("arn:aws:sts::" + FOREIGN + ":assumed-role/foreign/classic", session.assumedRoleArn());
        assertEquals(512, session.sessionToken().length());
        verify(iam).registerCognitoIdentitySession(eq(ACCOUNT), eq(session.accessKeyId()), anyString(), anyString(),
                eq(foreignArn), any(), isNull(), eq(ACCOUNT), eq("classic"), eq("AROAEXAMPLE:classic"),
                eq(Map.of("aud", List.of(POOL), "sub", List.of(IDENTITY), "amr", List.of("unauthenticated"))));
        assertTrue(credentials.recognizes("stripped-of-all-jwt-fields", foreignArn),
                "A Cognito role cannot fall through to the unrelated permissive legacy STS path");
    }

    // Catches: a role ARN of another partition than the stored role's taken for that role, which issues its session.
    @Test
    void aRoleArnOfAnotherPartitionThanTheStoredRolesGetsNoSession() {
        IdentityPool pool = pool();
        CognitoIdentity identity = identity();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/pool-role";
        String otherPartition = "arn:aws-cn:iam::" + ACCOUNT + ":role/pool-role";
        when(iam.findRole(ACCOUNT, "pool-role"))
                .thenReturn(Optional.of(new IamRole("AROAPOOL", "pool-role", "/", roleArn, trust(true))));
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(identity);
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);
        String token = tokens.mint(pool, identity, 600);

        assertThrows(AwsException.class,
                () -> credentials.assumeRole(token, otherPartition, "classic", 3600, null, 512, Map.of()));
        verify(iam, never()).registerCognitoIdentitySession(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
        assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/pool-role/classic",
                credentials.assumeRole(token, roleArn, "classic", 3600, null, 512, Map.of()).assumedRoleArn());
    }

    // Catches: a trust policy read without the keys of the request Cognito sends STS for the enhanced flow, or with
    // keys of the client's own connection, which that request does not come from.
    @Test
    void theEnhancedFlowsTrustPolicyReadsTheRequestCognitoMakes() {
        IdentityPool pool = pool();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/pool-role";
        pool.setRoles(Map.of("unauthenticated", roleArn));
        IamRole role = new IamRole("AROAPOOL", "pool-role", "/", roleArn, trust(true));
        when(iam.findRole(ACCOUNT, "pool-role")).thenReturn(Optional.of(role));
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(identity());
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);

        for (String met : List.of("{\"Bool\":{\"aws:SecureTransport\":\"true\"}}",
                "{\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}}",
                "{\"StringEquals\":{\"aws:ResourceAccount\":\"" + ACCOUNT + "\"}}",
                "{\"DateGreaterThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}}",
                "{\"NumericGreaterThan\":{\"aws:EpochTime\":\"1577836800\"}}",
                "{\"Bool\":{\"aws:ViaAWSService\":\"false\"}}",
                "{\"StringEquals\":{\"aws:FederatedProvider\":\"" + PRINCIPAL + "\"}}",
                "{\"StringEquals\":{\"aws:OriginIdentity/Issuer\":\"" + PRINCIPAL + "\"}}")) {
            role.setAssumeRolePolicyDocument(trustDenying(met));
            assertEquals("InvalidIdentityPoolConfigurationException", assertThrows(AwsException.class,
                    () -> credentials.enhanced(IDENTITY, Map.of(), null, "us-east-1"), met).getErrorCode());
        }
        for (String notMet : List.of("{\"Bool\":{\"aws:SecureTransport\":\"false\"}}",
                "{\"IpAddress\":{\"aws:SourceIp\":[\"0.0.0.0/0\",\"::/0\"]}}",
                "{\"Null\":{\"aws:PrincipalIsAWSService\":\"false\"}}",
                "{\"StringNotEquals\":{\"aws:FederatedProvider\":\"" + PRINCIPAL + "\"}}",
                "{\"StringNotEquals\":{\"aws:OriginIdentity/Issuer\":\"" + PRINCIPAL + "\"}}")) {
            role.setAssumeRolePolicyDocument(trustDenying(notMet));
            assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/pool-role/CognitoIdentityCredentials",
                    credentials.enhanced(IDENTITY, Map.of(), null, "us-east-1").assumedRoleArn());
        }
    }

    // Catches: the basic flow's trust policy read without the keys of the application's own request to STS.
    @Test
    void theBasicFlowsTrustPolicyReadsTheKeysOfTheApplicationsRequest() {
        IdentityPool pool = pool();
        CognitoIdentity identity = identity();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/pool-role";
        when(iam.findRole(ACCOUNT, "pool-role")).thenReturn(Optional.of(new IamRole("AROAPOOL", "pool-role", "/",
                roleArn, trustDenying("{\"IpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}"))));
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(identity);
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);
        String token = tokens.mint(pool, identity, 600);

        assertEquals("AccessDenied", assertThrows(AwsException.class, () -> credentials.assumeRole(token, roleArn,
                "classic", 3600, null, 0, Map.of("aws:SourceIp", List.of("192.0.2.7")))).getErrorCode());
        assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/pool-role/classic", credentials.assumeRole(token,
                roleArn, "classic", 3600, null, 0, Map.of("aws:SourceIp", List.of("198.51.100.7"))).assumedRoleArn());
    }

    @Test
    void tokenIdentitySelectsTheVerifierBeforeRoleTrust() {
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/mixed";
        IamRole role = new IamRole("AROAEXAMPLE", "mixed", "/", roleArn, trust(true));
        String external = Base64Url.encode("{\"alg\":\"RS256\"}") + "."
                + Base64Url.encode("{\"iss\":\"https://login.example.test\",\"sub\":\"app\"}") + ".signature";
        assertFalse(credentials.recognizes(external, roleArn, true));
        verifyNoInteractions(iam);
        when(iam.findRole(ACCOUNT, "mixed")).thenReturn(Optional.of(role));
        assertTrue(credentials.recognizes(external, roleArn, false));
        assertTrue(credentials.recognizes("stripped-of-all-jwt-fields", roleArn));
        String damaged = Base64Url.encode("{\"kid\":\"cognito-missing\"}") + "."
                + Base64Url.encode("{\"iss\":\"https://login.example.test\"}") + ".invalid";
        assertTrue(credentials.recognizes(damaged, roleArn, true));
        assertEquals("InvalidIdentityToken", assertThrows(AwsException.class,
                () -> credentials.assumeRole(damaged, roleArn, "damaged", 3600, null, 0, Map.of())).getErrorCode());
    }

    @Test
    void unsupportedRoleMappingsAndAbacRefuseBeforeAnyRoleOrSessionLookup() throws Exception {
        IdentityPool pool = pool();
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(identity());
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);
        pool.setRoleMappings(mapper.readTree("{\"provider\":{\"Type\":\"Token\"}}"));
        assertThrows(AwsException.class, () -> credentials.enhanced(IDENTITY, Map.of(), null, "us-east-1"));
        pool.setRoleMappings(null);
        PrincipalTagAttributeMap mapping = new PrincipalTagAttributeMap();
        mapping.setUseDefaults(true);
        pool.setPrincipalTagAttributeMaps(Map.of("provider", mapping));
        assertThrows(AwsException.class, () -> credentials.enhanced(IDENTITY, Map.of(), null, "us-east-1"));
        verifyNoInteractions(iam);
    }

    // Catches: a developer user that is unlinked and still gets credentials by a token of before, as the identity stays
    // active with a login of another provider.
    @Test
    void aTokenOfADeveloperUserGetsNothingOnceTheIdentityHasNoneAnyMore() {
        IdentityPool pool = pool();
        pool.setDeveloperProviderName(DEVELOPER);
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/pool-role";
        pool.setRoles(Map.of("authenticated", roleArn));
        when(iam.findRole(ACCOUNT, "pool-role"))
                .thenReturn(Optional.of(new IamRole("AROAPOOL", "pool-role", "/", roleArn, trust(true))));
        when(identities.publicPool(POOL, "us-east-1")).thenReturn(pool);
        CognitoIdentity linked = identity().linked(List.of(DEVELOPER, "accounts.example.com"), List.of("alice"),
                Instant.now());
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(linked);
        String token = tokens.mint(pool, linked, 600);
        Map<String, String> login = Map.of(CognitoIdentityTokens.issuer("us-east-1"), token);
        credentials.enhanced(IDENTITY, login, null, "us-east-1");
        credentials.assumeRole(token, roleArn, "classic", 3600, null, 512, Map.of());

        CognitoIdentity unlinked = linked.withoutDeveloperUser(DEVELOPER, "alice", Instant.now());
        assertTrue(unlinked.active());
        when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(unlinked);

        assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                () -> credentials.enhanced(IDENTITY, login, null, "us-east-1")).getErrorCode());
        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> credentials.assumeRole(token, roleArn, "classic", 3600, null, 512, Map.of())).getErrorCode());
    }

    @Test
    void classicExchangeBindsTheSignedPoolAndAccountToThePersistedIdentity() {
        IdentityPool signingPool = pool();
        String token = tokens.mint(signingPool, identity(), 600);
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/classic";
        for (String foreignPool : List.of(POOL, "us-east-1:bbbbbbbb-1234-1234-1234-123456789012")) {
            String owner = POOL.equals(foreignPool) ? FOREIGN : ACCOUNT;
            CognitoIdentity substituted = new CognitoIdentity(IDENTITY, foreignPool, owner, "us-east-1",
                    Instant.now(), Instant.now(), false, true, List.of(), List.of());
            IdentityPool resolved = pool();
            resolved.setIdentityPoolId(foreignPool);
            resolved.setAccountId(owner);
            when(identities.publicIdentity(IDENTITY, "us-east-1")).thenReturn(substituted);
            when(identities.publicPool(foreignPool, "us-east-1")).thenReturn(resolved);

            assertEquals("AccessDenied", assertThrows(AwsException.class,
                    () -> credentials.assumeRole(token, roleArn, "classic", 3600, null, 0, Map.of())).getErrorCode());
        }
        verifyNoInteractions(iam);
    }

    @Test
    void persistedSessionClaimsRemainDefensiveAndLegacySessionsHaveNoProvenance() throws Exception {
        List<String> methods = new ArrayList<>(List.of("authenticated", "login.example.test"));
        SessionCredential session = new SessionCredential();
        session.setCognitoIdentityClaims(Map.of("amr", methods, "aud", List.of(POOL)));
        methods.clear();
        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(session), SessionCredential.class);
        assertEquals(List.of("authenticated", "login.example.test"), restored.getCognitoIdentityClaims().get("amr"));
        assertThrows(UnsupportedOperationException.class, () -> restored.getCognitoIdentityClaims().put("sub", List.of("forged")));
        assertTrue(mapper.readValue("{}", SessionCredential.class).getCognitoIdentityClaims().isEmpty());
    }

    private IdentityPool pool() {
        IdentityPool pool = new IdentityPool();
        pool.setAccountId(ACCOUNT);
        pool.setIdentityPoolId(POOL);
        pool.setArn("arn:aws:cognito-identity:us-east-1:" + ACCOUNT + ":identitypool/" + POOL);
        pool.setAllowUnauthenticatedIdentities(true);
        pool.setAllowClassicFlow(true);
        return pool;
    }

    private CognitoIdentity identity() {
        return new CognitoIdentity(IDENTITY, POOL, ACCOUNT, "us-east-1", Instant.now(), Instant.now(), false, true,
                List.of(), List.of());
    }

    /** A trust policy allowing the pool's identities the role, but not where {@code condition} holds. */
    private String trustDenying(String condition) {
        String federated = "\"Principal\":{\"Federated\":\"" + PRINCIPAL
                + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":";
        return "{\"Statement\":[{\"Effect\":\"Allow\"," + federated + "{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\""
                + POOL + "\"}}},{\"Effect\":\"Deny\"," + federated + condition + "}]}";
    }

    private String trust(boolean audience) {
        return "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\"" + PRINCIPAL
                + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\""
                + (audience ? ",\"Condition\":{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + POOL + "\"}}" : "") + "}}";
    }
}
