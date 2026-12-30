package io.floci.aws.services.cognitoidentity;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityKey;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CognitoIdentitySigningInteropTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/member";
    private static final String DEVELOPER = "login.example.test";
    private static final String USER_POOL = "cognito-idp.us-east-1.amazonaws.com/us-east-1_members";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<IdentityPool> pools = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<CognitoIdentityKey> guestKeys =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT)
            .withStore("cognitoidentity-pools.json", pools)
            .withStore("cognitoidentity-token-keys.json", guestKeys);
    private final CognitoIdentityService service = new CognitoIdentityService(factory,
            new RegionResolver(REGION, ACCOUNT), mapper, null, Clock.systemUTC(),
            deleted -> this.tokens.onPoolDeleted(deleted));
    private final CognitoIdentityTokens tokens = new CognitoIdentityTokens(
            factory, mapper, new WebIdentityTokenVerifier(mapper), service);

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-south-1", "cn-north-1", "us-gov-west-1"})
    void verifiesPoolSigningKeysWithTheirOwnIssuerPoolAccountAndRegion(String region) {
        IdentityPool pool = pool(region);
        CognitoIdentityService.DeveloperOpenIdToken issued = issue(pool, region);

        assertTrue(tokens.recognizes(issued.token()));
        CognitoIdentityTokens.Verified verified = tokens.verify(issued.token());
        assertEquals(CognitoIdentityService.issuerForRegion(region), verified.issuer());
        assertEquals(pool.getIdentityPoolId(), verified.poolId());
        assertEquals(issued.identityId(), verified.identityId());
        assertEquals(ACCOUNT, verified.accountId());
        assertEquals(region, verified.region());
        assertTrue(verified.methods().containsAll(List.of("authenticated", DEVELOPER)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"issuer", "audience", "subjectRegion", "expired", "futureIssuedAt",
            "tooLong", "mixedMethods", "malformedMethods", "algorithm", "unknownKey", "signature"})
    void trustedPoolKeysDoNotRelaxTokenValidation(String alteration) throws Exception {
        IdentityPool pool = pool(REGION);
        String token = issue(pool, REGION).token();
        String[] parts = token.split("\\.");
        ObjectNode header = (ObjectNode) mapper.readTree(Base64Url.decode(parts[0]));
        ObjectNode claims = (ObjectNode) mapper.readTree(Base64Url.decode(parts[1]));
        long now = Instant.now().getEpochSecond();
        switch (alteration) {
            case "issuer" -> claims.put("iss", "https://untrusted.example.test");
            case "audience" -> claims.put("aud", REGION + ":00000000-0000-0000-0000-000000000000");
            case "subjectRegion" -> claims.put("sub", "eu-west-1:00000000-0000-0000-0000-000000000000");
            case "expired" -> {
                claims.put("iat", now - 1800);
                claims.put("exp", now - 900);
            }
            case "futureIssuedAt" -> {
                claims.put("iat", now + 3600);
                claims.put("exp", now + 4500);
            }
            case "tooLong" -> claims.put("exp", claims.path("iat").asLong() + 86401);
            case "mixedMethods" -> claims.withArray("amr").add("unauthenticated");
            case "malformedMethods" -> claims.withArray("amr").add(42);
            case "algorithm" -> header.put("alg", "none");
            case "unknownKey" -> header.put("kid", "not-a-registered-key");
            case "signature" -> {
                byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
                signature[0] ^= 1;
                token = parts[0] + "." + parts[1] + "." + Base64Url.encode(signature);
            }
            default -> throw new IllegalArgumentException(alteration);
        }
        if (!"signature".equals(alteration)) {
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pool.getSigningPrivateKey())));
            token = CompactJws.sign(mapper.writeValueAsBytes(header), mapper.writeValueAsBytes(claims),
                    key, "SHA512withRSA");
        }
        String presented = token;
        assertTrue(tokens.recognizes(presented));
        assertThrows(AwsException.class, () -> tokens.verify(presented));
    }

    @Test
    void rejectsKeyMetadataWhosePoolAccountDoesNotOwnTheStoredRecord() {
        IdentityPool pool = pool(REGION);
        String token = issue(pool, REGION).token();
        pool.setAccountId("999999999999");

        assertTrue(tokens.recognizes(token));
        assertThrows(AwsException.class, () -> tokens.verify(token));
    }

    @Test
    void rejectsAmbiguousSigningKeysAcrossAccounts() {
        IdentityPool pool = pool(REGION);
        String token = issue(pool, REGION).token();
        IdentityPool duplicate = mapper.convertValue(pool, IdentityPool.class);
        duplicate.setAccountId("999999999999");
        duplicate.setArn(new RegionResolver(REGION, duplicate.getAccountId()).buildArn("cognito-identity", REGION,
                CognitoIdentityResourceType.IDENTITY_POOL.prefix() + pool.getIdentityPoolId()));
        pools.putAllAtomicallyForAccount(duplicate.getAccountId(),
                Map.of(REGION + "::" + duplicate.getIdentityPoolId(), duplicate));

        assertThrows(AwsException.class, () -> tokens.verify(token));
    }

    @Test
    void poolDeletionRemovesThePoolSigningKeyFromTrust() {
        IdentityPool pool = pool(REGION);
        String token = issue(pool, REGION).token();
        tokens.verify(token);
        service.deleteIdentityPool(pool.getIdentityPoolId(), REGION);

        assertTrue(tokens.recognizes(token));
        assertThrows(AwsException.class, () -> tokens.verify(token));
        assertEquals(Optional.empty(), tokens.verifyOfDeletedPool(token));
    }

    // Catches: a deleted pool's guest refused at STS, which takes a token of before as AWS's evaluation suite records
    // it (deleted-pool-mints-nothing-new-yet-an-earlier-token-still-assumes-its-role); and a key left to sign with.
    @Test
    void aGuestsTokenOutlivesItsPoolAtStsAloneAndTheKeyLosesItsPrivateHalf() {
        IdentityPool pool = guestPool();
        CognitoIdentity guest = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        CognitoIdentity deletedBefore = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        String token = tokens.mint(pool, guest, 600);
        String ofDeletedIdentity = tokens.mint(pool, deletedBefore, 600);
        service.deleteIdentities(List.of(deletedBefore.identityId()), REGION);
        CognitoIdentityTokens.Verified before = tokens.verify(token);
        CognitoIdentityCredentials credentials = credentials(pool);
        assertEquals(Optional.empty(), tokens.verifyOfDeletedPool(token));
        credentials.assumeRole(token, ROLE_ARN, "before", 900, null, 0, Map.of());

        service.deleteIdentityPool(pool.getIdentityPoolId(), REGION);

        assertEquals(Optional.of(before), tokens.verifyOfDeletedPool(token));
        assertEquals(guest.identityId(),
                credentials.assumeRole(token, ROLE_ARN, "after", 900, null, 0, Map.of()).identityId());
        assertEquals(List.of(), guestKeys.scan(value -> true));
        assertEquals(1, tokens.listSigningKeys().size());
        refused("ResourceNotFoundException", () -> tokens.mint(pool, guest, 600));
        refused("ResourceNotFoundException", () -> credentials.enhanced(guest.identityId(), Map.of(), null, REGION));
        refused("InvalidIdentityToken",
                () -> credentials.assumeRole(ofDeletedIdentity, ROLE_ARN, "deleted", 900, null, 0, Map.of()));
        String[] parts = token.split("\\.");
        String[] otherParts = ofDeletedIdentity.split("\\.");
        refused("InvalidIdentityToken", () -> credentials.assumeRole(parts[0] + "." + parts[1] + "." + otherParts[2],
                ROLE_ARN, "forged", 900, null, 0, Map.of()));
    }

    @Test
    void whatIsKeptOfADeletedPoolEndsWithItsTokensARestartAResetAndItsAccount() {
        IdentityPool pool = guestPool();
        CognitoIdentity guest = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        String token = tokens.mint(pool, guest, 900);
        CognitoIdentityKey key = guestKeys.scan(value -> true).getFirst();
        service.deleteIdentityPool(pool.getIdentityPoolId(), REGION);
        assertTrue(tokens.verifyOfDeletedPool(token).isPresent());

        CognitoIdentityTokens restarted = new CognitoIdentityTokens(factory, mapper,
                new WebIdentityTokenVerifier(mapper), service);
        assertEquals(Optional.empty(), restarted.verifyOfDeletedPool(token));
        tokens.purgeAccount("999999999999");
        assertTrue(tokens.verifyOfDeletedPool(token).isPresent());
        tokens.purgeAccount(ACCOUNT);
        assertEquals(Optional.empty(), tokens.verifyOfDeletedPool(token));

        for (long secondsAgo : new long[] {590, 600}) {
            guestKeys.put(key.keyId(), key);
            tokens.onPoolDeleted(new CognitoIdentityService.IdentityPoolDeleted(pool, Set.of(guest.identityId()),
                    Instant.now().minusSeconds(secondsAgo)));
            assertEquals(secondsAgo < 600, tokens.verifyOfDeletedPool(token).isPresent());
        }
        assertEquals(List.of(), tokens.listSigningKeys());

        guestKeys.put(key.keyId(), key);
        tokens.onPoolDeleted(new CognitoIdentityService.IdentityPoolDeleted(pool, Set.of(guest.identityId()),
                Instant.now()));
        tokens.clear();
        assertEquals(Optional.empty(), tokens.verifyOfDeletedPool(token));
    }

    @Test
    void nothingIsKeptOfADeletedPoolThatHadTurnedTheBasicFlowOff() {
        IdentityPool pool = guestPool();
        CognitoIdentity guest = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        String token = tokens.mint(pool, guest, 600);
        IdentityPool turnedOff = guestPoolSettings(false);
        turnedOff.setIdentityPoolId(pool.getIdentityPoolId());
        service.updateIdentityPool(turnedOff, REGION);

        service.deleteIdentityPool(pool.getIdentityPoolId(), REGION);

        assertEquals(Optional.empty(), tokens.verifyOfDeletedPool(token));
        assertEquals(List.of(), guestKeys.scan(value -> true));
        assertEquals(List.of(), tokens.listSigningKeys());
    }

    @Test
    void bothDeveloperApisResolveTheSameIdentityAndRetainItsCreationTime() {
        IdentityPool pool = pool(REGION);
        CognitoIdentity original = service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(DEVELOPER, "developer-user"), REGION);

        CognitoIdentityService.DeveloperOpenIdToken issued = issue(pool, REGION);
        assertEquals(original.identityId(), issued.identityId());
        assertEquals(original.identityId(), tokens.verify(issued.token()).identityId());
        assertEquals(original.identityId(), service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(DEVELOPER, "developer-user"), REGION).identityId());
        assertEquals(original.creationDate(), service.publicIdentity(issued.identityId(), REGION).creationDate());
        assertEquals(List.of("developer-user"), service.lookupDeveloperIdentity(pool.getIdentityPoolId(),
                issued.identityId(), null, 60, null, REGION).developerUserIdentifiers());
    }

    @Test
    void poolSignedDeveloperTokensCreateManagementVisibleIdentityRecords() {
        IdentityPool pool = pool(REGION);
        CognitoIdentityService.DeveloperOpenIdToken issued = issue(pool, REGION);

        assertEquals(issued.identityId(), service.describeIdentity(issued.identityId(), REGION).identityId());
        assertEquals(issued.identityId(), service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(DEVELOPER, "developer-user"), REGION).identityId());
        assertEquals(List.of("developer-user"),
                service.publicIdentity(issued.identityId(), REGION).developerUserIdentifiers());
    }

    @Test
    void deletingAnIdentityRemovesBothRepresentationsOfItsDeveloperLinks() {
        IdentityPool pool = pool(REGION);
        CognitoIdentityService.DeveloperOpenIdToken issued = issue(pool, REGION);

        service.deleteIdentities(List.of(issued.identityId()), REGION);
        assertThrows(AwsException.class, () -> service.publicIdentity(issued.identityId(), REGION));
        assertFalse(pool.getDeveloperIdentities().containsValue(issued.identityId()));
        assertNotEquals(issued.identityId(), issue(pool, REGION).identityId());
    }

    @Test
    void unlinkingTheLastDeveloperUserCannotResurrectTheDisabledIdentity() {
        IdentityPool pool = pool(REGION);
        CognitoIdentityService.DeveloperOpenIdToken issued = issue(pool, REGION);

        service.unlinkDeveloperIdentity(issued.identityId(), pool.getIdentityPoolId(), DEVELOPER, "developer-user", REGION);
        CognitoIdentity disabled = service.publicIdentity(issued.identityId(), REGION);
        assertFalse(disabled.active());
        assertTrue(disabled.authenticated());
        assertFalse(pool.getDeveloperIdentities().containsValue(issued.identityId()));
        assertNotEquals(issued.identityId(), issue(pool, REGION).identityId());
    }

    // Catches: a developer user that is unlinked and still gets the pool's credentials by a token of before, as the
    // identity stays active with another developer user or with a login of another provider; and one refused at STS,
    // which takes such a token until it ends as AWS's evaluation suite records it for an identity that lost its user:
    // disabled-identity-merge-destination-lookup-rejected-old-token-still-vends.
    @Test
    void aDeveloperTokenGetsThePoolsCredentialsOnlyWhileItsOwnUserIsLinkedAndTheRoleAtStsAfterwards() {
        IdentityPool pool = pool(REGION);
        CognitoIdentityProvider userPool = new CognitoIdentityProvider();
        userPool.setProviderName(USER_POOL);
        pool.setCognitoIdentityProviders(new ArrayList<>(List.of(userPool)));
        CognitoIdentityCredentials credentials = credentials(pool);
        CognitoIdentityService.DeveloperOpenIdToken alice = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of(DEVELOPER, "alice", USER_POOL, "alice-login"),
                Map.of(), 900L, REGION);
        CognitoIdentityService.DeveloperOpenIdToken bob = linked(pool, alice.identityId(), "bob");
        requireCredentials(credentials, alice);

        service.unlinkDeveloperIdentity(alice.identityId(), pool.getIdentityPoolId(), DEVELOPER, "alice", REGION);
        requireOnlyTheRoleAtSts(credentials, alice);
        requireCredentials(credentials, bob);

        service.unlinkDeveloperIdentity(alice.identityId(), pool.getIdentityPoolId(), DEVELOPER, "bob", REGION);
        assertTrue(service.publicIdentity(alice.identityId(), REGION).active());
        requireOnlyTheRoleAtSts(credentials, alice);
        requireOnlyTheRoleAtSts(credentials, bob);

        CognitoIdentityService.DeveloperOpenIdToken carol = linked(pool, alice.identityId(), "carol");
        requireOnlyTheRoleAtSts(credentials, alice);
        requireOnlyTheRoleAtSts(credentials, bob);
        requireCredentials(credentials, carol);
    }

    @Test
    void failedCallbackPublishesNeitherIdentityNorLoginLink() {
        IdentityPool pool = pool(REGION);

        assertThrows(IllegalStateException.class, () -> service.developerIdentity(pool.getIdentityPoolId(), null,
                Map.of(DEVELOPER, "developer-user"), REGION, identity -> {
                    throw new IllegalStateException("mint failed");
                }));
        assertTrue(service.listIdentities(pool.getIdentityPoolId(), 60, null, false, REGION).identities().isEmpty());
        assertTrue(pool.getDeveloperIdentities().isEmpty());
    }

    @Test
    void failedPoolSigningDoesNotUpgradeAGuestOrPublishItsDeveloperLink() {
        IdentityPool pool = pool(REGION);
        pool.setAllowUnauthenticatedIdentities(true);
        issue(pool, REGION);
        CognitoIdentity guest = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        pool.setSigningPrivateKey("invalid-private-key");

        assertThrows(RuntimeException.class, () -> service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), guest.identityId(), Map.of(DEVELOPER, "another-user"),
                Map.of(), 900L, REGION));
        assertEquals(guest, service.publicIdentity(guest.identityId(), REGION));
        assertFalse(pool.getDeveloperIdentities().containsKey(DEVELOPER + ":another-user"));
    }

    @Test
    void taggedDeveloperTokensRequireTagSessionAndPreserveVerifiedSessionTags() {
        IdentityPool pool = pool(REGION);
        CognitoIdentityService.DeveloperOpenIdToken issued = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of(DEVELOPER, "developer-user"),
                Map.of("environment", "test"), 900L, REGION);
        assertEquals(Map.of("environment", "test"), tokens.verify(issued.token()).principalTags());
        IamService iam = mock(IamService.class);
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/tagged";
        IamRole role = new IamRole("AROATAGGED", "tagged", "/", roleArn,
                tagTrust(false, "test"));
        when(iam.findRole(ACCOUNT, "tagged")).thenReturn(Optional.of(role));
        CognitoIdentityCredentials credentials = new CognitoIdentityCredentials(service, tokens, iam,
                new WebIdentityTrustPolicyEvaluator(mapper), mapper);

        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> credentials.assumeRole(issued.token(), roleArn, "tagged", 900, null, 0, Map.of()))
                .getErrorCode());
        role.setAssumeRolePolicyDocument(tagTrust(true, "production"));
        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> credentials.assumeRole(issued.token(), roleArn, "tagged", 900, null, 0, Map.of()))
                .getErrorCode());
        role.setAssumeRolePolicyDocument(tagTrust(true, "test"));
        CognitoIdentityCredentials.Credentials session = credentials.assumeRole(
                issued.token(), roleArn, "tagged", 900, null, 0, Map.of());
        verify(iam).registerCognitoIdentitySession(ACCOUNT, session.accessKeyId(), session.secretKey(),
                session.sessionToken(), roleArn, session.expiration(), null, ACCOUNT, "tagged",
                session.assumedRoleId(), tokens.verify(issued.token()).trustClaims(),
                Map.of("environment", "test"), List.of());

        pool.setRoles(Map.of("authenticated", roleArn));
        CognitoIdentityCredentials.Credentials enhanced = credentials.enhanced(issued.identityId(),
                Map.of("cognito-identity.amazonaws.com", issued.token()), null, REGION);
        verify(iam).registerCognitoIdentitySession(ACCOUNT, enhanced.accessKeyId(), enhanced.secretKey(),
                enhanced.sessionToken(), roleArn, enhanced.expiration(), credentials.enhancedPolicy(true, REGION),
                ACCOUNT, "CognitoIdentityCredentials", enhanced.assumedRoleId(), tokens.verify(issued.token()).trustClaims(),
                Map.of("environment", "test"), List.of());
        assertThrows(AwsException.class, () -> credentials.enhanced(issued.identityId(),
                Map.of("untrusted.example.test", issued.token()), null, REGION));
    }

    @Test
    void handlerRetainsGuestTokenAndIdentityManagementOperations() throws Exception {
        IdentityPool pool = pool(REGION);
        pool.setAllowUnauthenticatedIdentities(true);
        CognitoIdentityJsonHandler handler = handler();
        JsonNode created = entity(handler.handle("GetId", mapper.createObjectNode()
                .put("IdentityPoolId", pool.getIdentityPoolId()).put("AccountId", ACCOUNT), REGION));
        String identityId = created.path("IdentityId").asString();

        JsonNode openId = entity(handler.handle("GetOpenIdToken",
                mapper.createObjectNode().put("IdentityId", identityId), REGION));
        assertEquals(identityId, tokens.verify(openId.path("Token").asString()).identityId());
        assertEquals(identityId, entity(handler.handle("DescribeIdentity",
                mapper.createObjectNode().put("IdentityId", identityId), REGION)).path("IdentityId").asString());
        assertEquals(1, entity(handler.handle("ListIdentities",
                mapper.createObjectNode().put("IdentityPoolId", pool.getIdentityPoolId())
                        .put("MaxResults", 60), REGION)).path("Identities").size());
        ObjectNode delete = mapper.createObjectNode();
        delete.putArray("IdentityIdsToDelete").add(identityId);
        assertEquals(0, entity(handler.handle("DeleteIdentities", delete, REGION)).path("UnprocessedIdentityIds").size());
        assertThrows(AwsException.class, () -> service.publicIdentity(identityId, REGION));
    }

    @Test
    void handlerDeveloperTokensPreserveTagsAndResolveThroughTheLegacyIdentityApi() throws Exception {
        IdentityPool pool = pool(REGION);
        ObjectNode request = mapper.createObjectNode().put("IdentityPoolId", pool.getIdentityPoolId())
                .put("TokenDuration", 900);
        request.putObject("Logins").put(DEVELOPER, "developer-user");
        request.putObject("PrincipalTags").put("environment", "test");
        JsonNode issued = entity(handler().handle("GetOpenIdTokenForDeveloperIdentity", request, REGION));

        CognitoIdentityTokens.Verified verified = tokens.verify(issued.path("Token").asString());
        assertEquals(Map.of("environment", "test"), verified.principalTags());
        assertEquals(issued.path("IdentityId").asString(), service.developerIdentity(
                pool.getIdentityPoolId(), null, Map.of(DEVELOPER, "developer-user"), REGION).identityId());
    }

    @Test
    void unsignedHandlerGetIdUsesThePoolRegionAndKeepsItsAccountBoundary() throws Exception {
        String region = "cn-north-1";
        IdentityPool pool = pool(region);
        pool.setAllowUnauthenticatedIdentities(true);
        ObjectNode request = mapper.createObjectNode().put("IdentityPoolId", pool.getIdentityPoolId())
                .put("AccountId", ACCOUNT);

        String identityId = entity(handler().handle("GetId", request, REGION, false))
                .path("IdentityId").asString();
        assertTrue(identityId.startsWith(region + ":"));
        assertEquals(ACCOUNT, service.publicIdentity(identityId, region).accountId());
        request.put("AccountId", "999999999999");
        assertThrows(AwsException.class, () -> handler().handle("GetId", request, REGION, false));
    }

    @Test
    void handlerRejectsNonStringLoginValuesAndUnsupportedActions() {
        IdentityPool pool = pool(REGION);
        ObjectNode request = mapper.createObjectNode().put("IdentityPoolId", pool.getIdentityPoolId());
        request.putObject("Logins").put(DEVELOPER, 42);

        assertEquals("SerializationException", assertThrows(AwsException.class,
                () -> handler().handle("GetId", request, REGION)).getErrorCode());
        assertEquals("SerializationException", assertThrows(AwsException.class,
                () -> handler().handle("GetOpenIdTokenForDeveloperIdentity", request, REGION)).getErrorCode());
        assertEquals("UnknownOperationException", assertThrows(AwsException.class,
                () -> handler().handle("Unimplemented", mapper.createObjectNode(), REGION)).getErrorCode());
    }

    @Test
    void discoveryPublishesOnlyPublicKeysForBothRetainedTokenFormats() {
        IdentityPool pool = pool(REGION);
        pool.setAllowUnauthenticatedIdentities(true);
        CognitoIdentity guest = service.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION);
        String guestToken = tokens.mint(pool, guest, 600);
        String developerToken = issue(pool, REGION).token();
        String guestKey = mapper.readTree(Base64Url.decode(guestToken.split("\\.")[0])).path("kid").asString();
        String developerKey = mapper.readTree(Base64Url.decode(developerToken.split("\\.")[0])).path("kid").asString();
        CognitoIdentityWellKnownController controller = new CognitoIdentityWellKnownController(
                service, new RegionResolver(REGION, ACCOUNT), mock(EmulatorConfig.class), tokens);

        try (Response response = controller.keys()) {
            JsonNode keys = mapper.valueToTree(response.getEntity()).path("keys");
            assertEquals(2, keys.size());
            List<String> keyIds = new ArrayList<>();
            for (JsonNode key : keys) {
                keyIds.add(key.path("kid").asString());
                assertEquals("RSA", key.path("kty").asString());
                assertEquals("RS512", key.path("alg").asString());
                assertEquals("sig", key.path("use").asString());
                assertEquals(6, key.size());
                assertFalse(key.path("n").asString().isBlank());
                assertFalse(key.path("e").asString().isBlank());
            }
            assertTrue(keyIds.containsAll(List.of(guestKey, developerKey)));
        }
    }

    private CognitoIdentityService.DeveloperOpenIdToken linked(IdentityPool pool, String identityId, String user) {
        CognitoIdentityService.DeveloperOpenIdToken token = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), identityId, Map.of(DEVELOPER, user), Map.of(), 900L, REGION);
        assertEquals(identityId, token.identityId());
        return token;
    }

    private IdentityPool guestPool() {
        return service.createIdentityPool(guestPoolSettings(true), REGION);
    }

    private static IdentityPool guestPoolSettings(boolean basicFlow) {
        IdentityPool pool = new IdentityPool();
        pool.setIdentityPoolName("signing_guests");
        pool.setAllowUnauthenticatedIdentities(true);
        pool.setAllowClassicFlow(basicFlow);
        return pool;
    }

    /** The exchange for a pool whose identities, signed in or not, have the role {@link #ROLE_ARN}. */
    private CognitoIdentityCredentials credentials(IdentityPool pool) {
        pool.setRoles(Map.of("authenticated", ROLE_ARN, "unauthenticated", ROLE_ARN));
        IamService iam = mock(IamService.class);
        when(iam.findRole(ACCOUNT, "member")).thenReturn(Optional.of(new IamRole("AROAMEMBER", "member", "/", ROLE_ARN,
                "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\"cognito-identity.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRoleWithWebIdentity\"}}")));
        return new CognitoIdentityCredentials(service, tokens, iam,
                new WebIdentityTrustPolicyEvaluator(mapper), mapper);
    }

    private static void refused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    /** Exchanges the token in the enhanced and in the basic flow. */
    private static void requireCredentials(CognitoIdentityCredentials credentials,
                                           CognitoIdentityService.DeveloperOpenIdToken token) {
        credentials.enhanced(token.identityId(), Map.of("cognito-identity.amazonaws.com", token.token()), null, REGION);
        credentials.assumeRole(token.token(), ROLE_ARN, "basic", 900, null, 0, Map.of());
    }

    /** The enhanced flow refuses the token, and STS assumes the role for its identity. */
    private static void requireOnlyTheRoleAtSts(CognitoIdentityCredentials credentials,
                                                CognitoIdentityService.DeveloperOpenIdToken token) {
        assertEquals("NotAuthorizedException", assertThrows(AwsException.class, () -> credentials.enhanced(
                token.identityId(), Map.of("cognito-identity.amazonaws.com", token.token()), null, REGION))
                .getErrorCode());
        assertEquals(token.identityId(),
                credentials.assumeRole(token.token(), ROLE_ARN, "basic", 900, null, 0, Map.of()).identityId());
    }

    private CognitoIdentityJsonHandler handler() {
        return new CognitoIdentityJsonHandler(service, mapper, tokens, mock(CognitoIdentityCredentials.class));
    }

    private JsonNode entity(Response response) {
        try (response) {
            assertEquals(200, response.getStatus());
            return (JsonNode) response.getEntity();
        }
    }

    private String tagTrust(boolean allowTagging, String environment) {
        String actions = allowTagging
                ? "[\"sts:AssumeRoleWithWebIdentity\",\"sts:TagSession\"]"
                : "\"sts:AssumeRoleWithWebIdentity\"";
        return "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\"cognito-identity.amazonaws.com\"},"
                + "\"Action\":" + actions + ",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/environment\":\""
                + environment + "\"}}}}";
    }

    private IdentityPool pool(String region) {
        IdentityPool pool = new IdentityPool();
        pool.setIdentityPoolName("signing_interop");
        pool.setDeveloperProviderName(DEVELOPER);
        pool.setAllowClassicFlow(true);
        return service.createIdentityPool(pool, region);
    }

    private CognitoIdentityService.DeveloperOpenIdToken issue(IdentityPool pool, String region) {
        return service.getOpenIdTokenForDeveloperIdentity(pool.getIdentityPoolId(), null,
                Map.of(DEVELOPER, "developer-user"), Map.of(), 900L, region);
    }
}
