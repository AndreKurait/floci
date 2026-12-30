package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StsRefusals;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.IdentityPoolDeleted;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.SigningKeyView;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.TrustedSigningKey;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Locally signed Cognito identity tokens, verified independently of IAM enforcement mode. */
@ApplicationScoped
public class CognitoIdentityTokens implements Resettable, AccountPurgeable {
    static final Set<String> GLOBAL_ISSUER_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-1", "us-west-2", "ap-northeast-1", "ap-northeast-2", // partition-literal: Published legacy global identity issuer region set.
            "ap-northeast-3", "ap-south-1", "ap-southeast-1", "ap-southeast-2", "ca-central-1", // partition-literal: Published legacy global identity issuer region set.
            "eu-central-1", "eu-north-1", "eu-west-1", "eu-west-2", "eu-west-3", "sa-east-1"); // partition-literal: Published legacy global identity issuer region set.
    private final ObjectMapper mapper;
    private final WebIdentityTokenVerifier verifier;
    private final CognitoIdentityService identities;
    /** By the ID of its signing key. Not stored, so a restart ends the tokens of its guests, too. */
    private final Map<String, DeletedPool> deletedPools = new ConcurrentHashMap<>();

    /** What is kept of a deleted pool while a token of one of its guests can last: its key without the private half. */
    private record DeletedPool(TrustedSigningKey key, Set<String> identityIds, Instant until) {}

    @Inject
    public CognitoIdentityTokens(ObjectMapper mapper, WebIdentityTokenVerifier verifier,
                                 CognitoIdentityService identities) {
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
        List<TrustedSigningKey> matches = identities.trustedSigningKeys(keyId);
        if (matches.size() != 1) {
            throw invalid(StsRefusals.KEY_NOT_FOUND);
        }
        return verify(token, matches.getFirst());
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
        Verified verified = verify(token, pool.key());
        return Optional.of(verified).filter(guest -> guest.methods().equals(List.of("unauthenticated"))
                && pool.identityIds().contains(guest.identityId()));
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

    /** The public keys of the deleted pools whose guests' tokens can still last. */
    public List<SigningKeyView> listSigningKeys() {
        return deletedPools.values().stream()
                .map(pool -> new SigningKeyView(pool.key().keyId(), pool.key().publicKey())).toList();
    }

    /**
     * Keeps the public half of a deleted pool's key in memory. A token AWS gave a guest before still assumes a role at
     * STS until it ends, as its evaluation suite records it.
     */
    synchronized void onPoolDeleted(@Observes IdentityPoolDeleted deleted) {
        IdentityPool pool = deleted.pool();
        if (pool.allowsClassicFlow()) {
            identities.trustedSigningKey(pool).ifPresent(key -> deletedPools.put(key.keyId(), new DeletedPool(key,
                    deleted.identityIds(), deleted.at().plusSeconds(CognitoIdentityService.PUBLIC_TOKEN_DURATION_SECONDS))));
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
