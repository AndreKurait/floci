package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.FederatedLogins;
import io.floci.aws.core.common.FederatedLogins.SamlLogin;
import io.floci.aws.core.common.FederatedLogins.Standing;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentity;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PooledIdentity;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
    /** The pool's kinds of role, which are also what an identity's token says of it in {@code amr}. */
    private static final String AUTHENTICATED = "authenticated";
    private static final String UNAUTHENTICATED = "unauthenticated";
    private static final Set<String> ROLE_TYPES = Set.of(AUTHENTICATED, UNAUTHENTICATED);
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
    private static final int MAX_LINKED_LOGINS = 20;
    /** The claims {@code UseDefaults} maps to principal tags, by tag key. */
    private static final Map<String, String> DEFAULT_PRINCIPAL_TAGS = new TreeMap<>(
            Map.of("client", "aud", "username", "sub"));
    private static final String LOGINS_DONT_MATCH =
            "Logins don't match. Please include at least one valid login for this identity or identity pool.";
    /**
     * Starts the key of a login that names no user while logins are checked. No checked login's key starts with a
     * colon: its provider's name starts with the host that publishes the provider's keys, or is an ARN.
     */
    private static final String NAMES_NO_USER = ":";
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
    /** How long a token of {@code GetOpenIdToken} lasts. */
    static final long PUBLIC_TOKEN_DURATION_SECONDS = 600L;

    /** The newest identity first, as AWS lists them, and those of one millisecond by their id. */
    private static final Comparator<PooledIdentity> NEWEST_FIRST =
            Comparator.comparing(PooledIdentity::creationDate).reversed().thenComparing(PooledIdentity::identityId);

    private final StorageBackend<String, IdentityPool> pools;
    private final StorageBackend<String, CognitoIdentity> identities;
    private final SignedMarkers identityMarkers = new SignedMarkers();
    private final Clock clock;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final CognitoService userPools;
    private final FederatedLogins federatedLogins;
    private final IdentityPoolSessions sessions;
    private final WebIdentityTokenVerifier tokenVerifier;
    private final Consumer<IdentityPoolDeleted> onDelete;

    /**
     * Fired after a pool and its {@code identityIds} are deleted, so the key its tokens are signed with goes, too.
     * {@code at} is read from the system's clock, as the times in a token are.
     */
    public record IdentityPoolDeleted(IdentityPool pool, Set<String> identityIds, Instant at) {}

    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, JacksonConfig.jsonMapper(), null, null, null,
                new WebIdentityTokenVerifier(JacksonConfig.jsonMapper()), Clock.systemUTC());
    }

    @Inject
    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver,
                                  ObjectMapper objectMapper, CognitoService userPools, FederatedLogins federatedLogins,
                                  IdentityPoolSessions sessions, WebIdentityTokenVerifier tokenVerifier, Clock clock,
                                  Event<IdentityPoolDeleted> deleted) {
        this(storageFactory, regionResolver, objectMapper, userPools, federatedLogins, sessions, tokenVerifier, clock,
                deleted::fire);
    }

    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver,
                                  ObjectMapper objectMapper, CognitoService userPools, FederatedLogins federatedLogins,
                                  IdentityPoolSessions sessions, WebIdentityTokenVerifier tokenVerifier, Clock clock) {
        this(storageFactory, regionResolver, objectMapper, userPools, federatedLogins, sessions, tokenVerifier, clock,
                deleted -> { });
    }

    CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver, ObjectMapper objectMapper,
                           CognitoService userPools, FederatedLogins federatedLogins, IdentityPoolSessions sessions,
                           WebIdentityTokenVerifier tokenVerifier, Clock clock,
                           Consumer<IdentityPoolDeleted> onDelete) {
        this.pools = storageFactory.create("cognitoidentity", "cognitoidentity-pools.json",
                new TypeReference<Map<String, IdentityPool>>() {});
        this.identities = storageFactory.create("cognitoidentity", "cognitoidentity-identities.json",
                new TypeReference<Map<String, CognitoIdentity>>() {});
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.userPools = userPools;
        this.federatedLogins = federatedLogins;
        this.sessions = sessions;
        this.tokenVerifier = tokenVerifier;
        this.clock = clock;
        this.onDelete = onDelete;
    }

    // ──────────────────────────── Identity pools ────────────────────────────

    public IdentityPool createIdentityPool(IdentityPool spec, String region) {
        validatePoolConfiguration(spec);

        String identityPoolId = region + ":" + UUID.randomUUID();
        spec.setIdentityPoolId(identityPoolId);
        spec.setArn(regionResolver.buildArn("cognito-identity", region, ARN_RESOURCE_PREFIX + identityPoolId));
        spec.setAccountId(regionResolver.getAccountId());
        spec.setCreatedAt(clock.instant());

        pools.put(storageKey(region, identityPoolId), spec);
        LOG.infov("Created Cognito identity pool: {0}", identityPoolId);
        return spec;
    }

    public boolean identityPoolExists(String identityPoolId, String region) {
        return pools.get(storageKey(region, identityPoolId)).isPresent();
    }

    public IdentityPool describeIdentityPool(String identityPoolId, String region) {
        requireIdentityPoolId(identityPoolId);
        return pools.get(storageKey(region, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 400));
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

        keepLinkedIdentities(existing, region);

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
        storedIdentities(pool, region, identityId -> true)
                .forEach(identity -> identityKeys.add(identity.identityId()));
        deleteForAccount(pool.getAccountId(), identityKeys);
        pools.delete(storageKey(region, identityPoolId));
        onDelete.accept(new IdentityPoolDeleted(pool, Set.copyOf(identityKeys), Instant.now()));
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
        validateRoleMappings(roleMappings, pool.getRoleMappings());
        return putRoles(pool, roles, roleMappings, region);
    }

    /** Puts back the roles and role mappings the pool had, whatever is asked of new ones since. */
    public synchronized void restoreIdentityPoolRoles(String identityPoolId, Map<String, String> roles,
                                                      JsonNode roleMappings, String region) {
        putRoles(describeIdentityPool(identityPoolId, region), roles, roleMappings, region);
    }

    private IdentityPool putRoles(IdentityPool pool, Map<String, String> roles, JsonNode roleMappings, String region) {
        pool.setRoles(new LinkedHashMap<>(roles));
        pool.setRoleMappings(roleMappings != null && roleMappings.isObject() ? roleMappings : null);
        pools.put(storageKey(region, pool.getIdentityPoolId()), pool);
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
        // With the defaults on, AWS keeps them in place of the pairs a request sends beside them.
        attributeMap.setPrincipalTags(new LinkedHashMap<>(attributeMap.isUseDefaults() ? DEFAULT_PRINCIPAL_TAGS
                : Objects.requireNonNullElseGet(principalTags, Map::of)));

        if (attributeMap.isUseDefaults() || !attributeMap.getPrincipalTags().isEmpty()) {
            pool.getPrincipalTagAttributeMaps().put(identityProviderName, attributeMap);
        } else {
            // It maps nothing, as for a provider none was ever set for.
            pool.getPrincipalTagAttributeMaps().remove(identityProviderName);
        }
        pools.put(storageKey(region, identityPoolId), pool);
        return attributeMap;
    }

    public PrincipalTagAttributeMap getPrincipalTagAttributeMap(String identityPoolId, String identityProviderName,
                                                                String region) {
        return findPrincipalTagAttributeMap(identityPoolId, identityProviderName, region)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No Principal Tags configured for Provider " + identityProviderName, 400));
    }

    /** The provider's attribute map in the pool, empty where none was set. */
    public Optional<PrincipalTagAttributeMap> findPrincipalTagAttributeMap(String identityPoolId,
                                                                           String identityProviderName,
                                                                           String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (identityProviderName == null || identityProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityProviderName is required.", 400);
        }
        return Optional.ofNullable(pool.getPrincipalTagAttributeMaps().get(identityProviderName));
    }

    // ──────────────────────────── Identities ────────────────────────────

    /**
     * {@code GetId}: the identity the logins resolve to, with each login not yet linked linked to it, or a new
     * identity holding them all. With no login, a new unauthenticated identity each call.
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
     * flow"). A login of another provider is checked against the provider's keys and client ids only where IAM is
     * enforced ({@link FederatedLogins}).
     *
     * <p>The checks and the links read one configuration: they run under the lock {@code UpdateIdentityPool} takes,
     * so a provider an update removes links nothing once the update is done.
     */
    public String getId(String identityPoolId, Map<String, String> logins, String region) {
        validateGetId(identityPoolId, logins);
        Map<String, CheckedLogin> standings = standings(describeIdentityPool(identityPoolId, region), logins);
        return resolveIdentity(identityPoolId, logins, standings, region);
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

    private synchronized String resolveIdentity(String identityPoolId, Map<String, String> logins,
                                                Map<String, CheckedLogin> standings, String region) {
        return resolveIdentity(describeIdentityPool(identityPoolId, region), logins, standings, region);
    }

    private String resolveIdentity(IdentityPool pool, Map<String, String> logins, Map<String, CheckedLogin> standings,
                                   String region) {
        Map<String, String> presented = new TreeMap<>(logins == null ? Map.of() : logins);
        if (presented.isEmpty()) {
            if (!pool.isAllowUnauthenticatedIdentities()) {
                throw unauthenticatedAccessRefused();
            }
            return mintIdentity(pool, region).identityId();
        }
        refuseLogins(pool, presented, standings);
        return linkLogins(pool, loginKeys(pool, presented), region);
    }

    private void refuseLogins(IdentityPool pool, Map<String, String> presented, Map<String, CheckedLogin> standings) {
        String developerProviderName = pool.getDeveloperProviderName();
        if (developerProviderName != null && presented.containsKey(developerProviderName)) {
            throw noPublicProvider();
        }
        refuseUnprovenLogins(pool, presented, standings);
    }

    /** Refuses logins whose tokens their providers do not stand behind, or whose providers the pool does not take. */
    private void refuseUnprovenLogins(IdentityPool pool, Map<String, String> logins,
                                      Map<String, CheckedLogin> standings) {
        logins.forEach((provider, token) -> refusePresentedToken(pool, provider, token, standings));
        logins.forEach((provider, token) -> refuseUntrustedProvider(pool, provider, token));
        logins.forEach((provider, token) -> refuseInactiveToken(pool, provider, token));
    }

    /** The identity the logins resolve to, with the unlinked ones linked to it, or a new identity holding them all. */
    private String linkLogins(IdentityPool pool, Map<String, String> loginKeys, String region) {
        Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
        String identityId = null;
        for (String loginKey : loginKeys.values()) {
            String owner = linked.get(loginKey);
            if (owner != null && identityId != null && !owner.equals(identityId)) {
                throw cannotMerge();
            }
            identityId = owner != null ? owner : identityId;
        }
        if (identityId != null) {
            refuseMerge(pool, activeIdentity(pool, identityId, region), List.of(), loginKeys);
            refuseSecondUsers(pool, loginKeys, identityId);
        }
        CognitoIdentity identity = identityId == null ? newIdentity(pool, region)
                : activeIdentity(pool, identityId, region);
        if (link(pool, loginKeys, List.of(), identity, now())) {
            putPool(pool);
        }
        return identity.identityId();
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
                throw cannotLink();
            }
        });
        return loginKeys;
    }

    /** The identities that hold the logins. A login none holds adds none. */
    private static Set<String> ownersOf(IdentityPool pool, Map<String, String> loginKeys) {
        return loginKeys.values().stream().map(pool.getDeveloperIdentities()::get).filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** An identity holds one user of each provider, so a second user of a provider it holds is not linked. */
    private static void refuseSecondUsers(IdentityPool pool, Map<String, String> loginKeys, String identityId) {
        for (Map.Entry<String, String> login : loginKeys.entrySet()) {
            String held = login.getKey() + ":";
            boolean holdsAnotherUser = pool.getDeveloperIdentities().entrySet().stream()
                    .anyMatch(entry -> entry.getValue().equals(identityId)
                            && withoutMark(entry.getKey()).startsWith(held)
                            && !entry.getKey().equals(login.getValue()));
            if (holdsAnotherUser) {
                throw cannotLink();
            }
        }
    }

    /**
     * Links each login to the identity, which that modifies at {@code now}, and stores the identity; whether it changed
     * what the pool holds. A login the identity has already changes nothing. The pool gets a new map, so a reader holds
     * one whole.
     */
    private boolean link(IdentityPool pool, Map<String, String> loginKeys, List<String> developerUsers,
                         CognitoIdentity identity, Instant now) {
        String identityId = identity.identityId();
        Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
        boolean modified = false;
        for (String loginKey : loginKeys.values()) {
            modified |= !identityId.equals(linked.put(loginKey, identityId));
        }
        boolean complete = identity.logins().containsAll(loginKeys.keySet())
                && identity.developerUserIdentifiers().containsAll(developerUsers);
        putIdentity(modified || !complete ? identity.linked(loginKeys.keySet(), developerUsers, now) : identity);
        if (modified) {
            pool.setDeveloperIdentities(linked);
        }
        return modified;
    }

    private CognitoIdentity mintIdentity(IdentityPool pool, String region) {
        CognitoIdentity identity = newIdentity(pool, region);
        putIdentity(identity);
        return identity;
    }

    /** A guest of the pool, not yet stored. */
    private CognitoIdentity newIdentity(IdentityPool pool, String region) {
        Instant now = now();
        return new CognitoIdentity(region + ":" + UUID.randomUUID(), pool.getIdentityPoolId(), pool.getAccountId(),
                region, now, now, false, true, List.of(), List.of(), null);
    }

    /** The pool's identity to sign in: a disabled one is refused as one the pool does not have. */
    private CognitoIdentity activeIdentity(IdentityPool pool, String identityId, String region) {
        return poolIdentities(pool, region, identityId::equals).stream().filter(CognitoIdentity::active)
                .findFirst().orElseThrow(() -> identityMissing(identityId));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    // ──────────────────────────── Identities ────────────────────────────

    public synchronized PooledIdentity describeIdentity(String identityId, String region) {
        return requireStored(identityId, region).described();
    }

    private CognitoIdentity requireStored(String identityId, String region) {
        return findIdentity(identityId, region).orElseThrow(() -> identityMissing(identityId));
    }

    /** One page of the pool's identities, the newest first, without the disabled ones when {@code hideDisabled}. */
    public synchronized IdentityPage listIdentities(String identityPoolId, int maxResults, String nextToken,
                                                    boolean hideDisabled, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        String scope = storageKey(region, identityPoolId);
        PooledIdentity last = nextToken == null ? null : lastListed(scope, nextToken);
        List<PooledIdentity> remaining = poolIdentities(pool, region, identityId -> true).stream()
                .filter(identity -> !hideDisabled || identity.active())
                .map(CognitoIdentity::described)
                .filter(identity -> last == null || NEWEST_FIRST.compare(identity, last) > 0)
                .sorted(NEWEST_FIRST)
                .toList();
        Slice<PooledIdentity> page = slice(remaining, maxResults, scope,
                end -> end.creationDate().toEpochMilli() + "|" + end.identityId());
        return new IdentityPage(page.items(), page.nextToken());
    }

    /** The first {@code maxResults} of what is left to list, and the token of the rest, or null when that is all. */
    private <T> Slice<T> slice(List<T> remaining, int maxResults, String scope, Function<T, String> cursor) {
        if (remaining.size() <= maxResults) {
            return new Slice<>(remaining, null);
        }
        return new Slice<>(remaining.subList(0, maxResults),
                identityMarkers.issue(scope, cursor.apply(remaining.get(maxResults - 1))));
    }

    /** The position the page before ended on, which holds even once that identity is deleted. */
    private PooledIdentity lastListed(String scope, String nextToken) {
        String cursor = identityMarkers.cursorOf(scope, nextToken);
        if (cursor == null) {
            throw invalidNextToken(nextToken);
        }
        int separator = cursor.indexOf('|');
        Instant creationDate = Instant.ofEpochMilli(Long.parseLong(cursor.substring(0, separator)));
        return new PooledIdentity(cursor.substring(separator + 1), null, creationDate, creationDate, List.of());
    }

    /** Deletes the identities and their links to logins. An id no identity has is passed over, as on AWS. */
    public synchronized void deleteIdentities(List<String> identityIds, String region) {
        if (new HashSet<>(identityIds).size() < identityIds.size()) {
            throw new AwsException("InvalidParameterException", "List of identityIds contains duplicates.", 400);
        }
        Set<String> found = new LinkedHashSet<>();
        for (String identityId : identityIds) {
            findIdentity(identityId, region).ifPresent(identity -> {
                found.add(identityId);
                String poolKey = storageKey(region, identity.identityPoolId());
                pools.get(poolKey).ifPresent(pool -> {
                    Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
                    if (linked.values().removeIf(identityId::equals)) {
                        pool.setDeveloperIdentities(linked);
                        pools.put(poolKey, pool);
                    }
                });
            });
        }
        deleteForAccount(regionResolver.getAccountId(), found);
    }

    private static AwsException invalidNextToken(String nextToken) {
        return new AwsException("InvalidParameterException", "Invalid NextToken: " + nextToken, 400);
    }

    // ──────────────────────────── Links between logins and identities ────────────────────────────

    /**
     * The developer users of an identity, or the identity of a developer user, one of which the caller names. Given
     * both, they must belong together.
     */
    public synchronized DeveloperUsers lookupDeveloperIdentity(String identityPoolId, String identityId,
                                                               String developerUserIdentifier, int maxResults,
                                                               String nextToken, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        CognitoIdentity identity = identityId == null ? null : requireStored(identityId, region);
        if (identity != null && !identityPoolId.equals(identity.identityPoolId())) {
            throw noAccessToIdentity();
        }
        if (identityId == null && developerUserIdentifier == null) {
            throw new AwsException("InvalidParameterException",
                    "Please specify either an identity id or developer user identifier", 400);
        }
        String owner = identityId;
        List<String> users;
        if (developerUserIdentifier == null) {
            users = identity.developerUserIdentifiers();
        } else {
            owner = identityOfDeveloperUser(pool, developerUserIdentifier, region);
            if (identityId != null && !identityId.equals(owner)) {
                throw new AwsException("ResourceConflictException",
                        "The provided user identifier and identity id do not match.", 400);
            }
            users = owner == null ? List.of() : List.of(developerUserIdentifier);
        }
        if (users.isEmpty()) {
            throw noAccessToIdentity();
        }
        String scope = storageKey(region, identityPoolId) + "/" + owner;
        String last = nextToken == null ? null : identityMarkers.cursorOf(scope, nextToken);
        if (nextToken != null && last == null) {
            throw invalidNextToken(nextToken);
        }
        List<String> remaining = users.stream()
                .filter(user -> last == null || user.compareTo(last) > 0)
                .sorted()
                .toList();
        Slice<String> page = slice(remaining, maxResults, scope, Function.identity());
        return new DeveloperUsers(owner, page.items(), page.nextToken());
    }

    /**
     * Moves every login of the destination user's identity to the source user's and disables the identity they leave.
     * AWS keeps the identity of the source, though its API reference reads the other way round.
     */
    public synchronized String mergeDeveloperIdentities(String identityPoolId, String developerProviderName,
                                                        String sourceUserIdentifier,
                                                        String destinationUserIdentifier, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        refuseOtherDeveloperProvider(pool, developerProviderName);
        String kept = requireDeveloperIdentity(pool, sourceUserIdentifier, region);
        String left = requireDeveloperIdentity(pool, destinationUserIdentifier, region);
        if (kept.equals(left)) {
            return kept;
        }
        CognitoIdentity keptIdentity = requireStored(kept, region);
        List<CognitoIdentity> leftIdentity = List.of(requireStored(left, region));
        refuseMerge(pool, keptIdentity, leftIdentity, Map.of());
        merge(pool, keptIdentity, leftIdentity);
        putPool(pool);
        return kept;
    }

    /**
     * Refuses to give {@code kept} the logins of the {@code left} identities, and the {@code presented} ones that are
     * linked next, when it cannot hold them all.
     */
    private void refuseMerge(IdentityPool pool, CognitoIdentity kept, List<CognitoIdentity> left,
                             Map<String, String> presented) {
        Map<String, String> logins = loginsOf(pool, kept);
        for (CognitoIdentity identity : left) {
            Map<String, String> moved = loginsOf(pool, identity);
            if (moved.values().stream().anyMatch(provider -> !provider.equals(pool.getDeveloperProviderName())
                    && logins.containsValue(provider))) {
                throw cannotMerge();
            }
            logins.putAll(moved);
        }
        presented.forEach((provider, loginKey) -> logins.putIfAbsent(loginKey, provider));
        if (logins.size() > MAX_LINKED_LOGINS) {
            throw new AwsException("InvalidParameterException",
                    "The number of linked logins is limited to " + MAX_LINKED_LOGINS + ".", 400);
        }
    }

    /**
     * Moves the logins of the {@code left} identities to {@code kept}, which is returned with them, and disables those
     * they leave. The caller stores the pool.
     */
    private CognitoIdentity merge(IdentityPool pool, CognitoIdentity kept, List<CognitoIdentity> left) {
        Instant now = now();
        CognitoIdentity merged = kept;
        Map<String, CognitoIdentity> changed = new LinkedHashMap<>();
        Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
        for (CognitoIdentity identity : left) {
            merged = merged.withLoginsOf(identity, now);
            changed.put(identity.identityId(), identity.mergedInto(kept, now));
            loginsOf(pool, identity).keySet().forEach(loginKey -> linked.put(loginKey, kept.identityId()));
        }
        changed.put(kept.identityId(), merged);
        putIdentities(pool.getAccountId(), changed);
        pool.setDeveloperIdentities(linked);
        return merged;
    }

    /** Unlinks one developer user from its identity. One that no identity of the pool has is passed over, as on AWS. */
    public synchronized void unlinkDeveloperIdentity(String identityId, String identityPoolId,
                                                     String developerProviderName, String developerUserIdentifier,
                                                     String region) {
        CognitoIdentity identity = requireStored(identityId, region);
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        refuseOtherDeveloperProvider(pool, developerProviderName);
        if (!identityPoolId.equals(identity.identityPoolId())) {
            throw forbiddenIdentity(identityId);
        }
        String owner = identityOfDeveloperUser(pool, developerUserIdentifier, region);
        if (owner == null) {
            return;
        }
        if (!owner.equals(identityId)) {
            throw new AwsException("ResourceConflictException", "The developer user identifier '"
                    + developerUserIdentifier + "' is already linked to another identity.", 400);
        }
        storeUnlinked(pool, identity.withoutDeveloperUser(developerProviderName, developerUserIdentifier, now()),
                Set.of(developerLoginKey(pool, developerUserIdentifier)));
    }

    /**
     * Unlinks the logins of {@code providersToRemove} from an identity, for a caller who presents one of its logins
     * with a public provider. A provider the identity has no login of is passed over, as on AWS. The call names no
     * account, so it runs in the identity pool's own.
     */
    public void unlinkIdentity(String identityId, Map<String, String> logins, List<String> providersToRemove,
                               String region) {
        unlinkIdentity(identityId, logins, standingsWith(identityId, logins, region), providersToRemove, region);
    }

    private synchronized void unlinkIdentity(String identityId, Map<String, String> logins,
                                             Map<String, CheckedLogin> standings, List<String> providersToRemove,
                                             String region) {
        IdentityPool pool = publicPool(publicIdentity(identityId, region).identityPoolId(), region);
        inAccountOf(pool, region, () -> {
            unlinkLogins(pool, requireStored(identityId, region), new TreeMap<>(logins), standings, providersToRemove);
            return null;
        });
    }

    private void unlinkLogins(IdentityPool pool, CognitoIdentity identity, Map<String, String> presented,
                              Map<String, CheckedLogin> standings, List<String> providersToRemove) {
        String identityId = identity.identityId();
        if (!identity.authenticated()) {
            throw new AwsException("NotAuthorizedException", "Cannot unlink unauthenticated user.", 400);
        }
        refuseUnprovenLogins(pool, presented, standings);
        if (presented.isEmpty()) {
            throw forbiddenIdentity(identityId);
        }
        Map<String, String> linked = pool.getDeveloperIdentities();
        Set<String> owners = ownersOf(pool, loginKeys(pool, presented));
        if (!owners.contains(identityId)) {
            throw loginsDontMatch();
        }
        if (presented.keySet().stream().allMatch(provider -> provider.equals(pool.getDeveloperProviderName()))) {
            throw noPublicProvider();
        }
        if (owners.stream().anyMatch(owner -> !owner.equals(identityId))) {
            throw new AwsException("ResourceConflictException", "A login presented for identity '" + identityId
                    + "' is already linked to another identity.", 400);
        }
        // A developer user identifier is no secret, so one next to a public login proves nothing.
        presented.keySet().removeIf(provider -> provider.equals(pool.getDeveloperProviderName()));
        if (loginKeys(pool, presented).values().stream().map(linked::get).noneMatch(identityId::equals)) {
            throw loginsDontMatch();
        }
        Set<String> removed = new HashSet<>();
        providersToRemove.forEach(provider -> removed.add(configuredProviderName(pool, provider)));
        // Only UnlinkDeveloperIdentity, which needs AWS credentials, unlinks a developer user.
        removed.remove(pool.getDeveloperProviderName());
        List<String> kept = identity.logins().stream()
                .filter(provider -> !removed.contains(configuredProviderName(pool, provider))).toList();
        Map<String, String> unlinked = loginsOf(pool, identity);
        unlinked.values().retainAll(removed);
        if (!unlinked.isEmpty() || kept.size() < identity.logins().size()) {
            storeUnlinked(pool, identity.keepingProviders(kept, now()), unlinked.keySet());
        }
    }

    /** Stores what an unlink left: the identity, which is disabled without a login, and the pool without the links. */
    private void storeUnlinked(IdentityPool pool, CognitoIdentity identity, Set<String> loginKeys) {
        putIdentity(identity);
        Map<String, String> linked = new LinkedHashMap<>(pool.getDeveloperIdentities());
        linked.keySet().removeAll(loginKeys);
        pool.setDeveloperIdentities(linked);
        putPool(pool);
    }

    /**
     * The logins linked to an identity: the provider of each, by its key. The identity names the providers its logins
     * were linked under, which the pool may have dropped or spelled another way since.
     */
    private Map<String, String> loginsOf(IdentityPool pool, CognitoIdentity identity) {
        Set<String> providers = providersOf(pool);
        providers.addAll(identity.logins());
        Map<String, String> logins = new LinkedHashMap<>();
        pool.getDeveloperIdentities().forEach((loginKey, owner) -> {
            if (owner.equals(identity.identityId())) {
                logins.put(loginKey, configuredProviderName(pool, providerOf(providers, loginKey)));
            }
        });
        return logins;
    }

    /** The identity a developer user of the pool is linked to, or null. */
    private String identityOfDeveloperUser(IdentityPool pool, String developerUserIdentifier, String region) {
        String linked = pool.getDeveloperIdentities().get(developerLoginKey(pool, developerUserIdentifier));
        String holder = poolIdentities(pool, region, identityId -> true).stream()
                .filter(identity -> identity.developerUserIdentifiers().contains(developerUserIdentifier))
                .map(CognitoIdentity::identityId).findFirst().orElse(linked);
        if (linked != null && !linked.equals(holder)) {
            throw new AwsException("ResourceConflictException", "Cannot merge these identities.", 400);
        }
        return holder;
    }

    private static String developerLoginKey(IdentityPool pool, String developerUserIdentifier) {
        return pool.getDeveloperProviderName() + ":" + developerUserIdentifier;
    }

    private String requireDeveloperIdentity(IdentityPool pool, String developerUserIdentifier, String region) {
        String identityId = identityOfDeveloperUser(pool, developerUserIdentifier, region);
        if (identityId == null) {
            throw new AwsException("ResourceNotFoundException", "User '" + developerUserIdentifier + "' not found.",
                    400);
        }
        return identityId;
    }

    private static void refuseOtherDeveloperProvider(IdentityPool pool, String developerProviderName) {
        if (!developerProviderName.equals(pool.getDeveloperProviderName())) {
            throw new AwsException("InvalidParameterException",
                    "This identity pool does not support the specified developer provider.", 400);
        }
    }

    private static AwsException cannotMerge() {
        return new AwsException("ResourceConflictException", "Cannot merge these identities.", 400);
    }

    private static AwsException cannotLink() {
        return new AwsException("ResourceConflictException", "Cannot link these logins.", 400);
    }

    private static AwsException loginsDontMatch() {
        return new AwsException("NotAuthorizedException", LOGINS_DONT_MATCH, 400);
    }

    private static AwsException unauthenticatedAccessRefused() {
        return new AwsException("NotAuthorizedException",
                "Unauthenticated access is not supported for this identity pool.", 400);
    }

    private static AwsException noAccessToIdentity() {
        return new AwsException("NotAuthorizedException", "You do not have access to this identity", 400);
    }

    private static AwsException forbiddenIdentity(String identityId) {
        return new AwsException("NotAuthorizedException", "Access to Identity '" + identityId + "' is forbidden.",
                400);
    }

    private static AwsException noPublicProvider() {
        return new AwsException("InvalidParameterException", "Please provide a valid public provider", 400);
    }

    /** The identity of a pool of the caller's account in the Region, disabled or not. */
    private Optional<CognitoIdentity> findIdentity(String identityId, String region) {
        return identities.get(identityId)
                .flatMap(identity -> pools.get(storageKey(region, identity.identityPoolId())))
                .or(() -> pools.scan(key -> key.startsWith(storageKey(region, ""))).stream()
                        .filter(pool -> pool.getDeveloperIdentities().containsValue(identityId))
                        .findFirst())
                .filter(pool -> regionResolver.getAccountId().equals(pool.getAccountId()))
                .flatMap(pool -> poolIdentities(pool, region, identityId::equals).stream().findFirst());
    }

    private List<CognitoIdentity> storedIdentities(IdentityPool pool, String region, Predicate<String> wanted) {
        List<CognitoIdentity> values = identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware
                ? aware.scanForAccount(pool.getAccountId(), wanted) : identities.scan(wanted);
        return values.stream().filter(value -> pool.getAccountId().equals(value.accountId())
                && pool.getIdentityPoolId().equals(value.identityPoolId()) && region.equals(value.region())).toList();
    }

    /**
     * The {@code wanted} identities of the pool. What an earlier Floci did not keep of one, its login providers or all
     * but its links to logins, is read from the pool's links.
     */
    private List<CognitoIdentity> poolIdentities(IdentityPool pool, String region, Predicate<String> wanted) {
        Map<String, CognitoIdentity> held = new LinkedHashMap<>();
        storedIdentities(pool, region, wanted).forEach(identity -> held.put(identity.identityId(), identity));
        Predicate<String> incomplete = identityId ->
                !held.containsKey(identityId) || held.get(identityId).logins() == null;
        linkedIdentities(pool, region, wanted.and(incomplete)).forEach(linked -> held.merge(linked.identityId(), linked,
                (stored, links) -> stored.withLogins(links.logins())));
        held.replaceAll((identityId, identity) ->
                identity.logins() == null ? identity.withLogins(List.of()) : identity);
        return List.copyOf(held.values());
    }

    /**
     * The {@code wanted} identities the pool's logins are linked to, for those an earlier Floci kept no more of, read
     * in one pass over the logins. When one was made is not known, so it takes the pool's own date.
     */
    private static List<CognitoIdentity> linkedIdentities(IdentityPool pool, String region, Predicate<String> wanted) {
        Set<String> providers = providersOf(pool);
        String developerProvider = pool.getDeveloperProviderName();
        Map<String, Set<String>> logins = new LinkedHashMap<>();
        Map<String, List<String>> developerUsers = new HashMap<>();
        pool.getDeveloperIdentities().forEach((loginKey, identityId) -> {
            if (wanted.test(identityId)) {
                String provider = providerOf(providers, loginKey);
                logins.computeIfAbsent(identityId, id -> new LinkedHashSet<>()).add(provider);
                if (provider.equals(developerProvider)) {
                    developerUsers.computeIfAbsent(identityId, id -> new ArrayList<>())
                            .add(loginKey.substring(provider.length() + 1));
                }
            }
        });
        Instant date = pool.getCreatedAt() == null ? Instant.EPOCH : pool.getCreatedAt().truncatedTo(ChronoUnit.MILLIS);
        return logins.entrySet().stream()
                .map(linked -> new CognitoIdentity(linked.getKey(), pool.getIdentityPoolId(), pool.getAccountId(),
                        region, date, date, true, true, developerUsers.get(linked.getKey()),
                        List.copyOf(linked.getValue()), null))
                .toList();
    }

    /** Stores what an earlier Floci only linked, while the pool still names the providers of those logins. */
    private void keepLinkedIdentities(IdentityPool pool, String region) {
        Set<CognitoIdentity> stored = new HashSet<>(storedIdentities(pool, region, identityId -> true));
        poolIdentities(pool, region, identityId -> true).stream().filter(identity -> !stored.contains(identity))
                .forEach(this::putIdentity);
    }

    /** The names of the login providers the pool has now. */
    private static Set<String> providersOf(IdentityPool pool) {
        Set<String> providers = new HashSet<>(pool.getSupportedLoginProviders().keySet());
        providers.addAll(openIdConnectProviderUrls(pool));
        providers.addAll(pool.getSamlProviderArns());
        pool.getCognitoIdentityProviders().forEach(provider -> providers.add(provider.getProviderName()));
        if (pool.getDeveloperProviderName() != null) {
            providers.add(pool.getDeveloperProviderName());
        }
        return providers;
    }

    /** The provider of a login key, {@code <provider>:<user>}, either half of which may hold a colon. */
    private static String providerOf(Set<String> providers, String loginKey) {
        String login = withoutMark(loginKey);
        return providers.stream().filter(provider -> login.startsWith(provider + ":"))
                .max(Comparator.comparingInt(String::length))
                .orElseGet(() -> {
                    int host = login.matches("https?://.*") ? login.indexOf("://") + 3 : 0;
                    return login.substring(0, login.indexOf(':', host));
                });
    }

    private static String withoutMark(String loginKey) {
        return loginKey.startsWith(NAMES_NO_USER) ? loginKey.substring(NAMES_NO_USER.length()) : loginKey;
    }

    /**
     * A login of a provider that issues OpenID Connect identity tokens, any user pool or one of the pool's OpenID
     * Connect providers, must be one, issued by that provider, and not expired. The issuer is read first, from the
     * claims alone: a token naming another issuer is refused for that whatever else is wrong with it, and so is an
     * OpenID Connect provider's token naming none, as nothing else ties it to the provider. A user pool's token must
     * carry the signature of the user pool that issued it, and an {@code aud}, which an access token does not carry.
     */
    private void refusePresentedToken(IdentityPool pool, String provider, String token,
                                      Map<String, CheckedLogin> standings) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (isSamlProvider(provider)) {
            if (isConfiguredLoginProvider(pool, provider) && claims(provider, token) == null) {
                throw new AwsException("NotAuthorizedException", "Invalid login token. Not a valid SAML assertion.",
                        400);
            }
            return;
        }
        if (userPoolId.isEmpty() && !openIdConnectProviderUrls(pool).contains(provider)) {
            // Without a user of its own in it, the token itself is the login, which no other token can claim to be.
            if (isConfiguredLoginProvider(pool, provider) && subjectOf(provider, token) != null) {
                refuseUnverified(pool, provider, standings.get(provider));
            }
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
                        "Invalid login token. Token signature invalid.", 400);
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
        if (userPoolId.isEmpty()) {
            refuseUnverified(pool, provider, standings.get(provider));
        }
    }

    /** Refuses a login that is not {@code TRUSTED}, or whose provider the pool has changed since it was checked. */
    private void refuseUnverified(IdentityPool pool, String provider, CheckedLogin checked) {
        if (!federatedLogins.checked()) {
            return;
        }
        String configured = registeredProviderArn(pool, provider)
                .orElseGet(() -> pool.getSupportedLoginProviders().get(provider));
        Standing standing = checked != null && checked.configured().equals(configured) ? checked.standing()
                : Standing.WRONG_AUDIENCE;
        if (standing == Standing.TRUSTED) {
            return;
        }
        throw new AwsException("NotAuthorizedException", standing == Standing.WRONG_AUDIENCE
                ? "Invalid login token. Incorrect token audience."
                : "Invalid login token. Token signature invalid.", 400);
    }

    private Map<String, CheckedLogin> standingsWith(String identityId, Map<String, String> logins, String region) {
        return standings(publicPool(publicIdentity(identityId, region).identityPoolId(), region), logins);
    }

    /**
     * How each login with a provider other than a user pool stands. Read before the service's lock is taken, as it may
     * ask the provider for its keys.
     */
    private Map<String, CheckedLogin> standings(IdentityPool pool, Map<String, String> logins) {
        if (logins == null || logins.isEmpty() || !federatedLogins.checked()) {
            return Map.of();
        }
        Map<String, CheckedLogin> standings = new HashMap<>();
        logins.forEach((provider, token) -> {
            Optional<String> registered = registeredProviderArn(pool, provider);
            String clientId = pool.getSupportedLoginProviders().get(provider);
            if (namedUserPoolId(provider).isPresent()) {
                return;
            }
            if (registered.isPresent()) {
                standings.put(provider, new CheckedLogin(registered.get(),
                        federatedLogins.withRegisteredProvider(registered.get(), token)));
            } else if (clientId != null && subjectOf(provider, token) != null) {
                standings.put(provider, new CheckedLogin(clientId,
                        federatedLogins.withPublicProvider(provider, clientId, token)));
            }
        });
        return standings;
    }

    private static Optional<String> registeredProviderArn(IdentityPool pool, String provider) {
        return pool.getOpenIdConnectProviderArns().stream()
                .filter(arn -> openIdConnectProviderUrl(arn).filter(provider::equals).isPresent()).findFirst();
    }

    /** How a login stood, and what the pool had for its provider then: the provider's ARN or the app's client id. */
    private record CheckedLogin(String configured, Standing standing) {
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

    // ──────────────────────────── OpenID tokens ────────────────────────────

    /**
     * {@code GetOpenIdToken}, the basic (classic) flow: a token for the identity, or for the one that holds the login
     * presented with a guest's id. A login no identity holds is linked to the identity. The call names no account, so
     * it runs in the identity pool's own.
     */
    public OpenIdToken getOpenIdToken(String identityId, Map<String, String> logins, String region) {
        return getOpenIdToken(identityId, logins, standingsWith(identityId, logins, region), region);
    }

    private synchronized OpenIdToken getOpenIdToken(String identityId, Map<String, String> logins,
                                                    Map<String, CheckedLogin> standings, String region) {
        IdentityPool pool = publicPool(publicIdentity(identityId, region).identityPoolId(), region);
        return inAccountOf(pool, region, () -> openIdToken(pool, requireStored(identityId, region),
                new TreeMap<>(logins == null ? Map.of() : logins), standings, region));
    }

    private OpenIdToken openIdToken(IdentityPool pool, CognitoIdentity identity, Map<String, String> presented,
                                    Map<String, CheckedLogin> standings, String region) {
        if (!pool.allowsClassicFlow()) {
            throw new AwsException("InvalidParameterException",
                    "Basic (classic) flow is not enabled, please use enhanced flow.", 400);
        }
        if (pool.getRoleMappings() != null && !pool.getRoleMappings().isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "Basic (classic) flow is not supported with RoleMappings, please use enhanced flow.", 400);
        }
        return authenticate(pool, identity, presented, standings, region,
                resolved -> publicToken(pool, resolved, presented, Map.of(), region));
    }

    /**
     * What {@code grant} gives the identity that the caller of a public operation is, by the id and the logins
     * presented: the identity itself for a guest, else as {@link #signIn} finds it.
     */
    private <T> T authenticate(IdentityPool pool, CognitoIdentity identity, Map<String, String> presented,
                               Map<String, CheckedLogin> standings, String region, Function<String, T> grant) {
        if (presented.isEmpty()) {
            requireGuest(pool, identity);
            return grant.apply(identity.identityId());
        }
        refusePublicLogins(pool, presented, standings, region);
        return signIn(pool, identity, loginKeys(pool, presented), region, grant);
    }

    /** Refuses logins that prove nothing about who the caller of a public operation is. */
    private void refusePublicLogins(IdentityPool pool, Map<String, String> presented,
                                    Map<String, CheckedLogin> standings, String region) {
        if (pool.getDeveloperProviderName() != null && presented.containsKey(pool.getDeveloperProviderName())) {
            throw noPublicProvider();
        }
        presented.forEach((provider, token) -> refuseOwnToken(provider, token, region));
        presented.forEach((provider, token) -> refusePresentedToken(pool, provider, token, standings));
        if (!presented.keySet().stream().allMatch(provider -> isConfiguredLoginProvider(pool, provider))) {
            throw loginsDontMatch();
        }
        presented.forEach((provider, token) -> refuseUntrustedProvider(pool, provider, token));
        presented.forEach((provider, token) -> refuseInactiveToken(pool, provider, token));
        // What a login gets here assumes a role at STS, so another provider's login needs its provider's word, which
        // Floci asks for only where IAM is enforced. A SAML assertion is always checked, against IAM's certificate.
        if (!federatedLogins.checked() && !presented.keySet().stream()
                .allMatch(provider -> namedUserPoolId(provider).isPresent() || isSamlProvider(provider))) {
            throw new AwsException("NotAuthorizedException", "External provider token validation is not supported.",
                    400);
        }
        // A login only its provider can confirm, which Floci does not ask, opens no role.
        if (federatedLogins.checked()
                && presented.entrySet().stream()
                        .anyMatch(login -> subjectOf(login.getKey(), login.getValue()) == null)) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Not a valid OpenId Connect identity token.", 400);
        }
    }

    /**
     * What {@code grant} gives the identity that the caller is by the id and the logins presented. A guest's id with a
     * login another identity holds is that identity, which takes the guest over. An identity with logins has to be
     * shown one of them, and takes over the holders of the others. The grant is made before anything is stored.
     */
    private <T> T signIn(IdentityPool pool, CognitoIdentity identity, Map<String, String> loginKeys, String region,
                         Function<String, T> grant) {
        String identityId = identity.identityId();
        Set<String> owners = ownersOf(pool, loginKeys);
        boolean guest = identity.active() && !identity.authenticated();
        if (!guest && identity.active() && !owners.contains(identityId) || !identity.active() && owners.isEmpty()) {
            throw loginsDontMatch();
        }
        String kept = identityId;
        if (guest || !identity.active()) {
            if (owners.size() > 1) {
                throw cannotMerge();
            }
            kept = owners.isEmpty() ? identityId : owners.iterator().next();
        }
        Set<String> absorbed = new LinkedHashSet<>(owners);
        if (guest) {
            absorbed.add(identityId);
        }
        absorbed.remove(kept);
        CognitoIdentity keptIdentity = activeIdentity(pool, kept, region);
        List<CognitoIdentity> left = absorbed.stream().map(owner -> activeIdentity(pool, owner, region)).toList();
        refuseMerge(pool, keptIdentity, left, loginKeys);
        owners.forEach(owner -> refuseSecondUsers(pool, loginKeys, owner));

        T granted = grant.apply(kept);
        CognitoIdentity merged = left.isEmpty() ? keptIdentity : merge(pool, keptIdentity, left);
        if (link(pool, loginKeys, List.of(), merged, now()) || !left.isEmpty()) {
            putPool(pool);
        }
        return granted;
    }

    // A token of an identity pool's own is no login, under whatever name it is sent.
    private void refuseOwnToken(String provider, String token, String region) {
        String issuer = issuerForRegion(region);
        JsonNode claims = readableClaims(token);
        if (provider.equals(withoutScheme(issuer))
                || claims != null && issuer.equals(JsonNodes.asText(claims.path("iss"), null))) {
            throw new AwsException("NotAuthorizedException", "Invalid login token. Can't pass in a Cognito token.",
                    400);
        }
    }

    // ──────────────────────────── Credentials ────────────────────────────

    /**
     * {@code GetCredentialsForIdentity}, the enhanced flow: a session of the role the pool gives the identity, or the
     * one that holds the logins, as {@link #getOpenIdToken} resolves it. An identity whose token the pool issued, a
     * developer's user or a guest, presents that token as its one login instead.
     */
    public IdentityCredentials getCredentialsForIdentity(String identityId, Map<String, String> logins,
                                                         String customRoleArn, String region) {
        RoleGrant grant = grantRole(identityId, logins, customRoleArn, standingsWith(identityId, logins, region),
                region);
        // STS opens the session outside this service's lock, and only of a role in the pool's account.
        return Optional.ofNullable(grant.roleArn()).filter(role -> isInAccountOf(grant.pool(), role))
                .flatMap(role -> inAccountOf(grant.pool(), region,
                        () -> sessions.open(role, grant.token(), grant.guest())))
                .map(session -> new IdentityCredentials(grant.identityId(), session))
                .orElseThrow(() -> new AwsException("InvalidIdentityPoolConfigurationException",
                        "Invalid identity pool configuration. Check assigned IAM roles for this pool.", 400));
    }

    private static boolean isInAccountOf(IdentityPool pool, String roleArn) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return false;
        }
        AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
        return pool.getAccountId().equals(role.accountId())
                && AwsArnUtils.parse(pool.getArn()).partition().equals(role.partition());
    }

    /** The role an identity gets, null where its pool has none for it, and the token STS opens its session with. */
    private record RoleGrant(IdentityPool pool, String identityId, String roleArn, String token, boolean guest) {
    }

    private synchronized RoleGrant grantRole(String identityId, Map<String, String> logins, String customRoleArn,
                                             Map<String, CheckedLogin> standings, String region) {
        IdentityPool pool = publicPool(publicIdentity(identityId, region).identityPoolId(), region);
        return inAccountOf(pool, region, () -> grantRole(pool, requireStored(identityId, region),
                new TreeMap<>(logins == null ? Map.of() : logins), customRoleArn, standings, region));
    }

    private RoleGrant grantRole(IdentityPool pool, CognitoIdentity identity, Map<String, String> presented,
                                String customRoleArn, Map<String, CheckedLogin> standings, String region) {
        String own = presented.size() == 1 ? presented.get(withoutScheme(issuerForRegion(region))) : null;
        if (own != null) {
            return redeem(pool, identity, own, customRoleArn, region);
        }
        boolean guest = presented.isEmpty();
        return authenticate(pool, identity, presented, standings, region, resolved -> new RoleGrant(pool, resolved,
                guest ? guestRole(pool, customRoleArn) : mappedRole(pool, presented, customRoleArn),
                publicToken(pool, resolved, presented, principalTags(pool, presented), region).token(), guest));
    }

    /**
     * The role of the identity that presents {@code token}, which its pool has to have issued to it. It counts until it
     * ends, as at STS, whatever the identity has become since.
     */
    private RoleGrant redeem(IdentityPool pool, CognitoIdentity identity, String token, String customRoleArn,
                             String region) {
        AwsException notOwn = new AwsException("NotAuthorizedException",
                "Invalid login token. Not a Cognito token.", 400);
        if (customRoleArn != null || pool.getSigningPublicKey() == null || pool.getSigningPublicKey().isBlank()) {
            throw notOwn;
        }
        WebIdentityToken verified;
        try {
            verified = tokenVerifier.verifyRs512(token, parsePublicKey(pool.getSigningPublicKey()),
                    issuerForRegion(region), pool.getIdentityPoolId());
        } catch (WebIdentityTokenVerifier.ExpiredTokenException e) {
            throw new AwsException("NotAuthorizedException", "Invalid login token. Token is expired.", 400);
        } catch (WebIdentityTokenVerifier.InvalidTokenException e) {
            LOG.debugv("Refusing the token presented for identity {0}: {1}", identity.identityId(), e.getMessage());
            throw notOwn;
        }
        if (!identity.identityId().equals(verified.subject())) {
            throw notOwn;
        }
        boolean guest = !RoleMappings.values(verified.claims().path("amr")).contains(AUTHENTICATED);
        if (guest && !pool.isAllowUnauthenticatedIdentities()) {
            throw unauthenticatedAccessRefused();
        }
        return new RoleGrant(pool, identity.identityId(), pool.getRoles().get(guest ? UNAUTHENTICATED : AUTHENTICATED),
                token, guest);
    }

    private static String guestRole(IdentityPool pool, String customRoleArn) {
        if (customRoleArn != null) {
            throw noCustomRole();
        }
        return pool.getRoles().get(UNAUTHENTICATED);
    }

    /**
     * The role of signed-in users: what the first login with a role mapping gets by it, else what a SAML assertion
     * gives, else the pool's own.
     */
    private String mappedRole(IdentityPool pool, Map<String, String> presented, String customRoleArn) {
        String authenticated = pool.getRoles().get(AUTHENTICATED);
        for (Map.Entry<String, String> login : presented.entrySet()) {
            Optional<JsonNode> mapping = roleMapping(pool, login.getKey(), login.getValue());
            if (mapping.isPresent()) {
                return RoleMappings.roleFor(mapping.get(), claimsOf(login.getKey(), login.getValue()),
                        login.getKey(), customRoleArn, authenticated);
            }
        }
        for (Map.Entry<String, String> login : presented.entrySet()) {
            if (isSamlProvider(login.getKey())) {
                return assertedRole(login.getKey(), login.getValue(), customRoleArn, authenticated);
            }
        }
        if (customRoleArn != null) {
            throw noCustomRole();
        }
        return authenticated;
    }

    /**
     * The role a SAML assertion gives: "These are the roles that the user can assume. [...] If you receive multiple
     * roles in the SAML assertion, populate the optional customRoleArn parameter when you call
     * getCredentialsForIdentity. The user assumes this customRoleArn if the role matches one in the claim in the SAML
     * assertion" (Cognito Developer Guide). The guide does not say what several without that parameter give, so they
     * get the pool's role, as a user whose assertion names none does.
     */
    private String assertedRole(String provider, String assertion, String customRoleArn, String authenticated) {
        List<String> roles = federatedLogins.samlLogin(provider, assertion).map(SamlLogin::roles).orElse(List.of());
        if (customRoleArn == null) {
            return roles.size() == 1 ? roles.getFirst() : authenticated;
        }
        if (!roles.contains(customRoleArn)) {
            throw new AwsException("NotAuthorizedException",
                    "CustomRoleARN: " + customRoleArn + " is not present in the SAML assertion", 400);
        }
        return customRoleArn;
    }

    /**
     * The mapping of a login: a user pool's is kept under {@code <provider name>:<app client id>}, that of an OpenID
     * Connect provider under its ARN, and any other under the name its logins are keyed by.
     */
    private Optional<JsonNode> roleMapping(IdentityPool pool, String provider, String token) {
        JsonNode mappings = pool.getRoleMappings();
        if (mappings == null) {
            return Optional.empty();
        }
        String client = namedUserPoolId(provider).isPresent()
                ? ":" + JsonNodes.asText(claimsOf(provider, token).path("aud"), "") : "";
        return mappings.properties().stream()
                .filter(mapping -> mapping.getKey().endsWith(client) && isConfiguredAs(pool, provider,
                        mapping.getKey().substring(0, mapping.getKey().length() - client.length())))
                .map(Map.Entry::getValue).findFirst();
    }

    /**
     * Whether {@code configured}, the name a role mapping or an attribute map is kept under, is that of the provider a
     * login is keyed by: the same user pool, however either names it, the ARN of an OpenID Connect provider, or the
     * same name.
     */
    private boolean isConfiguredAs(IdentityPool pool, String provider, String configured) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        return userPoolId.isPresent() ? userPoolId.equals(namedUserPoolId(configured))
                : configured.equals(registeredProviderArn(pool, provider).orElse(provider));
    }

    /** The session tags the logins' claims set, by the attribute maps the pool has for their providers. */
    private Map<String, String> principalTags(IdentityPool pool, Map<String, String> presented) {
        Map<String, String> tags = new TreeMap<>();
        presented.forEach((provider, token) -> attributeMap(pool, provider).ifPresent(attributes -> {
            Map<String, String> claimsByTag = attributes.isUseDefaults() ? DEFAULT_PRINCIPAL_TAGS
                    : attributes.getPrincipalTags();
            claimsByTag.forEach((tag, claim) -> {
                List<String> values = RoleMappings.values(claimsOf(provider, token).path(claim));
                // A session tag is one value.
                if (values.size() == 1) {
                    tags.putIfAbsent(tag, values.getFirst());
                }
            });
        }));
        return tags;
    }

    private Optional<PrincipalTagAttributeMap> attributeMap(IdentityPool pool, String provider) {
        return pool.getPrincipalTagAttributeMaps().values().stream()
                .filter(attributes -> isConfiguredAs(pool, provider, attributes.getIdentityProviderName()))
                .findFirst();
    }

    private JsonNode claimsOf(String provider, String token) {
        JsonNode claims = claims(provider, token);
        return claims == null ? MissingNode.getInstance() : claims;
    }

    private static AwsException noCustomRole() {
        return new AwsException("InvalidParameterException",
                "Only SAML providers and providers with RoleMappings support custom role ARN.", 400);
    }

    /**
     * Refuses the credentials {@code GetCredentialsForIdentity} gave where they call this service's own operations,
     * whatever their role allows: only the ones that take no credentials serve an identity.
     */
    public void refuseIdentityCredentials(String accessKeyId) {
        if (accessKeyId != null && sessions.opened(accessKeyId)) {
            throw new AwsException("AccessDeniedException",
                    "These credentials are not valid for accessing this resource", 400);
        }
    }

    /** The token of the identity a public caller is, whether it signed in or not. */
    private OpenIdToken publicToken(IdentityPool pool, String identityId, Map<String, String> presented,
                                    Map<String, String> principalTags, String region) {
        if (ensureSigningKeys(pool)) {
            putPool(pool);
        }
        List<String> authentication = presented.isEmpty() ? List.of(UNAUTHENTICATED)
                : signInMethods(loginKeys(pool, presented));
        return new OpenIdToken(identityId, buildOpenIdToken(pool, identityId, authentication, principalTags,
                PUBLIC_TOKEN_DURATION_SECONDS, region));
    }

    /** The {@code amr} of a caller who signed in: with which providers, and as which user of a user pool. */
    private List<String> signInMethods(Map<String, String> loginKeys) {
        List<String> methods = new ArrayList<>(List.of(AUTHENTICATED));
        loginKeys.forEach((provider, loginKey) -> methods.addAll(signInMethods(provider, loginKey)));
        return List.copyOf(methods);
    }

    // What AWS names the user of another public provider by is not documented, so only the provider is named. The sub of
    // a user pool's user holds no colon.
    private List<String> signInMethods(String provider, String loginKey) {
        return namedUserPoolId(provider).isEmpty() ? List.of(provider)
                : List.of(provider, provider + ":CognitoSignIn" + loginKey.substring(loginKey.lastIndexOf(':')));
    }

    public synchronized OpenIdToken getOpenIdTokenForDeveloperIdentity(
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

        Map<String, String> developerIdentities = pool.getDeveloperIdentities();
        String existingIdentityId = identityOfDeveloperUser(pool, developerUserIdentifier, region);
        String identityId;
        boolean poolModified = false;
        if (requestedIdentityId != null) {
            CognitoIdentity requested = poolIdentities(pool, region, requestedIdentityId::equals).stream()
                    .findFirst().orElseThrow(() -> identityMissing(requestedIdentityId));
            if (!requested.active()) {
                // A disabled identity takes no login, so its name leads to the identity the user has now.
                if (existingIdentityId == null) {
                    throw loginsDontMatch();
                }
                identityId = existingIdentityId;
            } else {
                if (existingIdentityId != null && !existingIdentityId.equals(requestedIdentityId)) {
                    throw new AwsException("DeveloperUserAlreadyRegisteredException",
                            "Developer user identifier '" + developerUserIdentifier
                                    + "' is already registered with another identity.", 400);
                }
                identityId = requestedIdentityId;
            }
        } else {
            identityId = existingIdentityId;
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

        CognitoIdentity identity = identityId == null ? newIdentity(pool, region)
                : activeIdentity(pool, identityId, region);
        refuseMerge(pool, identity, List.of(), loginKeys);
        if (ensureSigningKeys(pool)) {
            poolModified = true;
        }

        String token = buildOpenIdToken(pool, identity.identityId(), List.of(AUTHENTICATED, developerProviderName,
                developerUserMethod(pool, developerUserIdentifier)), principalTags, duration, region);
        if (link(pool, loginKeys, List.of(developerUserIdentifier), identity, now())) {
            poolModified = true;
        }
        if (poolModified) {
            pools.put(storageKey(region, identityPoolId), pool);
        }
        return new OpenIdToken(identity.identityId(), token);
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

    private record Slice<T>(List<T> items, String nextToken) {}

    public record IdentityPage(List<PooledIdentity> identities, String nextToken) {}

    /** One page of {@code LookupDeveloperIdentity}: an identity and the developer users linked to it. */
    public record DeveloperUsers(String identityId, List<String> developerUserIdentifiers, String nextToken) {}

    /** Result of the {@code GetOpenIdToken} operations: the resolved identity id and signed OIDC JWT. */
    public record OpenIdToken(String identityId, String token) {}

    /** An identity's session of the role its pool gives it. */
    public record IdentityCredentials(String identityId, IdentityPoolSessions.Session session) {
    }

    public record SigningKeyView(String keyId, RSAPublicKey publicKey) {}

    record TrustedSigningKey(String keyId, RSAPublicKey publicKey, String issuer, String poolId,
                             String accountId, String region) {}

    List<TrustedSigningKey> trustedSigningKeys(String keyId) {
        List<IdentityPool> ownedPools = pools instanceof AccountAwareStorageBackend<IdentityPool> aware
                ? aware.scanAllAccountEntries(value -> true).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().getAccountId()))
                        .map(entry -> entry.value()).toList()
                : pools.scan(value -> true);
        return ownedPools.stream().filter(pool -> keyId.equals(pool.getSigningKeyId())).map(this::trustedSigningKey)
                .flatMap(Optional::stream).toList();
    }

    /** The key a pool's tokens are signed with, without its private half, or empty for a pool that has signed none. */
    Optional<TrustedSigningKey> trustedSigningKey(IdentityPool pool) {
        if (pool.getSigningKeyId() == null || pool.getSigningPublicKey() == null
                || !AwsArnUtils.isArn(pool.getArn()) || !isIdentityId(pool.getIdentityPoolId())) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(pool.getArn());
        if (!"cognito-identity".equals(arn.service()) || !pool.getAccountId().equals(arn.accountId())
                || !(ARN_RESOURCE_PREFIX + pool.getIdentityPoolId()).equals(arn.resource())
                || !pool.getIdentityPoolId().startsWith(arn.region() + ":")
                || !AwsRegions.partitionFor(arn.region()).equals(arn.partition())) {
            return Optional.empty();
        }
        return Optional.of(new TrustedSigningKey(pool.getSigningKeyId(), parsePublicKey(pool.getSigningPublicKey()),
                issuerForRegion(arn.region()), pool.getIdentityPoolId(), pool.getAccountId(), arn.region()));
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
        return pool.getOpenIdConnectProviderArns().stream()
                .flatMap(arn -> openIdConnectProviderUrl(arn).stream()).toList();
    }

    private static Optional<String> openIdConnectProviderUrl(String providerArn) {
        if (!AwsArnUtils.isArn(providerArn)) {
            return Optional.empty();
        }
        String prefix = IamResourceType.OIDC_PROVIDER.prefix();
        String resource = AwsArnUtils.parse(providerArn).resource();
        return resource.startsWith(prefix) ? Optional.of(resource.substring(prefix.length())) : Optional.empty();
    }

    private String loginStorageKey(String providerName, String loginValue, String developerProviderName) {
        if (providerName.equals(developerProviderName)) {
            return providerName + ":" + loginValue;
        }
        String subject = subjectOf(providerName, loginValue);
        if (subject != null) {
            return providerName + ":" + subject;
        }
        return (federatedLogins.checked() ? NAMES_NO_USER : "") + providerName + ":" + loginValue;
    }

    /** The user a login names, null for a token that names none. */
    private String subjectOf(String provider, String token) {
        JsonNode payload = claims(provider, token);
        String sub = payload == null ? null : JsonNodes.asText(payload.path("sub"), null);
        return sub != null && !sub.isBlank() ? sub : null;
    }

    /** What a login says of its user: a verified SAML assertion's attributes, or a token's claims as they are. */
    private JsonNode claims(String provider, String token) {
        return isSamlProvider(provider)
                ? federatedLogins.samlLogin(provider, token).map(SamlLogin::claims).orElse(null)
                : readableClaims(token);
    }

    /** Whether a login is keyed by the ARN of a SAML provider, as the logins of one are. */
    private static boolean isSamlProvider(String provider) {
        return AwsArnUtils.isArnFor(provider, "iam", "saml-provider");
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
            // An opaque provider token has no claim set.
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

    /** The {@code amr} value that names the developer user a token was made for. */
    static String developerUserMethod(IdentityPool pool, String developerUserIdentifier) {
        return pool.getDeveloperProviderName() + ":" + pool.getIdentityPoolId() + ":" + developerUserIdentifier;
    }

    private String buildOpenIdToken(IdentityPool pool, String identityId, List<String> authentication,
                                    Map<String, String> principalTags, long durationSeconds, String region) {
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
        authentication.forEach(amr::add);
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

    private void validateRoleMappings(JsonNode roleMappings, JsonNode stored) {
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
                            "RuleConfiguration is required for Rules", 400);
                }
            }
            // "If you specify Token or Rules as the Type, AmbiguousRoleResolution is required." A mapping that is
            // stored without it is taken again as it is: a stack sends it beside each change of the pool's roles.
            if (JsonNodes.asText(mapping.path("AmbiguousRoleResolution"), "").isEmpty()
                    && (stored == null || !mapping.equals(stored.path(entry.getKey())))) {
                throw new AwsException("InvalidParameterException",
                        "AmbiguousRoleResolution must be specified for " + type, 400);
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
                        "IdentityPool '" + identityPoolId + "' not found.", 400));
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
            throw poolMissing(poolId);
        }
        return matches.getFirst();
    }

    public CognitoIdentity getId(String poolId, String accountId, Map<String, String> logins, String region) {
        IdentityPool pool = publicPool(poolId, region);
        if (accountId != null && !pool.getAccountId().equals(accountId)) {
            throw poolMissing(poolId);
        }
        if (logins != null && !logins.isEmpty()) {
            validateGetId(poolId, logins);
        }
        return getId(poolId, accountId, logins, standings(pool, logins), region);
    }

    private synchronized CognitoIdentity getId(String poolId, String accountId, Map<String, String> logins,
                                               Map<String, CheckedLogin> standings, String region) {
        IdentityPool pool = publicPool(poolId, region);
        if (accountId != null && !pool.getAccountId().equals(accountId)) {
            throw poolMissing(poolId);
        }
        if (logins != null && !logins.isEmpty()) {
            return publicIdentity(inAccountOf(pool, region, () -> resolveIdentity(pool, logins, standings, region)),
                    region);
        }
        requireGuest(pool, null);
        return mintIdentity(pool, region);
    }

    /** A public call names no account, so it runs in the identity pool's own. */
    private static <T> T inAccountOf(IdentityPool pool, String region, Supplier<T> call) {
        return RequestScopes.callAs(pool.getAccountId(), region, call);
    }

    public CognitoIdentity publicIdentity(String identityId, String region) {
        requireIdentity(identityId, region);
        List<CognitoIdentity> matches = identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware
                ? aware.findAllAccountEntries(identityId).stream()
                        .filter(entry -> entry.accountId().equals(entry.value().accountId()))
                        .map(entry -> entry.value()).toList()
                : identities.get(identityId).stream().toList();
        if (matches.size() != 1 || !region.equals(matches.getFirst().region())) {
            throw identityMissing(identityId);
        }
        CognitoIdentity identity = matches.getFirst();
        IdentityPool pool = publicPool(identity.identityPoolId(), region);
        if (!pool.getAccountId().equals(identity.accountId())) {
            throw identityMissing(identityId);
        }
        return identity;
    }

    private CognitoIdentity ownIdentity(String identityId, String region) {
        requireIdentity(identityId, region);
        return requireStored(identityId, region);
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
        CognitoIdentity linked = poolIdentities(pool, region, identityId -> true).stream()
                .filter(identity -> identity.developerUserIdentifiers().contains(user)).findFirst().orElse(null);
        CognitoIdentity selected = requestedIdentityId == null ? linked : ownIdentity(requestedIdentityId, region);
        if (selected != null && (!selected.identityPoolId().equals(poolId) || !selected.active())) {
            throw identityMissing(selected.identityId());
        }
        if (linked != null && selected != null && !linked.identityId().equals(selected.identityId())) {
            throw new AwsException("DeveloperUserAlreadyRegisteredException",
                    "The developer user is already registered with another identity.", 400);
        }
        Instant now = now();
        CognitoIdentity identity = (selected == null ? newIdentity(pool, region) : selected)
                .linked(Set.of(provider), List.of(user), now);
        T result = beforePublish.apply(identity);
        if (link(pool, Map.of(provider, provider + ":" + user), List.of(user), identity, now)) {
            pools.put(storageKey(pool), pool);
        }
        return result;
    }

    public static void requireGuest(IdentityPool pool, CognitoIdentity identity) {
        if (identity != null && (identity.authenticated() || !identity.active())) {
            throw forbiddenIdentity(identity.identityId());
        }
        if (!pool.isAllowUnauthenticatedIdentities()) {
            throw unauthenticatedAccessRefused();
        }
    }

    private void putIdentity(CognitoIdentity identity) {
        putIdentities(identity.accountId(), Map.of(identity.identityId(), identity));
    }

    private void putIdentities(String accountId, Map<String, CognitoIdentity> changed) {
        if (identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware) {
            aware.putAllAtomicallyForAccount(accountId, changed);
        } else {
            identities.putAllAtomically(changed);
        }
    }

    private void putPool(IdentityPool pool) {
        if (pools instanceof AccountAwareStorageBackend<IdentityPool> aware) {
            aware.putAllAtomicallyForAccount(pool.getAccountId(), Map.of(storageKey(pool), pool));
        } else {
            pools.put(storageKey(pool), pool);
        }
    }

    private void deleteForAccount(String account, Set<String> keys) {
        if (identities instanceof AccountAwareStorageBackend<CognitoIdentity> aware) {
            aware.deleteAllAtomicallyForAccounts(Map.of(account, keys));
        } else {
            identities.deleteAllAtomically(keys);
        }
    }

    private static void requireIdentity(String id, String region) {
        if (!isIdentityId(id) || !id.startsWith(region + ":")) {
            throw new AwsException("InvalidParameterException", "A valid identity identifier in this region is required.", 400);
        }
    }

    private static AwsException identityMissing(String identityId) {
        return new AwsException("ResourceNotFoundException", "Identity '" + identityId + "' not found.", 400);
    }

    private static AwsException poolMissing(String identityPoolId) {
        return new AwsException("ResourceNotFoundException", "IdentityPool '" + identityPoolId + "' not found.", 400);
    }
}
