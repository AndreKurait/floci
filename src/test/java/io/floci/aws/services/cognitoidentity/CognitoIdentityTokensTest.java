package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CognitoIdentityTokensTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private final ObjectMapper mapper = new ObjectMapper();
    private final CognitoIdentityService identities = identities(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final WebIdentityTokenVerifier verifier = new WebIdentityTokenVerifier(mapper);
    private final CognitoIdentityTokens tokens = new CognitoIdentityTokens(mapper, verifier, identities);
    private final IdentityPool pool = guestPool(identities);
    private final String guest = guest(identities, pool);

    @TempDir
    Path directory;

    @Test
    void issuedTokenHasIndependentlyVerifiedRs512SignatureAndBoundClaims() throws Exception {
        String token = identities.getOpenIdToken(guest, null, REGION).token();
        String[] parts = token.split("\\.");
        JsonNode header = decode(parts[0]);
        JsonNode claims = decode(parts[1]);
        assertEquals("RS512", header.path("alg").asString());
        assertEquals(pool.getSigningKeyId(), header.path("kid").asString());
        RSAPublicKey publicKey = identities.parsePublicKey(pool.getSigningPublicKey());
        Signature signature = Signature.getInstance("SHA512withRSA");
        signature.initVerify(publicKey);
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        assertTrue(signature.verify(Base64.getUrlDecoder().decode(parts[2])));
        assertEquals(pool.getIdentityPoolId(), claims.path("aud").asString());
        assertEquals(guest, claims.path("sub").asString());
        assertEquals("https://cognito-identity.amazonaws.com", claims.path("iss").asString());
        assertEquals(List.of("unauthenticated"),
                mapper.convertValue(claims.path("amr"), new TypeReference<List<String>>() {}));
        assertEquals(600, claims.path("exp").asLong() - claims.path("iat").asLong());
        assertEquals(ACCOUNT, tokens.verify(token).accountId());
        assertThrows(WebIdentityTokenVerifier.InvalidTokenException.class,
                () -> verifier.verify(token, publicKey, CognitoIdentityService.issuerForRegion(REGION),
                        pool.getIdentityPoolId()),
                "The original EKS verifier must remain RS256-only");
    }

    @Test
    void refusesUnsignedTamperedWrongAudienceExpiredAndUnknownKeyTokens() throws Exception {
        String[] parts = identities.getOpenIdToken(guest, null, REGION).token().split("\\.");
        assertThrows(AwsException.class, () -> tokens.verify(parts[0] + "." + parts[1] + "."));
        ObjectNode changed = (ObjectNode) decode(parts[1]);
        changed.put("sub", "us-east-1:bbbbbbbb-1234-1234-1234-123456789012");
        String tampered = parts[0] + "." + encode(changed) + "." + parts[2];
        assertThrows(AwsException.class, () -> tokens.verify(tampered));
        changed.put("aud", "us-east-1:cccccccc-1234-1234-1234-123456789012");
        assertThrows(AwsException.class, () -> tokens.verify(sign(changed, "RS512", "SHA512withRSA")));
        changed.put("aud", pool.getIdentityPoolId()).put("exp", Instant.now().minusSeconds(120).getEpochSecond());
        AwsException expired = assertThrows(AwsException.class,
                () -> tokens.verify(sign(changed, "RS512", "SHA512withRSA")));
        assertEquals("ExpiredTokenException", expired.getErrorCode());
        changed.put("exp", Instant.now().plusSeconds(600).getEpochSecond());
        assertThrows(AwsException.class, () -> tokens.verify(sign(changed, "RS256", "SHA256withRSA")));
        ObjectNode header = (ObjectNode) decode(parts[0]);
        header.put("alg", "none");
        assertThrows(AwsException.class, () -> tokens.verify(encode(header) + "." + parts[1] + "."));
        header.put("kid", "cognito-unknown");
        assertThrows(AwsException.class, () -> tokens.verify(encode(header) + "." + parts[1] + "." + parts[2]));
        assertTrue(tokens.recognizes(tampered));
        assertFalse(tokens.recognizes("opaque-unrelated-token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[\"sts.amazonaws.com\"]", "[\"sts.amazonaws.com\", \"client\"]",
            "{\"client\":\"sts.amazonaws.com\"}", "null"})
    void unrelatedOidcAudienceShapesDoNotBreakCognitoTokenRouting(String audience) throws Exception {
        ObjectNode header = mapper.createObjectNode().put("kid", "oidc-key");
        ObjectNode claims = mapper.createObjectNode().put("iss", "https://oidc.example.test").put("sub", "subject");
        claims.set("aud", mapper.readTree(audience));

        assertFalse(tokens.recognizes(encode(header) + "." + encode(claims) + ".signature"));
    }

    @Test
    void cognitoLookingTokensWithArrayAudiencesStillRequireATrustedSigningKey() throws Exception {
        ObjectNode header = mapper.createObjectNode().put("kid", "cognito-untrusted");
        ObjectNode claims = mapper.createObjectNode().put("iss", "https://oidc.example.test").put("sub", "subject");
        claims.putArray("aud").add("sts.amazonaws.com");
        String token = encode(header) + "." + encode(claims) + ".signature";

        assertTrue(tokens.recognizes(token));
        AwsException error = assertThrows(AwsException.class, () -> tokens.verify(token));
        assertEquals("InvalidIdentityToken", error.getErrorCode());
    }

    @Test
    void persistedKeyVerifiesExistingTokensAfterStorageReload() {
        Path file = directory.resolve("pools.json");
        CognitoIdentityService original = identities(stored(file));
        IdentityPool stored = guestPool(original);
        String token = original.getOpenIdToken(guest(original, stored), null, REGION).token();

        CognitoIdentityService restarted = identities(stored(file));
        CognitoIdentityTokens.Verified verified = new CognitoIdentityTokens(mapper, verifier, restarted).verify(token);
        assertEquals(stored.getIdentityPoolId(), verified.poolId());
        assertEquals(ACCOUNT, verified.accountId());
        assertEquals(1, restarted.listSigningKeys().size());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,cognito-identity.amazonaws.com", "ap-northeast-3,cognito-identity.amazonaws.com",
            "eu-south-1,cognito-identity.eu-south-1.amazonaws.com",
            "cn-north-1,cognito-identity.cn-north-1.amazonaws.com.cn",
            "us-gov-west-1,cognito-identity.us-gov-west-1.amazonaws.com"})
    void issuerUsesPublishedGlobalAndRegionalForms(String region, String expected) {
        assertEquals(expected, CognitoIdentityTokens.issuer(region));
    }

    private String sign(JsonNode claims, String algorithm, String jca) throws Exception {
        PrivateKey privateKey = KeyFactory.getInstance("RSA").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pool.getSigningPrivateKey())));
        return CompactJws.sign(mapper.writeValueAsBytes(Map.of("alg", algorithm, "kid", pool.getSigningKeyId())),
                mapper.writeValueAsBytes(claims), privateKey, jca);
    }

    private JsonNode decode(String part) throws Exception {
        return mapper.readTree(Base64.getUrlDecoder().decode(part));
    }

    private String encode(JsonNode value) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(value));
    }

    private static CognitoIdentityService identities(AccountAwareStorageBackend<IdentityPool> pools) {
        return new CognitoIdentityService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("cognitoidentity-pools.json", pools), new RegionResolver(REGION, ACCOUNT));
    }

    private static AccountAwareStorageBackend<IdentityPool> stored(Path file) {
        PersistentStorage<String, IdentityPool> storage = new PersistentStorage<>(file, new TypeReference<>() {});
        storage.load();
        return new AccountAwareStorageBackend<>(storage, null, ACCOUNT);
    }

    private static IdentityPool guestPool(CognitoIdentityService identities) {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("tokens");
        spec.setAllowUnauthenticatedIdentities(true);
        return identities.createIdentityPool(spec, REGION);
    }

    private static String guest(CognitoIdentityService identities, IdentityPool pool) {
        return identities.getId(pool.getIdentityPoolId(), ACCOUNT, Map.of(), REGION).identityId();
    }
}
