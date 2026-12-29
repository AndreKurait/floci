package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StsRefusals;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.IdentityPoolDeleted;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.SigningKeyView;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.TrustedSigningKey;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityKey;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Locally signed Cognito identity tokens, verified independently of IAM enforcement mode. */
@ApplicationScoped
public class CognitoIdentityTokens implements Resettable, AccountPurgeable {
    /** How long a token of GetOpenIdToken lasts. */
    static final long OPEN_ID_TOKEN_SECONDS = 600;
    static final Set<String> GLOBAL_ISSUER_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-1", "us-west-2", "ap-northeast-1", "ap-northeast-2", // partition-literal: Published legacy global identity issuer region set.
            "ap-northeast-3", "ap-south-1", "ap-southeast-1", "ap-southeast-2", "ca-central-1", // partition-literal: Published legacy global identity issuer region set.
            "eu-central-1", "eu-north-1", "eu-west-1", "eu-west-2", "eu-west-3", "sa-east-1"); // partition-literal: Published legacy global identity issuer region set.
    private final StorageBackend<String, CognitoIdentityKey> keys;
    private final ObjectMapper mapper;
    private final WebIdentityTokenVerifier verifier;
    private final CognitoIdentityService identities;
    /** By the ID of the key a pool's guest tokens were signed with. Not stored, so a restart ends them, too. */
    private final Map<String, DeletedPool> deletedPools = new ConcurrentHashMap<>();

    /** What is kept of a deleted pool while a token of one of its guests can last: its key without the private half. */
    private record DeletedPool(CognitoIdentityKey key, Set<String> identityIds, Instant until) {}

    public CognitoIdentityTokens(StorageFactory factory, ObjectMapper mapper, WebIdentityTokenVerifier verifier) {
        this(factory, mapper, verifier, null);
    }

    @Inject
    public CognitoIdentityTokens(StorageFactory factory, ObjectMapper mapper, WebIdentityTokenVerifier verifier,
                                 CognitoIdentityService identities) {
        this(factory.create("cognitoidentity", "cognitoidentity-token-keys.json",
                new TypeReference<Map<String, CognitoIdentityKey>>() {}), mapper, verifier, identities);
    }

    CognitoIdentityTokens(StorageBackend<String, CognitoIdentityKey> keys, ObjectMapper mapper,
                          WebIdentityTokenVerifier verifier) {
        this(keys, mapper, verifier, null);
    }

    CognitoIdentityTokens(StorageBackend<String, CognitoIdentityKey> keys, ObjectMapper mapper,
                          WebIdentityTokenVerifier verifier, CognitoIdentityService identities) {
        this.keys = keys;
        this.mapper = mapper;
        this.verifier = verifier;
        this.identities = identities;
    }

    public static String issuer(String region) {
        return GLOBAL_ISSUER_REGIONS.contains(region) ? ServicePrincipals.of("cognito-identity")
                : "cognito-identity." + region + "." + AwsRegions.dnsSuffixFor(region);
    }

    public record Verified(String issuer, String poolId, String identityId, String accountId,
                           String region, List<String> methods, Map<String, String> principalTags,
                           List<String> transitiveTagKeys) {
        private static final String SCHEME = "https://";

        public Verified(String issuer, String poolId, String identityId, String accountId,
                        String region, List<String> methods) {
            this(issuer, poolId, identityId, accountId, region, methods, Map.of(), List.of());
        }

        public Verified {
            methods = List.copyOf(methods);
            principalTags = Map.copyOf(principalTags);
            transitiveTagKeys = List.copyOf(transitiveTagKeys);
        }

        /** The issuer without the scheme a token signed with a pool's own key gives it, as IAM and a login name it. */
        public String issuerHost() {
            return issuer.startsWith(SCHEME) ? issuer.substring(SCHEME.length()) : issuer;
        }

        public Map<String, List<String>> trustClaims() {
            return Map.of("aud", List.of(poolId), "sub", List.of(identityId), "amr", methods);
        }
    }

    public String mint(IdentityPool pool, CognitoIdentity identity, long durationSeconds) {
        if (durationSeconds < 1 || durationSeconds > 86400) {
            throw new AwsException("InvalidParameterException", "TokenDuration must be between 1 and 86400.", 400);
        }
        CognitoIdentityKey key = keyFor(pool, identity.region());
        List<String> methods = identity.authenticated()
                ? List.of("authenticated", pool.getDeveloperProviderName()) : List.of("unauthenticated");
        Instant now = Instant.now();
        try {
            PrivateKey privateKey = KeyFactory.getInstance("RSA").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key.privateKey())));
            return CompactJws.sign(mapper.writeValueAsBytes(Map.of("alg", "RS512", "typ", "JWT", "kid", key.keyId())),
                    mapper.writeValueAsBytes(Map.of("iss", issuer(identity.region()), "sub", identity.identityId(),
                            "aud", pool.getIdentityPoolId(), "amr", methods, "iat", now.getEpochSecond(),
                            "exp", now.plusSeconds(durationSeconds).getEpochSecond())),
                    privateKey, "SHA512withRSA");
        } catch (GeneralSecurityException | JacksonException e) {
            throw new IllegalStateException("Unable to sign Cognito identity token", e);
        }
    }

    /** Routes recognizable Cognito tokens before STS's unrelated legacy unknown-issuer fallback. */
    public boolean recognizes(String token) {
        JsonNode header = part(token, 0);
        JsonNode claims = part(token, 1);
        return JsonNodes.asText(header.path("kid"), "").startsWith("cognito-")
                || JsonNodes.asText(claims.path("iss"), "").contains("cognito-identity.")
                || (CognitoIdentityService.isIdentityId(JsonNodes.asText(claims.path("aud"), ""))
                    && CognitoIdentityService.isIdentityId(JsonNodes.asText(claims.path("sub"), "")));
    }

    public Verified verify(String token) {
        if (verifier.isUnsigned(token)) {
            throw invalid(StsRefusals.UNSIGNED);
        }
        String keyId = part(token, 0).path("kid").asString();
        List<CognitoIdentityKey> matches = keys instanceof AccountAwareStorageBackend<CognitoIdentityKey> aware
                ? aware.findAllAccountEntries(keyId).stream()
                        .filter(e -> e.accountId().equals(e.value().accountId())).map(e -> e.value()).toList()
                : keys.get(keyId).stream().toList();
        List<TrustedSigningKey> poolKeys = identities == null
                ? List.of() : identities.trustedSigningKeys(keyId);
        if (matches.size() + poolKeys.size() != 1) {
            throw invalid(StsRefusals.KEY_NOT_FOUND);
        }
        return verify(token, matches.isEmpty() ? poolKeys.getFirst() : trusted(matches.getFirst()));
    }

    /**
     * What a token given to a guest of a pool deleted since says, verified as every other. Empty for one that is none:
     * of a pool that is there or had the basic flow off, of a signed-in identity or one that was deleted before.
     */
    Optional<Verified> verifyOfDeletedPool(String token) {
        Instant now = Instant.now();
        deletedPools.values().removeIf(pool -> !now.isBefore(pool.until()));
        DeletedPool pool = deletedPools.get(JsonNodes.asText(part(token, 0).path("kid"), ""));
        if (pool == null || verifier.isUnsigned(token)) {
            return Optional.empty();
        }
        Verified verified = verify(token, trusted(pool.key()));
        return Optional.of(verified).filter(guest -> guest.methods().equals(List.of("unauthenticated"))
                && pool.identityIds().contains(guest.identityId()));
    }

    private static TrustedSigningKey trusted(CognitoIdentityKey key) {
        try {
            RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(key.publicKey())));
            return new TrustedSigningKey(key.keyId(), publicKey, issuer(key.region()), key.identityPoolId(),
                    key.accountId(), key.region());
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw invalid("The Cognito identity token is invalid.");
        }
    }

    private Verified verify(String token, TrustedSigningKey key) {
        String region = key.region();
        WebIdentityToken verified;
        try {
            verified = verifier.verifyRs512(token, key.publicKey(), key.issuer(), key.poolId());
        } catch (WebIdentityTokenVerifier.ExpiredTokenException e) {
            throw new AwsException("ExpiredTokenException", StsRefusals.EXPIRED, 400);
        } catch (WebIdentityTokenVerifier.InvalidSignatureException e) {
            throw invalid(StsRefusals.NOT_VALIDATED);
        } catch (WebIdentityTokenVerifier.InvalidTokenException | IllegalArgumentException e) {
            throw invalid("The Cognito identity token is invalid.");
        }
        JsonNode claimSet = part(token, 1);
        JsonNode amr = claimSet.path("amr");
        List<String> methods = new ArrayList<>();
        if (amr.isArray()) {
            amr.forEach(value -> {
                if (value.isString()) {
                    methods.add(value.asString());
                }
            });
        }
        boolean authenticated = methods.contains("authenticated");
        boolean unauthenticated = methods.contains("unauthenticated");
        if (!CognitoIdentityService.isIdentityId(verified.subject())
                || !verified.subject().startsWith(region + ":")
                || authenticated == unauthenticated || methods.size() != amr.size()
                || (unauthenticated && methods.size() != 1)
                || !claimSet.path("iat").isIntegralNumber() || !claimSet.path("iat").canConvertToLong()
                || !claimSet.path("exp").isIntegralNumber() || !claimSet.path("exp").canConvertToLong()
                || claimSet.path("exp").asLong() <= claimSet.path("iat").asLong()
                || claimSet.path("exp").asLong() - claimSet.path("iat").asLong() > 86400
                || claimSet.path("iat").asLong() > Instant.now().plusSeconds(60).getEpochSecond()) {
            throw invalid("The Cognito identity token claims are invalid.");
        }
        return new Verified(verified.issuer(), key.poolId(), verified.subject(), key.accountId(), region, methods,
                verified.principalTags(), verified.transitiveTagKeys());
    }

    public List<SigningKeyView> listSigningKeys() {
        List<CognitoIdentityKey> owned = keys instanceof AccountAwareStorageBackend<CognitoIdentityKey> aware
                ? aware.scanAllAccountEntries(value -> true).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().accountId()))
                        .map(entry -> entry.value()).toList()
                : keys.scan(value -> true);
        List<SigningKeyView> result = new ArrayList<>();
        for (CognitoIdentityKey key : Stream.concat(owned.stream(), deletedPools.values().stream()
                .map(DeletedPool::key)).toList()) {
            try {
                RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                        new X509EncodedKeySpec(Base64.getDecoder().decode(key.publicKey())));
                result.add(new SigningKeyView(key.keyId(), publicKey));
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new IllegalStateException("Unable to read Cognito identity public signing key", e);
            }
        }
        return result;
    }

    /**
     * Deletes the key of a deleted pool. A token AWS gave a guest before still assumes a role at STS until it ends, as
     * its evaluation suite records it, so the public half is kept in memory for as long as such a token lasts.
     */
    synchronized void onPoolDeleted(@Observes IdentityPoolDeleted deleted) {
        IdentityPool pool = deleted.pool();
        for (CognitoIdentityKey key : keysOf(pool)) {
            AccountAwareStorageBackend.deleteInAccount(keys, key.accountId(), key.keyId());
            if (pool.isAllowClassicFlow()) {
                CognitoIdentityKey publicHalf = new CognitoIdentityKey(key.keyId(), key.identityPoolId(),
                        key.accountId(), key.region(), key.publicKey(), null);
                deletedPools.put(key.keyId(), new DeletedPool(publicHalf, deleted.identityIds(),
                        deleted.at().plusSeconds(OPEN_ID_TOKEN_SECONDS)));
            }
        }
    }

    @Override
    public void clear() {
        deletedPools.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        deletedPools.values().removeIf(pool -> accountId.equals(pool.key().accountId()));
    }

    private List<CognitoIdentityKey> keysOf(IdentityPool pool) {
        List<CognitoIdentityKey> owned = keys instanceof AccountAwareStorageBackend<CognitoIdentityKey> aware
                ? aware.scanForAccount(pool.getAccountId(), value -> true) : keys.scan(value -> true);
        return owned.stream().filter(key -> pool.getIdentityPoolId().equals(key.identityPoolId())
                && pool.getAccountId().equals(key.accountId())).toList();
    }

    private synchronized CognitoIdentityKey keyFor(IdentityPool pool, String region) {
        List<CognitoIdentityKey> held = keysOf(pool);
        if (!held.isEmpty()) {
            return held.getFirst();
        }
        if (identities != null) {
            // A pool deleted since the request found it gets no key again.
            identities.publicPool(pool.getIdentityPoolId(), region);
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            CognitoIdentityKey key = new CognitoIdentityKey("cognito-" + UUID.randomUUID(), pool.getIdentityPoolId(),
                    pool.getAccountId(), region, Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
                    Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
            if (keys instanceof AccountAwareStorageBackend<CognitoIdentityKey> aware) {
                aware.putAllAtomicallyForAccount(pool.getAccountId(), Map.of(key.keyId(), key));
            } else {
                keys.putAllAtomically(Map.of(key.keyId(), key));
            }
            return key;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to create Cognito identity signing key", e);
        }
    }

    private JsonNode part(String token, int index) {
        try {
            String[] parts = token == null ? new String[0] : token.split("\\.", -1);
            if (parts.length == 3) {
                JsonNode value = mapper.readTree(Base64.getUrlDecoder().decode(parts[index]));
                return value == null ? mapper.createObjectNode() : value;
            }
        } catch (JacksonException | IllegalArgumentException ignored) {
            // An untrusted probe is not authorization; the verifier supplies the refusal.
        }
        return mapper.createObjectNode();
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidIdentityToken", message, 400);
    }
}
