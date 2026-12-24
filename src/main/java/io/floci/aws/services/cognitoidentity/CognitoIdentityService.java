package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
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
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Amazon Cognito Identity (federated identity pools) management plane.
 *
 * <p>Pool ids follow the AWS format {@code <region>:<uuid>} and pool ARNs the documented
 * {@code arn:aws:cognito-identity:<region>:<account>:identitypool/<poolId>} form, so a caller
 * that parses either gets the same structure it would from AWS.
 */
@ApplicationScoped
public class CognitoIdentityService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(CognitoIdentityService.class);

    private static final Pattern IDENTITY_POOL_NAME = Pattern.compile("[\\w\\s+=,.@-]+");
    private static final Pattern DEVELOPER_PROVIDER_NAME = Pattern.compile("[\\w._-]+");
    private static final Pattern IDENTITY_ID = Pattern.compile("[\\w-]+:[0-9a-f-]+");
    private static final Pattern IDENTITY_POOL_ID = IDENTITY_ID;
    private static final int MAX_IDENTITY_POOL_ID_LENGTH = 55;
    // A Logins key naming a user pool as AWS documents it: cognito-idp.<region>.<DNS suffix>/<user pool id>.
    private static final Pattern USER_POOL_PROVIDER =
            Pattern.compile("cognito-idp\\.([a-z0-9-]+)\\.([a-z0-9.-]+)/([^/]+)");
    private static final Set<String> ROLE_TYPES = Set.of("authenticated", "unauthenticated");
    private static final Set<String> ROLE_MAPPING_TYPES = Set.of("Token", "Rules");
    private static final String ARN_RESOURCE_PREFIX = CognitoIdentityResourceType.IDENTITY_POOL.prefix();
    /**
     * Commercial AWS Regions where Cognito Identity OpenID tokens use the global issuer host
     * ({@code cognito-identity.amazonaws.com}) rather than a regional host.
     */
    private static final Set<String> GLOBAL_ISSUER_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-1", "us-west-2", // partition-literal: AWS Cognito global-issuer legacy region
            "ap-northeast-1", "ap-northeast-2", "ap-northeast-3", // partition-literal: AWS Cognito global-issuer legacy region
            "ap-south-1", "ap-southeast-1", "ap-southeast-2", // partition-literal: AWS Cognito global-issuer legacy region
            "ca-central-1", // partition-literal: AWS Cognito global-issuer legacy region
            "eu-central-1", "eu-north-1", "eu-west-1", "eu-west-2", "eu-west-3", // partition-literal: AWS Cognito global-issuer legacy region
            "sa-east-1"); // partition-literal: AWS Cognito global-issuer legacy region
    private static final String AWS_TAGS_CLAIM = "https://aws.amazon.com/tags";
    private static final int MAX_LIST_RESULTS = 60;
    private static final int MAX_LOGINS = 10;
    private static final int MAX_LOGIN_PROVIDER_LENGTH = 128;
    private static final int MAX_LOGIN_TOKEN_LENGTH = 50000;
    private static final List<String> LOGIN_PROVIDER_RULES =
            SmithyValidationErrors.constraintSet(1, MAX_LOGIN_PROVIDER_LENGTH, null, null);
    private static final List<String> LOGIN_TOKEN_RULES =
            SmithyValidationErrors.constraintSet(1, MAX_LOGIN_TOKEN_LENGTH, null, null);
    private static final int MAX_PRINCIPAL_TAGS = 50;
    private static final int MAX_PRINCIPAL_TAG_KEY_LENGTH = 128;
    private static final int MAX_PRINCIPAL_TAG_VALUE_LENGTH = 256;
    private static final long MIN_TOKEN_DURATION_SECONDS = 1L;
    private static final long MAX_TOKEN_DURATION_SECONDS = 86400L;
    private static final long DEFAULT_TOKEN_DURATION_SECONDS = 900L;

    private final StorageBackend<String, IdentityPool> pools;
    private final RegionResolver regionResolver;
    private final StorageBackend<String, CognitoIdentity> identities;
    private final ObjectMapper objectMapper;
    private final CognitoService userPools;

    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, JacksonConfig.jsonMapper(), null);
    }

    @Inject
    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver,
                                  ObjectMapper objectMapper, CognitoService userPools) {
        this.pools = storageFactory.create("cognitoidentity", "cognitoidentity-pools.json",
                new TypeReference<Map<String, IdentityPool>>() {});
        this.regionResolver = regionResolver;
        this.identities = storageFactory.create("cognitoidentity", "cognitoidentity-identities.json",
                new TypeReference<Map<String, CognitoIdentity>>() {});
        this.objectMapper = objectMapper;
        this.userPools = userPools;
    }

    // ──────────────────────────── Identity pools ────────────────────────────

    public IdentityPool createIdentityPool(IdentityPool spec, String region) {
        validatePoolConfiguration(spec);

        String identityPoolId = region + ":" + UUID.randomUUID();
        spec.setIdentityPoolId(identityPoolId);
        spec.setArn(regionResolver.buildArn("cognito-identity", region, ARN_RESOURCE_PREFIX + identityPoolId));
        spec.setAccountId(regionResolver.getAccountId());
        spec.setCreatedAt(Instant.now());

        pools.put(storageKey(region, identityPoolId), spec);
        LOG.infov("Created Cognito identity pool: {0}", identityPoolId);
        return spec;
    }

    public IdentityPool describeIdentityPool(String identityPoolId, String region) {
        requireIdentityPoolId(identityPoolId);
        return pools.get(storageKey(region, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 404));
    }

    /**
     * {@code UpdateIdentityPool} takes the whole {@code IdentityPool} shape and replaces the
     * stored pool with it: a member the caller omits is reset to its default rather than
     * carried over. The roles, role mappings and principal-tag maps are set by their own
     * operations and are not part of the shape, so they survive the replace. The shape carries
     * the tags, so the replace runs one at a time with the tag calls, which never write back a
     * pool it replaced.
     */
    public synchronized IdentityPool updateIdentityPool(IdentityPool spec, String region) {
        IdentityPool existing = describeIdentityPool(spec.getIdentityPoolId(), region);
        validatePoolConfiguration(spec);
        if (existing.getDeveloperProviderName() != null
                && !existing.getDeveloperProviderName().equals(spec.getDeveloperProviderName())) {
            throw new AwsException("InvalidParameterException",
                    "DeveloperProviderName cannot be changed after it is set.", 400);
        }

        spec.setArn(existing.getArn());
        spec.setAccountId(existing.getAccountId());
        spec.setCreatedAt(existing.getCreatedAt());
        spec.setRoles(existing.getRoles());
        spec.setRoleMappings(existing.getRoleMappings());
        spec.setPrincipalTagAttributeMaps(existing.getPrincipalTagAttributeMaps());
        spec.setDeveloperIdentities(existing.getDeveloperIdentities());
        spec.setSigningKeyId(existing.getSigningKeyId());
        spec.setSigningPublicKey(existing.getSigningPublicKey());
        spec.setSigningPrivateKey(existing.getSigningPrivateKey());

        pools.put(storageKey(region, spec.getIdentityPoolId()), spec);
        LOG.infov("Updated Cognito identity pool: {0}", spec.getIdentityPoolId());
        return spec;
    }

    public synchronized void deleteIdentityPool(String identityPoolId, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        Set<String> identityKeys = new LinkedHashSet<>();
        poolIdentities(pool, region).forEach(identity -> identityKeys.add(identity.identityId()));
        deleteForAccount(pool.getAccountId(), identityKeys);
        pools.delete(storageKey(region, identityPoolId));
        LOG.infov("Deleted Cognito identity pool: {0}", identityPoolId);
    }

    /**
     * Returns one page of pools ordered by pool id. The pagination token is the index of the
     * first pool of the next page, which keeps the token stable for the common case of a pool
     * set that only grows.
     */
    public Page listIdentityPools(Integer maxResults, String nextToken, String region) {
        int limit = maxResults == null ? MAX_LIST_RESULTS : maxResults;
        if (limit < 1 || limit > MAX_LIST_RESULTS) {
            throw new AwsException("InvalidParameterException",
                    "MaxResults must be between 1 and " + MAX_LIST_RESULTS + ".", 400);
        }
        int offset = parseToken(nextToken);

        String regionPrefix = region + "::";
        List<IdentityPool> ordered = pools.scan(key -> key.startsWith(regionPrefix)).stream()
                .sorted(Comparator.comparing(IdentityPool::getIdentityPoolId))
                .toList();
        if (offset >= ordered.size()) {
            return new Page(List.of(), null);
        }
        int end = Math.min(offset + limit, ordered.size());
        return new Page(ordered.subList(offset, end), end < ordered.size() ? String.valueOf(end) : null);
    }

    // ──────────────────────────── Pool roles ────────────────────────────

    /** Replaces the pool's roles and role mappings; an empty map of roles leaves it none. */
    public synchronized IdentityPool setIdentityPoolRoles(String identityPoolId, Map<String, String> roles,
                                                          JsonNode roleMappings, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (roles == null) {
            throw new AwsException("InvalidParameterException", "Roles is required.", 400);
        }
        for (Map.Entry<String, String> entry : roles.entrySet()) {
            if (!ROLE_TYPES.contains(entry.getKey())) {
                throw new AwsException("InvalidParameterException",
                        "Role key '" + entry.getKey() + "' must be one of authenticated, unauthenticated.", 400);
            }
            if (entry.getValue() == null || entry.getValue().isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "Role ARN for '" + entry.getKey() + "' must not be empty.", 400);
            }
        }
        validateRoleMappings(roleMappings);

        pool.setRoles(new LinkedHashMap<>(roles));
        pool.setRoleMappings(roleMappings != null && roleMappings.isObject() ? roleMappings : null);
        pools.put(storageKey(region, identityPoolId), pool);
        return pool;
    }

    public IdentityPool getIdentityPoolRoles(String identityPoolId, String region) {
        return describeIdentityPool(identityPoolId, region);
    }

    // ──────────────────────── Principal tag attribute maps ────────────────────────

    public synchronized PrincipalTagAttributeMap setPrincipalTagAttributeMap(String identityPoolId,
                                                                             String identityProviderName,
                                                                             Boolean useDefaults,
                                                                             Map<String, String> principalTags,
                                                                             String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (identityProviderName == null || identityProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityProviderName is required.", 400);
        }

        PrincipalTagAttributeMap attributeMap = new PrincipalTagAttributeMap();
        attributeMap.setIdentityProviderName(identityProviderName);
        attributeMap.setUseDefaults(useDefaults != null && useDefaults);
        attributeMap.setPrincipalTags(principalTags != null ? new LinkedHashMap<>(principalTags) : new LinkedHashMap<>());

        if (attributeMap.isUseDefaults() || !attributeMap.getPrincipalTags().isEmpty()) {
            pool.getPrincipalTagAttributeMaps().put(identityProviderName, attributeMap);
        } else {
            // It maps nothing, as for a provider none was ever set for.
            pool.getPrincipalTagAttributeMaps().remove(identityProviderName);
        }
        pools.put(storageKey(region, identityPoolId), pool);
        return attributeMap;
    }

    /**
     * A provider with no attribute map is not an error in AWS. The read returns the provider
     * with an empty map, so an unset provider yields defaults rather than a not-found.
     */
    public PrincipalTagAttributeMap getPrincipalTagAttributeMap(String identityPoolId, String identityProviderName,
                                                                String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (identityProviderName == null || identityProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityProviderName is required.", 400);
        }
        PrincipalTagAttributeMap attributeMap = pool.getPrincipalTagAttributeMaps().get(identityProviderName);
        if (attributeMap != null) {
            return attributeMap;
        }
        PrincipalTagAttributeMap empty = new PrincipalTagAttributeMap();
        empty.setIdentityProviderName(identityProviderName);
        return empty;
    }

    // ──────────────────────────── Identities ────────────────────────────

    /**
     * {@code GetId}: the identity the logins resolve to, with each login not yet linked linked to it, or a new
     * identity holding them all. With no login, a new unauthenticated identity each call; Floci serves no read of
     * identities, so it keeps none of those.
     *
     * <p>Logins are refused before anything is linked, in AWS's order. A login of the developer provider is refused:
     * its users sign in through {@code GetOpenIdTokenForDeveloperIdentity}, which takes the developer's credentials,
     * and this call takes none. Then, entry by entry in provider-name order: a login whose provider issues OpenID
     * Connect identity tokens (a user pool, or one of the pool's OpenID Connect providers) must be one, issued by that
     * provider and not expired, and a user pool's must carry the user pool's signature and an {@code aud}; the pool
     * must be configured with the provider, and with the app client a user pool token names; and a user pool provider
     * entry with {@code ServerSideTokenCheck} on asks the user pool whether the token's user still signs in. AWS
     * checks a token "is valid and from the configured provider", "is not expired" and "matches the application
     * identifier created with that provider" whatever that setting (Developer Guide, "Identity pools authentication
     * flow"). An OpenID Connect provider's keys are on its own servers, which Floci does not ask, so its signature
     * goes unchecked.
     *
     * <p>The checks and the links read one configuration: they run under the lock {@code UpdateIdentityPool} takes,
     * so a provider an update removes links nothing once the update is done.
     */
    public String getId(String identityPoolId, Map<String, String> logins, String region) {
        validateGetId(identityPoolId, logins);
        return resolveIdentity(identityPoolId, logins, region);
    }

    private static void validateGetId(String identityPoolId, Map<String, String> logins) {
        List<String> violations = new ArrayList<>();
        if (identityPoolId == null) {
            violations.add(SmithyValidationErrors.notNull("identityPoolId"));
        } else {
            String length = SmithyValidationErrors.lengthOutOfRange("identityPoolId", identityPoolId, 1,
                    MAX_IDENTITY_POOL_ID_LENGTH);
            if (length != null) {
                violations.add(length);
            }
            if (!IDENTITY_POOL_ID.matcher(identityPoolId).matches()) {
                violations.add(SmithyValidationErrors.pattern("identityPoolId", identityPoolId,
                        IDENTITY_POOL_ID.pattern()));
            }
        }
        String loginCount = logins == null ? null : SmithyValidationErrors.sizeOutOfRange("logins", logins.size(), 0,
                MAX_LOGINS);
        if (loginCount != null) {
            violations.add(loginCount);
        }
        // A login token is sensitive in the model, so neither half of an entry is quoted back.
        if (logins != null && logins.keySet().stream().anyMatch(provider -> !lengthWithin(provider,
                MAX_LOGIN_PROVIDER_LENGTH))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapKeys("logins", null,
                    LOGIN_PROVIDER_RULES));
        }
        if (logins != null && logins.values().stream().anyMatch(token -> !lengthWithin(token,
                MAX_LOGIN_TOKEN_LENGTH))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapValues("logins", null,
                    LOGIN_TOKEN_RULES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static boolean lengthWithin(String value, int max) {
        return value != null && !value.isEmpty() && value.length() <= max;
    }

    private synchronized String resolveIdentity(String identityPoolId, Map<String, String> logins, String region) {
        return resolveIdentity(describeIdentityPool(identityPoolId, region), logins, region);
    }

    private String resolveIdentity(IdentityPool pool, Map<String, String> logins, String region) {
        Map<String, String> presented = new TreeMap<>(logins == null ? Map.of() : logins);
        if (presented.isEmpty()) {
            if (!pool.isAllowUnauthenticatedIdentities()) {
                throw new AwsException("NotAuthorizedException",
                        "Unauthenticated access is not supported for this identity pool.", 400);
            }
            CognitoIdentity identity = newIdentity(pool, region, false, List.of());
            putIdentity(identity);
            return identity.identityId();
        }
        refuseLogins(pool, presented);
        return linkLogins(pool, loginKeys(pool, presented), region);
    }

    private void refuseLogins(IdentityPool pool, Map<String, String> presented) {
        String developerProviderName = pool.getDeveloperProviderName();
        if (developerProviderName != null && presented.containsKey(developerProviderName)) {
            throw new AwsException("InvalidParameterException", "Please provide a valid public provider", 400);
        }
        presented.forEach((provider, token) -> refusePresentedToken(pool, provider, token));
        presented.forEach((provider, token) -> refuseUntrustedProvider(pool, provider, token));
        presented.forEach((provider, token) -> refuseInactiveToken(pool, provider, token));
    }

    /** The identity the logins resolve to, with the unlinked ones linked to it, or a new identity holding them all. */
    private String linkLogins(IdentityPool pool, Map<String, String> loginKeys, String region) {
        Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
        String identityId = null;
        for (String loginKey : loginKeys.values()) {
            String owner = linked.get(loginKey);
            if (owner != null && identityId != null && !owner.equals(identityId)) {
                throw new AwsException("ResourceConflictException", "Cannot merge these identities.", 400);
            }
            identityId = owner != null ? owner : identityId;
        }
        if (identityId != null) {
            // An identity holds one user of each provider, so a second user of a provider it holds is not linked.
            for (Map.Entry<String, String> login : loginKeys.entrySet()) {
                String held = login.getKey() + ":";
                String resolved = identityId;
                boolean holdsAnotherUser = linked.entrySet().stream()
                        .anyMatch(entry -> entry.getValue().equals(resolved) && entry.getKey().startsWith(held)
                                && !entry.getKey().equals(login.getValue()));
                if (holdsAnotherUser) {
                    throw new AwsException("ResourceConflictException", "Cannot link these logins.", 400);
                }
            }
        } else {
            identityId = region + ":" + UUID.randomUUID();
        }
        putIdentity(resolvedIdentity(pool, identityId, List.of(), region));
        if (link(linked, loginKeys.values(), identityId)) {
            pool.setDeveloperIdentities(linked);
            putPool(pool);
        }
        return identityId;
    }

    /**
     * The storage key of each login, by the provider name it is linked under. A user pool keyed by its documented
     * name and by the issuer of a Floci token is one provider, so two such logins are one login when they name one
     * user, and a second user of a provider otherwise, which an identity does not hold.
     */
    private Map<String, String> loginKeys(IdentityPool pool, Map<String, String> logins) {
        Map<String, String> loginKeys = new LinkedHashMap<>();
        logins.forEach((provider, token) -> {
            String named = configuredProviderName(pool, provider);
            String loginKey = loginStorageKey(named, token, pool.getDeveloperProviderName());
            String other = loginKeys.putIfAbsent(named, loginKey);
            if (other != null && !other.equals(loginKey)) {
                throw new AwsException("ResourceConflictException", "Cannot link these logins.", 400);
            }
        });
        return loginKeys;
    }

    // Links each login to the identity; whether that changed what the pool holds.
    private static boolean link(Map<String, String> linked, Collection<String> loginKeys, String identityId) {
        boolean modified = false;
        for (String loginKey : loginKeys) {
            if (!identityId.equals(linked.put(loginKey, identityId))) {
                modified = true;
            }
        }
        return modified;
    }

    /**
     * A login of a provider that issues OpenID Connect identity tokens, any user pool or one of the pool's OpenID
     * Connect providers, must be one, issued by that provider, and not expired. The issuer is read first, from the
     * claims alone: a token naming another issuer is refused for that whatever else is wrong with it, and so is an
     * OpenID Connect provider's token naming none, as nothing else ties it to the provider. A user pool's token must
     * carry the signature of the user pool that issued it, and an {@code aud}, which an access token does not carry.
     */
    private void refusePresentedToken(IdentityPool pool, String provider, String token) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (userPoolId.isEmpty() && !openIdConnectProviderUrls(pool).contains(provider)) {
            return;
        }
        JsonNode claims = readableClaims(token);
        String issuer = claims == null ? null : JsonNodes.asText(claims.path("iss"), null);
        if (issuer != null || (claims != null && userPoolId.isEmpty())) {
            // A Floci user pool signs its tokens with its own issuer, the one a client reads its keys from.
            boolean sameIssuer = issuer != null && (userPoolId.isPresent()
                    ? issuer.equals(userPools.getIssuer(userPoolId.get()))
                    : withoutScheme(issuer).equals(provider));
            if (!sameIssuer) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Issuer doesn't match providerName", 400);
            }
        }
        if (claims == null || !signed(token)) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Not a valid OpenId Connect identity token.", 400);
        }
        if (userPoolId.isPresent()) {
            if (!userPoolId.equals(inAccountOfUserPool(pool, userPoolId.get(),
                    () -> userPools.verifiedIssuingPoolId(token)))) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Couldn't verify signed token.", 400);
            }
            if (JsonNodes.asText(claims.path("aud"), "").isBlank()) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Missing a required claim: aud", 400);
            }
        }
        JsonNode expiry = claims.path("exp");
        long now = Instant.now().getEpochSecond();
        if (expiry.isNumber() && now >= expiry.longValue()) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Token expired: " + now + " >= " + expiry.longValue(), 400);
        }
    }

    /**
     * The pool must be configured with the provider of every login, and a user pool login with the app client its
     * token was issued to, its {@code aud}.
     */
    private void refuseUntrustedProvider(IdentityPool pool, String provider, String token) {
        if (provider.equals(pool.getDeveloperProviderName()) || isConfiguredLoginProvider(pool, provider)) {
            if (namedUserPoolId(provider).isPresent() && appClientEntries(pool, provider, token).isEmpty()) {
                throw new AwsException("NotAuthorizedException",
                        "Token is not from a supported provider of this identity pool.", 400);
            }
            return;
        }
        boolean configuresNoProvider = pool.getSupportedLoginProviders().isEmpty()
                && pool.getCognitoIdentityProviders().isEmpty()
                && pool.getOpenIdConnectProviderArns().isEmpty()
                && pool.getSamlProviderArns().isEmpty()
                && (pool.getDeveloperProviderName() == null || pool.getDeveloperProviderName().isBlank());
        throw new AwsException("NotAuthorizedException", configuresNoProvider
                ? "Identity pool - " + pool.getIdentityPoolId() + " does not have identity providers configured."
                : "Token is not from a supported provider of this identity pool.", 400);
    }

    // A user pool provider entry with ServerSideTokenCheck on takes a token only while its user pool stands behind it,
    // the entry of the user pool and of the app client the token names.
    private void refuseInactiveToken(IdentityPool pool, String provider, String token) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (userPoolId.isEmpty()) {
            return;
        }
        boolean checked = appClientEntries(pool, provider, token).stream()
                .anyMatch(CognitoIdentityProvider::isServerSideTokenCheck);
        if (checked && inAccountOfUserPool(pool, userPoolId.get(),
                () -> userPools.identityTokenIsInactive(userPoolId.get(), token))) {
            throw new AwsException("NotAuthorizedException", "Token is inactive", 400);
        }
    }

    // The app clients that the pool's provider entries name tell which account's user pool is meant.
    private <T> T inAccountOfUserPool(IdentityPool pool, String userPoolId, Supplier<T> call) {
        List<String> clientIds = pool.getCognitoIdentityProviders().stream()
                .filter(entry -> namedUserPoolId(entry.getProviderName()).filter(userPoolId::equals).isPresent())
                .map(CognitoIdentityProvider::getClientId)
                .filter(clientId -> clientId != null && !clientId.isBlank())
                .toList();
        return userPools.inAccountOf(userPoolId, clientIds, call);
    }

    // The pool's provider entries of the user pool a provider name names whose app client is the token's aud; an
    // entry naming no client takes any.
    private List<CognitoIdentityProvider> appClientEntries(IdentityPool pool, String provider, String token) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        JsonNode claims = readableClaims(token);
        String audience = claims == null ? null : JsonNodes.asText(claims.path("aud"), null);
        return pool.getCognitoIdentityProviders().stream()
                .filter(entry -> userPoolId.equals(namedUserPoolId(entry.getProviderName())))
                .filter(entry -> entry.getClientId() == null || entry.getClientId().isBlank()
                        || entry.getClientId().equals(audience))
                .toList();
    }

    /**
     * The user pool a provider name names: {@code cognito-idp.<region>.<DNS suffix>/<user pool id>}, the form AWS
     * documents, with the DNS suffix of the region's partition, or the issuer of a Floci user pool without its
     * scheme, the {@code iss} its tokens carry.
     */
    private Optional<String> namedUserPoolId(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        Matcher documented = USER_POOL_PROVIDER.matcher(provider);
        if (documented.matches() && documented.group(2).equals(dnsSuffix(documented.group(1)))) {
            return Optional.of(documented.group(3));
        }
        String userPoolId = provider.substring(provider.lastIndexOf('/') + 1);
        return !userPoolId.isEmpty() && withoutScheme(userPools.getIssuer(userPoolId)).equals(provider)
                ? Optional.of(userPoolId) : Optional.empty();
    }

    /**
     * The name a login is linked under: for a user pool, the provider name the pool is configured with, so a login
     * keyed by the Floci issuer and one keyed by the documented name are one login; any other name as it is.
     */
    private String configuredProviderName(IdentityPool pool, String provider) {
        if (provider.equals(pool.getDeveloperProviderName())) {
            return provider;
        }
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (userPoolId.isEmpty()) {
            return provider;
        }
        return pool.getCognitoIdentityProviders().stream()
                .map(CognitoIdentityProvider::getProviderName)
                .filter(name -> userPoolId.equals(namedUserPoolId(name)))
                .findFirst()
                .orElse(provider);
    }

    private String dnsSuffix(String region) {
        return AwsPartitions.find(regionResolver.partitionForRegion(region))
                .map(AwsPartition::dnsSuffix)
                .orElseGet(() -> AwsRegions.dnsSuffixFor(region));
    }

    private static String withoutScheme(String url) {
        int scheme = url.indexOf("://");
        return scheme < 0 ? url : url.substring(scheme + 3);
    }

    // ──────────────────────── Developer OpenID tokens ────────────────────────

    public synchronized DeveloperOpenIdToken getOpenIdTokenForDeveloperIdentity(
            String identityPoolId,
            String requestedIdentityId,
            Map<String, String> logins,
            Map<String, String> principalTags,
            Long tokenDuration,
            String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (logins == null || logins.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Logins is required and must not be empty.", 400);
        }
        if (logins.size() > MAX_LOGINS) {
            throw new AwsException("InvalidParameterException",
                    "Logins cannot contain more than " + MAX_LOGINS + " entries.", 400);
        }
        for (Map.Entry<String, String> entry : logins.entrySet()) {
            String providerKey = entry.getKey();
            String loginValue = entry.getValue();
            if (providerKey == null || providerKey.isEmpty() || providerKey.length() > MAX_LOGIN_PROVIDER_LENGTH) {
                throw new AwsException("InvalidParameterException",
                        "Login provider name must be between 1 and " + MAX_LOGIN_PROVIDER_LENGTH + " characters.", 400);
            }
            if (loginValue == null || loginValue.isEmpty() || loginValue.length() > MAX_LOGIN_TOKEN_LENGTH) {
                throw new AwsException("InvalidParameterException",
                        "Login token must be between 1 and " + MAX_LOGIN_TOKEN_LENGTH + " characters.", 400);
            }
        }
        if (principalTags != null) {
            if (principalTags.size() > MAX_PRINCIPAL_TAGS) {
                throw new AwsException("InvalidParameterException",
                        "PrincipalTags cannot contain more than " + MAX_PRINCIPAL_TAGS + " entries.", 400);
            }
            for (Map.Entry<String, String> entry : principalTags.entrySet()) {
                String tagKey = entry.getKey();
                String tagValue = entry.getValue();
                if (tagKey == null || tagKey.isEmpty() || tagKey.length() > MAX_PRINCIPAL_TAG_KEY_LENGTH) {
                    throw new AwsException("InvalidParameterException",
                            "PrincipalTags key must be between 1 and " + MAX_PRINCIPAL_TAG_KEY_LENGTH
                                    + " characters.", 400);
                }
                if (tagValue == null || tagValue.isEmpty() || tagValue.length() > MAX_PRINCIPAL_TAG_VALUE_LENGTH) {
                    throw new AwsException("InvalidParameterException",
                            "PrincipalTags value must be between 1 and " + MAX_PRINCIPAL_TAG_VALUE_LENGTH
                                    + " characters.", 400);
                }
            }
        }
        String developerProviderName = pool.getDeveloperProviderName();
        if (developerProviderName == null || developerProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "IdentityPool '" + identityPoolId + "' does not have a DeveloperProviderName configured.", 400);
        }
        String developerUserIdentifier = logins.get(developerProviderName);
        if (developerUserIdentifier == null || developerUserIdentifier.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Logins must contain a non-empty entry for DeveloperProviderName '"
                            + developerProviderName + "'.", 400);
        }
        for (String providerKey : logins.keySet()) {
            if (!developerProviderName.equals(providerKey) && !isConfiguredLoginProvider(pool, providerKey)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid login token. Provider '" + providerKey
                                + "' is not configured for identity pool '" + identityPoolId + "'.", 400);
            }
        }
        long duration = tokenDuration == null ? DEFAULT_TOKEN_DURATION_SECONDS : tokenDuration;
        if (duration < MIN_TOKEN_DURATION_SECONDS || duration > MAX_TOKEN_DURATION_SECONDS) {
            throw new AwsException("InvalidParameterException",
                    "TokenDuration must be between " + MIN_TOKEN_DURATION_SECONDS
                            + " and " + MAX_TOKEN_DURATION_SECONDS + ".", 400);
        }
        if (requestedIdentityId != null
                && (requestedIdentityId.isEmpty() || requestedIdentityId.length() > 55
                        || !IDENTITY_ID.matcher(requestedIdentityId).matches())) {
            throw new AwsException("InvalidParameterException",
                    "Invalid IdentityId: " + requestedIdentityId, 400);
        }

        Map<String, String> developerIdentities = new LinkedHashMap<>(pool.getDeveloperIdentities());
        String developerKey = developerProviderName + ":" + developerUserIdentifier;
        String existingIdentityId = developerIdentities.get(developerKey);
        CognitoIdentity linkedIdentity = poolIdentities(pool, region).stream()
                .filter(identity -> identity.developerUserIdentifiers().contains(developerUserIdentifier))
                .findFirst().orElse(null);
        if (linkedIdentity != null) {
            if (existingIdentityId != null && !existingIdentityId.equals(linkedIdentity.identityId())) {
                throw new AwsException("ResourceConflictException", "Cannot merge these identities.", 400);
            }
            existingIdentityId = linkedIdentity.identityId();
        }
        String identityId;
        boolean poolModified = false;
        if (requestedIdentityId != null) {
            boolean recorded = poolIdentities(pool, region).stream()
                    .anyMatch(identity -> identity.identityId().equals(requestedIdentityId) && identity.active());
            if (!developerIdentities.containsValue(requestedIdentityId) && !recorded) {
                throw new AwsException("ResourceNotFoundException",
                        "Identity '" + requestedIdentityId + "' not found.", 404);
            }
            if (existingIdentityId != null && !existingIdentityId.equals(requestedIdentityId)) {
                throw new AwsException("DeveloperUserAlreadyRegisteredException",
                        "Developer user identifier '" + developerUserIdentifier
                                + "' is already registered with another identity.", 400);
            }
            identityId = requestedIdentityId;
        } else {
            identityId = existingIdentityId;
            if (identityId == null) {
                identityId = region + ":" + UUID.randomUUID();
            }
        }

        Map<String, String> loginKeys = loginKeys(pool, logins);
        for (Map.Entry<String, String> login : loginKeys.entrySet()) {
            String mapped = developerIdentities.get(login.getValue());
            if (mapped != null && !mapped.equals(identityId)) {
                if (login.getKey().equals(developerProviderName)) {
                    throw new AwsException("DeveloperUserAlreadyRegisteredException",
                            "Login '" + login.getKey() + "' is already registered with another identity.", 400);
                }
                throw new AwsException("ResourceConflictException",
                        "Login '" + login.getKey() + "' is already linked to another identity.", 400);
            }
        }

        if (ensureSigningKeys(pool)) {
            poolModified = true;
        }
        if (link(developerIdentities, loginKeys.values(), identityId)) {
            poolModified = true;
        }

        CognitoIdentity identity = resolvedIdentity(pool, identityId, List.of(developerUserIdentifier), region);
        String token = buildOpenIdToken(pool, identityId, developerProviderName, developerUserIdentifier,
                principalTags, duration, region);
        putIdentity(identity);
        if (poolModified) {
            pool.setDeveloperIdentities(developerIdentities);
            pools.put(storageKey(region, identityPoolId), pool);
        }
        return new DeveloperOpenIdToken(identityId, token);
    }

    public List<SigningKeyView> listSigningKeys() {
        List<IdentityPool> allPools;
        if (pools instanceof AccountAwareStorageBackend<IdentityPool> aware) {
            allPools = aware.scanAllAccountEntries(k -> true).stream()
                    .map(entry -> entry.value())
                    .toList();
        } else {
            allPools = pools.scan(k -> true);
        }
        List<SigningKeyView> result = new ArrayList<>();
        for (IdentityPool pool : allPools) {
            if (pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank()
                    && pool.getSigningKeyId() != null && !pool.getSigningKeyId().isBlank()) {
                result.add(new SigningKeyView(pool.getSigningKeyId(), parsePublicKey(pool.getSigningPublicKey())));
            }
        }
        return result;
    }

    public static String issuerForRegion(String region) {
        String dnsSuffix = AwsRegions.dnsSuffixFor(region);
        if (GLOBAL_ISSUER_REGIONS.contains(region)) {
            return "https://cognito-identity." + dnsSuffix;
        }
        return "https://cognito-identity." + region + "." + dnsSuffix;
    }

    public RSAPublicKey parsePublicKey(String encodedPublicKey) {
        try {
            byte[] keyBytes = Base64.getDecoder().decode(encodedPublicKey);
            return (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(keyBytes));
        } catch (Exception e) {
            throw new RuntimeException("Failed to decode Cognito Identity RSA public key", e);
        }
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        return findByArn(resourceArn, region).getIdentityPoolTags();
    }

    /**
     * Gives the pool a new map, one tag call at a time, so a reader holds one whole set and no call loses another's.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Tags is required.", 400);
        }
        IdentityPool pool = findByArn(resourceArn, region);
        Map<String, String> updated = new LinkedHashMap<>(pool.getIdentityPoolTags());
        updated.putAll(tags);
        Map<String, String> previous = pool.getIdentityPoolTags();
        pool.setIdentityPoolTags(updated);
        TagCommits.put(pools, storageKey(pool), pool, previous, pool::setIdentityPoolTags);
    }

    /** As {@link #tagResource}, a new map one call at a time. */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("InvalidParameterException", "TagKeys is required.", 400);
        }
        IdentityPool pool = findByArn(resourceArn, region);
        Map<String, String> updated = new LinkedHashMap<>(pool.getIdentityPoolTags());
        tagKeys.forEach(updated::remove);
        Map<String, String> previous = pool.getIdentityPoolTags();
        pool.setIdentityPoolTags(updated);
        TagCommits.put(pools, storageKey(pool), pool, previous, pool::setIdentityPoolTags);
    }

    @Override
    public String namespace() {
        return "cognito-identity";
    }

    /** A request names an identity pool by the id Cognito minted, which its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the identity pool whose ARN is {@code arn}, in the account the ARN names, whichever account the
     * request is made in, so a Deny on the pool's tags holds for a request of another account too. Read in place under
     * the Region the ARN names and the pool's id, as the tag handlers read it, a pool stored before storage was
     * account-aware included, and matched on the whole ARN. Tag calls give the pool a new map, so the read is of one
     * whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cognito-identity")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (parsed.accountId().isBlank() || !parsed.resource().startsWith(ARN_RESOURCE_PREFIX)) {
            return Map.of();
        }
        Map<String, String> tags = AccountAwareStorageBackend.readInAccount(pools, parsed.accountId(),
                        storageKey(parsed.region(), parsed.resource().substring(ARN_RESOURCE_PREFIX.length())))
                .filter(pool -> arn.equals(pool.getArn()))
                .map(IdentityPool::getIdentityPoolTags)
                .orElse(Map.of());
        return new LinkedHashMap<>(tags);
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /** One page of {@code ListIdentityPools} results plus the token for the page after it. */
    public record Page(List<IdentityPool> identityPools, String nextToken) {}

    /** Result of {@code GetOpenIdTokenForDeveloperIdentity}: the resolved identity id and signed OIDC JWT. */
    public record DeveloperOpenIdToken(String identityId, String token) {}

    public record SigningKeyView(String keyId, RSAPublicKey publicKey) {}

    record TrustedSigningKey(String keyId, RSAPublicKey publicKey, String issuer, String poolId,
                             String accountId, String region) {}

    List<TrustedSigningKey> trustedSigningKeys(String keyId) {
        List<IdentityPool> ownedPools = pools instanceof AccountAwareStorageBackend<IdentityPool> aware
                ? aware.scanAllAccountEntries(value -> true).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().getAccountId()))
                        .map(entry -> entry.value()).toList()
                : pools.scan(value -> true);
        List<TrustedSigningKey> result = new ArrayList<>();
        for (IdentityPool pool : ownedPools) {
            if (!keyId.equals(pool.getSigningKeyId()) || pool.getSigningPublicKey() == null
                    || !AwsArnUtils.isArn(pool.getArn()) || !isIdentityId(pool.getIdentityPoolId())) {
                continue;
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(pool.getArn());
            if (!"cognito-identity".equals(arn.service()) || !pool.getAccountId().equals(arn.accountId())
                    || !(ARN_RESOURCE_PREFIX + pool.getIdentityPoolId()).equals(arn.resource())
                    || !pool.getIdentityPoolId().startsWith(arn.region() + ":")
                    || !AwsRegions.partitionFor(arn.region()).equals(arn.partition())) {
                continue;
            }
            result.add(new TrustedSigningKey(keyId, parsePublicKey(pool.getSigningPublicKey()),
                    issuerForRegion(arn.region()), pool.getIdentityPoolId(), pool.getAccountId(), arn.region()));
        }
        return result;
    }

    private boolean isConfiguredLoginProvider(IdentityPool pool, String providerKey) {
        if (pool.getSupportedLoginProviders().containsKey(providerKey)) {
            return true;
        }
        Optional<String> userPoolId = namedUserPoolId(providerKey);
        for (CognitoIdentityProvider provider : pool.getCognitoIdentityProviders()) {
            if (providerKey.equals(provider.getProviderName())
                    || userPoolId.isPresent() && userPoolId.equals(namedUserPoolId(provider.getProviderName()))) {
                return true;
            }
        }
        return openIdConnectProviderUrls(pool).contains(providerKey)
                || pool.getSamlProviderArns().contains(providerKey);
    }

    // The provider URLs of the pool's OpenID Connect provider ARNs, the names their logins are keyed by.
    private static List<String> openIdConnectProviderUrls(IdentityPool pool) {
        List<String> urls = new ArrayList<>();
        for (String oidcArn : pool.getOpenIdConnectProviderArns()) {
            if (AwsArnUtils.isArn(oidcArn)) {
                AwsArnUtils.Arn parsed = AwsArnUtils.parse(oidcArn);
                if (parsed.resource().startsWith(IamResourceType.OIDC_PROVIDER.prefix())) {
                    urls.add(parsed.resource().substring(IamResourceType.OIDC_PROVIDER.prefix().length()));
                }
            }
        }
        return urls;
    }

    private String loginStorageKey(String providerName, String loginValue, String developerProviderName) {
        if (providerName.equals(developerProviderName)) {
            return providerName + ":" + loginValue;
        }
        String subject = extractJwtSubject(loginValue);
        return providerName + ":" + (subject != null ? subject : loginValue);
    }

    private String extractJwtSubject(String token) {
        JsonNode payload = readableClaims(token);
        String sub = payload == null ? null : JsonNodes.asText(payload.path("sub"), null);
        return sub != null && !sub.isBlank() ? sub : null;
    }

    // The claim set of a compact JWS, read without its signature; null for a value that is not one.
    private JsonNode readableClaims(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        try {
            JsonNode payload = objectMapper.readTree(Base64Url.decode(parts[1]));
            return payload != null && payload.isObject() ? payload : null;
        } catch (IllegalArgumentException | JacksonException ignored) {
            // Non-JWT provider tokens (such as opaque or SAML values) have no claim set.
            return null;
        }
    }

    // Whether a compact JWS carries a signature: an alg other than none, and a signature part.
    private boolean signed(String token) {
        String[] parts = token.split("\\.", -1);
        try {
            JsonNode header = objectMapper.readTree(Base64Url.decode(parts[0]));
            String alg = header != null && header.isObject() ? JsonNodes.asText(header.path("alg"), null) : null;
            return alg != null && !alg.isBlank() && !"none".equalsIgnoreCase(alg) && !parts[2].isEmpty();
        } catch (IllegalArgumentException | JacksonException e) {
            return false;
        }
    }

    private boolean ensureSigningKeys(IdentityPool pool) {
        if (pool.getSigningKeyId() != null && !pool.getSigningKeyId().isBlank()
                && pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank()
                && pool.getSigningPrivateKey() != null && !pool.getSigningPrivateKey().isBlank()) {
            return false;
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            pool.setSigningKeyId(pool.getIdentityPoolId() + ":1");
            pool.setSigningPublicKey(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
            pool.setSigningPrivateKey(Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
            return true;
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate Cognito Identity RSA signing keypair", e);
        }
    }

    private String buildOpenIdToken(IdentityPool pool, String identityId, String developerProviderName,
                                    String developerUserIdentifier, Map<String, String> principalTags,
                                    long durationSeconds, String region) {
        long iat = Instant.now().getEpochSecond();
        long exp = iat + durationSeconds;

        ObjectNode header = objectMapper.createObjectNode();
        header.put("alg", "RS512");
        header.put("typ", "JWT");
        header.put("kid", pool.getSigningKeyId());

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("sub", identityId);
        payload.put("aud", pool.getIdentityPoolId());
        ArrayNode amr = payload.putArray("amr");
        amr.add("authenticated");
        amr.add(developerProviderName);
        amr.add(developerProviderName + ":" + pool.getIdentityPoolId() + ":" + developerUserIdentifier);
        payload.put("iss", issuerForRegion(region));
        payload.put("exp", exp);
        payload.put("iat", iat);
        if (principalTags != null && !principalTags.isEmpty()) {
            ObjectNode awsTags = payload.putObject(AWS_TAGS_CLAIM);
            ObjectNode principalTagsNode = awsTags.putObject("principal_tags");
            for (Map.Entry<String, String> entry : principalTags.entrySet()) {
                principalTagsNode.putArray(entry.getKey()).add(entry.getValue());
            }
        }

        try {
            byte[] privateKeyBytes = Base64.getDecoder().decode(pool.getSigningPrivateKey());
            PrivateKey privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(privateKeyBytes));
            return CompactJws.sign(
                    objectMapper.writeValueAsBytes(header),
                    objectMapper.writeValueAsBytes(payload),
                    privateKey,
                    "SHA512withRSA");
        } catch (Exception e) {
            throw new RuntimeException("Failed to sign Cognito Identity OpenID token", e);
        }
    }

    /** The most user-pool providers one identity pool can name. */
    static final int MAX_COGNITO_IDENTITY_PROVIDERS = 50;

    private void validatePoolConfiguration(IdentityPool spec) {
        String name = spec.getIdentityPoolName();
        if (name == null || name.isBlank() || name.length() > 128 || !IDENTITY_POOL_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidParameterException",
                    "IdentityPoolName must be 1-128 characters matching [\\w\\s+=,.@-]+.", 400);
        }
        if (spec.getCognitoIdentityProviders() != null
                && spec.getCognitoIdentityProviders().size() > MAX_COGNITO_IDENTITY_PROVIDERS) {
            throw new AwsException("LimitExceededException",
                    "An identity pool may name at most " + MAX_COGNITO_IDENTITY_PROVIDERS
                            + " Cognito identity providers.", 400);
        }
        String developerProviderName = spec.getDeveloperProviderName();
        if (developerProviderName != null
                && (developerProviderName.length() > 128
                    || !DEVELOPER_PROVIDER_NAME.matcher(developerProviderName).matches())) {
            throw new AwsException("InvalidParameterException",
                    "DeveloperProviderName must be 1-128 characters matching [\\w._-]+.", 400);
        }
    }

    private void validateRoleMappings(JsonNode roleMappings) {
        if (roleMappings == null || !roleMappings.isObject()) {
            return;
        }
        roleMappings.properties().iterator().forEachRemaining(entry -> {
            JsonNode mapping = entry.getValue();
            String type = JsonNodes.asText(mapping.path("Type"), null);
            if (type == null || !ROLE_MAPPING_TYPES.contains(type)) {
                throw new AwsException("InvalidParameterException",
                        "RoleMapping Type for '" + entry.getKey() + "' must be one of Token, Rules.", 400);
            }
            if ("Rules".equals(type)) {
                JsonNode rules = mapping.path("RulesConfiguration").path("Rules");
                if (!rules.isArray() || rules.isEmpty()) {
                    throw new AwsException("InvalidParameterException",
                            "RoleMapping '" + entry.getKey() + "' of type Rules requires RulesConfiguration.Rules.",
                            400);
                }
            }
        });
    }

    private void requireIdentityPoolId(String identityPoolId) {
        if (identityPoolId == null || identityPoolId.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityPoolId is required.", 400);
        }
    }

    private IdentityPool findByArn(String resourceArn, String region) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Invalid ResourceArn: " + resourceArn, 400);
        }
        if (!"cognito-identity".equals(arn.service()) || !arn.resource().startsWith(ARN_RESOURCE_PREFIX)) {
            throw new AwsException("InvalidParameterException", "Invalid ResourceArn: " + resourceArn, 400);
        }
        String identityPoolId = arn.resource().substring(ARN_RESOURCE_PREFIX.length());
        String arnRegion = arn.region().isEmpty() ? region : arn.region();
        return pools.get(storageKey(arnRegion, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 404));
    }

    private int parseToken(String nextToken) {
        if (nextToken == null || nextToken.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(nextToken);
            if (offset < 0) {
                throw new NumberFormatException(nextToken);
            }
            return offset;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterException", "Invalid NextToken: " + nextToken, 400);
        }
    }

    private String storageKey(String region, String identityPoolId) {
        return region + "::" + identityPoolId;
    }

    private String storageKey(IdentityPool pool) {
        return storageKey(AwsArnUtils.parse(pool.getArn()).region(), pool.getIdentityPoolId());
    }

    public static boolean isIdentityId(String value) {
        return value != null && value.matches("[\\w-]+:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    public IdentityPool publicPool(String poolId, String region) {
        requireIdentity(poolId, region);
        String key = storageKey(region, poolId);
        List<IdentityPool> matches = pools instanceof AccountAwareStorageBackend<IdentityPool> aware
                ? aware.findAllAccountEntries(key).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().getAccountId()))
                        .map(entry -> entry.value()).toList()
                : pools.get(key).stream().toList();
        if (matches.size() != 1) {
            throw identityMissing();
        }
        return matches.getFirst();
    }

    public synchronized CognitoIdentity getId(String poolId, String accountId, Map<String, String> logins,
                                               String region) {
        IdentityPool pool = publicPool(poolId, region);
        if (accountId != null && !pool.getAccountId().equals(accountId)) {
            throw identityMissing();
        }
        if (logins != null && !logins.isEmpty()) {
            validateGetId(poolId, logins);
            return publicIdentity(inAccountOf(pool, region, () -> resolveIdentity(pool, logins, region)), region);
        }
        requireGuest(pool, null);
        CognitoIdentity identity = newIdentity(pool, region, false, List.of());
        putIdentity(identity);
        return identity;
    }

    /** A public call names no account, so it runs in the identity pool's own. */
    private static <T> T inAccountOf(IdentityPool pool, String region, Supplier<T> call) {
        return RequestScopes.callAs(pool.getAccountId(), region, call);
    }

    /** Whether each login is one of a user pool, whose tokens Floci can check. */
    public boolean areUserPoolLogins(Map<String, String> logins) {
        return userPools != null
                && logins.keySet().stream().allMatch(provider -> namedUserPoolId(provider).isPresent());
    }

    /**
     * Signs an identity in with logins of user pools, as {@code GetCredentialsForIdentity} does: with the checks of
     * {@code GetId}, and only if one of the logins is this identity's already. The others are linked to it. Returns how
     * the session is authenticated, the {@code amr} that a role's trust policy can ask for: each user pool, and its user.
     */
    public synchronized List<String> signIn(CognitoIdentity identity, Map<String, String> logins, String region) {
        IdentityPool pool = publicPool(identity.identityPoolId(), region);
        return inAccountOf(pool, region, () -> {
            refuseLogins(pool, logins);
            Map<String, String> loginKeys = loginKeys(pool, logins);
            Map<String, String> linked = pool.getDeveloperIdentities();
            if (loginKeys.values().stream().noneMatch(login -> identity.identityId().equals(linked.get(login)))) {
                throw new AwsException("NotAuthorizedException", "Logins don't match. Please include at least one valid"
                        + " login for this identity or identity pool.", 400);
            }
            linkLogins(pool, loginKeys, region);
            List<String> methods = new ArrayList<>(List.of("authenticated"));
            loginKeys.forEach((provider, login) -> methods.addAll(List.of(provider,
                    provider + ":CognitoSignIn" + login.substring(provider.length()))));
            return methods;
        });
    }

    public CognitoIdentity publicIdentity(String identityId, String region) {
        requireIdentity(identityId, region);
        List<CognitoIdentity> matches = identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware
                ? aware.findAllAccountEntries(identityId).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().accountId()))
                        .map(entry -> entry.value()).toList()
                : identities.get(identityId).stream().toList();
        if (matches.size() != 1 || !region.equals(matches.getFirst().region())) {
            throw identityMissing();
        }
        CognitoIdentity identity = matches.getFirst();
        IdentityPool pool = publicPool(identity.identityPoolId(), region);
        if (!pool.getAccountId().equals(identity.accountId())) {
            throw identityMissing();
        }
        return identity;
    }

    public CognitoIdentity describeIdentity(String identityId, String region) {
        requireIdentity(identityId, region);
        CognitoIdentity identity = identities.get(identityId).orElseThrow(CognitoIdentityService::identityMissing);
        if (!identity.accountId().equals(regionResolver.getAccountId()) || !identity.region().equals(region)) {
            throw identityMissing();
        }
        describeIdentityPool(identity.identityPoolId(), region);
        return identity;
    }

    public record IdentityPage(List<CognitoIdentity> identities, String nextToken) {}

    public IdentityPage listIdentities(String poolId, Integer maxResults, String nextToken,
                                       boolean hideDisabled, String region) {
        IdentityPool pool = describeIdentityPool(poolId, region);
        List<CognitoIdentity> values = poolIdentities(pool, region).stream()
                .filter(identity -> !hideDisabled || identity.active())
                .sorted(Comparator.comparing(CognitoIdentity::identityId)).toList();
        int limit = pageSize(maxResults);
        String cursor = cursor(nextToken, poolId + ":identities:" + hideDisabled);
        List<CognitoIdentity> remaining = values.stream()
                .filter(identity -> cursor == null || identity.identityId().compareTo(cursor) > 0).toList();
        List<CognitoIdentity> page = remaining.stream().limit(limit).toList();
        return new IdentityPage(page, remaining.size() > limit
                ? nextToken(poolId + ":identities:" + hideDisabled, page.getLast().identityId()) : null);
    }

    public CognitoIdentity developerIdentity(String poolId, String requestedIdentityId,
                                              Map<String, String> logins, String region) {
        return developerIdentity(poolId, requestedIdentityId, logins, region, Function.identity());
    }

    public synchronized <T> T developerIdentity(String poolId, String requestedIdentityId,
                                                Map<String, String> logins, String region,
                                                Function<CognitoIdentity, T> beforePublish) {
        IdentityPool pool = describeIdentityPool(poolId, region);
        String provider = pool.getDeveloperProviderName();
        if (provider == null || logins.size() != 1 || !logins.containsKey(provider)
                || logins.get(provider) == null || logins.get(provider).isBlank()) {
            throw new AwsException("InvalidParameterException", "A configured developer provider login is required.", 400);
        }
        String user = logins.get(provider);
        CognitoIdentity linked = poolIdentities(pool, region).stream()
                .filter(identity -> identity.developerUserIdentifiers().contains(user)).findFirst().orElse(null);
        CognitoIdentity selected = requestedIdentityId == null ? linked : describeIdentity(requestedIdentityId, region);
        if (selected != null && (!selected.identityPoolId().equals(poolId) || !selected.active())) {
            throw identityMissing();
        }
        if (linked != null && selected != null && !linked.identityId().equals(selected.identityId())) {
            throw new AwsException("DeveloperUserAlreadyRegisteredException",
                    "The developer user is already registered with another identity.", 400);
        }
        if (selected == null) {
            selected = newIdentity(pool, region, true, List.of(user));
        } else {
            List<String> users = new ArrayList<>(selected.developerUserIdentifiers());
            if (!users.contains(user)) {
                users.add(user);
            }
            selected = selected.withDeveloperUsers(users, Instant.now());
        }
        T result = beforePublish.apply(selected);
        putIdentity(selected);
        Map<String, String> linkedLogins = new LinkedHashMap<>(pool.getDeveloperIdentities());
        linkedLogins.put(provider + ":" + user, selected.identityId());
        pool.setDeveloperIdentities(linkedLogins);
        pools.put(storageKey(pool), pool);
        return result;
    }

    public record DeveloperLookup(String identityId, List<String> developerUserIdentifiers, String nextToken) {}

    public DeveloperLookup lookupDeveloper(String poolId, String identityId, String developerUser,
                                           Integer maxResults, String nextToken, String region) {
        IdentityPool pool = describeIdentityPool(poolId, region);
        if (identityId == null && developerUser == null) {
            throw new AwsException("InvalidParameterException", "An identity or developer user is required.", 400);
        }
        CognitoIdentity identity = identityId == null ? poolIdentities(pool, region).stream()
                .filter(value -> value.developerUserIdentifiers().contains(developerUser))
                .findFirst().orElseThrow(CognitoIdentityService::identityMissing) : describeIdentity(identityId, region);
        if (!poolId.equals(identity.identityPoolId())) {
            throw identityMissing();
        }
        if (developerUser != null && !identity.developerUserIdentifiers().contains(developerUser)) {
            throw new AwsException("ResourceConflictException", "The developer user does not match the identity.", 400);
        }
        int limit = pageSize(maxResults);
        String scope = poolId + ":developer:" + identity.identityId();
        String cursor = cursor(nextToken, scope);
        List<String> remaining = identity.developerUserIdentifiers().stream().sorted()
                .filter(value -> cursor == null || value.compareTo(cursor) > 0).toList();
        List<String> page = remaining.stream().limit(limit).toList();
        return new DeveloperLookup(identity.identityId(), page,
                remaining.size() > limit ? nextToken(scope, page.getLast()) : null);
    }

    public synchronized void unlinkDeveloper(String poolId, String identityId, String provider,
                                               String developerUser, String region) {
        IdentityPool pool = describeIdentityPool(poolId, region);
        CognitoIdentity identity = describeIdentity(identityId, region);
        if (!poolId.equals(identity.identityPoolId()) || provider == null
                || !provider.equals(pool.getDeveloperProviderName())
                || !identity.developerUserIdentifiers().contains(developerUser)) {
            throw new AwsException("ResourceConflictException", "The developer login is not linked to this identity.", 400);
        }
        List<String> users = new ArrayList<>(identity.developerUserIdentifiers());
        users.remove(developerUser);
        putIdentity(identity.withDeveloperUsers(users, Instant.now()));
        Map<String, String> linkedLogins = new LinkedHashMap<>(pool.getDeveloperIdentities());
        linkedLogins.remove(provider + ":" + developerUser, identityId);
        pool.setDeveloperIdentities(linkedLogins);
        pools.put(storageKey(pool), pool);
    }

    public synchronized List<String> deleteIdentities(List<String> identityIds, String region) {
        if (identityIds == null || identityIds.isEmpty() || identityIds.size() > 60) {
            throw new AwsException("InvalidParameterException", "Between 1 and 60 identities are required.", 400);
        }
        identityIds.forEach(value -> requireIdentity(value, region));
        Set<String> existing = new LinkedHashSet<>();
        List<String> unprocessed = new ArrayList<>();
        for (String id : identityIds) {
            CognitoIdentity identity = identities.get(id).orElse(null);
            if (identity != null && identity.accountId().equals(regionResolver.getAccountId())
                    && identity.region().equals(region)) {
                existing.add(id);
            }
        }
        for (IdentityPool pool : pools.scan(value -> true)) {
            if (!regionResolver.getAccountId().equals(pool.getAccountId())
                    || !pool.getIdentityPoolId().startsWith(region + ":")) {
                continue;
            }
            Map<String, String> linkedLogins = new LinkedHashMap<>(pool.getDeveloperIdentities());
            if (linkedLogins.values().removeIf(existing::contains)) {
                pool.setDeveloperIdentities(linkedLogins);
                pools.put(storageKey(pool), pool);
            }
        }
        deleteForAccount(regionResolver.getAccountId(), existing);
        return unprocessed;
    }

    public static void requireGuest(IdentityPool pool, CognitoIdentity identity) {
        if (!pool.isAllowUnauthenticatedIdentities()
                || (identity != null && (identity.authenticated() || !identity.active()))) {
            throw new AwsException("NotAuthorizedException", "Unauthenticated access is not supported.", 400);
        }
    }

    public static void rejectLogins(Map<String, String> logins) {
        if (logins != null && !logins.isEmpty()) {
            throw new AwsException("NotAuthorizedException", "External provider token validation is not supported.", 400);
        }
    }

    public static void requireSupportedRoleConfiguration(IdentityPool pool) {
        if ((pool.getRoleMappings() != null && !pool.getRoleMappings().isEmpty())
                || (pool.getPrincipalTagAttributeMaps() != null && !pool.getPrincipalTagAttributeMaps().isEmpty())) {
            throw new AwsException("InvalidIdentityPoolConfigurationException",
                    "Credential issuance with role mappings or principal-tag mappings is not supported.", 400);
        }
    }

    private List<CognitoIdentity> poolIdentities(IdentityPool pool, String region) {
        List<CognitoIdentity> values = identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware
                ? aware.scanForAccount(pool.getAccountId(), key -> true) : identities.scan(key -> true);
        return values.stream().filter(value -> pool.getAccountId().equals(value.accountId())
                && pool.getIdentityPoolId().equals(value.identityPoolId()) && region.equals(value.region())).toList();
    }

    private void putIdentity(CognitoIdentity identity) {
        if (identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware) {
            aware.putAllAtomicallyForAccount(identity.accountId(), Map.of(identity.identityId(), identity));
        } else {
            identities.putAllAtomically(Map.of(identity.identityId(), identity));
        }
    }

    private void putPool(IdentityPool pool) {
        if (pools instanceof AccountAwareStorageBackend<IdentityPool> aware) {
            aware.putAllAtomicallyForAccount(pool.getAccountId(), Map.of(storageKey(pool), pool));
        } else {
            pools.put(storageKey(pool), pool);
        }
    }

    private CognitoIdentity resolvedIdentity(IdentityPool pool, String identityId, List<String> developerUsers,
                                             String region) {
        CognitoIdentity previous = poolIdentities(pool, region).stream()
                .filter(identity -> identityId.equals(identity.identityId())).findFirst().orElse(null);
        if (previous != null && !previous.active()) {
            throw identityMissing();
        }
        Set<String> users = new LinkedHashSet<>(previous == null ? List.of() : previous.developerUserIdentifiers());
        users.addAll(developerUsers);
        Instant now = Instant.now();
        return new CognitoIdentity(identityId, pool.getIdentityPoolId(), pool.getAccountId(), region,
                previous == null ? now : previous.creationDate(), now, true, true, List.copyOf(users));
    }

    private void deleteForAccount(String account, Set<String> keys) {
        if (identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware) {
            aware.deleteAllAtomicallyForAccounts(Map.of(account, keys));
        } else {
            identities.deleteAllAtomically(keys);
        }
    }

    private static CognitoIdentity newIdentity(IdentityPool pool, String region, boolean authenticated,
                                               List<String> developerUsers) {
        Instant now = Instant.now();
        return new CognitoIdentity(region + ":" + UUID.randomUUID(), pool.getIdentityPoolId(), pool.getAccountId(),
                region, now, now, authenticated, true, developerUsers);
    }

    private static void requireIdentity(String id, String region) {
        if (!isIdentityId(id) || !id.startsWith(region + ":")) {
            throw new AwsException("InvalidParameterException", "A valid identity identifier in this region is required.", 400);
        }
    }

    private static AwsException identityMissing() {
        return new AwsException("ResourceNotFoundException", "The identity or identity pool was not found.", 400);
    }

    private static int pageSize(Integer requested) {
        int value = requested == null ? 60 : requested;
        if (value < 1 || value > 60) {
            throw new AwsException("InvalidParameterException", "MaxResults must be between 1 and 60.", 400);
        }
        return value;
    }

    private static String nextToken(String scope, String last) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((scope + "\n" + last).getBytes(StandardCharsets.UTF_8));
    }

    private static String cursor(String token, String scope) {
        if (token == null) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            if (decoded.startsWith(scope + "\n") && decoded.length() > scope.length() + 1) {
                return decoded.substring(scope.length() + 1);
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid or foreign pagination tokens are refused below.
        }
        throw new AwsException("InvalidParameterException", "The pagination token is invalid for this request.", 400);
    }
}
