package io.floci.aws.services.cognito;

import io.floci.aws.config.AwsEndpointSpoofing;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CloudFrontEdgeDomain;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmResourceType;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.cloudfront.CloudFrontResourceType;
import io.floci.aws.services.cognito.model.CognitoAuthEvent;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.EmailMfaSettings;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.ManagedLoginBranding;
import io.floci.aws.services.cognito.model.RefreshTokenFamily;
import io.floci.aws.services.cognito.model.ResourceServer;
import io.floci.aws.services.cognito.model.ResourceServerScope;
import io.floci.aws.services.cognito.model.RevokedTokenInfo;
import io.floci.aws.services.cognito.model.SmsMfaSettings;
import io.floci.aws.services.cognito.model.SoftwareTokenMfaSettings;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolClientSecret;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import io.floci.aws.services.cognito.model.WebAuthnConfiguration;
import io.floci.aws.services.cognito.model.WebAuthnCredential;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.CognitoSmsRole;
import io.floci.aws.services.cognito.verification.CustomSenderCodeEncryptor;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeException;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.secretsmanager.RandomPasswordGenerator;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.sns.SnsService;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.common.ReservedTags.rejectUnknownReservedTags;
import static io.floci.aws.core.common.Strings.blankToNull;

@ApplicationScoped
public class CognitoService implements ResourceProvider, StoredResourceArns {
    static final int DEFAULT_REFRESH_TOKEN_VALIDITY_DAYS = 30;
    private static final List<String> OIDC_PROFILE_ATTRIBUTES = List.of("name", "family_name", "given_name",
            "middle_name", "nickname", "preferred_username", "profile", "picture", "website", "gender", "birthdate",
            "zoneinfo", "locale");
    private static final Duration MIN_ACCESS_AND_ID_TOKEN_VALIDITY = Duration.ofMinutes(5);
    private static final Duration MAX_ACCESS_AND_ID_TOKEN_VALIDITY = Duration.ofDays(1);
    private static final Duration MIN_REFRESH_TOKEN_VALIDITY = Duration.ofMinutes(60);
    private static final Duration MAX_REFRESH_TOKEN_VALIDITY = Duration.ofDays(3650);
    static final List<String> DEFAULT_EXPLICIT_AUTH_FLOWS =
            List.of("ALLOW_REFRESH_TOKEN_AUTH", "ALLOW_USER_SRP_AUTH", "ALLOW_CUSTOM_AUTH");
    /** The policy AWS gives a pool created without one. How long a temporary password lasts isn't chosen in it. */
    public static final Map<String, Object> DEFAULT_PASSWORD_POLICY = Map.of("MinimumLength", 8,
            "RequireUppercase", true, "RequireLowercase", true, "RequireNumbers", true, "RequireSymbols", true);
    private static final Duration RESET_CODE_VALIDITY = Duration.ofHours(1);
    private static final Duration SIGN_IN_CODE_VALIDITY = Duration.ofMinutes(5);
    private static final String PASSWORD_REFUSED = "Password does not conform to policy: ";
    private static final String SIGN_UP_PASSWORD_REFUSED = "Password did not conform with policy: ";
    private static final String CREATED_PASSWORD_REFUSED = "Password did not conform with password policy: ";
    private static final String COGNITO_PASSWORD_SYMBOLS =
            "^$*.[]{}()?\"!@#%&/\\,><':;|_~`=+-";
    private static final int GENERATED_PASSWORD_MINIMUM_LENGTH = 8;
    private static final List<String> MESSAGE_ACTIONS = List.of("RESEND", "SUPPRESS");
    private static final List<String> DELIVERY_MEDIUMS = List.of("SMS", "EMAIL");
    // JVM-local stripes bound lock memory without retaining one lock for every user key.
    private static final int USER_LOCK_STRIPES = 512;
    static final int DEFAULT_TEMPORARY_PASSWORD_DAYS = 7;
    /** The aliases that name a user only while their {@code _verified} attribute is true. */
    private static final List<String> VERIFIED_ALIASES = List.of("email", "phone_number");
    // A Cognito email attribute is one address, not an SES display-name or recipient list.
    private static final Pattern EMAIL_ATTRIBUTE_PATTERN =
            Pattern.compile("[^\\s\\p{Cntrl}@<>,;]+@[^\\s\\p{Cntrl}@<>,;]+");
    private static final int EMAIL_ATTRIBUTE_MAX_LENGTH = 2048;
    private static final int MAX_AUTH_EVENTS_PAGE = 60;
    private static final int MAX_QUERY_LIMIT = 60;
    private static final int MAX_RESOURCE_SERVERS_PAGE = 50;
    private static final Duration LIST_USERS_TOKEN_LIFETIME = Duration.ofHours(1);
    private static final Pattern PHONE_USERNAME_PATTERN = Pattern.compile("\\+[0-9]{1,15}");
    private static final Pattern EVENT_ID_PATTERN = Pattern.compile("[\\w+-]+");
    private static final int EVENT_ID_MAX_LENGTH = 50;
    private static final Pattern FEEDBACK_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9-_=.]+");
    private static final List<String> FEEDBACK_VALUES = List.of("Invalid", "Valid");
    private static final int MAX_DEVICES_PAGE = 60;
    /** Word characters and {@code +} are the model's, and AWS's evaluation suite records that a hyphen is taken. */
    private static final Pattern CUSTOM_CLIENT_SECRET = Pattern.compile("[\\w+-]{24,64}");
    private static final Pattern PAGINATION_TOKEN_PATTERN = Pattern.compile("[\\S]+");
    /**
     * No configured CloudFront suffix, for the test constructors: the suffix then follows the
     * request's partition. CDI wires {@code floci.services.cloudfront.domain-suffix}.
     */
    private static final String UNCONFIGURED_CLOUDFRONT_DOMAIN_SUFFIX = null;

    private static final Logger LOG = Logger.getLogger(CognitoService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The scope of every access token from an API sign-in such as InitiateAuth, and what the user's own operations need. */
    private static final String USER_ADMIN_SCOPE = "aws.cognito.signin.user.admin";
    /** The kinds of keys a user pool is encrypted at rest with, as {@code KeyConfiguration.KeyType} names them. */
    static final String AWS_OWNED_KEY = "AWS_OWNED_KEY";
    static final String CUSTOMER_MANAGED_KEY = "CUSTOMER_MANAGED_KEY";
    /** The pattern the API reference gives {@code KeyConfiguration.KmsKeyArn}, for the text of a refusal. */
    private static final String KEY_ARN_PATTERN = "arn:" // partition-literal: Amazon Cognito's own text
            + "[\\w+=/,.@-]+:[\\w+=/,.@-]+:([\\w+=/,.@-]*)?:[0-9]+:"
            + "[\\w+=/,.@-]+(:[\\w+=/,.@-]+)?(:[\\w+=/,.@-]+)?";
    private static final List<String> API_SIGN_IN_SCOPES = List.of(USER_ADMIN_SCOPE);
    /**
     * Starts the refresh token field that holds an OAuth grant's scopes. A family id, a UUID, never
     * starts with it, so a token whose username holds a pipe is never read as one with scopes.
     */
    private static final String REFRESH_TOKEN_SCOPE_FIELD = "scope=";
    /**
     * Starts the refresh token field that holds when the user signed in, in epoch seconds. A family id
     * never starts with it either, so a token minted before the field existed is never read as one with it.
     */
    private static final String REFRESH_TOKEN_AUTH_TIME_FIELD = "auth_time=";
    /** Starts the refresh token field that holds the ID a rotation gave the token. */
    private static final String REFRESH_TOKEN_ID_FIELD = "id=";

    private static final String IDENTITIES_ATTRIBUTE = "identities";
    private static final String GROUPS_CLAIM = "cognito:groups";
    private static final String ROLES_CLAIM = "cognito:roles";
    private static final String PREFERRED_ROLE_CLAIM = "cognito:preferred_role";

    // AWS provider types that double as the provider name. SAML and OIDC types are only
    // knowable from a registered IdP, which floci does not model, so they stay null.
    private static final Set<String> NAMED_PROVIDER_TYPES =
            Set.of("Facebook", "Google", "LoginWithAmazon", "SignInWithApple");

    // scope is included because AWS changes it only through scopesToAdd and scopesToSuppress.
    private static final Set<String> MACHINE_TOKEN_PROTECTED_CLAIMS = Set.of(
            "sub", "client_id", "event_id", "version", "acr", "amr", "auth_time", "azp", "exp", "iat",
            "iss", "jti", "nbf", "nonce", "origin_jti", "token_use", "username", "device_key", "at_hash",
            "scope");


    /**
     * Claim overrides returned by a PreTokenGeneration Lambda trigger.
     * <p>
     * Supports both V1 (single claims map applied to both id and access tokens)
     * and V2 (per-token-type claim overrides + scope changes for the access
     * token). For V1 lambdas the parser populates the id/access slots with the
     * same map.
     */
    public record ClaimsOverride(Map<String, Object> idClaimsToAddOrOverride,
                                  List<String> idClaimsToSuppress,
                                  Map<String, Object> accessClaimsToAddOrOverride,
                                  List<String> accessClaimsToSuppress,
                                  List<String> scopesToAdd,
                                  List<String> scopesToSuppress,
                                  GroupClaims groupOverride) {}

    /**
     * What a user's groups put in its tokens: their names, in {@code cognito:groups} of either token, and in the ID
     * token alone their IAM roles, {@code cognito:roles}, and the preferred one of those,
     * {@code cognito:preferred_role}, null for none.
     */
    record GroupClaims(List<String> groups, List<String> roles, String preferredRole) {
    }

    private final StorageBackend<String, UserPool> poolStore;
    private final StorageBackend<String, UserPoolClient> clientStore;
    private final StorageBackend<String, ResourceServer> resourceServerStore;
    private final Object resourceServerCreateLock = new Object();
    private final StorageBackend<String, UserPoolDomain> domainStore;
    private final StorageBackend<String, IdentityProvider> identityProviderStore;
    private final StorageBackend<String, CognitoUser> userStore;
    private final StorageBackend<String, CognitoGroup> groupStore;
    private final StorageBackend<String, RevokedTokenInfo> revokedTokenStore;
    private final StorageBackend<String, CognitoAuthEvent> authEventStore;
    private final CognitoRefreshTokenRotation refreshTokenRotation;
    private final AtomicLong authEventSequence = new AtomicLong();
    private final Clock clock;
    private final SignedMarkers listUsersTokens = new SignedMarkers();
    private final String baseUrl;
    private final String cloudFrontDomainSuffix;
    private final RegionResolver regionResolver;
    private final AcmService acmService;
    private final VerificationCodeService verificationCodeService;
    /** The codes of users who do not exist, in memory and capped: any made-up name starts one. */
    private final VerificationCodeService unknownUsersCodes;
    private final CognitoWrongCodes wrongCodes;
    private final CognitoMessageDispatcher messageDispatcher;
    /** The key behind {@link #simulatedUserBytes}, drawn per instance so they are not computable offline. */
    private final byte[] simulatedUserKey = newSimulatedUserKey();
    private final CustomSenderCodeEncryptor customSenderCodeEncryptor;
    private final CognitoCustomSenderKeys customSenderKeys;
    private final CognitoAtRestKeys atRestKeys;
    private final CognitoSesIdentityAccess sesIdentityAccess;
    private final TlsCertificateManager certificateManager;
    private final boolean enforceTokenValidityLimits;
    private final StripedLocks userLocks = new StripedLocks(USER_LOCK_STRIPES);
    private final StripedLocks poolLocks = new StripedLocks(USER_LOCK_STRIPES);
    private final StripedLocks federatedSignInLocks = new StripedLocks(USER_LOCK_STRIPES);
    private final StripedLocks aliasLocks = new StripedLocks(USER_LOCK_STRIPES);
    // Reserve names per account through registration callbacks, without blocking their admin requests.
    private final Set<String> userCreatesInFlight = ConcurrentHashMap.newKeySet();
    /** The sub each creation in progress gives its user, which no other creation in the pool may give. */
    private final Set<SubClaim> subClaims = ConcurrentHashMap.newKeySet();

    // Keyed by session token; contains SRP ephemeral state (bPrivate, B, A, secretBlock)
    private final CognitoAuthFlowHandler authFlowHandler;
    private final CognitoWebAuthn webAuthn;
    private final CognitoTermsDocuments termsDocuments;
    private final CognitoUiCustomizations uiCustomizations;
    private final CognitoRiskConfigurations riskConfigurations;
    /** The address the current request came from, null outside a request. */
    private final Supplier<String> requestAddress;

    private Object userLock(String poolId, String username) {
        UserPool pool = poolStore.get(poolId).orElse(null);
        String key = userKey(poolId, pool == null ? username : signInKey(pool, username));
        return userLocks.lockFor(key);
    }

    /**
     * Held by every write that reads a pool and stores it back whole, so one write never stores a
     * pool read before another write landed. The lock is per pool id, not per instance, since some
     * of these writes store a new copy in place of the instance another write is holding.
     */
    private Object poolLock(String poolId) {
        return poolLocks.lockFor(poolId);
    }

    @Inject
    public CognitoService(StorageFactory storageFactory, EmulatorConfig emulatorConfig,
            RegionResolver regionResolver, LambdaService lambdaService, AcmService acmService,
            SesService sesService, SnsService snsService, KmsService kmsService, Clock clock,
            TlsCertificateManager certificateManager, ServiceCallAuthorizer serviceCallAuthorizer,
            ServiceRoleRequestAuthorizer serviceRoleRequests, ServiceRoleAuthorizer serviceRoles,
            CognitoCustomSenderKeys customSenderKeys, CognitoAtRestKeys atRestKeys,
            CurrentVertxRequest currentRequest) {
        this(
                storageFactory.create("cognito", "cognito-pools.json",
                        new TypeReference<Map<String, UserPool>>() {}),
                storageFactory.create("cognito", "cognito-clients.json",
                        new TypeReference<Map<String, UserPoolClient>>() {}),
                storageFactory.create("cognito", "cognito-resource-servers.json",
                        new TypeReference<Map<String, ResourceServer>>() {}),
                storageFactory.create("cognito", "cognito-domains.json",
                        new TypeReference<Map<String, UserPoolDomain>>() {}),
                storageFactory.create("cognito", "cognito-identity-providers.json",
                        new TypeReference<Map<String, IdentityProvider>>() {}),
                storageFactory.create("cognito", "cognito-users.json",
                        new TypeReference<Map<String, CognitoUser>>() {}),
                storageFactory.create("cognito", "cognito-groups.json",
                        new TypeReference<Map<String, CognitoGroup>>() {}),
                storageFactory.create("cognito", "cognito-revoked-tokens.json",
                        new TypeReference<Map<String, RevokedTokenInfo>>() {}),
                storageFactory.create("cognito", "cognito-auth-events.json",
                        new TypeReference<Map<String, CognitoAuthEvent>>() {}),
                storageFactory.create("cognito", "cognito-refresh-token-families.json",
                        new TypeReference<Map<String, RefreshTokenFamily>>() {}),
                trimTrailingSlash(emulatorConfig.effectiveBaseUrl()),
                emulatorConfig.services().cloudfront().domainSuffix().orElse(null),
                regionResolver,
                new CognitoTriggerInvoker(lambdaService, serviceCallAuthorizer),
                acmService,
                new VerificationCodeService(storageFactory, clock),
                new CognitoMessageDispatcher(sesService, snsService, regionResolver,
                        new CognitoSmsRole(serviceRoleRequests, serviceRoles)),
                certificateManager,
                clock,
                emulatorConfig.services().cognito().enforceTokenValidityLimits(),
                new CustomSenderCodeEncryptor(kmsService),
                customSenderKeys,
                atRestKeys,
                new CognitoSesIdentityAccess(serviceCallAuthorizer),
                () -> RequestSourceAddress.ofCurrent(currentRequest)
        );
    }

    CognitoService(StorageBackend<String, UserPool> poolStore,
                   StorageBackend<String, UserPoolClient> clientStore,
                   StorageBackend<String, ResourceServer> resourceServerStore,
                   StorageBackend<String, CognitoUser> userStore,
                   StorageBackend<String, CognitoGroup> groupStore,
                   StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
                   String baseUrl,
                   RegionResolver regionResolver,
                   CognitoTriggerInvoker triggers,
                   AcmService acmService) {
        this(poolStore, clientStore, resourceServerStore, userStore, groupStore, revokedTokenStore, baseUrl,
                UNCONFIGURED_CLOUDFRONT_DOMAIN_SUFFIX, regionResolver, triggers, acmService);
    }

    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            String baseUrl,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager) {
        this(poolStore, clientStore, resourceServerStore, domainStore, identityProviderStore, userStore,
                groupStore, revokedTokenStore, baseUrl, UNCONFIGURED_CLOUDFRONT_DOMAIN_SUFFIX, regionResolver,
                triggers, acmService, verificationCodeService, messageDispatcher, certificateManager);
    }

    CognitoService(StorageBackend<String, UserPool> poolStore,
                   StorageBackend<String, UserPoolClient> clientStore,
                   StorageBackend<String, ResourceServer> resourceServerStore,
                   StorageBackend<String, CognitoUser> userStore,
                   StorageBackend<String, CognitoGroup> groupStore,
                   StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
                   String baseUrl,
                   String cloudFrontDomainSuffix,
                   RegionResolver regionResolver,
                   CognitoTriggerInvoker triggers,
                   AcmService acmService) {
        this(poolStore, clientStore, resourceServerStore, new InMemoryStorage<>(),
                new InMemoryStorage<>(), userStore, groupStore, revokedTokenStore, baseUrl,
                cloudFrontDomainSuffix, regionResolver, triggers, acmService, null, null, null);
    }

    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            String baseUrl,
            String cloudFrontDomainSuffix,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager) {
        this(poolStore, clientStore, resourceServerStore, domainStore, identityProviderStore, userStore,
                groupStore, revokedTokenStore, baseUrl, cloudFrontDomainSuffix, regionResolver, triggers,
                acmService, verificationCodeService, messageDispatcher, certificateManager, Clock.systemUTC());
    }

    /**
     * Accepts the {@link Clock} used to time-bound Cognito auth challenge sessions (see
     * {@link CognitoAuthFlowHandler}); every constructor above defaults to {@link Clock#systemUTC()}
     * so existing call sites are unaffected. Enforces AWS's token validity limits, as Floci does by
     * default.
     */
    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            String baseUrl,
            String cloudFrontDomainSuffix,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager,
            Clock clock) {
        this(poolStore, clientStore, resourceServerStore, domainStore, identityProviderStore, userStore,
                groupStore, revokedTokenStore, baseUrl, cloudFrontDomainSuffix, regionResolver, triggers,
                acmService, verificationCodeService, messageDispatcher, certificateManager, clock, true, null);
    }

    /**
     * Full constructor. Production code reaches this through the {@code @Inject} constructor above,
     * with the CDI-managed clock and {@code floci.services.cognito.enforce-token-validity-limits}.
     *
     * @param enforceTokenValidityLimits whether an app client's token validity must be within AWS's
     *                                   limits; see {@link #validateTokenValidityLimits}
     * @param customSenderCodeEncryptor  encrypts the codes handed to custom sender triggers, which
     *                                   stay unavailable without it
     */
    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            String baseUrl,
            String cloudFrontDomainSuffix,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager,
            Clock clock,
            boolean enforceTokenValidityLimits,
            CustomSenderCodeEncryptor customSenderCodeEncryptor) {
        this(poolStore, clientStore, resourceServerStore, domainStore, identityProviderStore, userStore,
                groupStore, revokedTokenStore, new InMemoryStorage<>(), baseUrl, cloudFrontDomainSuffix,
                regionResolver, triggers, acmService, verificationCodeService, messageDispatcher,
                certificateManager, clock, enforceTokenValidityLimits, customSenderCodeEncryptor);
    }

    /** As above, with the store of the sign-in events that {@code AdminListUserAuthEvents} lists. */
    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            StorageBackend<String, CognitoAuthEvent> authEventStore,
            String baseUrl,
            String cloudFrontDomainSuffix,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager,
            Clock clock,
            boolean enforceTokenValidityLimits,
            CustomSenderCodeEncryptor customSenderCodeEncryptor) {
        this(poolStore, clientStore, resourceServerStore, domainStore, identityProviderStore, userStore, groupStore,
                revokedTokenStore, authEventStore, new InMemoryStorage<>(), baseUrl, cloudFrontDomainSuffix,
                regionResolver, triggers, acmService, verificationCodeService, messageDispatcher, certificateManager,
                clock,
                enforceTokenValidityLimits, customSenderCodeEncryptor, null, null, new CognitoSesIdentityAccess(null),
                () -> null);
    }

    /**
     * As above, with what decides whether a caller may have Amazon Cognito use the key of a custom sender trigger and
     * the one a user pool is encrypted at rest with, and whether a user pool may send as Amazon Cognito from the SES
     * identity its email configuration names, and the address a request came from. The constructors above take neither
     * key, check the identity's Region alone, as with IAM enforcement off, and know no address.
     */
    CognitoService(StorageBackend<String, UserPool> poolStore,
            StorageBackend<String, UserPoolClient> clientStore,
            StorageBackend<String, ResourceServer> resourceServerStore,
            StorageBackend<String, UserPoolDomain> domainStore,
            StorageBackend<String, IdentityProvider> identityProviderStore,
            StorageBackend<String, CognitoUser> userStore,
            StorageBackend<String, CognitoGroup> groupStore,
            StorageBackend<String, RevokedTokenInfo> revokedTokenStore,
            StorageBackend<String, CognitoAuthEvent> authEventStore,
            StorageBackend<String, RefreshTokenFamily> refreshTokenFamilyStore,
            String baseUrl,
            String cloudFrontDomainSuffix,
            RegionResolver regionResolver, CognitoTriggerInvoker triggers, AcmService acmService,
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher,
            TlsCertificateManager certificateManager,
            Clock clock,
            boolean enforceTokenValidityLimits,
            CustomSenderCodeEncryptor customSenderCodeEncryptor,
            CognitoCustomSenderKeys customSenderKeys,
            CognitoAtRestKeys atRestKeys,
            CognitoSesIdentityAccess sesIdentityAccess,
            Supplier<String> requestAddress) {
        this.poolStore = poolStore;
        this.authEventStore = authEventStore;
        this.refreshTokenRotation = new CognitoRefreshTokenRotation(refreshTokenFamilyStore, clock);
        this.clock = clock;
        this.clientStore = clientStore;
        this.resourceServerStore = resourceServerStore;
        this.domainStore = domainStore;
        this.identityProviderStore = identityProviderStore;
        this.userStore = userStore;
        this.groupStore = groupStore;
        this.revokedTokenStore = revokedTokenStore;
        this.baseUrl = baseUrl;
        this.cloudFrontDomainSuffix = cloudFrontDomainSuffix;
        this.regionResolver = regionResolver;
        this.acmService = acmService;
        this.verificationCodeService = verificationCodeService;
        this.unknownUsersCodes = VerificationCodeService.ofUnknownUsers(clock);
        this.wrongCodes = new CognitoWrongCodes(clock);
        this.messageDispatcher = messageDispatcher;
        this.customSenderCodeEncryptor = customSenderCodeEncryptor;
        this.customSenderKeys = customSenderKeys;
        this.atRestKeys = atRestKeys;
        this.sesIdentityAccess = sesIdentityAccess;
        this.certificateManager = certificateManager;
        this.enforceTokenValidityLimits = enforceTokenValidityLimits;
        this.authFlowHandler = new CognitoAuthFlowHandler(this, triggers, regionResolver, clock);
        this.webAuthn = new CognitoWebAuthn(clock);
        this.termsDocuments = new CognitoTermsDocuments(this, clock);
        this.uiCustomizations = new CognitoUiCustomizations(this, clock);
        this.riskConfigurations = new CognitoRiskConfigurations(this, messageDispatcher, MAPPER, clock);
        this.requestAddress = requestAddress;
    }

    /**
     * Dates the temporary passwords stored before their date was kept, at the start. Their days count from now on, so
     * that no user is refused at the first start that counts them.
     *
     * @return how many there were
     */
    int dateOlderTemporaryPasswords() {
        long now = clock.instant().getEpochSecond();
        int dated = 0;
        for (AccountAwareStorageBackend.AccountEntry<CognitoUser> entry : AccountAwareStorageBackend
                .entriesOnceInEveryAccount(userStore, regionResolver.getDefaultAccountId(), key -> true)) {
            CognitoUser user = entry.value();
            if (user.getPasswordSetDate() == null && hasTemporaryPassword(user)) {
                user.setPasswordSetDate(now);
                AccountAwareStorageBackend.putInRecordAccount(userStore, entry.accountId(), entry.key(), user);
                dated++;
            }
        }
        return dated;
    }

    // ──────────────────────────── User Pools ────────────────────────────

    /** As {@link #createUserPool(Map, String, Caller)}, for nobody, whom IAM enforcement lets use no KMS key. */
    UserPool createUserPool(Map<String, Object> request, String region) {
        return createUserPool(request, region, null);
    }

    /** Creates a user pool, {@code caller} using the KMS keys of its custom sender triggers and of its data. */
    @SuppressWarnings("unchecked")
    public UserPool createUserPool(Map<String, Object> request, String region, Caller caller) {
        String name = (String) request.get("PoolName");
        Map<String, String> userPoolTags = (Map<String, String>) request.get("UserPoolTags");
        rejectUnknownReservedTags(userPoolTags,"UserPoolTaggingException");
        String id = resolveUserPoolId(region, userPoolTags);
        if (poolStore.get(id).isPresent()) {
            throw new AwsException("ResourceConflictException", "User pool already exists", 400);
        }
        UserPool pool = new UserPool();
        pool.setId(id);
        pool.setName(name);
        pool.setArn(regionResolver.buildArn("cognito-idp", region, CognitoResourceType.USER_POOL.prefix() + id));
        pool.setClientIdOverride(getClientIdOverride(userPoolTags));
        pool.setClientSecretOverride(ReservedTags.extractOverrideCognitoClientSecret(userPoolTags));
        pool.setPolicies(Map.of("PasswordPolicy", DEFAULT_PASSWORD_POLICY));
        populateUserPool(pool, request);
        String senderKey = customSenderKey(pool);
        if (senderKey != null) {
            customSenderKeys.create(caller, senderKey, pool.getArn());
        }
        pool.setAtRestKeyArn(atRestKey("CreateUserPool", request, caller, pool));
        sesIdentityAccess.check(request, pool.getArn());

        ensureSigningKeyId(pool);
        ensureRefreshTokenSecret(pool);
        poolStore.put(id, pool);
        LOG.infov("Created User Pool: {0}", id);
        return pool;
    }

    /**
     * The KMS key of the pool's custom sender triggers, null for a pool without one. Measured (eu-west-1,
     * 2026-10-16): such a trigger needs a KMSKeyID, on CreateUserPool and UpdateUserPool alike.
     */
    private static @Nullable String customSenderKey(UserPool pool) {
        Map<String, Object> config = pool.getLambdaConfig();
        if (config == null || (!config.containsKey("CustomEmailSender") && !config.containsKey("CustomSMSSender"))) {
            return null;
        }
        if (!(config.get("KMSKeyID") instanceof String keyId) || keyId.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "KMSKeyId parameter is required when Custom SMS/Email Lambda trigger is used.", 400);
        }
        return keyId;
    }

    /**
     * The customer managed key {@code request} has the user pool encrypted at rest with, once {@code caller} and Amazon
     * Cognito may use it; null for an AWS owned key. By the API reference a request that names no key's ARN uses one of
     * AWS's.
     */
    private @Nullable String atRestKey(String operation, Map<String, Object> request, Caller caller, UserPool pool) {
        if (!(request.get("KeyConfiguration") instanceof Map<?, ?> configuration)) {
            return null;
        }
        Object type = configuration.get("KeyType");
        if (type != null && !AWS_OWNED_KEY.equals(type) && !CUSTOMER_MANAGED_KEY.equals(type)) {
            throw validationError("Value '" + type + "' at 'keyConfiguration.keyType' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [AWS_OWNED_KEY, CUSTOMER_MANAGED_KEY]");
        }
        if (AWS_OWNED_KEY.equals(type) || !(configuration.get("KmsKeyArn") instanceof String key)) {
            return null;
        }
        if (!AwsArnUtils.isArn(key)) {
            throw validationError("Value '" + key + "' at 'keyConfiguration.kmsKeyArn' failed to satisfy constraint: "
                    + "Member must satisfy regular expression pattern: " + KEY_ARN_PATTERN);
        }
        atRestKeys.requireUsable(operation, caller, key, pool.getArn());
        return key;
    }

    private @Nullable String getClientIdOverride(Map<String, String> userPoolTags) {
        String overrideMode = ReservedTags.extractOverrideCognitoClientId(userPoolTags);
        if (overrideMode != null &&
                (!overrideMode.equals("use-name") && !overrideMode.startsWith("append-to-name:") && !overrideMode.startsWith("prepend-to-name:"))) {
                throw new AwsException("InvalidParameterException", "Invalid override mode for Cognito client ID. Only use-name, append-to-name: and prepend-to-name: are allowed", 400);
        }
        return overrideMode;
    }

    /** As {@link #updateUserPool(Map, String, Caller)}, for nobody, whom IAM enforcement lets use no KMS key. */
    UserPool updateUserPool(Map<String, Object> request, String region) {
        return updateUserPool(request, region, null);
    }

    /** Updates a user pool, {@code caller} using the KMS keys the request gives its custom sender triggers and data. */
    public UserPool updateUserPool(Map<String, Object> request, String region, Caller caller) {
        String id = (String) request.get("UserPoolId");
        synchronized (poolLock(id)) {
            UserPool pool = describeUserPoolRefusingSilently(id);
            UserPool updatedPool = MAPPER.convertValue(pool, UserPool.class);

            populateUserPool(updatedPool, request);
            if (request.containsKey("LambdaConfig")) {
                String senderKey = customSenderKey(updatedPool);
                if (senderKey != null) {
                    customSenderKeys.update(caller, senderKey, updatedPool.getArn());
                }
            }
            if (request.get("KeyConfiguration") != null) {
                updatedPool.setAtRestKeyArn(atRestKey("UpdateUserPool", request, caller, updatedPool));
            }
            if (request.get("PoolName") instanceof String poolName && !poolName.isBlank()) {
                updatedPool.setName(poolName);
            }
            sesIdentityAccess.check(request, updatedPool.getArn());

            updatedPool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            poolStore.put(id, updatedPool);
            LOG.infov("Updated User Pool: {0}", id);
            return updatedPool;
        }
    }

    /**
     * A copy of the settings {@link #updateUserPool} can change, and nothing else (no signing
     * material), for a caller that puts them back with {@link #restoreUserPoolSettings}: the rollback
     * of a CloudFormation update that changed the pool in place.
     */
    public UserPool userPoolSettings(String userPoolId) {
        UserPool settings = new UserPool();
        settings.setId(userPoolId);
        copyUserPoolSettings(describeUserPool(userPoolId), settings);
        return MAPPER.convertValue(settings, UserPool.class);
    }

    /**
     * Puts back the settings {@link #userPoolSettings} copied, including clearing one the update
     * added, which {@link #updateUserPool} cannot do since it only applies what a request names.
     * Everything else on the pool, its users and signing keys among them, stays as it is now.
     */
    public UserPool restoreUserPoolSettings(UserPool settings) {
        synchronized (poolLock(settings.getId())) {
            UserPool pool = describeUserPool(settings.getId());
            UserPool restored = MAPPER.convertValue(pool, UserPool.class);
            copyUserPoolSettings(MAPPER.convertValue(settings, UserPool.class), restored);
            restored.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            poolStore.put(restored.getId(), restored);
            LOG.infov("Restored User Pool settings: {0}", restored.getId());
            return restored;
        }
    }

    /**
     * The name, every field {@code populateUserPool} sets and the MFA factors, which is what an
     * update can change: CloudFormation sets the factors of a pool's EnabledMfas.
     */
    private static void copyUserPoolSettings(UserPool from, UserPool to) {
        to.setName(from.getName());
        to.setPolicies(from.getPolicies());
        to.setDeletionProtection(from.getDeletionProtection());
        to.setLambdaConfig(from.getLambdaConfig());
        to.setSchemaAttributes(from.getSchemaAttributes());
        to.setAutoVerifiedAttributes(from.getAutoVerifiedAttributes());
        to.setAliasAttributes(from.getAliasAttributes());
        to.setUsernameAttributes(from.getUsernameAttributes());
        to.setSmsVerificationMessage(from.getSmsVerificationMessage());
        to.setEmailVerificationMessage(from.getEmailVerificationMessage());
        to.setEmailVerificationSubject(from.getEmailVerificationSubject());
        to.setVerificationMessageTemplate(from.getVerificationMessageTemplate());
        to.setSmsAuthenticationMessage(from.getSmsAuthenticationMessage());
        to.setMfaConfiguration(from.getMfaConfiguration());
        to.setSoftwareTokenMfaEnabled(from.getSoftwareTokenMfaEnabled());
        to.setSmsMfaConfiguration(from.getSmsMfaConfiguration());
        to.setEmailMfaConfiguration(from.getEmailMfaConfiguration());
        to.setDeviceConfiguration(from.getDeviceConfiguration());
        to.setEmailConfiguration(from.getEmailConfiguration());
        to.setSmsConfiguration(from.getSmsConfiguration());
        to.setUserPoolTags(from.getUserPoolTags());
        to.setAdminCreateUserConfig(from.getAdminCreateUserConfig());
        to.setUserPoolAddOns(from.getUserPoolAddOns());
        to.setUsernameConfiguration(from.getUsernameConfiguration());
        to.setAccountRecoverySetting(from.getAccountRecoverySetting());
        to.setUserAttributeUpdateSettings(from.getUserAttributeUpdateSettings());
        to.setUserPoolTier(from.getUserPoolTier());
        to.setAtRestKeyArn(from.getAtRestKeyArn());
    }

    public void addCustomAttributes(String userPoolId, List<Map<String, Object>> customAttributes) {
        synchronized (poolLock(userPoolId)) {
            addCustomAttributesUnderPoolLock(userPoolId, customAttributes);
        }
    }

    private void addCustomAttributesUnderPoolLock(String userPoolId, List<Map<String, Object>> customAttributes) {
        UserPool pool = describeUserPool(userPoolId);
        List<Map<String, Object>> schema = pool.getSchemaAttributes();
        if (schema == null) {
            schema = new ArrayList<>();
        }
        for (Map<String, Object> attr : customAttributes) {
            attr = new HashMap<>(attr);
            String name = (String) attr.get("Name");
            if (name == null || name.isEmpty()) {
                throw new AwsException("InvalidParameterException", "Attribute name is required.", 400);
            }

            // Strip prefix to validate name length and pattern
            String strippedName = CognitoErrors.bareAttributeName(name);

            if (strippedName.isEmpty() || strippedName.length() > 20) {
                throw new AwsException("InvalidParameterException", "Attribute name length must be between 1 and 20 characters.", 400);
            }

            if (!strippedName.matches("[\\p{L}\\p{M}\\p{S}\\p{N}\\p{P}]+")) {
                throw new AwsException("InvalidParameterException", "Attribute name contains invalid characters.", 400);
            }

            attr.put("Name", prefixedAttributeName(name, Boolean.TRUE.equals(attr.get("DeveloperOnlyAttribute"))));

            String finalName = (String) attr.get("Name");
            boolean exists = schema.stream().anyMatch(existing -> finalName.equals(existing.get("Name")));
            if (exists) {
                // AttributeDataType defaults to String when the request leaves it out
                Object dataType = attr.get("AttributeDataType");
                throw CognitoErrors.attributeNameNotUnique(finalName, dataType == null ? "String" : dataType.toString());
            }

            schema.add(attr);
        }
        pool.setSchemaAttributes(schema);
        pool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        poolStore.put(userPoolId, pool);
        LOG.infov("Added custom attributes to User Pool: {0}", userPoolId);
    }

    /**
     * Normalizes and validates a supplied {@code PasswordPolicy}.
     *
     * <p>On live Cognito, when {@code PasswordPolicy} is provided, {@code MinimumLength} must be
     * between 6 and 99. If omitted, live Cognito evaluates it as 0 and rejects the request with
     * {@code InvalidParameterException} ("Value '0' at 'policies.passwordPolicy.minimumLength'
     * failed to satisfy constraint: Member must have value greater than or equal to 6").
     *
     * <p>{@code TemporaryPasswordValidityDays} defaults to 7 (the one default the API reference
     * documents explicitly). {@link #DEFAULT_PASSWORD_POLICY} is stored as it stands, as in a pool created
     * without a policy.
     *
     * <p>RequireUppercase, RequireLowercase, RequireNumbers and RequireSymbols are deliberately
     * left alone: absence means "not required", which {@link CognitoReportedSettings#policies} reports
     * as false.
     *
     * <p>Policies without a {@code PasswordPolicy} keep the pool's own: a new pool has
     * {@link #DEFAULT_PASSWORD_POLICY}, and one stored before pools got it has none.
     */
    @SuppressWarnings("unchecked")
    private void setPolicies(UserPool pool, Map<String, Object> requested) {
        Map<String, Object> policies = requested == null ? Map.of() : requested;
        if (!(policies.get("PasswordPolicy") instanceof Map<?, ?> raw)) {
            Map<String, Object> kept = new HashMap<>(policies);
            kept.remove("PasswordPolicy");
            if (pool.getPolicies() != null && pool.getPolicies().get("PasswordPolicy") instanceof Map<?, ?> own) {
                kept.put("PasswordPolicy", own);
            }
            pool.setPolicies(kept);
            return;
        }
        Map<String, Object> passwordPolicy = new HashMap<>((Map<String, Object>) raw);
        validatePasswordPolicy(passwordPolicy);
        if (!DEFAULT_PASSWORD_POLICY.equals(raw)) {
            passwordPolicy.putIfAbsent("TemporaryPasswordValidityDays", DEFAULT_TEMPORARY_PASSWORD_DAYS);
        }
        Map<String, Object> normalized = new HashMap<>(policies);
        normalized.put("PasswordPolicy", passwordPolicy);
        pool.setPolicies(normalized);
    }

    /**
     * Gives a pool without a {@code SignInPolicy} AWS's default, {@code PASSWORD} alone. DescribeUserPool on
     * AWS reports {@code {"AllowedFirstAuthFactors": ["PASSWORD"]}} for a pool created without one, on any
     * tier. A pool with no sign-in policy already offers only password challenges.
     */
    private static void defaultSignInPolicy(UserPool pool) {
        Map<String, Object> policies = pool.getPolicies() == null ? new HashMap<>() : new HashMap<>(pool.getPolicies());
        if (policies.get("SignInPolicy") instanceof Map<?, ?>) {
            return;
        }
        policies.put("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of("PASSWORD")));
        pool.setPolicies(policies);
    }

    private void validatePasswordPolicy(Map<String, Object> passwordPolicy) {
        Object minLengthVal = passwordPolicy.get("MinimumLength");
        if (minLengthVal == null) {
            throw validationError(
                    "Value '0' at 'policies.passwordPolicy.minimumLength' failed to satisfy constraint: Member must have value greater than or equal to 6");
        }
        BigInteger minLength = policyInteger(passwordPolicy, "MinimumLength", "minimumLength");
        if (minLength.compareTo(BigInteger.valueOf(6)) < 0) {
            throw validationError(
                    "Value '" + minLengthVal + "' at 'policies.passwordPolicy.minimumLength' failed to satisfy constraint: Member must have value greater than or equal to 6");
        }
        if (minLength.compareTo(BigInteger.valueOf(99)) > 0) {
            throw validationError(
                    "Value '" + minLengthVal + "' at 'policies.passwordPolicy.minimumLength' failed to satisfy constraint: Member must have value less than or equal to 99");
        }

        if (passwordPolicy.containsKey("TemporaryPasswordValidityDays")) {
            Object tempDaysVal = passwordPolicy.get("TemporaryPasswordValidityDays");
            if (tempDaysVal != null) {
                BigInteger tempDays = policyInteger(passwordPolicy, "TemporaryPasswordValidityDays",
                        "temporaryPasswordValidityDays");
                if (tempDays.compareTo(BigInteger.ZERO) < 0) {
                    throw validationError(
                            "Value '" + tempDaysVal + "' at 'policies.passwordPolicy.temporaryPasswordValidityDays' failed to satisfy constraint: Member must have value greater than or equal to 0");
                }
                if (tempDays.compareTo(BigInteger.valueOf(365)) > 0) {
                    throw validationError(
                            "Value '" + tempDaysVal + "' at 'policies.passwordPolicy.temporaryPasswordValidityDays' failed to satisfy constraint: Member must have value less than or equal to 365");
                }
            }
        }

        if (passwordPolicy.containsKey("PasswordHistorySize")) {
            Object historySizeVal = passwordPolicy.get("PasswordHistorySize");
            if (historySizeVal != null) {
                BigInteger historySize = policyInteger(passwordPolicy, "PasswordHistorySize", "passwordHistorySize");
                if (historySize.compareTo(BigInteger.ZERO) < 0) {
                    throw validationError(
                            "Value '" + historySizeVal + "' at 'policies.passwordPolicy.passwordHistorySize' failed to satisfy constraint: Member must have value greater than or equal to 0");
                }
                if (historySize.compareTo(BigInteger.valueOf(24)) > 0) {
                    throw validationError(
                            "Value '" + historySizeVal + "' at 'policies.passwordPolicy.passwordHistorySize' failed to satisfy constraint: Member must have value less than or equal to 24");
                }
            }
        }
    }

    private static String prefixedAttributeName(String name, boolean developerOnly) {
        if (name.startsWith("custom:") || name.startsWith("dev:")) {
            return name;
        }
        return (developerOnly ? "dev:custom:" : "custom:") + name;
    }

    private static List<Map<String, Object>> prefixCustomSchemaAttributes(List<Map<String, Object>> schema) {
        if (schema == null) {
            return null;
        }
        List<Map<String, Object>> prefixed = new ArrayList<>(schema.size());
        for (Map<String, Object> attr : schema) {
            String name = attr == null ? null : (String) attr.get("Name");
            if (name == null || name.isBlank() || CognitoStandardAttributes.isStandard(name)) {
                prefixed.add(attr);
                continue;
            }
            Map<String, Object> copy = new HashMap<>(attr);
            copy.put("Name", prefixedAttributeName(name, Boolean.TRUE.equals(attr.get("DeveloperOnlyAttribute"))));
            prefixed.add(copy);
        }
        return prefixed;
    }

    @SuppressWarnings("unchecked")
    private void populateUserPool(UserPool pool, Map<String, Object> request) {
        if (request.containsKey("Policies")) {
            setPolicies(pool, (Map<String, Object>) request.get("Policies"));
        }
        defaultSignInPolicy(pool);
        if (request.containsKey("DeletionProtection")) pool.setDeletionProtection((String) request.get("DeletionProtection"));
        if (request.containsKey("LambdaConfig")) pool.setLambdaConfig((Map<String, Object>) request.get("LambdaConfig"));
        if (request.containsKey("Schema")) pool.setSchemaAttributes(prefixCustomSchemaAttributes((List<Map<String, Object>>) request.get("Schema")));
        if (request.containsKey("AutoVerifiedAttributes")) pool.setAutoVerifiedAttributes((List<String>) request.get("AutoVerifiedAttributes"));
        if (request.containsKey("AliasAttributes")) pool.setAliasAttributes((List<String>) request.get("AliasAttributes"));
        if (request.containsKey("UsernameAttributes")) pool.setUsernameAttributes((List<String>) request.get("UsernameAttributes"));
        if (request.containsKey("SmsVerificationMessage")) pool.setSmsVerificationMessage((String) request.get("SmsVerificationMessage"));
        if (request.containsKey("EmailVerificationMessage")) pool.setEmailVerificationMessage((String) request.get("EmailVerificationMessage"));
        if (request.containsKey("EmailVerificationSubject")) pool.setEmailVerificationSubject((String) request.get("EmailVerificationSubject"));
        if (request.containsKey("VerificationMessageTemplate")) pool.setVerificationMessageTemplate((Map<String, Object>) request.get("VerificationMessageTemplate"));
        if (request.containsKey("SmsAuthenticationMessage")) pool.setSmsAuthenticationMessage((String) request.get("SmsAuthenticationMessage"));
        if (request.containsKey("MfaConfiguration")) pool.setMfaConfiguration((String) request.get("MfaConfiguration"));
        if (request.containsKey("DeviceConfiguration")) pool.setDeviceConfiguration((Map<String, Object>) request.get("DeviceConfiguration"));
        if (request.containsKey("EmailConfiguration")) pool.setEmailConfiguration((Map<String, Object>) request.get("EmailConfiguration"));
        if (request.containsKey("SmsConfiguration")) pool.setSmsConfiguration((Map<String, Object>) request.get("SmsConfiguration"));
        if (request.containsKey("UserPoolTags")) pool.setUserPoolTags(ReservedTags.stripReservedTags((Map<String, String>) request.get("UserPoolTags")));
        if (request.containsKey("AdminCreateUserConfig")) pool.setAdminCreateUserConfig((Map<String, Object>) request.get("AdminCreateUserConfig"));
        if (request.containsKey("UserPoolAddOns")) pool.setUserPoolAddOns((Map<String, Object>) request.get("UserPoolAddOns"));
        if (request.containsKey("UsernameConfiguration")) pool.setUsernameConfiguration((Map<String, Object>) request.get("UsernameConfiguration"));
        if (request.containsKey("AccountRecoverySetting")) {
            pool.setAccountRecoverySetting((Map<String, Object>) request.get("AccountRecoverySetting"));
            validateAccountRecoverySetting(pool);
        }
        if (request.containsKey("UserAttributeUpdateSettings")) {
            pool.setUserAttributeUpdateSettings(validateUserAttributeUpdateSettings(
                    (Map<String, Object>) request.get("UserAttributeUpdateSettings")));
        }
        if (request.containsKey("UserPoolTier")) pool.setUserPoolTier((String) request.get("UserPoolTier"));
        refuseOneTimePasswordsWithRequiredMfa(pool, pool.getMfaConfiguration());
    }

    /**
     * "You can't set MFA to required in user pools that support one-time passwords. You can't add EMAIL_OTP or
     * SMS_OTP to AllowedFirstAuthFactors when MFA is required in your user pool." The developer guide gives no
     * error for it, so the message is Floci's.
     */
    private static void refuseOneTimePasswordsWithRequiredMfa(UserPool pool, String mfaConfiguration) {
        if ("ON".equals(mfaConfiguration) && CognitoAuthFlowHandler.signInPolicyHasOneTimePassword(pool)) {
            throw new AwsException("InvalidParameterException", "MFA can't be required in a user pool whose "
                    + "AllowedFirstAuthFactors has EMAIL_OTP or SMS_OTP.", 400);
        }
    }

    private void validateAccountRecoverySetting(UserPool pool) {
        List<String> mechanisms = accountRecoveryMechanisms(pool);
        if (mechanisms.contains("admin_only") && mechanisms.stream().anyMatch(name -> !"admin_only".equals(name))) {
            throw new AwsException("InvalidParameterException",
                    "Invalid account recovery setting parameter. "
                            + "Account Recovery Setting cannot use admin_only setting with any other recovery mechanisms.",
                    400);
        }
    }

    private Map<String, Object> validateUserAttributeUpdateSettings(Map<String, Object> settings) {
        if (settings == null || settings.isEmpty()) {
            return new HashMap<>();
        }

        Object rawAttributes = settings.get("AttributesRequireVerificationBeforeUpdate");
        if (!(rawAttributes instanceof List<?> attributes)) {
            throw new AwsException("InvalidParameterException",
                    "AttributesRequireVerificationBeforeUpdate must be a list", 400);
        }

        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (Object attribute : attributes) {
            String name = String.valueOf(attribute);
            if (!"email".equals(name) && !"phone_number".equals(name)) {
                throw new AwsException("InvalidParameterException",
                        "AttributesRequireVerificationBeforeUpdate only supports email and phone_number", 400);
            }
            normalized.add(name);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("AttributesRequireVerificationBeforeUpdate", new ArrayList<>(normalized));
        return result;
    }

    /** {@link #describeUserPool} for the operations whose refusal of a missing pool carries no message. */
    private UserPool describeUserPoolRefusingSilently(String id) {
        if (poolStore.get(id).isEmpty()) {
            throw CognitoErrors.userPoolNotFoundWithoutMessage();
        }
        return describeUserPool(id);
    }

    public UserPool describeUserPool(String id) {
        UserPool pool = poolStore.get(id)
                .orElseThrow(() -> userPoolNotFound(id));
        boolean generatedKeyId = ensureSigningKeyId(pool);
        boolean generatedSecret = ensureRefreshTokenSecret(pool);
        if (generatedKeyId || generatedSecret) {
            poolStore.put(id, pool);
        }
        return pool;
    }

    public UserPool setUserPoolMfaConfig(String id, String mfaConfiguration,
                                         Boolean softwareTokenMfaEnabled,
                                         boolean otherFactorConfigured) {
        return setUserPoolMfaConfig(id, mfaConfiguration, softwareTokenMfaEnabled, otherFactorConfigured, null);
    }

    /**
     * @param otherFactorConfigured whether to configure SMS MFA with an empty SmsMfaConfiguration
     * @param webAuthnConfiguration the request's WebAuthnConfiguration, or null to keep the stored one
     */
    public UserPool setUserPoolMfaConfig(String id, String mfaConfiguration,
                                         Boolean softwareTokenMfaEnabled,
                                         boolean otherFactorConfigured,
                                         WebAuthnConfiguration webAuthnConfiguration) {
        return setUserPoolMfaConfig(id, mfaConfiguration, softwareTokenMfaEnabled,
                otherFactorConfigured ? Map.of() : null, null, webAuthnConfiguration);
    }

    /**
     * SetUserPoolMfaConfig. Stores the MFA mode, the software-token setting, the SMS and email MFA
     * configurations and the passkey ({@code WebAuthnConfiguration}) settings, which is what
     * GetUserPoolMfaConfig reports back and what the Terraform provider reads to detect drift on
     * mfa_configuration / software_token_mfa_configuration / web_authn_configuration.
     *
     * <p>SMS and email MFA configurations turn those factors on for the pool: Floci delivers their
     * codes through SNS and SES.
     *
     * @param smsMfaConfiguration the request's SmsMfaConfiguration, or null when absent; its
     *     SmsAuthenticationMessage and SmsConfiguration also become the pool's, as on AWS
     * @param emailMfaConfiguration the request's EmailMfaConfiguration, or null when absent
     * @param webAuthnConfiguration the request's WebAuthnConfiguration, or null to keep the stored one.
     *     Unlike the SMS and email configurations it does not count towards the factor rules below,
     *     measured against the live service, which accepts it alongside OFF and does not accept it
     *     as the sole factor for ON or OPTIONAL.
     */
    public UserPool setUserPoolMfaConfig(String id, String mfaConfiguration,
                                         Boolean softwareTokenMfaEnabled,
                                         Map<String, Object> smsMfaConfiguration,
                                         Map<String, Object> emailMfaConfiguration,
                                         WebAuthnConfiguration webAuthnConfiguration) {
        synchronized (poolLock(id)) {
            UserPool pool = describeUserPool(id);
            applyMfaConfig(pool, mfaConfiguration, softwareTokenMfaEnabled, smsMfaConfiguration,
                    emailMfaConfiguration, webAuthnConfiguration, false);
            poolStore.put(id, pool);
            return pool;
        }
    }

    /**
     * SetUserPoolMfaConfig where a factor that is not given is turned off instead of kept, which is
     * how CloudFormation applies a user pool's EnabledMfas. The settings are built on a copy and
     * stored in one write, so a concurrent sign-in never reads the pool between its old and new
     * MFA settings, and under the pool lock, so a concurrent tag or update is kept.
     * SMS is the exception: once enabled, only MfaConfiguration OFF turns it off, as the
     * AWS::Cognito::UserPool reference documents, so an SMS setting that is not given is kept,
     * with the pool's current message and SMS configuration rather than the ones it was enabled
     * with, since an update may have just changed them.
     */
    public UserPool replaceUserPoolMfaConfig(String id, String mfaConfiguration,
                                             Boolean softwareTokenMfaEnabled,
                                             Map<String, Object> smsMfaConfiguration,
                                             Map<String, Object> emailMfaConfiguration) {
        synchronized (poolLock(id)) {
            UserPool pool = MAPPER.convertValue(describeUserPool(id), UserPool.class);
            if (smsMfaConfiguration == null && mfaConfiguration != null && !"OFF".equals(mfaConfiguration)
                    && pool.getSmsMfaConfiguration() != null) {
                smsMfaConfiguration = new LinkedHashMap<>(pool.getSmsMfaConfiguration());
                if (pool.getSmsAuthenticationMessage() != null) {
                    smsMfaConfiguration.put("SmsAuthenticationMessage", pool.getSmsAuthenticationMessage());
                }
                if (pool.getSmsConfiguration() != null) {
                    smsMfaConfiguration.put("SmsConfiguration", pool.getSmsConfiguration());
                }
            }
            applyMfaConfig(pool, mfaConfiguration, softwareTokenMfaEnabled, smsMfaConfiguration,
                    emailMfaConfiguration, null, true);
            poolStore.put(id, pool);
            return pool;
        }
    }

    private void applyMfaConfig(UserPool pool, String mfaConfiguration,
                                Boolean softwareTokenMfaEnabled,
                                Map<String, Object> smsMfaConfiguration,
                                Map<String, Object> emailMfaConfiguration,
                                WebAuthnConfiguration webAuthnConfiguration,
                                boolean replaceFactors) {
        boolean otherFactorConfigured = smsMfaConfiguration != null || emailMfaConfiguration != null;
        if (webAuthnConfiguration != null) {
            validateWebAuthnConfiguration(webAuthnConfiguration);
        }
        // An absent MfaConfiguration means OFF, not "leave the current mode alone":
        // measured against the live service, which resets a pool that was OPTIONAL back
        // to OFF when the member is omitted.
        String mode = mfaConfiguration != null ? mfaConfiguration : "OFF";
        if (!List.of("OPTIONAL", "OFF", "ON").contains(mode)) {
            throw validationError(
                    "Value '" + mode
                            + "' at 'mfaConfiguration' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [OPTIONAL, OFF, ON]");
        }
        // Presence, not value: the live service rejects OFF alongside
        // SoftwareTokenMfaConfiguration{Enabled:false} just as it does Enabled:true, and
        // conversely accepts ON alongside Enabled:false, so the member being there is what
        // counts, despite the "must be enabled" wording of the second message.
        boolean anyFactorConfigured = softwareTokenMfaEnabled != null || otherFactorConfigured;
        if ("OFF".equals(mode) && anyFactorConfigured) {
            throw new AwsException("InvalidParameterException",
                    "Invalid MFA configuration given, can't turn off MFA and configure an "
                            + "MFA together.", 400);
        }
        if (!"OFF".equals(mode) && !anyFactorConfigured) {
            throw new AwsException("InvalidParameterException",
                    "Invalid MFA Configuration given. SMS MFA, Email MFA, or Software Token "
                            + "MFA must be enabled.", 400);
        }
        refuseOneTimePasswordsWithRequiredMfa(pool, mode);
        pool.setMfaConfiguration(mode);
        if ("OFF".equals(mode)) {
            // Turning MFA off drops the factor configuration with it: the live service
            // answers OFF alone afterwards, with no SoftwareTokenMfaConfiguration member.
            pool.setSoftwareTokenMfaEnabled(null);
            pool.setSmsMfaConfiguration(null);
            pool.setEmailMfaConfiguration(null);
        } else {
            if (softwareTokenMfaEnabled != null || replaceFactors) {
                pool.setSoftwareTokenMfaEnabled(softwareTokenMfaEnabled);
            }
            if (smsMfaConfiguration == null && replaceFactors) {
                pool.setSmsMfaConfiguration(null);
            }
            if (smsMfaConfiguration != null) {
                pool.setSmsMfaConfiguration(new LinkedHashMap<>(smsMfaConfiguration));
                if (smsMfaConfiguration.get("SmsAuthenticationMessage") instanceof String message) {
                    pool.setSmsAuthenticationMessage(message);
                }
                if (smsMfaConfiguration.get("SmsConfiguration") instanceof Map<?, ?> smsConfiguration) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    smsConfiguration.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    pool.setSmsConfiguration(copy);
                }
            }
            if (emailMfaConfiguration != null || replaceFactors) {
                pool.setEmailMfaConfiguration(emailMfaConfiguration != null
                        ? new LinkedHashMap<>(emailMfaConfiguration) : null);
            }
        }
        if (webAuthnConfiguration != null) {
            pool.setWebAuthnConfiguration(webAuthnConfiguration);
        }
    }

    private static void validateWebAuthnConfiguration(WebAuthnConfiguration configuration) {
        String relyingPartyId = configuration.getRelyingPartyId();
        if (relyingPartyId != null && (relyingPartyId.isEmpty() || relyingPartyId.length() > 127)) {
            throw validationError(
                    "Value at 'webAuthnConfiguration.relyingPartyId' failed to "
                            + "satisfy constraint: Member must have length between 1 and 127");
        }
        String userVerification = configuration.getUserVerification();
        if (userVerification != null && !List.of("required", "preferred").contains(userVerification)) {
            throw validationError(
                    "Value '" + userVerification + "' at "
                            + "'webAuthnConfiguration.userVerification' failed to satisfy constraint: Member must "
                            + "satisfy enum value set: [required, preferred]");
        }
        String factorConfiguration = configuration.getFactorConfiguration();
        if (factorConfiguration != null
                && !List.of("SINGLE_FACTOR", "MULTI_FACTOR_WITH_USER_VERIFICATION").contains(factorConfiguration)) {
            throw validationError(
                    "Value '" + factorConfiguration + "' at "
                            + "'webAuthnConfiguration.factorConfiguration' failed to satisfy constraint: Member "
                            + "must satisfy enum value set: [SINGLE_FACTOR, MULTI_FACTOR_WITH_USER_VERIFICATION]");
        }
    }

    public List<UserPool> listUserPools() {
        String region = regionResolver.getRegion();
        return poolStore.scan(k -> true).stream()
                .filter(pool -> {
                    String poolRegion = poolRegion(pool);
                    return poolRegion == null || poolRegion.equals(region);
                })
                .toList();
    }

    /**
     * One ListUserPools page, ordered by pool id. {@code MaxResults} is required here, unlike the other
     * lists. The token is scoped to the account and region it was listed in.
     */
    public PaginatedResult<UserPool> listUserPools(Integer maxResults, String nextToken) {
        int pageSize = pageSize("maxResults", maxResults, true, 1, MAX_QUERY_LIMIT, "nextToken", nextToken);
        return Pagination.paginate(listUserPools(), UserPool::getId, pageSize, nextToken,
                "ListUserPools:" + regionResolver.getAccountId() + ":" + regionResolver.getRegion(),
                invalid -> new AwsException("InvalidParameterException", "Invalid pagination token given.", 400));
    }

    /**
     * Refuses a pool from another region as not found, as AWS does: a pool lives in the region its
     * id names. A pool whose region cannot be told stays reachable, as {@link #listUserPools} lists it.
     */
    public void requireUserPoolInRegion(String userPoolId, String region) {
        poolStore.get(userPoolId).ifPresent(pool -> {
            String poolRegion = poolRegion(pool);
            if (poolRegion != null && !poolRegion.equals(region)) {
                throw userPoolNotFound(userPoolId);
            }
        });
    }

    /** {@link #requireUserPoolInRegion} for an operation that names the pool by its ARN, as tagging does. */
    public void requireUserPoolArnInRegion(String resourceArn, String region) {
        requireUserPoolInRegion(extractUserPoolIdFromArn(resourceArn), region);
    }

    /** Pools are stored by id for every region; the region comes from the pool ARN, else the id prefix. */
    private static String poolRegion(UserPool pool) {
        if (pool.getArn() != null && AwsArnUtils.isArn(pool.getArn())) {
            return AwsArnUtils.parse(pool.getArn()).region();
        }
        String id = pool.getId();
        int underscore = id == null ? -1 : id.indexOf('_');
        return underscore > 0 ? id.substring(0, underscore) : null;
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (UserPool pool : poolStore.scan(k -> true)) {
            String arn = pool.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "cognito-idp:userpool", "cognito-idp",
                    parsed.region(), parsed.accountId(),
                    pool.getCreationDate() > 0 ? Instant.ofEpochSecond(pool.getCreationDate()) : Instant.now(),
                    pool.getUserPoolTags() != null ? pool.getUserPoolTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("cognito-idp:userpool", "cognito-idp", true));
    }

    /** The ARN must name the pool itself: the same id under another region or account is another pool. */
    private UserPool describeUserPoolByArn(String resourceArn) {
        String poolId = extractUserPoolIdFromArn(resourceArn);
        UserPool pool = describeUserPool(poolId);
        if (pool.getArn() != null && !pool.getArn().equals(resourceArn)) {
            throw userPoolNotFound(poolId);
        }
        return pool;
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Tags are required", 400);
        }
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        synchronized (poolLock(extractUserPoolIdFromArn(resourceArn))) {
            UserPool pool = describeUserPoolByArn(resourceArn);
            pool.setUserPoolTags(mergeUserPoolTags(pool.getUserPoolTags(), tags));
            pool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            poolStore.put(pool.getId(), pool);
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("InvalidParameterException", "TagKeys are required", 400);
        }
        synchronized (poolLock(extractUserPoolIdFromArn(resourceArn))) {
            UserPool pool = describeUserPoolByArn(resourceArn);
            pool.setUserPoolTags(removeUserPoolTags(pool.getUserPoolTags(), tagKeys));
            pool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            poolStore.put(pool.getId(), pool);
        }
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        UserPool pool = describeUserPoolByArn(resourceArn);
        return new HashMap<>(pool.getUserPoolTags() != null ? pool.getUserPoolTags() : Map.of());
    }

    @Override
    public String namespace() {
        return "cognito-idp";
    }

    /** A request names a user pool by the id Cognito minted, which its ARN ends in, so there is nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the user pool whose ARN is {@code arn}, in the request's account, where the handlers read: an ARN of
     * another account names none. Read in place under the pool's id, a pool stored before storage was account-aware
     * included, and matched on the whole ARN, or on the id for a pool stored before pools recorded their ARN, as
     * {@link #describeUserPoolByArn} matches it. Tag calls store a new map under the pool's lock, so the read is of
     * one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cognito-idp")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId()) || !parsed.resource().startsWith(CognitoResourceType.USER_POOL.prefix())) {
            return Map.of();
        }
        Map<String, String> tags = AccountAwareStorageBackend.readInAccount(poolStore, parsed.accountId(),
                        parsed.resource().substring(CognitoResourceType.USER_POOL.prefix().length()))
                .filter(pool -> pool.getArn() == null || arn.equals(pool.getArn()))
                .map(UserPool::getUserPoolTags)
                .orElse(Map.of());
        return new LinkedHashMap<>(tags);
    }

    private static String extractUserPoolIdFromArn(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidParameterException", "ResourceArn is required", 400);
        }
        // arn:aws:cognito-idp:<region>:<account>:userpool/<pool-id>
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Invalid resource ARN: " + resourceArn, 400);
        }
        if (!"cognito-idp".equals(arn.service())) {
            throw new AwsException("InvalidParameterException", "Invalid resource ARN: " + resourceArn, 400);
        }
        String resource = arn.resource();
        if (!resource.startsWith(CognitoResourceType.USER_POOL.prefix())) {
            throw new AwsException("InvalidParameterException", "Invalid resource ARN: " + resourceArn, 400);
        }
        String poolId = resource.substring(CognitoResourceType.USER_POOL.prefix().length());
        if (poolId.isBlank()) {
            throw new AwsException("InvalidParameterException", "Invalid resource ARN: " + resourceArn, 400);
        }
        return poolId;
    }

    public boolean userPoolExists(String userPoolId) {
        return poolStore.get(userPoolId).isPresent();
    }

    public boolean hasDomain(String userPoolId) {
        return !domainsOf(userPoolId).isEmpty();
    }

    public void deleteUserPool(String id) {
        // Deletion protection is the pool's own guard against this call: with it ACTIVE, AWS
        // refuses until an UpdateUserPool switches it to INACTIVE (developer guide, "User pool
        // deletion protection"), and a CloudFormation delete of the pool reports DELETE_FAILED.
        String deletionProtection = poolStore.get(id).map(UserPool::getDeletionProtection).orElse(null);
        if ("ACTIVE".equalsIgnoreCase(deletionProtection)) {
            throw new AwsException("InvalidParameterException",
                    "The user pool cannot be deleted because deletion protection is activated. "
                            + "Deletion protection must be inactivated first.", 400);
        }
        // AWS refuses to delete a pool that still has a hosted UI / custom domain; the
        // DeleteUserPool API reference documents this exact InvalidParameterException.
        if (!domainsOf(id).isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "User pool cannot be deleted. It has a domain configured that should be deleted first.", 400);
        }
        // github.com/floci-io/floci/issues/2864: every record the pool owns goes with it. On AWS
        // a pool id is never reused, so the question does not arise; here floci:override-id makes
        // ids caller-chosen and therefore reusable, and anything left behind is inherited by the
        // next pool pinned to the same id. Orphaned users keep their password hashes and orphaned
        // clients keep their secrets.
        String prefix = id + "::";
        groupStore.scan(k -> k.startsWith(prefix))
                .forEach(g -> groupStore.delete(groupKey(id, g.getGroupName())));
        userStore.scan(k -> k.startsWith(prefix))
                .forEach(u -> {
                    synchronized (userLock(id, u.getUsername())) {
                        userStore.delete(userKey(id, u.getUsername()));
                    }
                });
        deleteAuthEventsOfPool(id);
        resourceServerStore.scan(k -> k.startsWith(prefix))
                .forEach(r -> resourceServerStore.delete(resourceServerKey(id, r.getIdentifier())));
        // Revoked tokens are keyed revoked:{poolId}:{jti}, and a jti may itself contain a colon
        // (global revocations use global:{username}), so the prefix cannot be bounded by the
        // separator alone. Pool ids are caller-chosen and may also contain a colon, which would
        // let this prefix match a live pool whose id extends this one and reinstate its revoked
        // tokens. The record's own userPoolId settles ownership. Keys are collected before
        // deleting so the backing key set is not modified while it is being iterated.
        String revokedPrefix = "revoked:" + id + ":";
        revokedTokenStore.keys().stream()
                .filter(k -> k.startsWith(revokedPrefix))
                .filter(k -> revokedTokenStore.get(k)
                        .map(t -> id.equals(t.getUserPoolId()))
                        .orElse(false))
                .toList()
                .forEach(revokedTokenStore::delete);
        refreshTokenRotation.deletePool(id);
        if (verificationCodeService != null) {
            verificationCodeService.invalidateForPool(id);
        }
        unknownUsersCodes.invalidateForPool(id);
        // Same lock as the provider mutations: a create or update that interleaves with
        // this cascade would otherwise reinstate a provider for a pool that is going away.
        // The pool lock as well: a first use generating the pool's signing key pair writes the stored
        // pool back under it, and must not reinstate a pool deleted while the key pair was made. A new
        // client is stored under it, so that none comes after these.
        synchronized (poolLock(id)) {
            // Clients are keyed by client id alone, so they are found by their userPoolId field.
            listUserPoolClients(id).forEach(c -> clientStore.delete(c.getClientId()));
            synchronized (identityProviderLock) {
                identityProviderStore.scan(k -> k.startsWith(prefix))
                        .forEach(p -> identityProviderStore.delete(identityProviderKey(id, p.getProviderName())));
                // Clients are keyed by client id alone, so they are found by their userPoolId field.
                listUserPoolClients(id).forEach(c -> clientStore.delete(c.getClientId()));
                poolStore.delete(id);
            }
        }
    }

    // ──────────────────────────── User Pool Clients ────────────────────────────

    public UserPoolClient createUserPoolClient(String userPoolId, String clientName, boolean generateSecret,
                                               boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows,
                                               List<String> allowedOAuthScopes) {
        return createUserPoolClient(userPoolId, clientName, generateSecret,
                allowedOAuthFlowsUserPoolClient, allowedOAuthFlows, allowedOAuthScopes, null,
                List.of(), null, List.of(), null, null, List.of(), null, List.of(), null, null,
                null, List.of(), null, null);
    }

    public UserPoolClient createUserPoolClient(String userPoolId, String clientName,
                                               boolean generateSecret, boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows, List<String> allowedOAuthScopes,
                                               Map<String, Object> analyticsConfiguration, List<String> callbackURLs,
                                               String defaultRedirectURI, List<String> explicitAuthFlows, Integer accessTokenValidity,
                                               Integer idTokenValidity, List<String> logoutURLs, String preventUserExistenceErrors,
                                               List<String> readAttributes, Integer refreshTokenValidity,
                                               List<String> supportedIdentityProviders, Map<String, String> tokenValidityUnits,
                                               List<String> writeAttributes, Map<String, Object> refreshTokenRotation,
                                               Boolean enableTokenRevocation) {
        return createUserPoolClient(userPoolId, clientName, generateSecret, allowedOAuthFlowsUserPoolClient,
                allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs,
                defaultRedirectURI, explicitAuthFlows, accessTokenValidity, idTokenValidity,
                logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                supportedIdentityProviders, tokenValidityUnits, writeAttributes, refreshTokenRotation,
                enableTokenRevocation, null, null);
    }

    public UserPoolClient createUserPoolClient(String userPoolId, String clientName,
                                               boolean generateSecret, boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows, List<String> allowedOAuthScopes,
                                               Map<String, Object> analyticsConfiguration, List<String> callbackURLs,
                                               String defaultRedirectURI, List<String> explicitAuthFlows, Integer accessTokenValidity,
                                               Integer idTokenValidity, List<String> logoutURLs, String preventUserExistenceErrors,
                                               List<String> readAttributes, Integer refreshTokenValidity,
                                               List<String> supportedIdentityProviders, Map<String, String> tokenValidityUnits,
                                               List<String> writeAttributes, Map<String, Object> refreshTokenRotation,
                                               Boolean enableTokenRevocation, Integer authSessionValidity,
                                               Boolean enablePropagateAdditionalUserContextData) {

        validateAuthSessionValidity(authSessionValidity);
        UserPool userPool = describeUserPoolRefusingSilently(userPoolId);
        requireSecretToPropagateContext(enablePropagateAdditionalUserContextData, generateSecret);
        requireKnownClientAttributes(userPool, readAttributes, writeAttributes, null, "creating");
        String clientId = clientIdFor(userPool, clientName);
        UserPoolClient client = requestedClientSettings(clientName, allowedOAuthFlowsUserPoolClient,
                allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs, defaultRedirectURI,
                explicitAuthFlows, accessTokenValidity, idTokenValidity, logoutURLs, preventUserExistenceErrors,
                readAttributes, refreshTokenValidity, supportedIdentityProviders, tokenValidityUnits,
                writeAttributes, refreshTokenRotation, enableTokenRevocation, authSessionValidity,
                enablePropagateAdditionalUserContextData, false);
        if (client.getSupportedIdentityProviders().isEmpty()) {
            client.setSupportedIdentityProviders(List.of("COGNITO"));
        }
        requireExistingScopes(userPoolId, client.getAllowedOAuthScopes(), List.of());
        client.setClientId(clientId);
        client.setUserPoolId(userPoolId);
        client.setGenerateSecret(generateSecret);
        if (generateSecret) {
            String clientSecret = generateSecretValue();
            if (userPool.getClientSecretOverride() != null) {
                clientSecret = userPool.getClientSecretOverride();
                if (clientSecret.isEmpty()) {
                    throw new AwsException("InvalidParameterException", "Client secret override cannot be empty", 400);
                }
            }
            client.setClientSecret(clientSecret);

            long epochMillis = System.currentTimeMillis();
            UserPoolClientSecret userPoolClientSecret = new UserPoolClientSecret(
                    clientId + "--" + epochMillis,
                    epochMillis / 1000,
                    clientSecret
            );

            client.getUserPoolClientSecrets().add(userPoolClientSecret);
        }
        synchronized (poolLock(userPoolId)) {
            // Deleted meanwhile, the pool would leave this client to the next one of its id.
            describeUserPoolRefusingSilently(userPoolId);
            requireExistingProviders(userPoolId, client.getSupportedIdentityProviders(), List.of());
            clientStore.put(clientId, client);
        }
        LOG.infov("Created User Pool Client: {0} for pool {1}", clientId, userPoolId);
        return client;
    }

    /** The client in this pool, a miss naming the id: for the operations that reach a client on the way to something else. */
    public UserPoolClient describeUserPoolClient(String userPoolId, String clientId) {
        return userPoolClient(userPoolId, clientId, () -> CognitoErrors.userPoolClientNotFound(clientId));
    }

    /** Whether the pool exists and has the client, or with a null {@code clientId} whether it exists. */
    public boolean hasUserPoolClient(String userPoolId, String clientId) {
        return poolStore.get(userPoolId).isPresent() && (clientId == null || clientStore.get(clientId)
                .filter(client -> userPoolId.equals(client.getUserPoolId())).isPresent());
    }

    /** The client in this pool, a miss not naming the id: DescribeUserPoolClient and UpdateUserPoolClient's own wording. */
    public UserPoolClient addressedUserPoolClient(String userPoolId, String clientId) {
        return userPoolClient(userPoolId, clientId, CognitoErrors::userPoolClientDoesNotExist);
    }

    private UserPoolClient userPoolClient(String userPoolId, String clientId,
                                          Supplier<AwsException> missing) {
        describeUserPool(userPoolId);
        clientStore.get(clientId).orElseThrow(missing);
        return clientInPool(userPoolId, clientId);
    }

    private UserPoolClient clientInPool(String userPoolId, String clientId) {
        UserPoolClient client = describeUserPoolClient(clientId);
        if (!client.getUserPoolId().equals(userPoolId)) {
            throw CognitoErrors.userPoolClientNotInPool(clientId, userPoolId);
        }
        return client;
    }

    /**
     * The id a client created now with this name in this pool would get: derived from the name when
     * the pool carries the {@code floci:override-cognito-client-id} tag, otherwise null because it
     * would be random. Lets a caller that must not overwrite an existing client check first.
     */
    public String deterministicClientIdFor(String userPoolId, String clientName) {
        UserPool userPool = describeUserPool(userPoolId);
        return userPool.getClientIdOverride() == null ? null : clientIdFor(userPool, clientName);
    }

    private static String clientIdFor(UserPool userPool, String clientName) {
        String override = userPool.getClientIdOverride();
        if (override != null) {
            if (override.equalsIgnoreCase("use-name")) {
                return clientName;
            } else if (override.startsWith("append-to-name:")) {
                return clientName + override.substring(15);
            } else if (override.startsWith("prepend-to-name:")) {
                return override.substring(16) + clientName;
            }
        }
        return UUID.randomUUID().toString().replace("-", "").substring(0, 26);
    }

    /** By id alone, for callers that hold only the client id, such as a CloudFormation stack resource. */
    public UserPoolClient describeUserPoolClient(String clientId) {
        return clientStore.get(clientId)
                .orElseThrow(() -> CognitoErrors.userPoolClientNotFound(clientId));
    }

    /**
     * Refuses an API request about {@code username} that does not carry the hash its app client's secret makes of it,
     * and one with a hash for a client that has no secret. AWS decides this before it looks at the user or a code.
     */
    void requireSecretHash(String clientId, String username, String secretHash) {
        ClientSecrets.requireHash(describeUserPoolClient(clientId), secretHash, username);
    }

    /** Refuses an API request without a secret of its app client, unless the client has none. */
    void requireClientSecret(String clientId, String clientSecret) {
        UserPoolClient client = describeUserPoolClient(clientId);
        if (ClientSecrets.has(client) && !ClientSecrets.matches(client, clientSecret)) {
            throw new AwsException("NotAuthorizedException", "Invalid client or secret", 400);
        }
    }

    /**
     * The name the secret hash of a token refresh is made of: the username in the user's tokens, or the {@code sub} in
     * a pool whose users sign in with an email address or phone number. A user of an identity provider has both, and
     * they differ.
     */
    String refreshHashName(UserPool pool, String username) {
        return usesAliasUsernames(pool)
                ? findUser(pool, username).map(CognitoService::subjectOf).orElse(username)
                : username;
    }

    public List<UserPoolClient> listUserPoolClients(String userPoolId) {
        describeUserPool(userPoolId);
        return clientStore.scan(k -> clientStore.get(k).map(c -> c.getUserPoolId().equals(userPoolId)).orElse(false));
    }

    /** One ListUserPoolClients page, ordered by client id. */
    public PaginatedResult<UserPoolClient> listUserPoolClients(String userPoolId, Integer maxResults,
                                                               String nextToken) {
        // The model's least is 1, and AWS takes 0.
        int pageSize = pageSize(maxResults, 0, MAX_QUERY_LIMIT, nextToken);
        return Pagination.paginate(listUserPoolClients(userPoolId), UserPoolClient::getClientId, pageSize,
                nextToken, poolPageScope("ListUserPoolClients", userPoolId), CognitoService::invalidNextToken);
    }

    public void deleteUserPoolClient(String clientId) {
        deleteUserPoolClient(describeUserPoolClient(clientId).getUserPoolId(), clientId);
    }

    /** Under the pool lock, as the other delete, so that a change which has read the client cannot store it again. */
    public void deleteUserPoolClient(String userPoolId, String clientId) {
        synchronized (poolLock(userPoolId)) {
            describeUserPoolClient(userPoolId, clientId);
            clientStore.delete(clientId);
        }
    }

    /**
     * Applies {@code change} to a copy of the client and stores it, under the pool's lock. A change that throws
     * stores nothing. Returns what the change returns.
     */
    <T> T changeUserPoolClient(String userPoolId, String clientId, Function<UserPoolClient, T> change) {
        synchronized (poolLock(userPoolId)) {
            UserPoolClient client = copyOf(describeUserPoolClient(userPoolId, clientId));
            T changed = change.apply(client);
            clientStore.put(clientId, client);
            return changed;
        }
    }

    /** As {@link #changeUserPoolClient}, for the user pool itself. */
    <T> T changeUserPool(String userPoolId, Function<UserPool, T> change) {
        synchronized (poolLock(userPoolId)) {
            UserPool pool = MAPPER.convertValue(describeUserPool(userPoolId), UserPool.class);
            T changed = change.apply(pool);
            poolStore.put(userPoolId, pool);
            return changed;
        }
    }

    public UserPoolClient updateUserPoolClient(String userPoolId, String clientId, String clientName,
                                               Boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows,
                                               List<String> allowedOAuthScopes) {
        return updateUserPoolClient(
                userPoolId,
                clientId,
                clientName,
                allowedOAuthFlowsUserPoolClient,
                allowedOAuthFlows,
                allowedOAuthScopes,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    public UserPoolClient updateUserPoolClient(String userPoolId, String clientId, String clientName,
                                               Boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows,
                                               List<String> allowedOAuthScopes,
                                               Map<String, Object> analyticsConfiguration,
                                               List<String> callbackURLs,
                                               String defaultRedirectURI,
                                               List<String> explicitAuthFlows,
                                               Integer accessTokenValidity,
                                               Integer idTokenValidity,
                                               List<String> logoutURLs,
                                               String preventUserExistenceErrors,
                                               List<String> readAttributes,
                                               Integer refreshTokenValidity,
                                               List<String> supportedIdentityProviders,
                                               Map<String, String> tokenValidityUnits,
                                               List<String> writeAttributes,
                                               Map<String, Object> refreshTokenRotation,
                                               Boolean enableTokenRevocation) {
        return updateUserPoolClient(userPoolId, clientId, clientName, allowedOAuthFlowsUserPoolClient,
                allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs,
                defaultRedirectURI, explicitAuthFlows, accessTokenValidity, idTokenValidity,
                logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                supportedIdentityProviders, tokenValidityUnits, writeAttributes, refreshTokenRotation,
                enableTokenRevocation, null, null);
    }

    /**
     * AWS: "If you don't provide a value for an attribute, Amazon Cognito sets it to its default value."
     * So a setting the request leaves out, null here, takes the default a new client gets rather than
     * keeping its stored value. The name is the exception: the API documents no default for it, so an
     * update without one keeps the client's.
     */
    public UserPoolClient updateUserPoolClient(String userPoolId, String clientId, String clientName,
                                               Boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows, List<String> allowedOAuthScopes,
                                               Map<String, Object> analyticsConfiguration, List<String> callbackURLs,
                                               String defaultRedirectURI, List<String> explicitAuthFlows,
                                               Integer accessTokenValidity, Integer idTokenValidity,
                                               List<String> logoutURLs, String preventUserExistenceErrors,
                                               List<String> readAttributes, Integer refreshTokenValidity,
                                               List<String> supportedIdentityProviders, Map<String, String> tokenValidityUnits,
                                               List<String> writeAttributes, Map<String, Object> refreshTokenRotation,
                                               Boolean enableTokenRevocation, Integer authSessionValidity,
                                               Boolean enablePropagateAdditionalUserContextData) {
        return updateUserPoolClient(userPoolId, clientId, clientName, allowedOAuthFlowsUserPoolClient,
                allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs,
                defaultRedirectURI, explicitAuthFlows, accessTokenValidity, idTokenValidity,
                logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                supportedIdentityProviders, tokenValidityUnits, writeAttributes, refreshTokenRotation,
                enableTokenRevocation, authSessionValidity, enablePropagateAdditionalUserContextData, false);
    }

    /**
     * As above. With {@code formerSettings}, for a stack that goes back to settings the client had, a scope, an
     * attribute name or a refresh token rotation that a request is refused for today is taken as it was. An identity
     * provider the pool no longer has stays out, as in {@link #restoreUserPoolClientSettings}. The secret that
     * {@code EnablePropagateAdditionalUserContextData} needs is asked for all the same, since that setting decides
     * which address a sign-in is checked with.
     */
    public UserPoolClient updateUserPoolClient(String userPoolId, String clientId, String clientName,
                                               Boolean allowedOAuthFlowsUserPoolClient,
                                               List<String> allowedOAuthFlows, List<String> allowedOAuthScopes,
                                               Map<String, Object> analyticsConfiguration, List<String> callbackURLs,
                                               String defaultRedirectURI, List<String> explicitAuthFlows,
                                               Integer accessTokenValidity, Integer idTokenValidity,
                                               List<String> logoutURLs, String preventUserExistenceErrors,
                                               List<String> readAttributes, Integer refreshTokenValidity,
                                               List<String> supportedIdentityProviders,
                                               Map<String, String> tokenValidityUnits, List<String> writeAttributes,
                                               Map<String, Object> refreshTokenRotation,
                                               Boolean enableTokenRevocation, Integer authSessionValidity,
                                               Boolean enablePropagateAdditionalUserContextData,
                                               boolean formerSettings) {
        validateAuthSessionValidity(authSessionValidity);
        synchronized (poolLock(userPoolId)) {
            UserPoolClient stored = addressedUserPoolClient(userPoolId, clientId);
            requireSecretToPropagateContext(enablePropagateAdditionalUserContextData, ClientSecrets.has(stored));
            UserPool pool = describeUserPool(userPoolId);
            if (!formerSettings) {
                requireKnownClientAttributes(pool, readAttributes, writeAttributes, stored, "updating");
            }
            UserPoolClient settings = requestedClientSettings(
                    clientName != null ? clientName : stored.getClientName(),
                    Boolean.TRUE.equals(allowedOAuthFlowsUserPoolClient), allowedOAuthFlows, allowedOAuthScopes,
                    analyticsConfiguration, callbackURLs, defaultRedirectURI, explicitAuthFlows, accessTokenValidity,
                    idTokenValidity, logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                    supportedIdentityProviders, tokenValidityUnits, writeAttributes, refreshTokenRotation,
                    enableTokenRevocation, authSessionValidity, enablePropagateAdditionalUserContextData,
                    formerSettings);
            if (formerSettings) {
                leaveOutMissingProviders(userPoolId, settings);
            } else {
                requireExistingScopes(userPoolId, settings.getAllowedOAuthScopes(),
                        normalizeStringList(stored.getAllowedOAuthScopes()));
                requireExistingProviders(userPoolId, settings.getSupportedIdentityProviders(),
                        normalizeStringList(stored.getSupportedIdentityProviders()));
            }
            UserPoolClient client = copyOf(stored);
            copyUserPoolClientSettings(settings, client);

            client.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            clientStore.put(clientId, client);
            LOG.infov("Updated User Pool Client: {0} for pool {1}", clientId, userPoolId);
            return client;
        }
    }

    /**
     * Refuses a scope that no resource server of the pool defines. One the client {@code held} already is not asked
     * again: a client keeps the scopes that its resource server drops.
     */
    private void requireExistingScopes(String userPoolId, List<String> scopes, List<String> held) {
        Set<String> defined = null;
        for (String scope : scopes) {
            if (isBuiltInScope(scope) || held.contains(scope)) {
                continue;
            }
            if (defined == null) {
                defined = resourceServerScopes(userPoolId);
            }
            if (!defined.contains(scope)) {
                throw new AwsException("ScopeDoesNotExistException", "Invalid scope requested: " + scope, 400);
            }
        }
    }

    private Set<String> resourceServerScopes(String userPoolId) {
        Set<String> scopes = new HashSet<>();
        for (ResourceServer server : listResourceServers(userPoolId)) {
            for (ResourceServerScope scope : server.getScopes()) {
                scopes.add(server.getIdentifier() + "/" + scope.getScopeName());
            }
        }
        return scopes;
    }

    /** Refuses an identity provider that the pool does not have, but for one the client {@code held} already. */
    private void requireExistingProviders(String userPoolId, List<String> providers, List<String> held) {
        for (String provider : providers) {
            if (!held.contains(provider) && !hasProvider(userPoolId, provider)) {
                throw new AwsException("InvalidParameterException",
                        "The provider " + provider + " does not exist for User Pool " + userPoolId + ".", 400);
            }
        }
    }

    /** For settings the client had: a provider deleted since then is not put back into the client it was taken out of. */
    private void leaveOutMissingProviders(String userPoolId, UserPoolClient settings) {
        settings.setSupportedIdentityProviders(normalizeStringList(settings.getSupportedIdentityProviders()).stream()
                .filter(provider -> hasProvider(userPoolId, provider)).toList());
    }

    private boolean hasProvider(String userPoolId, String provider) {
        return "COGNITO".equals(provider)
                || identityProviderStore.get(identityProviderKey(userPoolId, provider)).isPresent();
    }

    /**
     * A deep copy of a stored client, for a change that stores the copy: a put that cannot be saved then
     * leaves the stored client as it was. Callers hold the pool lock across the read, the change and the
     * put, so two changes to one client cannot each start from the same old copy and drop the other's.
     */
    private static UserPoolClient copyOf(UserPoolClient client) {
        return MAPPER.convertValue(client, UserPoolClient.class);
    }

    /**
     * A copy of the settings {@link #updateUserPoolClient} can change, for a caller that puts them
     * back with {@link #restoreUserPoolClientSettings}: the rollback of a CloudFormation update that
     * changed the client in place. A deep copy, so nothing done to it reaches the stored client.
     */
    public UserPoolClient userPoolClientSettings(String userPoolId, String clientId) {
        UserPoolClient settings = new UserPoolClient();
        settings.setUserPoolId(userPoolId);
        settings.setClientId(clientId);
        copyUserPoolClientSettings(describeUserPoolClient(userPoolId, clientId), settings);
        return copyOf(settings);
    }

    /**
     * Puts back the settings {@link #userPoolClientSettings} copied, exactly as they were, which
     * {@link #updateUserPoolClient} cannot do since it applies a create's defaults and normalization.
     * An identity provider deleted since then stays out. The client's id, secrets and branding stay as
     * they are now.
     */
    public UserPoolClient restoreUserPoolClientSettings(UserPoolClient settings) {
        UserPoolClient restored;
        synchronized (poolLock(settings.getUserPoolId())) {
            restored = copyOf(describeUserPoolClient(settings.getUserPoolId(), settings.getClientId()));
            copyUserPoolClientSettings(copyOf(settings), restored);
            leaveOutMissingProviders(settings.getUserPoolId(), restored);
            restored.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            clientStore.put(restored.getClientId(), restored);
        }
        LOG.infov("Restored User Pool Client settings: {0} for pool {1}", restored.getClientId(),
                restored.getUserPoolId());
        return restored;
    }

    /**
     * The settings a create or an update sets, from the request: normalized, checked, and with the
     * default a new client gets for each one the request omits. The client's id, pool, secret and dates
     * are the caller's.
     */
    private UserPoolClient requestedClientSettings(String clientName, boolean allowedOAuthFlowsUserPoolClient,
                                                   List<String> allowedOAuthFlows, List<String> allowedOAuthScopes,
                                                   Map<String, Object> analyticsConfiguration,
                                                   List<String> callbackURLs,
                                                   String defaultRedirectURI, List<String> explicitAuthFlows,
                                                   Integer accessTokenValidity, Integer idTokenValidity,
                                                   List<String> logoutURLs, String preventUserExistenceErrors,
                                                   List<String> readAttributes, Integer refreshTokenValidity,
                                                   List<String> supportedIdentityProviders,
                                                   Map<String, String> tokenValidityUnits, List<String> writeAttributes,
                                                   Map<String, Object> refreshTokenRotation,
                                                   Boolean enableTokenRevocation, Integer authSessionValidity,
                                                   Boolean enablePropagateAdditionalUserContextData,
                                                   boolean formerSettings) {
        List<String> normalizedAllowedOAuthFlows = normalizeStringList(allowedOAuthFlows);
        List<String> normalizedAllowedOAuthScopes = normalizeStringList(allowedOAuthScopes);
        List<String> normalizedCallbackUrls = normalizeStringList(callbackURLs);
        String normalizedDefaultRedirectUri = normalizeOptionalString(defaultRedirectURI);
        List<String> normalizedLogoutUrls = normalizeStringList(logoutURLs);
        Map<String, String> copiedTokenValidityUnits = copyStringMap(tokenValidityUnits);
        Integer normalizedRefreshTokenValidity = normalizeRefreshTokenValidity(refreshTokenValidity,
                copiedTokenValidityUnits);

        validateUserPoolClientConfiguration(
                allowedOAuthFlowsUserPoolClient,
                normalizedAllowedOAuthFlows,
                normalizedCallbackUrls,
                normalizedDefaultRedirectUri,
                accessTokenValidity,
                idTokenValidity,
                normalizedRefreshTokenValidity,
                normalizedLogoutUrls,
                copiedTokenValidityUnits
        );
        validateTokenValidityLimits(accessTokenValidity, idTokenValidity, normalizedRefreshTokenValidity,
                copiedTokenValidityUnits);

        UserPoolClient settings = new UserPoolClient();
        settings.setClientName(clientName);
        settings.setAllowedOAuthFlowsUserPoolClient(allowedOAuthFlowsUserPoolClient);
        settings.setAllowedOAuthFlows(normalizedAllowedOAuthFlows);
        settings.setAllowedOAuthScopes(normalizedAllowedOAuthScopes);
        settings.setAnalyticsConfiguration(copyObjectMap(analyticsConfiguration));
        settings.setCallbackURLs(normalizedCallbackUrls);
        settings.setDefaultRedirectURI(normalizedDefaultRedirectUri);
        settings.setExplicitAuthFlows(normalizeStringList(explicitAuthFlows));
        settings.setAccessTokenValidity(accessTokenValidity);
        settings.setIdTokenValidity(idTokenValidity);
        if (authSessionValidity != null) {
            settings.setAuthSessionValidity(authSessionValidity);
        }
        settings.setLogoutURLs(normalizedLogoutUrls);
        settings.setPreventUserExistenceErrors(preventUserExistenceErrors);
        settings.setReadAttributes(normalizeStringList(readAttributes));
        settings.setRefreshTokenValidity(normalizedRefreshTokenValidity);
        settings.setSupportedIdentityProviders(supportedIdentityProviders == null
                ? List.of("COGNITO")
                : normalizeStringList(supportedIdentityProviders));
        settings.setTokenValidityUnits(copiedTokenValidityUnits);
        if (!formerSettings) {
            requireNamedAttributes(readAttributes, "readAttributes");
            requireNamedAttributes(writeAttributes, "writeAttributes");
        }
        settings.setWriteAttributes(normalizeStringList(writeAttributes));
        settings.setRefreshTokenRotation(formerSettings ? CognitoRefreshTokenRotation.former(refreshTokenRotation)
                : CognitoRefreshTokenRotation.checked(refreshTokenRotation, settings.getExplicitAuthFlows()));
        settings.setEnableTokenRevocation(enableTokenRevocation != null ? enableTokenRevocation : Boolean.TRUE);
        settings.setEnablePropagateAdditionalUserContextData(
                Boolean.TRUE.equals(enablePropagateAdditionalUserContextData));
        return settings;
    }

    private static void requireSecretToPropagateContext(Boolean propagates, boolean hasSecret) {
        if (Boolean.TRUE.equals(propagates) && !hasSecret) {
            throw new AwsException("InvalidParameterException",
                    "Client Secret is required to set EnablePropagateAdditionalUserContextData as true", 400);
        }
    }

    /** The name and every field {@link #updateUserPoolClient} sets. */
    private static void copyUserPoolClientSettings(UserPoolClient from, UserPoolClient to) {
        to.setClientName(from.getClientName());
        to.setAllowedOAuthFlowsUserPoolClient(from.isAllowedOAuthFlowsUserPoolClient());
        to.setAllowedOAuthFlows(from.getAllowedOAuthFlows());
        to.setAllowedOAuthScopes(from.getAllowedOAuthScopes());
        to.setAnalyticsConfiguration(from.getAnalyticsConfiguration());
        to.setCallbackURLs(from.getCallbackURLs());
        to.setDefaultRedirectURI(from.getDefaultRedirectURI());
        to.setExplicitAuthFlows(from.getExplicitAuthFlows());
        to.setAccessTokenValidity(from.getAccessTokenValidity());
        to.setIdTokenValidity(from.getIdTokenValidity());
        to.setAuthSessionValidity(from.getAuthSessionValidity());
        to.setLogoutURLs(from.getLogoutURLs());
        to.setPreventUserExistenceErrors(from.getPreventUserExistenceErrors());
        to.setReadAttributes(from.getReadAttributes());
        to.setRefreshTokenValidity(from.getRefreshTokenValidity());
        to.setSupportedIdentityProviders(from.getSupportedIdentityProviders());
        to.setTokenValidityUnits(from.getTokenValidityUnits());
        to.setWriteAttributes(from.getWriteAttributes());
        to.setRefreshTokenRotation(from.getRefreshTokenRotation());
        to.setEnableTokenRevocation(from.getEnableTokenRevocation());
        to.setEnablePropagateAdditionalUserContextData(from.getEnablePropagateAdditionalUserContextData());
    }

    private static void validateAuthSessionValidity(Integer authSessionValidity) {
        if (authSessionValidity != null && (authSessionValidity < 3 || authSessionValidity > 15)) {
            String constraint = authSessionValidity < 3
                    ? "Member must have value greater than or equal to 3"
                    : "Member must have value less than or equal to 15";
            throw validationError(
                    "Value '" + authSessionValidity
                            + "' at 'authSessionValidity' failed to satisfy constraint: " + constraint);
        }
    }

    public List<UserPoolClientSecret> listUserPoolClientSecrets(String userPoolId, String clientId) {
        UserPoolClient client = clientInPool(userPoolId, clientId);
        return client.getUserPoolClientSecrets();
    }

    public UserPoolClientSecret addUserPoolClientSecret(String clientId, String clientSecret, String userPoolId) {
        // First, since a miss names the client, also for a pool that does not exist.
        clientInPool(userPoolId, clientId);
        return changeUserPoolClient(userPoolId, clientId, client -> {
            if (client.getUserPoolClientSecrets().size() >= 2) {
                throw new AwsException("LimitExceededException",
                        "Client secrets cannot exceed limit of 2 secrets.", 400);
            }

            if (clientSecret != null && !CUSTOM_CLIENT_SECRET.matcher(clientSecret).matches()) {
                throw new AwsException("InvalidParameterException",
                        "Client secret format is invalid.", 400);
            }
            long epochMillis = System.currentTimeMillis();
            UserPoolClientSecret userPoolClientSecret = new UserPoolClientSecret(
                    clientId + "--" + epochMillis,
                    epochMillis / 1000,
                    clientSecret == null ? generateSecretValue() : clientSecret
            );

            client.getUserPoolClientSecrets().add(userPoolClientSecret);

            return userPoolClientSecret;
        });
    }

    public void deleteUserPoolClientSecret(String clientId, String clientSecretId, String userPoolId) {
        // First, since a miss names the client, also for a pool that does not exist.
        clientInPool(userPoolId, clientId);
        changeUserPoolClient(userPoolId, clientId, client -> {
            UserPoolClientSecret userPoolClientSecret = client.getUserPoolClientSecrets().stream()
                    .filter(s -> s.getClientSecretId().equals(clientSecretId))
                    .findFirst()
                    .orElseThrow(() -> new AwsException(
                            "ResourceNotFoundException", "Client secret does not exist", 400));

            if (client.getUserPoolClientSecrets().size() <= 1) {
                throw new AwsException(
                        "InvalidParameterException", "Cannot delete the only " +
                        "client secret.", 400
                );
            }

            if (userPoolClientSecret.getClientSecretValue().equals(client.getClientSecret())) {
                client.setClientSecret(null);
            }

            return client.getUserPoolClientSecrets().remove(userPoolClientSecret);
        });
    }

    // ──────────────────────────── Resource Servers ────────────────────────────

    public ResourceServer createResourceServer(String userPoolId, String identifier, String name,
                                               List<ResourceServerScope> scopes) {
        describeUserPool(userPoolId);
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identifier is required", 400);
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException", "Name is required", 400);
        }

        String key = resourceServerKey(userPoolId, identifier);
        synchronized (resourceServerCreateLock) {
            if (resourceServerStore.get(key).isPresent()) {
                throw new AwsException("ResourceConflictException", "Resource server already exists", 400);
            }

            ResourceServer server = new ResourceServer();
            server.setUserPoolId(userPoolId);
            server.setIdentifier(identifier);
            server.setName(name);
            server.setScopes(normalizeScopes(scopes));
            resourceServerStore.put(key, server);
            return server;
        }
    }

    public ResourceServer describeResourceServer(String userPoolId, String identifier) {
        describeUserPool(userPoolId);
        return resourceServerStore.get(resourceServerKey(userPoolId, identifier))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Resource server not found", 400));
    }

    public List<ResourceServer> listResourceServers(String userPoolId) {
        describeUserPool(userPoolId);
        String prefix = userPoolId + "::";
        return resourceServerStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(server -> userPoolId.equals(server.getUserPoolId()))
                .toList();
    }

    /** One ListResourceServers page, ordered by identifier. */
    public PaginatedResult<ResourceServer> listResourceServers(String userPoolId, Integer maxResults,
                                                               String nextToken) {
        int pageSize = pageSize(maxResults, 1, MAX_RESOURCE_SERVERS_PAGE, nextToken);
        return Pagination.paginate(listResourceServers(userPoolId), ResourceServer::getIdentifier, pageSize,
                nextToken, poolPageScope("ListResourceServers", userPoolId), CognitoService::invalidNextToken);
    }

    public ResourceServer updateResourceServer(String userPoolId, String identifier, String name,
                                               List<ResourceServerScope> scopes) {
        if (userPoolId == null || userPoolId.isBlank()) {
            throw new AwsException("InvalidParameterException", "UserPoolId is required", 400);
        }
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identifier is required", 400);
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException", "Name is required", 400);
        }

        ResourceServer server = describeResourceServer(userPoolId, identifier);
        server.setName(name);
        server.setScopes(normalizeScopes(scopes));
        server.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        resourceServerStore.put(resourceServerKey(userPoolId, identifier), server);
        return server;
    }

    public void deleteResourceServer(String userPoolId, String identifier) {
        describeResourceServer(userPoolId, identifier);
        resourceServerStore.delete(resourceServerKey(userPoolId, identifier));
    }

    // ──────────────────────────── Identity Providers ────────────────────────────

    public static final Set<String> PROVIDER_TYPES =
            Set.of("Facebook", "SAML", "SignInWithApple", "LoginWithAmazon", "OIDC", "Google");

    public IdentityProvider createIdentityProvider(String userPoolId, String providerName, String providerType,
                                                   Map<String, String> providerDetails,
                                                   Map<String, String> attributeMapping,
                                                   List<String> idpIdentifiers) {
        describeUserPool(userPoolId);
        if (providerName == null || providerName.isBlank()) {
            throw new AwsException("InvalidParameterException", "ProviderName is required", 400);
        }
        validateProviderType(providerType);

        String key = identityProviderKey(userPoolId, providerName);
        synchronized (identityProviderLock) {
            // The pool was checked before the lock, so a DeleteUserPool that ran its
            // cascade in between would leave this create writing a provider for a pool
            // that no longer exists. Update needs no equivalent recheck: the cascade
            // removes the provider, so its own lookup throws.
            describeUserPool(userPoolId);
            if (identityProviderStore.get(key).isPresent()) {
                throw new AwsException("DuplicateProviderException",
                        providerName + " already exists for tenant " + userPoolId + ".", 400);
            }

            IdentityProvider provider = new IdentityProvider();
            provider.setUserPoolId(userPoolId);
            provider.setProviderName(providerName);
            provider.setProviderType(providerType);
            provider.setProviderDetails(copyOrEmpty(providerDetails));
            // AWS supplies a default mapping only when the member is absent; an explicitly
            // empty map is stored as given.
            provider.setAttributeMapping(attributeMapping == null
                    ? new LinkedHashMap<>(Map.of("username", "sub"))
                    : new LinkedHashMap<>(attributeMapping));
            provider.setIdpIdentifiers(idpIdentifiers == null
                    ? new ArrayList<>() : new ArrayList<>(idpIdentifiers));
            identityProviderStore.put(key, provider);
            return provider;
        }
    }

    public IdentityProvider describeIdentityProvider(String userPoolId, String providerName) {
        describeUserPool(userPoolId);
        return identityProviderStore.get(identityProviderKey(userPoolId, providerName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Identity provider " + providerName + " for tenantId " + userPoolId
                                + " does not exist.", 400));
    }

    public List<IdentityProvider> listIdentityProviders(String userPoolId) {
        describeUserPool(userPoolId);
        String prefix = userPoolId + "::";
        return identityProviderStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(provider -> userPoolId.equals(provider.getUserPoolId()))
                .toList();
    }

    /** One ListIdentityProviders page, ordered by provider name. */
    public PaginatedResult<IdentityProvider> listIdentityProviders(String userPoolId, Integer maxResults,
                                                                   String nextToken) {
        int pageSize = pageSize(maxResults, 0, MAX_QUERY_LIMIT, nextToken);
        return Pagination.paginate(listIdentityProviders(userPoolId), IdentityProvider::getProviderName,
                pageSize, nextToken, poolPageScope("ListIdentityProviders", userPoolId),
                CognitoService::invalidNextToken);
    }

    /**
     * Members the request omits are left as they were: AWS preserves the stored
     * {@code AttributeMapping} and {@code IdpIdentifiers} rather than clearing them, and an
     * explicitly empty map or list is what clears them.
     */
    public IdentityProvider updateIdentityProvider(String userPoolId, String providerName,
                                                   Map<String, String> providerDetails,
                                                   Map<String, String> attributeMapping,
                                                   List<String> idpIdentifiers) {
        describeUserPool(userPoolId);
        String key = identityProviderKey(userPoolId, providerName);
        synchronized (identityProviderLock) {
            IdentityProvider provider = copyOf(identityProviderStore.get(key)
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Identity provider " + providerName + " in User Pool " + userPoolId
                                    + " does not exist.", 400)));

            if (providerDetails != null) {
                provider.setProviderDetails(new LinkedHashMap<>(providerDetails));
            }
            if (attributeMapping != null) {
                provider.setAttributeMapping(new LinkedHashMap<>(attributeMapping));
            }
            if (idpIdentifiers != null) {
                provider.setIdpIdentifiers(new ArrayList<>(idpIdentifiers));
            }
            provider.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            identityProviderStore.put(key, provider);
            return provider;
        }
    }

    /**
     * Deletes the provider and takes it out of the app clients that name it, as AWS does. A later provider of the
     * same name then signs nobody in to them until they name it again.
     */
    public void deleteIdentityProvider(String userPoolId, String providerName) {
        synchronized (poolLock(userPoolId)) {
            describeIdentityProvider(userPoolId, providerName);
            for (UserPoolClient stored : listUserPoolClients(userPoolId)) {
                List<String> left = new ArrayList<>(normalizeStringList(stored.getSupportedIdentityProviders()));
                if (left.remove(providerName)) {
                    UserPoolClient client = copyOf(stored);
                    client.setSupportedIdentityProviders(left);
                    clientStore.put(client.getClientId(), client);
                }
            }
            synchronized (identityProviderLock) {
                identityProviderStore.delete(identityProviderKey(userPoolId, providerName));
            }
        }
    }

    private void validateProviderType(String providerType) {
        if (providerType == null || !PROVIDER_TYPES.contains(providerType)) {
            throw validationError(
                    "Value '" + providerType + "' at 'providerType' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: "
                            + "[Facebook, SAML, SignInWithApple, LoginWithAmazon, OIDC, Google]");
        }
    }

    private Map<String, String> copyOrEmpty(Map<String, String> source) {
        return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
    }

    private IdentityProvider copyOf(IdentityProvider source) {
        IdentityProvider copy = new IdentityProvider();
        copy.setUserPoolId(source.getUserPoolId());
        copy.setProviderName(source.getProviderName());
        copy.setProviderType(source.getProviderType());
        copy.setProviderDetails(new LinkedHashMap<>(source.getProviderDetails()));
        copy.setAttributeMapping(new LinkedHashMap<>(source.getAttributeMapping()));
        copy.setIdpIdentifiers(new ArrayList<>(source.getIdpIdentifiers()));
        copy.setCreationDate(source.getCreationDate());
        copy.setLastModifiedDate(source.getLastModifiedDate());
        return copy;
    }

    // ──────────────────────────── User Pool Domains ────────────────────────────

    private static final String CERTIFICATE_NOT_USABLE = "The specified SSL certificate doesn't exist, "
            + "isn't in us-east-1 region, isn't valid, or doesn't include a valid certificate chain."; // partition-literal: AWS's message text
    /** The partitions where AWS documents user pool custom domains as not available. */
    private static final Set<String> CUSTOM_DOMAIN_UNAVAILABLE_PARTITIONS = Set.of("aws-us-gov", "aws-eusc", "aws-cn");

    /**
     * Creates either an Amazon Cognito prefix domain ({@code customDomainConfig == null})
     * or a custom domain fronted by an ACM certificate. Domain names are globally unique
     * across pools, matching AWS's shared namespace for hosted UI/managed login domains.
     */
    public UserPoolDomain createUserPoolDomain(String domain, String userPoolId,
            Map<String, Object> customDomainConfig, Integer managedLoginVersion) {
        describeUserPool(userPoolId);
        if (domain == null || domain.isBlank()) {
            throw new AwsException("InvalidParameterException", "Domain is required", 400);
        }
        if (!findDomains(domain).isEmpty()) {
            throw CognitoErrors.domainExists();
        }

        UserPoolDomain userPoolDomain = new UserPoolDomain();
        userPoolDomain.setDomain(domain);
        userPoolDomain.setUserPoolId(userPoolId);
        userPoolDomain.setAwsAccountId(regionResolver.getAccountId());
        userPoolDomain.setManagedLoginVersion(managedLoginVersion);
        userPoolDomain.setStatus("ACTIVE");
        userPoolDomain.setVersion(generateDomainVersion());
        userPoolDomain.setS3Bucket("aws-cognito-prod-" + regionResolver.getRegion() + "-assets");

        if (customDomainConfig != null) {
            requireCustomDomainsAvailable(regionResolver.getRegion());
            String certificateArn = (String) customDomainConfig.get("CertificateArn");
            if (certificateArn == null || certificateArn.isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "CertificateArn is required in CustomDomainConfig", 400);
            }
            requireUsableCertificate(certificateArn);
            userPoolDomain.setCertificateArn(certificateArn);
            Object securityPolicy = customDomainConfig.get("SecurityPolicy");
            userPoolDomain.setSecurityPolicy(securityPolicy != null ? securityPolicy.toString() : "TLS_V1_2_2021");
            userPoolDomain.setCloudFrontDistribution(
                    CloudFrontEdgeDomain.create(regionResolver.getPartition(), cloudFrontDomainSuffix).domainName());
        }

        // Check and write as one step: two accounts racing for one name write to different
        // account-prefixed keys, so without the lock both would succeed and the name would be
        // ambiguous for routing.
        synchronized (domainLock) {
            if (!findDomains(domain).isEmpty()) {
                throw CognitoErrors.domainExists();
            }
            if (userPoolDomain.isCustomDomain()) {
                registerCertificateUse(userPoolDomain.getCertificateArn(), userPoolDomain);
            }
            domainStore.put(domain, userPoolDomain);
        }
        // Outside the lock: the reissue blocks until the HTTPS listener has switched certificates.
        // The names of prefix domains are on the certificate from the start, or not at all (AwsEndpointSpoofing).
        if (customDomainConfig != null && certificateManager != null) {
            certificateManager.ensureHost(domain);
        }
        LOG.infov("Created User Pool Domain: {0} for pool {1}", domain, userPoolId);
        return userPoolDomain;
    }

    public UserPoolDomain describeUserPoolDomain(String domain) {
        requireDomainName(domain);
        return domainStore.get(domain)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Domain does not exist", 400));
    }

    /**
     * The domain that DescribeUserPoolDomain answers for {@code name}: AWS takes the host name of a prefix domain for
     * its prefix, too. Domains are stored by name alone, but a domain belongs to its pool's region, so one of another
     * region than {@code region} is none. A null region finds a domain in every one.
     */
    Optional<UserPoolDomain> findUserPoolDomain(String name, String region) {
        requireDomainName(name);
        return domainStore.get(name)
                .or(() -> domainStore.scan(key -> true).stream().filter(domain -> region != null
                        && !domain.isCustomDomain() && prefixDomainName(domain, region).equals(name)).findFirst())
                .filter(domain -> region == null || poolStore.get(domain.getUserPoolId())
                        .map(CognitoService::poolRegion).map(region::equals).orElse(true));
    }

    private static void requireDomainName(String domain) {
        if (domain == null || domain.isBlank()) {
            throw new AwsException("InvalidParameterException", "Domain is required", 400);
        }
    }

    /**
     * Resolves a request {@code Host} to the domain whose managed login it asks for: a prefix domain at
     * its AWS name, or a custom domain. The prefix domain goes first, because a custom domain of another
     * account may have been given its AWS name.
     */
    public Optional<UserPoolDomain> findServedDomain(String hostname) {
        return allDomains().stream().filter(domain -> {
            // An ID that somebody chose may name no region.
            int regionEnd = domain.getUserPoolId().indexOf('_');
            String region = regionEnd > 0 ? domain.getUserPoolId().substring(0, regionEnd)
                    : regionResolver.getDefaultRegion();
            return !domain.isCustomDomain() && prefixDomainName(domain, region).equalsIgnoreCase(hostname);
        }).findFirst().or(() -> findCustomDomain(hostname));
    }

    /** The name AWS serves a prefix domain at: {@code <prefix>.auth.<region>.amazoncognito.<partition suffix>}. */
    private static String prefixDomainName(UserPoolDomain domain, String region) {
        return domain.getDomain() + ".auth." + region + "."
                + AwsEndpointSpoofing.userPoolDomainSuffix(AwsRegions.dnsSuffixFor(region));
    }

    /**
     * Resolves a request {@code Host} to the custom domain it names. An OAuth call carries no
     * SigV4 account, so the lookup spans every account rather than the request's default one.
     */
    public Optional<UserPoolDomain> findCustomDomain(String hostname) {
        List<UserPoolDomain> matches = findDomains(hostname).stream()
                .filter(UserPoolDomain::isCustomDomain)
                .toList();
        if (matches.size() > 1) {
            LOG.warnv("Custom domain {0} exists in {1} accounts and is not routed; delete the duplicates",
                    hostname, matches.size());
            return Optional.empty();
        }
        return matches.stream().findFirst();
    }

    /**
     * Domain names are one namespace across every account on AWS, so this is also the
     * uniqueness check {@link #createUserPoolDomain} runs. More than one match can only come
     * from data persisted before that check spanned accounts.
     */
    private List<UserPoolDomain> findDomains(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        return allDomains().stream()
                .filter(d -> name.equalsIgnoreCase(d.getDomain()))
                .toList();
    }

    /** The prefix and custom domains of a user pool. */
    List<UserPoolDomain> domainsOf(String userPoolId) {
        return domainStore.scan(key -> true).stream()
                .filter(domain -> userPoolId.equals(domain.getUserPoolId()))
                .toList();
    }

    /**
     * Whether a page is the classic hosted UI, branding version 1. That is a setting of the domain that serves the
     * page: {@code customDomain}, or without one the pool's prefix domain, whose pages Floci serves on its own host.
     * A pool with a custom domain alone has that domain's version on both.
     */
    boolean servesClassicPages(String userPoolId, String customDomain) {
        List<UserPoolDomain> domains = domainsOf(userPoolId);
        return domains.stream()
                .filter(domain -> customDomain == null
                        ? !domain.isCustomDomain() : customDomain.equals(domain.getDomain()))
                .findFirst()
                .or(() -> domains.stream().findFirst())
                .filter(domain -> !Integer.valueOf(MANAGED_LOGIN_PAGES).equals(domain.getManagedLoginVersion()))
                .isPresent();
    }

    public Optional<UserPoolDomain> findCustomDomainForPool(String poolId) {
        return allDomains().stream()
                .filter(d -> d.isCustomDomain() && poolId.equals(d.getUserPoolId()))
                .findFirst();
    }

    public UserPoolDomainNames findDomainNamesForPool(String poolId) {
        String domain = null;
        String customDomain = null;
        List<UserPoolDomain> domains;
        if (domainStore instanceof AccountAwareStorageBackend<UserPoolDomain> aware) {
            domains = new ArrayList<>(aware.scanForAccount(regionResolver.getAccountId(), key -> true));
            domains.addAll(aware.scanUnscopedLegacy(
                    userPoolDomain -> regionResolver.getAccountId().equals(userPoolDomain.getAwsAccountId())));
        } else {
            domains = domainStore.scan(key -> true);
        }
        for (UserPoolDomain userPoolDomain : domains) {
            if (!poolId.equals(userPoolDomain.getUserPoolId())) {
                continue;
            }
            if (userPoolDomain.isCustomDomain() && customDomain == null) {
                customDomain = userPoolDomain.getDomain();
            } else if (!userPoolDomain.isCustomDomain() && domain == null) {
                domain = userPoolDomain.getDomain();
            }
        }
        return new UserPoolDomainNames(domain, customDomain);
    }

    public record UserPoolDomainNames(String domain, String customDomain) { }

    private List<UserPoolDomain> allDomains() {
        return domainStore instanceof AccountAwareStorageBackend<UserPoolDomain> aware
                ? aware.scanAllAccounts()
                : domainStore.scan(key -> true);
    }

    /**
     * Changes a domain in place: the certificate behind a custom domain ({@code CustomDomainConfig})
     * or the managed login version. As on AWS the domain keeps its CloudFront distribution, so a
     * DNS alias pointing at it stays valid. A setting the request omits is left unchanged.
     */
    public UserPoolDomain updateUserPoolDomain(String domain, String userPoolId,
            Map<String, Object> customDomainConfig, Integer managedLoginVersion) {
        describeUserPool(userPoolId);
        UserPoolDomain userPoolDomain = describeUserPoolDomain(domain);
        if (!userPoolDomain.getUserPoolId().equals(userPoolId)) {
            throw new AwsException("ResourceNotFoundException", "Domain does not exist", 400);
        }
        String certificateArn = userPoolDomain.getCertificateArn();
        if (customDomainConfig != null) {
            requireCustomDomainsAvailable(regionResolver.getRegion());
            if (!userPoolDomain.isCustomDomain()) {
                throw new AwsException("InvalidParameterException",
                        "CustomDomainConfig cannot be set on an Amazon Cognito prefix domain", 400);
            }
            certificateArn = (String) customDomainConfig.get("CertificateArn");
            if (certificateArn == null || certificateArn.isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "CertificateArn is required in CustomDomainConfig", 400);
            }
        }
        Object securityPolicy = customDomainConfig == null ? null : customDomainConfig.get("SecurityPolicy");
        rewriteDomain(userPoolDomain, certificateArn,
                securityPolicy == null ? userPoolDomain.getSecurityPolicy() : securityPolicy.toString(),
                managedLoginVersion == null ? userPoolDomain.getManagedLoginVersion() : managedLoginVersion);
        LOG.infov("Updated User Pool Domain: {0} for pool {1}", domain, userPoolId);
        return userPoolDomain;
    }

    /** Gives a domain the certificate, the security policy and the login version it had {@code before} an update. */
    public void restoreUserPoolDomain(UserPoolDomain before) {
        rewriteDomain(describeUserPoolDomain(before.getDomain()), before.getCertificateArn(),
                before.getSecurityPolicy(), before.getManagedLoginVersion());
    }

    private void rewriteDomain(UserPoolDomain domain, String certificateArn, String securityPolicy,
                               Integer managedLoginVersion) {
        String previousCertificateArn = domain.getCertificateArn();
        // A new certificate is checked and registered before anything changes, so a failure leaves
        // the domain on its current certificate.
        boolean certificateChanged = !Objects.equals(certificateArn, previousCertificateArn);
        if (certificateChanged) {
            requireUsableCertificate(certificateArn);
            registerCertificateUse(certificateArn, domain);
        }
        domain.setCertificateArn(certificateArn);
        domain.setSecurityPolicy(securityPolicy);
        domain.setManagedLoginVersion(managedLoginVersion);
        domain.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        domainStore.put(domain.getDomain(), domain);
        if (certificateChanged) {
            acmService.removeInUseBy(previousCertificateArn,
                    cloudFrontDistributionArn(regionResolver.getPartition(), domain), certificateRegion());
        }
    }

    public void deleteUserPoolDomain(String domain, String userPoolId) {
        UserPoolDomain userPoolDomain = describeUserPoolDomain(domain);
        if (!userPoolDomain.getUserPoolId().equals(userPoolId)) {
            throw new AwsException("ResourceNotFoundException", "Domain does not exist", 400);
        }
        domainStore.delete(domain);
        if (userPoolDomain.isCustomDomain()) {
            acmService.removeInUseBy(userPoolDomain.getCertificateArn(),
                    cloudFrontDistributionArn(regionResolver.getPartition(), userPoolDomain), certificateRegion());
        }
        LOG.infov("Deleted User Pool Domain: {0} for pool {1}", domain, userPoolId);
    }

    /**
     * Registers the domain on its certificate before the domain is stored or changed, so a
     * certificate that disappears between the check and the registration leaves nothing behind.
     */
    private void registerCertificateUse(String certificateArn, UserPoolDomain userPoolDomain) {
        try {
            acmService.addInUseBy(certificateArn, cloudFrontDistributionArn(regionResolver.getPartition(), userPoolDomain), certificateRegion());
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("InvalidParameterException", CERTIFICATE_NOT_USABLE, 400);
        }
    }

    /**
     * User pool custom domains are not available in AWS GovCloud (US) or in the AWS European
     * Sovereign Cloud: both guides say "Custom domains for user pools are not available"
     * (https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-cog.html,
     * https://docs.aws.eu/esc/latest/userguide/cognito.html). Nor in the China Regions, whose guides
     * say "Amazon Cognito User Pools are not currently available in the China (Beijing) Region"
     * (https://docs.amazonaws.cn/en_us/aws/latest/userguide/cognito.html) and "Amazon CloudFront in
     * the China Regions currently does not support Amazon Certificate Manager"
     * (https://docs.amazonaws.cn/en_us/aws/latest/userguide/cloudfront.html), so no ACM certificate
     * could front one. Prefix domains are. No source shows AWS's message for the refusal, so the
     * wording is Floci's own.
     */
    private static void requireCustomDomainsAvailable(String region) {
        AwsPartition partition = AwsPartitions.forRegionOrCommercial(region);
        if (CUSTOM_DOMAIN_UNAVAILABLE_PARTITIONS.contains(partition.id())) {
            throw new AwsException("InvalidParameterException",
                    "Custom domains for user pools are not available in partition " + partition.id() + ".", 400);
        }
    }

    /**
     * A custom domain is served by CloudFront, whose certificates live in the global Region of the
     * request's partition: {@code us-east-1} in {@code aws}, which is the one AWS's message names.
     */
    private String certificateRegion() {
        return regionResolver.getGlobalRegion();
    }

    /**
     * AWS accepts only an issued ACM certificate from that Region behind a custom domain, and answers
     * anything else with this one message. ACM finds a certificate by its id alone, so the ARN's
     * partition and account are checked here: a certificate in another partition or account is
     * never the caller's.
     */
    private void requireUsableCertificate(String certificateArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(certificateArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", CERTIFICATE_NOT_USABLE, 400);
        }
        if (!"acm".equals(arn.service()) || !certificateRegion().equals(arn.region())
                || !arn.partition().equals(regionResolver.getPartition())
                || !arn.accountId().equals(regionResolver.getAccountId())
                || !arn.resource().startsWith(AcmResourceType.CERTIFICATE.prefix())) {
            throw new AwsException("InvalidParameterException", CERTIFICATE_NOT_USABLE, 400);
        }
        Certificate certificate;
        try {
            certificate = acmService.describeCertificate(certificateArn, certificateRegion());
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("InvalidParameterException", CERTIFICATE_NOT_USABLE, 400);
        }
        if (certificate.getStatus() != CertificateStatus.ISSUED) {
            throw new AwsException("InvalidParameterException", CERTIFICATE_NOT_USABLE, 400);
        }
    }

    /**
     * What a custom domain registers on its certificate: the CloudFront distribution that serves
     * it, which is what ACM lists on AWS. Floci has no distribution object, so the id is the label
     * of the generated CloudFront name.
     */
    private static String cloudFrontDistributionArn(String partition, UserPoolDomain userPoolDomain) {
        String name = userPoolDomain.getCloudFrontDistribution();
        String id = name.substring(0, name.indexOf('.')).toUpperCase(Locale.ROOT);
        return AwsArnUtils.Arn.global(partition, "cloudfront", userPoolDomain.getAwsAccountId(),
                CloudFrontResourceType.DISTRIBUTION.prefix() + id).toString();
    }

    private String generateDomainVersion() {
        return DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now());
    }

    // ──────────────────────────── Log Delivery ────────────────────────────

    private static final Set<String> LOG_LEVELS = Set.of("ERROR", "INFO");
    private static final Set<String> LOG_EVENT_SOURCES = Set.of("userAuthEvents", "userNotification");
    private static final int MAX_LOG_CONFIGURATIONS = 2;

    /**
     * Replaces the pool's log configuration wholesale: AWS has no merge semantics here, and an
     * empty list is what clears it.
     */
    public UserPool setLogDeliveryConfiguration(String userPoolId, List<Map<String, Object>> logConfigurations) {
        validateLogConfigurations(logConfigurations);
        rejectUnusableEventSources(logConfigurations);

        synchronized (poolLock(userPoolId)) {
            UserPool pool = describeUserPool(userPoolId);
            pool.setLogConfigurations(new ArrayList<>(logConfigurations));
            poolStore.put(userPoolId, pool);
            return pool;
        }
    }

    public UserPool getLogDeliveryConfiguration(String userPoolId) {
        return describeUserPool(userPoolId);
    }

    /**
     * The shape checks AWS runs before it looks the pool up, so an oversized or malformed request
     * against a pool that does not exist reports the request problem rather than the missing pool.
     * Every violation is collected into one message, the list-length one ahead of the per-element
     * ones, the way the service reports them.
     */
    private void validateLogConfigurations(List<Map<String, Object>> configs) {
        if (configs == null) {
            throw validationErrors(List.of(
                    SmithyValidationErrors.notNull("logConfigurations")));
        }

        List<String> errors = new ArrayList<>();
        if (configs.size() > MAX_LOG_CONFIGURATIONS) {
            errors.add("Value '" + renderLogConfigurations(configs) + "' at 'logConfigurations' failed to "
                    + "satisfy constraint: Member must have length less than or equal to " + MAX_LOG_CONFIGURATIONS);
        }
        for (int i = 0; i < configs.size(); i++) {
            Map<String, Object> config = configs.get(i);
            collectLogMemberError(errors, config.get("LogLevel"), LOG_LEVELS, i, "logLevel", "[ERROR, INFO]");
            collectLogMemberError(errors, config.get("EventSource"), LOG_EVENT_SOURCES, i, "eventSource",
                    "[userAuthEvents, userNotification]");
        }
        if (!errors.isEmpty()) {
            throw validationErrors(errors);
        }
    }

    /**
     * Both complaints share one message, the missing-destination clause first, and each event
     * source is named once however many configurations carry it.
     *
     * <p>"more then once" is the service's own spelling, kept so the message matches byte for byte.
     */
    private void rejectUnusableEventSources(List<Map<String, Object>> configs) {
        Set<String> withoutDestination = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> duplicated = new LinkedHashSet<>();
        for (Map<String, Object> config : configs) {
            String eventSource = String.valueOf(config.get("EventSource"));
            if (!hasLogDestination(config)) {
                withoutDestination.add(eventSource);
            }
            if (!seen.add(eventSource)) {
                duplicated.add(eventSource);
            }
        }

        StringBuilder message = new StringBuilder();
        if (!withoutDestination.isEmpty()) {
            message.append(" Following event sources in request have no destination: ")
                    .append(new ArrayList<>(withoutDestination)).append(".");
        }
        if (!duplicated.isEmpty()) {
            message.append(" Following event sources appear more then once in a request: ")
                    .append(new ArrayList<>(duplicated)).append(".");
        }
        if (!message.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Request validation Failed." + message, 400);
        }
    }

    private static AwsException validationErrors(List<String> errors) {
        return SmithyValidationErrors.exception("InvalidParameterException", errors);
    }

    private static AwsException validationError(String violation) {
        return SmithyValidationErrors.exception("InvalidParameterException", violation);
    }

    /** Mirrors the request model's {@code toString}, which AWS embeds in the length-constraint message. */
    private String renderLogConfigurations(List<Map<String, Object>> configs) {
        List<String> rendered = new ArrayList<>();
        for (Map<String, Object> config : configs) {
            rendered.add("LogConfigurationType(logLevel=" + config.get("LogLevel")
                    + ", eventSource=" + config.get("EventSource")
                    + ", cloudWatchLogsConfiguration=" + renderLogDestination(
                            config.get("CloudWatchLogsConfiguration"), "CloudWatchLogsConfigurationType",
                            "LogGroupArn", "logGroupArn")
                    + ", s3Configuration=" + renderLogDestination(
                            config.get("S3Configuration"), "S3ConfigurationType", "BucketArn", "bucketArn")
                    + ", firehoseConfiguration=" + renderLogDestination(
                            config.get("FirehoseConfiguration"), "FirehoseConfigurationType",
                            "StreamArn", "streamArn")
                    + ")");
        }
        return "[" + String.join(", ", rendered) + "]";
    }

    private String renderLogDestination(Object value, String typeName, String requestMember, String modelMember) {
        if (!(value instanceof Map<?, ?> destination)) {
            return "null";
        }
        return typeName + "(" + modelMember + "=" + destination.get(requestMember) + ")";
    }

    private boolean hasLogDestination(Map<String, Object> config) {
        return config.get("CloudWatchLogsConfiguration") != null
                || config.get("FirehoseConfiguration") != null
                || config.get("S3Configuration") != null;
    }

    /** AWS reports the offending member with a 1-based index, e.g. {@code logConfigurations.1.member.logLevel}. */
    private void collectLogMemberError(List<String> errors, Object value, Set<String> allowed, int index,
                                       String member, String enumSet) {
        if (value == null || !allowed.contains(String.valueOf(value))) {
            errors.add("Value '" + value + "' at 'logConfigurations." + (index + 1) + ".member." + member
                    + "' failed to satisfy constraint: Member must satisfy enum value set: " + enumSet);
        }
    }

    // ──────────────────────────── Users ────────────────────────────

    public CognitoUser adminCreateUser(String userPoolId, String username, Map<String, String> attributes,
                                       String temporaryPassword) {
        return adminCreateUser(userPoolId, username, attributes, temporaryPassword, null);
    }

    /**
     * AdminCreateUser with optional MessageAction.
     *
     * <p>Without a {@code temporaryPassword}, Cognito generates one, unless the pool offers
     * passwordless sign-in, where the user is created {@code CONFIRMED} with no password. A user
     * with a password starts in {@code FORCE_CHANGE_PASSWORD}.</p>
     *
     * <p>{@code messageAction = null} sends the invitation; {@code "SUPPRESS"} sends nothing.
     * {@code "RESEND"} gives an existing {@code FORCE_CHANGE_PASSWORD} user a new temporary
     * password, the requested one or a generated one, and sends the invitation again.</p>
     */
    public CognitoUser adminCreateUser(String userPoolId,
                                       String username,
                                       Map<String, String> attributes,
                                       String temporaryPassword,
                                       String messageAction) {
        return adminCreateUser(userPoolId, username, attributes, temporaryPassword, messageAction, false);
    }

    public CognitoUser adminCreateUser(String userPoolId,
                                       String username,
                                       Map<String, String> attributes,
                                       String temporaryPassword,
                                       String messageAction,
                                       boolean forceAliasCreation) {
        return adminCreateUser(userPoolId, username, attributes, temporaryPassword, messageAction,
                forceAliasCreation, List.of(), Map.of(), Map.of());
    }

    /**
     * AdminCreateUser with the request's {@code DesiredDeliveryMediums} for the invitation, where an
     * empty list means AWS's default, {@code SMS}, and its {@code ValidationData} and
     * {@code ClientMetadata}, which reach only the Lambda triggers and are never stored.
     */
    public CognitoUser adminCreateUser(String userPoolId,
                                       String username,
                                       Map<String, String> attributes,
                                       String temporaryPassword,
                                       String messageAction,
                                       boolean forceAliasCreation,
                                       List<String> desiredDeliveryMediums,
                                       Map<String, String> validationData,
                                       Map<String, String> clientMetadata) {
        validateMessageAction(messageAction);
        List<String> deliveryMediums = invitationDeliveryMediums(desiredDeliveryMediums);
        // Locked on the requested username/alias (not yet resolved to a canonical id, since
        // an alias pool doesn't have one until creation), so two concurrent requests for the
        // same identifier can't both pass the existence/alias check and create duplicates.
        Object lock = userLock(userPoolId, username);
        if ("RESEND".equals(messageAction)) {
            return resendInvitation(userPoolId, username, temporaryPassword, clientMetadata, deliveryMediums, lock);
        }

        // The PreSignUp and CustomMessage triggers run with no lock held: a function can call back
        // into the pool, and a call that needs the same lock stripe would wait until the invocation
        // timed out. A taken username or alias is refused before the triggers see the request, and
        // checked again under the lock once they return, since users can change while they run.
        UserPool pool = describeUserPool(userPoolId);
        // Claimed before the username is checked, so an overlapping request for it is refused here
        // rather than passing the check while this one is in its trigger and invoking the trigger
        // again. That includes a function calling back for the username it was given.
        String inFlightKey = regionResolver.getAccountId() + "::" + userKey(userPoolId, signInKey(pool, username));
        if (!userCreatesInFlight.add(inFlightKey)) {
            throw new AwsException("UsernameExistsException", "User account already exists", 400);
        }
        try {
            requireNoAliasFormat(pool, username);
            requireUsernameAvailable(pool, username);
            requireAliasesAvailable(pool, username, attributes, forceAliasCreation);
            String sub = attributes == null || usesAliasUsernames(pool) ? null : attributes.get("sub");
            return withUnusedSub(pool, sub, () -> {
                String password = initialPassword(pool, temporaryPassword);
                CognitoUser user = newAdminCreatedUser(pool, username, attributes, password);
                requireUnusedIdentities(pool, user.getUsername(), user.getAttributes());

                // Before anything is stored, so a trigger that refuses the user leaves the pool unchanged.
                authFlowHandler.firePreSignUpForAdminCreateUser(pool, user, validationData, clientMetadata);
                Invitation invitation = "SUPPRESS".equals(messageAction) ? null : new Invitation(password,
                        deliveryMediums, invitationCustomMessage(pool, user, deliveryMediums, clientMetadata));

                synchronized (aliasLocks.lockFor(userPoolId)) {
                    requireAliasesAvailable(pool, username, user.getAttributes(), forceAliasCreation);
                    synchronized (lock) {
                        storeAdminCreatedUserUnderUserLock(userPoolId, username, user, invitation);
                    }
                    takeVerifiedAliases(pool, user);
                    return user;
                }
            });
        } finally {
            userCreatesInFlight.remove(inFlightKey);
        }
    }

    private static void validateMessageAction(String messageAction) {
        if (messageAction != null && !MESSAGE_ACTIONS.contains(messageAction)) {
            throw validationError(
                    "Value '" + messageAction + "' at 'messageAction' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: [RESEND, SUPPRESS]");
        }
    }

    /** The request's {@code DesiredDeliveryMediums}, or {@code SMS}, AWS's default, when it names none. */
    private static List<String> invitationDeliveryMediums(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of("SMS");
        }
        if (!DELIVERY_MEDIUMS.containsAll(requested)) {
            throw validationError(
                    "Value '" + requested + "' at 'desiredDeliveryMediums' failed to "
                            + "satisfy constraint: Member must satisfy constraint: "
                            + "[Member must satisfy enum value set: [SMS, EMAIL]]");
        }
        return requested;
    }

    private CognitoUser resendInvitation(String userPoolId, String username, String temporaryPassword,
                                         Map<String, String> clientMetadata, List<String> deliveryMediums,
                                         Object lock) {
        // The CustomMessage trigger runs with no lock held, as on create; the user is read again
        // under the lock before anything changes.
        UserPool pool = describeUserPool(userPoolId);
        CognitoUser target = resendTarget(pool, username);
        Map<String, Object> customMessage = invitationCustomMessage(pool, target, deliveryMediums, clientMetadata);
        synchronized (lock) {
            return resendInvitationUnderUserLock(userPoolId, username, temporaryPassword, deliveryMediums,
                    customMessage);
        }
    }

    private CognitoUser resendInvitationUnderUserLock(String userPoolId, String username, String temporaryPassword,
                                                      List<String> deliveryMediums,
                                                      Map<String, Object> customMessage) {
        UserPool pool = describeUserPool(userPoolId);
        CognitoUser existing = resendTarget(pool, username);
        // "RESEND ... to reset the temporary-password duration with a new temporary password".
        String password = temporaryPassword != null && !temporaryPassword.isEmpty()
                ? temporaryPassword : generateTemporaryPassword(pool);
        // Checked and sent before the stored user changes, so a refused password or a failed
        // delivery leaves the user's current temporary password working.
        validatePasswordAgainstPolicy(pool, existing, password, CREATED_PASSWORD_REFUSED);
        deliverInvitation(pool, existing, new Invitation(password, deliveryMediums, customMessage));
        updateUserPassword(existing, password, CREATED_PASSWORD_REFUSED);
        existing.setTemporaryPassword(true);
        existing.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, existing.getUsername()), existing);
        LOG.infov("Resent invitation for user {0} in pool {1}", existing.getUsername(), userPoolId);
        return existing;
    }

    /** The user a RESEND for {@code username} names, refused unless it awaits its first sign-in. */
    private CognitoUser resendTarget(UserPool pool, String username) {
        CognitoUser existing = findUserByUsername(pool, username);
        if (usesAliasUsernames(pool) && existing == null) {
            existing = findUserByAlias(pool.getId(), aliasAttributeForValue(pool, username), username);
        }
        if (existing == null) {
            throw CognitoErrors.userNotFound();
        }
        if (!"FORCE_CHANGE_PASSWORD".equals(existing.getUserStatus())) {
            final String userStateExceptionMessage = """
                    User is in %s state and cannot be resent an invitation.
                    """.formatted(existing.getUserStatus());
            throw new AwsException("UnsupportedUserStateException", userStateExceptionMessage, 400);
        }
        return existing;
    }

    /**
     * Refuses an AdminCreateUser for {@code username} when a user already has it as their username
     * or, in a {@code UsernameAttributes} pool, as their sign-in email or phone number. AWS answers
     * {@code UsernameExistsException} there whether or not the address is verified, and
     * ForceAliasCreation does not move it to the new user.
     */
    private void requireUsernameAvailable(UserPool pool, String username) {
        CognitoUser existing = findUserByUsername(pool, username);
        if (usesAliasUsernames(pool) && existing == null) {
            existing = findUserByAlias(pool.getId(), aliasAttributeForValue(pool, username), username);
        }
        if (existing != null) {
            throw new AwsException("UsernameExistsException", "User account already exists", 400);
        }
    }

    /**
     * Refuses an AdminCreateUser whose verified address or number is another user's alias, unless
     * {@code ForceAliasCreation} is set: "the API call will migrate the alias from the previous user to the newly
     * created user". The reference names {@code AliasExistsException} for the refusal; AWS answers as for a taken
     * username. It moves no {@code preferred_username}, so one that names another user is refused either way, and so
     * is a username that is another user's {@code preferred_username}.
     */
    private void requireAliasesAvailable(UserPool pool, String username, Map<String, String> attributes,
                                         boolean forceAliasCreation) {
        if (!forceAliasCreation && attributes != null && holdsAliasOfAnother(pool, username, attributes)
                || namesAnotherUser(pool, username, username)
                || attributes != null && namesAnotherUser(pool, username, attributes.get("preferred_username"))) {
            throw new AwsException("UsernameExistsException", "User account already exists", 400);
        }
    }

    /**
     * The new user's password: the requested one, or a generated one unless the pool offers
     * passwordless sign-in, where the user gets none. "If you don't specify a value, Amazon Cognito
     * generates one for you unless you have passwordless options active for your user pool."
     */
    private String initialPassword(UserPool pool, String temporaryPassword) {
        if (temporaryPassword != null && !temporaryPassword.isEmpty()) {
            return temporaryPassword;
        }
        return passwordlessFactors(pool).isEmpty() ? generateTemporaryPassword(pool) : null;
    }

    /**
     * The passwordless first factors the pool offers, an email or SMS one-time password. A passkey
     * does not count: AWS still needs a password for a user whose only factors are a password and
     * a passkey. As in USER_AUTH, a Lite pool offers none.
     */
    private static List<String> passwordlessFactors(UserPool pool) {
        if ("LITE".equals(pool.getUserPoolTier())) {
            return List.of();
        }
        List<String> factors = new ArrayList<>(CognitoAuthFlowHandler.allowedFirstAuthFactors(pool));
        factors.retainAll(List.of("EMAIL_OTP", "SMS_OTP"));
        return factors;
    }

    /**
     * A temporary password that meets any password policy: the policy's minimum length, and at
     * least eight characters, with an uppercase and a lowercase letter, a digit and a symbol.
     * Secrets Manager's punctuation is the same set as Cognito's password symbols.
     */
    @SuppressWarnings("unchecked")
    private String generateTemporaryPassword(UserPool pool) {
        int minimumLength = 0;
        if (pool.getPolicies() != null && pool.getPolicies().get("PasswordPolicy") instanceof Map<?, ?> policy) {
            minimumLength = policyInt((Map<String, Object>) policy, "MinimumLength");
        }
        return RandomPasswordGenerator.generate(MAPPER.createObjectNode()
                .put("PasswordLength", Math.max(GENERATED_PASSWORD_MINIMUM_LENGTH, minimumLength)));
    }

    private CognitoUser newAdminCreatedUser(UserPool pool, String username, Map<String, String> attributes,
                                            String password) {
        Map<String, String> resolvedAttributes = attributes == null
                ? new HashMap<>() : new HashMap<>(attributes);

        String canonicalUsername = username;
        if (usesAliasUsernames(pool)) {
            resolvedAttributes.put(aliasAttributeForValue(pool, username), username);
            canonicalUsername = UUID.randomUUID().toString();
            resolvedAttributes.put("sub", canonicalUsername);
        }

        validateSchemaAttributes(pool, resolvedAttributes);
        requireNoAliasFormatPreferred(pool, resolvedAttributes);
        validateEmailAttribute(resolvedAttributes, false);

        CognitoUser user = new CognitoUser();
        user.setUsername(canonicalUsername);
        user.setUserPoolId(pool.getId());
        user.getAttributes().putAll(resolvedAttributes);

        // Ensure sub attribute is present
        if (!user.getAttributes().containsKey("sub")) {
            user.getAttributes().put("sub", UUID.randomUUID().toString());
        }

        if (password != null) {
            updateUserPassword(user, password, CREATED_PASSWORD_REFUSED);
            user.setTemporaryPassword(true);
            user.setUserStatus("FORCE_CHANGE_PASSWORD");
        } else {
            requirePasswordlessSignInAttribute(pool, user);
            requireSchemaRequiredAttributes(pool, user);
        }
        return user;
    }

    /**
     * "To create a user without a password, you must provide attribute values for an available
     * passwordless sign-in factor": an email address for EMAIL_OTP, a phone number for SMS_OTP.
     */
    private void requirePasswordlessSignInAttribute(UserPool pool, CognitoUser user) {
        List<String> attributes = new ArrayList<>();
        for (String factor : passwordlessFactors(pool)) {
            attributes.add("EMAIL_OTP".equals(factor) ? "email" : "phone_number");
        }
        if (attributes.stream().noneMatch(attribute -> user.getAttributes().get(attribute) != null)) {
            throw new AwsException("InvalidParameterException",
                    "A user without a password needs a value for " + String.join(" or ", attributes) + ".", 400);
        }
    }

    /**
     * "When you create a user without a password, your request only succeeds if the user provides
     * values for all attributes that you have marked as required in your user pool." A user with a
     * temporary password may leave them out and supply them at the NEW_PASSWORD_REQUIRED challenge.
     */
    private static void requireSchemaRequiredAttributes(UserPool pool, CognitoUser user) {
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> attribute : CognitoStandardAttributes.merge(pool.getSchemaAttributes())) {
            String name = String.valueOf(attribute.get("Name"));
            String value = user.getAttributes().get(name);
            if (isRequired(attribute) && (value == null || value.isEmpty())) {
                missing.add(name + ": The attribute is required");
            }
        }
        if (!missing.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "Attributes did not conform to the schema: " + String.join(", ", missing), 400);
        }
    }

    /**
     * What the invitation for a new or resent user needs: the temporary password it carries,
     * {@code null} for a user without one, the mediums it goes to, and the CustomMessage trigger's
     * response, {@code null} when the trigger is not configured or failed.
     */
    private record Invitation(String temporaryPassword, List<String> deliveryMediums,
                              Map<String, Object> customMessage) {
    }

    /** The CustomMessage trigger's response, fired only when the invitation has somewhere to go. */
    private Map<String, Object> invitationCustomMessage(UserPool pool, CognitoUser user, List<String> deliveryMediums,
                                                        Map<String, String> clientMetadata) {
        if (messageDispatcher == null || !CognitoMessageDispatcher.hasInvitationRecipient(user, deliveryMediums)) {
            return null;
        }
        return authFlowHandler.fireCustomMessageForAdminCreateUser(pool, user, clientMetadata);
    }

    private void deliverInvitation(UserPool pool, CognitoUser user, Invitation invitation) {
        if (invitation == null || messageDispatcher == null) {
            return;
        }
        try {
            messageDispatcher.dispatchInvitation(pool, user, invitation.temporaryPassword(),
                    invitation.deliveryMediums(), invitation.customMessage());
        } catch (CognitoSmsRole.RefusedException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to deliver the invitation for user {0} in pool {1}",
                    user.getUsername(), pool.getId());
            throw new AwsException("CodeDeliveryFailureException", "Failed to deliver the message.", 400);
        }
    }

    private void storeAdminCreatedUserUnderUserLock(String userPoolId, String username, CognitoUser user,
                                                    Invitation invitation) {
        // Read again under the lock rather than reused from before the triggers: while they ran, the
        // pool may have been deleted or another request may have taken the username.
        UserPool pool = describeUserPool(userPoolId);
        requireUsernameAvailable(pool, username);
        if (!user.getAttributes().containsKey(IDENTITIES_ATTRIBUTE)) {
            deliverAndStore(pool, user, invitation);
            return;
        }
        synchronized (identityLinkLock) {
            requireUnusedIdentities(pool, user.getUsername(), user.getAttributes());
            deliverAndStore(pool, user, invitation);
        }
    }

    /**
     * The invitation is sent once nothing else can refuse the request and before anything is stored, so a failed
     * delivery leaves no user behind.
     */
    private void deliverAndStore(UserPool pool, CognitoUser user, Invitation invitation) {
        deliverInvitation(pool, user, invitation);
        userStore.put(userKey(pool.getId(), user.getUsername()), user);
        LOG.infov("Created user {0} in pool {1}", user.getUsername(), pool.getId());
    }

    /**
     * Creates the user a UserMigration function answers. With {@code forceAliasCreation} an alias of another user
     * moves to this one; without it "the user isn't migrated and an error is returned to the client app".
     */
    void adminCreateMigratedUser(String userPoolId, String username, String password,
                                 Map<String, String> attributes, String finalUserStatus,
                                 boolean forceAliasCreation) {
        synchronized (aliasLocks.lockFor(userPoolId)) {
            UserPool pool = describeUserPool(userPoolId);
            if (attributes != null && (!forceAliasCreation && holdsAliasOfAnother(pool, username, attributes)
                    || namesAnotherUser(pool, username, attributes.get("preferred_username")))) {
                throw aliasExists();
            }
            CognitoUser user;
            synchronized (userLock(userPoolId, username)) {
                synchronized (identityLinkLock) {
                    user = adminCreateMigratedUserUnderUserLock(userPoolId, username, password, attributes,
                            finalUserStatus);
                }
            }
            takeVerifiedAliases(pool, user);
        }
    }

    private CognitoUser adminCreateMigratedUserUnderUserLock(String userPoolId, String username, String password,
                                  Map<String, String> attributes, String finalUserStatus) {
        UserPool pool = describeUserPool(userPoolId);
        boolean aliasPool = usesAliasUsernames(pool);

        Map<String, String> resolvedAttributes = attributes == null
                ? new HashMap<>() : new HashMap<>(attributes);
        String answeredUsername = resolvedAttributes.remove("username");
        boolean hasAliasAttributes = pool.getAliasAttributes() != null && !pool.getAliasAttributes().isEmpty();
        if (answeredUsername != null && !hasAliasAttributes && !answeredUsername.equals(username)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid user attributes: username: must match the username of the request.", 400);
        }
        validateSchemaAttributes(pool, resolvedAttributes);

        CognitoUser existing;
        String canonicalUsername;
        if (aliasPool) {
            String aliasAttribute = aliasAttributeForValue(pool, username);
            resolvedAttributes.put(aliasAttribute, username);
            existing = findUserByAlias(userPoolId, aliasAttribute, username);
            canonicalUsername = existing != null ? existing.getUsername() : UUID.randomUUID().toString();
            resolvedAttributes.put("sub", canonicalUsername);
        } else {
            existing = findUserByUsername(pool, username);
            canonicalUsername = existing == null ? username : existing.getUsername();
            if (existing != null) {
                resolvedAttributes.put("sub", subjectOf(existing));
            }
        }
        requireUnusedIdentities(pool, canonicalUsername, resolvedAttributes);
        String key = userKey(userPoolId, canonicalUsername);

        CognitoUser user = existing != null ? existing : new CognitoUser();
        user.setUsername(canonicalUsername);
        user.setUserPoolId(userPoolId);
        user.getAttributes().putAll(resolvedAttributes);
        if (!user.getAttributes().containsKey("sub")) {
            user.getAttributes().put("sub", UUID.randomUUID().toString());
        }
        if (password != null && !password.isEmpty()) {
            // "If the password doesn't meet the password policy that you configured, Amazon Cognito still accepts the
            // password so that it can continue to migrate the user."
            setUserPassword(describeUserPool(userPoolId), user, password);
            user.setTemporaryPassword(false);
        }
        user.setUserStatus(finalUserStatus == null ? "CONFIRMED" : finalUserStatus);
        user.setEnabled(true);
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);

        String newSub = existing != null || aliasPool ? null : resolvedAttributes.get("sub");
        withUnusedSub(pool, newSub, () -> {
            userStore.put(key, user);
            return user;
        });
        LOG.infov("Migrated user {0} into pool {1} (status={2})", canonicalUsername, userPoolId, user.getUserStatus());
        return user;
    }

    public void adminUserGlobalSignOut(String userPoolId, String username) {
        // Validate user exists
        CognitoUser user = adminGetUser(userPoolId, username);

        // Revoke all tokens for this user
        revokeAllUserTokens(userPoolId, user.getUsername());

        LOG.infov("AdminUserGlobalSignOut: revoked all tokens for user {0} in pool {1}", user.getUsername(), userPoolId);
    }

    /**
     * GlobalSignOut — the self-service counterpart to AdminUserGlobalSignOut, authenticated
     * with the caller's access token instead of admin credentials. Invalidates the access,
     * ID, and refresh tokens Cognito issued to the user, matching AWS behavior.
     */
    public void globalSignOut(String accessToken) {
        if (accessToken == null || accessToken.isEmpty()) {
            throw validationError(
                    "Value at 'accessToken' failed to satisfy constraint: Member must not be null");
        }

        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();
        CognitoUser user;
        try {
            user = adminGetUser(poolId, username);
        } catch (AwsException e) {
            if ("UserNotFoundException".equals(e.getErrorCode())
                    || "ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
            }
            throw e;
        }

        revokeAllUserTokens(poolId, user.getUsername());

        LOG.infov("GlobalSignOut: revoked all tokens for user {0} in pool {1}", user.getUsername(), poolId);
    }

    /**
     * DeleteUser: the self-service counterpart to AdminDeleteUser, authenticated with the caller's
     * access token instead of admin credentials. Deletes the user profile and removes them from all
     * groups, matching AWS behavior.
     */
    public void deleteUser(String accessToken) {
        if (accessToken == null || accessToken.isEmpty()) {
            throw validationError(
                    "Value at 'accessToken' failed to satisfy constraint: Member must not be null");
        }

        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();
        try {
            adminDeleteUser(poolId, username);
        } catch (AwsException e) {
            if ("UserNotFoundException".equals(e.getErrorCode())
                    || "ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
            }
            throw e;
        }

        LOG.infov("DeleteUser: deleted user {0} in pool {1}", username, poolId);
    }

    /**
     * {@link #adminGetUser} for the public operations that name the user by {@code ClientId} and
     * {@code Username} rather than by pool, which report a miss as the pair not being found.
     */
    private CognitoUser adminGetUserForClient(String userPoolId, String username) {
        try {
            return adminGetUser(userPoolId, username);
        } catch (AwsException e) {
            if ("UserNotFoundException".equals(e.getErrorCode())) {
                throw CognitoErrors.usernameClientNotFound();
            }
            throw e;
        }
    }

    /** As {@link #adminGetUserForClient}, but null for a username no user has when the client hides that. */
    private CognitoUser userUnlessHidden(UserPoolClient client, String username) {
        try {
            return adminGetUserForClient(client.getUserPoolId(), username);
        } catch (AwsException e) {
            if (blankToNull(username) != null && CognitoErrors.hidesUnknownUser(client, e)) {
                return null;
            }
            throw e;
        }
    }

    public CognitoUser adminGetUser(String userPoolId, String username) {
        UserPool pool = poolStore.get(userPoolId).orElseThrow(
                () -> userPoolNotFound(userPoolId));
        LinkedHashMap<String, CognitoUser> matches = new LinkedHashMap<>();
        userStore.get(userKey(userPoolId, username))
                .ifPresent(u -> matches.put(u.getUsername(), u));
        String prefix = userPoolId + "::";
        userStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(u -> matchesAliasOrUsernameAttribute(pool, u, username))
                .forEach(u -> matches.putIfAbsent(u.getUsername(), u));
        if (matches.isEmpty()) {
            throw CognitoErrors.userNotFound();
        }
        if (matches.size() > 1) {
            throw new AwsException("InvalidParameterException",
                    "Multiple users found for the supplied username", 400);
        }
        return matches.values().iterator().next();
    }

    public void adminDeleteUser(String userPoolId, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminDeleteUserUnderUserLock(userPoolId, resolvedUser.getUsername());
        }
    }

    private void adminDeleteUserUnderUserLock(String userPoolId, String username) {
        CognitoUser user = adminGetUser(userPoolId, username);
        deleteUserRecordAndGroups(userPoolId, user);
    }

    /** The {@code sub} of a user: the attribute, else the username. */
    static String subjectOf(CognitoUser user) {
        return user.getAttributes().getOrDefault("sub", user.getUsername());
    }

    /** A user's sub and identities do not change directly: a write or a delete of either is refused. */
    static void requireMutableAttributes(Iterable<String> attributeNames) {
        for (String name : attributeNames) {
            if (isNonMutable(name)) {
                throw nonMutableAttribute(name);
            }
        }
    }

    private static boolean isNonMutable(String name) {
        return "sub".equals(name) || IDENTITIES_ATTRIBUTE.equals(name);
    }

    /**
     * A pool attribute declared {@code Mutable: false} keeps the value it was given: an update or a delete of it is
     * refused with AWS's recorded text for a standard attribute (recorded for both update paths; a delete has none).
     */
    private static void requireMutableInPool(UserPool pool, Iterable<String> attributeNames) {
        for (String name : attributeNames) {
            if (isImmutableInPool(pool, name)) {
                throw immutableAttributeRefused(name);
            }
        }
    }

    /**
     * What a NEW_PASSWORD_REQUIRED answer may change. A required attribute the user lacks is given there, since the
     * first sign-in cannot finish without it; a required attribute that has a value keeps it, and a blank value would
     * delete it. An immutable attribute is written only at creation, so the answer takes one only when it is required
     * and the user lacks a value; any other immutable attribute is refused.
     */
    private static void requireNewPasswordAttributes(UserPool pool, CognitoUser user,
                                                     Map<String, String> attributes) {
        List<Map<String, Object>> schema = CognitoStandardAttributes.merge(pool.getSchemaAttributes());
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            String name = attribute.getKey();
            String value = attribute.getValue();
            Map<String, Object> definition = schema.stream()
                    .filter(candidate -> Objects.equals(name, candidate.get("Name")))
                    .findFirst()
                    .orElse(Map.of());
            boolean required = isRequired(definition);
            boolean immutable = isImmutable(definition);
            String current = user.getAttributes().get(name);
            boolean hasValue = current != null && !current.isBlank();
            if (required && hasValue) {
                if (value == null || value.isBlank()) {
                    throw new AwsException("InvalidParameterException",
                            "user." + name + ": Required attribute cannot be deleted.\n", 400);
                }
                if (!value.equals(current)) {
                    throw new AwsException("InvalidParameterException",
                            "user." + name + ": Attribute cannot be updated.\n", 400);
                }
            }
            if (immutable && !(required && !hasValue)) {
                throw immutableAttributeRefused(name);
            }
        }
    }

    /** The attribute names a client's read or write list stands for: oidc:profile stands for the profile attributes. */
    private static Set<String> namesAClientListStands(List<String> clientList) {
        Set<String> names = new HashSet<>();
        for (String name : clientList) {
            if ("oidc:profile".equals(name)) {
                names.addAll(OIDC_PROFILE_ATTRIBUTES);
            } else {
                names.add(name);
            }
        }
        return names;
    }

    private static void requireWritableByClient(UserPool pool, UserPoolClient client, Map<String, String> attributes) {
        attributes.forEach((name, value) -> {
            if (!isWritableByClient(pool, client, name, value)) {
                throw new AwsException("NotAuthorizedException",
                        "A client attempted to write unauthorized attribute", 400);
            }
        });
    }

    /**
     * A client whose WriteAttributes names attributes writes only those and gives values to the pool's required ones:
     * "All app clients can write user pool required attributes" (Cognito Developer Guide). A blank value deletes, so it
     * needs the list. An unset or empty list writes all. Developer-only attributes "are read-only to all app clients"
     * (SchemaAttributeType).
     */
    private static boolean isWritableByClient(UserPool pool, UserPoolClient client, String name, String value) {
        if (isDeveloperOnly(pool, name)) {
            return false;
        }
        List<String> writable = client == null ? null : client.getWriteAttributes();
        return writable == null || writable.isEmpty() || namesAClientListStands(writable).contains(name)
                || value != null && !value.isBlank() && isRequiredInPool(pool, name);
    }

    /**
     * What a provider's attribute mapping writes through a client: "If your IdP sends a value for a mapped non-writable
     * attribute, Amazon Cognito doesn't set the attribute value and proceeds with authentication" (Cognito Developer
     * Guide). No client's list can name email_verified or phone_number_verified, so each goes with what it verifies.
     */
    private static Map<String, String> writableByClient(UserPool pool, UserPoolClient client,
                                                        Map<String, String> mappedAttributes) {
        Map<String, String> written = new LinkedHashMap<>(mappedAttributes);
        written.keySet().removeIf(name -> {
            String asked = VERIFIED_ALIASES.stream().filter(alias -> name.equals(alias + "_verified")).findFirst()
                    .orElse(name);
            return !isWritableByClient(pool, client, asked, mappedAttributes.get(asked));
        });
        return written;
    }

    /**
     * The required attributes the user has no value for, as a JSON list of {@code userAttributes.<name>}: the form the
     * SDKs strip the prefix from. For the NEW_PASSWORD_REQUIRED challenge.
     */
    static String requiredAttributesLacking(UserPool pool, CognitoUser user) {
        List<String> names = CognitoStandardAttributes.merge(pool.getSchemaAttributes()).stream()
                .filter(CognitoService::isRequired)
                .map(attribute -> (String) attribute.get("Name"))
                .filter(name -> {
                    String value = user.getAttributes().get(name);
                    return value == null || value.isBlank();
                })
                .map(name -> "userAttributes." + name)
                .toList();
        return MAPPER.writeValueAsString(names);
    }

    private static boolean isImmutableInPool(UserPool pool, String name) {
        return CognitoStandardAttributes.merge(pool.getSchemaAttributes()).stream()
                .anyMatch(attribute -> Objects.equals(name, attribute.get("Name")) && isImmutable(attribute));
    }

    private static boolean isRequiredInPool(UserPool pool, String name) {
        return CognitoStandardAttributes.merge(pool.getSchemaAttributes()).stream()
                .anyMatch(attribute -> Objects.equals(name, attribute.get("Name")) && isRequired(attribute));
    }

    private static boolean isDeveloperOnly(UserPool pool, String name) {
        return name != null && name.startsWith("dev:")
                || CognitoStandardAttributes.merge(pool.getSchemaAttributes()).stream()
                        .anyMatch(attribute -> Objects.equals(name, attribute.get("Name"))
                                && Boolean.parseBoolean(String.valueOf(attribute.get("DeveloperOnlyAttribute"))));
    }

    // A template may give both flags as text.
    private static boolean isRequired(Map<String, Object> schemaAttribute) {
        return Boolean.parseBoolean(String.valueOf(schemaAttribute.get("Required")));
    }

    private static boolean isImmutable(Map<String, Object> schemaAttribute) {
        return "false".equalsIgnoreCase(String.valueOf(schemaAttribute.get("Mutable")));
    }

    private static AwsException immutableAttributeRefused(String name) {
        return new AwsException("InvalidParameterException", "user." + name + ": Attribute cannot be updated.\n", 400);
    }

    private static AwsException nonMutableAttribute(String name) {
        return new AwsException("InvalidParameterException", "Cannot modify the non-mutable attribute " + name, 400);
    }

    private record SubClaim(String accountId, String userPoolId, String sub) {
    }

    /**
     * Creates a user with the {@code sub} its request gives, {@code null} for none. A sub names one user of the pool,
     * so one that a user of the pool has is refused. So is one that another creation in progress gives, because that
     * creation has not stored its user while its trigger runs.
     */
    private CognitoUser withUnusedSub(UserPool pool, String sub, Supplier<CognitoUser> creation) {
        if (sub == null) {
            return creation.get();
        }
        SubClaim claim = new SubClaim(regionResolver.getAccountId(), pool.getId(), sub);
        if (!subClaims.add(claim)) {
            throw nonMutableAttribute("sub");
        }
        try {
            if (usersOf(pool).anyMatch(user -> sub.equals(subjectOf(user)))) {
                throw nonMutableAttribute("sub");
            }
            return creation.get();
        } finally {
            subClaims.remove(claim);
        }
    }

    /**
     * Refuses {@code attributes} for {@code username} that name an identity another user of the pool has: an identity
     * is that of one user, as for AdminLinkProviderForUser. Asked under {@link #identityLinkLock} when the user is
     * stored.
     */
    private void requireUnusedIdentities(UserPool pool, String username, Map<String, String> attributes) {
        ArrayNode identities = readIdentities(username, attributes.get(IDENTITIES_ATTRIBUTE));
        if (identities.isEmpty()) {
            return;
        }
        List<CognitoUser> others = usersOf(pool).filter(user -> !username.equals(user.getUsername())).toList();
        for (JsonNode identity : identities) {
            String providerName = JsonNodes.asText(identity.path("providerName"), "");
            String userId = JsonNodes.asText(identity.path("userId"), "");
            if (!providerName.isEmpty() && !userId.isEmpty()
                    && others.stream().anyMatch(user -> hasIdentity(user, providerName, userId))) {
                throw nonMutableAttribute(IDENTITIES_ATTRIBUTE);
            }
        }
    }

    private Stream<CognitoUser> usersOf(UserPool pool) {
        String prefix = pool.getId() + "::";
        // A pool's ID may hold "::" too, so the prefix alone can match a user of another pool.
        return userStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(user -> pool.getId().equals(user.getUserPoolId()));
    }

    /** A federated user's sub and identities are Cognito's: a mapping that names one of them is not written. */
    static void putFederatedAttributes(CognitoUser user, Map<String, String> mappedAttributes) {
        mappedAttributes.forEach((name, value) -> {
            if (!isNonMutable(name)) {
                user.getAttributes().put(name, value);
            }
        });
    }

    /**
     * Whether what was issued to the user named {@code username}, with {@code subject} and at {@code issuedAt}, belongs
     * to another user now: a deleted user's session, code or cookie, once a user of the name exists again. A user that
     * does not exist has nothing issued to another user here. A record with no subject, stored before subjects were,
     * is matched by time instead: the user was created at or after the second it was issued.
     */
    boolean issuedToAnotherUser(String userPoolId, String username, String subject, Instant issuedAt) {
        CognitoUser user = userNamed(userPoolId, username);
        if (user == null) {
            return false;
        }
        if (subject != null) {
            return !subject.equals(subjectOf(user));
        }
        return issuedAt != null && user.getCreationDate() >= issuedAt.getEpochSecond();
    }

    /**
     * The user {@code username} names now, as {@link #adminGetUser} resolves it, which a preferred username or alias
     * also takes; null when no user does. A check of a record compares the subject with this user's, so a deleted
     * user's record does not answer for the user a preferred username of the same name now gives.
     */
    CognitoUser userNamed(String userPoolId, String username) {
        try {
            return adminGetUser(userPoolId, username);
        } catch (AwsException e) {
            if ("UserNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /** The {@code sub} a record made now is held to: that of the user {@code username} names, or null for none. */
    String subjectNamed(String userPoolId, String username) {
        CognitoUser user = userNamed(userPoolId, username);
        return user == null ? null : subjectOf(user);
    }

    private void deleteUserRecordAndGroups(String userPoolId, CognitoUser user) {
        // Every code the user was sent, of every purpose, goes with the user: none can answer for a user of the name.
        if (verificationCodeService != null) {
            for (VerificationCode.Purpose purpose : VerificationCode.Purpose.values()) {
                verificationCodeService.invalidatePrevious(userPoolId, user.getUsername(), purpose);
            }
        }
        String cutoffJti = deletedCutoffJti(user.getUsername());
        revokedTokenStore.put(revokedTokenKey(userPoolId, cutoffJti), new RevokedTokenInfo(cutoffJti, "deleted",
                user.getUsername(), userPoolId, System.currentTimeMillis(), Long.MAX_VALUE));
        for (String groupName : new ArrayList<>(user.getGroupNames())) {
            groupStore.get(groupKey(userPoolId, groupName)).ifPresent(group -> {
                group.removeUserName(user.getUsername());
                group.setLastModifiedDate(System.currentTimeMillis() / 1000L);
                groupStore.put(groupKey(userPoolId, groupName), group);
            });
        }
        userStore.delete(userKey(userPoolId, user.getUsername()));
        deleteAuthEventsOfUser(userPoolId, user);
    }

    public void adminSetUserPassword(String userPoolId, String username, String password, boolean permanent) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminSetUserPasswordUnderUserLock(userPoolId, resolvedUser.getUsername(), password, permanent);
        }
    }

    private void adminSetUserPasswordUnderUserLock(String userPoolId, String username, String password,
                                                    boolean permanent) {
        CognitoUser user = adminGetUser(userPoolId, username);
        updateUserPassword(user, password, PASSWORD_REFUSED);
        user.setTemporaryPassword(!permanent);
        user.setUserStatus(permanent ? "CONFIRMED" : "FORCE_CHANGE_PASSWORD");
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        LOG.infov("Set password for user {0} in pool {1} (permanent={2})", user.getUsername(), userPoolId, permanent);
    }

    public void adminUpdateUserAttributes(String userPoolId, String username, Map<String, String> attributes) {
        adminUpdateUserAttributes(userPoolId, username, attributes, Map.of());
    }

    public void adminUpdateUserAttributes(String userPoolId, String username, Map<String, String> attributes,
                                          Map<String, String> clientMetadata) {
        requireMutableAttributes(attributes.keySet());
        requireMutableInPool(describeUserPool(userPoolId), attributes.keySet());
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        List<AttributeCodeMessage> messages = new ArrayList<>();
        AttributeCodeSending sending;
        synchronized (aliasLocks.lockFor(userPoolId)) {
            try {
                synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
                    adminUpdateUserAttributesUnderUserLock(
                            userPoolId, resolvedUser.getUsername(), attributes, clientMetadata, messages);
                    sending = attributeCodeSending(userPoolId, resolvedUser.getUsername(), null);
                }
            } catch (CustomEmailSenderException e) {
                // The attributes are stored all the same.
                takeChangedAliases(userPoolId, resolvedUser.getUsername(), attributes.keySet());
                throw e;
            }
            takeChangedAliases(userPoolId, resolvedUser.getUsername(), attributes.keySet());
        }
        sendAttributeCodeMessages(sending, "CustomMessage_UpdateUserAttribute", clientMetadata, messages);
    }

    private void adminUpdateUserAttributesUnderUserLock(
            String userPoolId, String username, Map<String, String> attributes,
            Map<String, String> clientMetadata, List<AttributeCodeMessage> messages) {
        CognitoUser currentUser = adminGetUser(userPoolId, username);
        UserPool pool = describeUserPool(userPoolId);
        validateSchemaAttributes(pool, attributes);
        requireNoAliasFormatPreferred(pool, attributes);
        requirePreferredUsernameFree(pool, currentUser, attributes);
        boolean stagesContactUpdate = attributes.entrySet().stream()
                .anyMatch(attribute -> isVerifiableContactAttribute(attribute.getKey())
                        && shouldVerifyAttribute(pool, attribute.getKey())
                        && !isExplicitlyVerified(attributes, attribute.getKey())
                        && blankToNull(attribute.getValue()) != null);
        CognitoUser updatedUser = stagesContactUpdate
                ? MAPPER.convertValue(currentUser, CognitoUser.class) : currentUser;
        validateEmailAttribute(attributes, true);
        if (usesAliasUsernames(pool)) {
            for (String aliasAttribute : pool.getUsernameAttributes()) {
                String newValue = attributes.get(aliasAttribute);
                if (blankToNull(newValue) == null || newValue.equals(currentUser.getAttributes().get(aliasAttribute))) {
                    continue;
                }
                CognitoUser other = findUserByAlias(userPoolId, aliasAttribute, newValue);
                if (other != null && !other.getUsername().equals(currentUser.getUsername())) {
                    throw new AwsException("AliasExistsException",
                            "An account with the given " + aliasAttribute + " already exists.", 400);
                }
            }
        }
        Map<String, String> contacts = new LinkedHashMap<>();
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            String attributeName = attribute.getKey();
            String value = attribute.getValue();
            boolean contact = isVerifiableContactAttribute(attributeName);
            if (blankToNull(value) == null) {
                updatedUser.getAttributes().remove(attributeName);
                updatedUser.getAttributes().remove(attributeName + "_verified");
                clearPendingAttributeVerification(userPoolId, updatedUser, attributeName);
            } else if (contact && shouldVerifyAttribute(pool, attributeName)
                    && !isExplicitlyVerified(attributes, attributeName)) {
                String pending = updatedUser.getPendingAttributes().get(attributeName);
                boolean sameCurrent = value.equals(updatedUser.getAttributes().get(attributeName));
                if (sameCurrent && "true".equalsIgnoreCase(
                        updatedUser.getAttributes().get(attributeName + "_verified"))) {
                    continue;
                }
                if (value.equals(pending) || sameCurrent) {
                    ensureVerificationWiring();
                    if (verificationCodeService.hasUsableCode(
                            userPoolId, updatedUser.getUsername(), verificationPurpose(attributeName))) {
                        continue;
                    }
                }
                clearPendingAttributeVerification(userPoolId, updatedUser, attributeName);
                stageContactAttributeUpdate(pool, updatedUser, attributeName, value);
                contacts.put(attributeName, value);
            } else {
                clearPendingAttributeVerification(userPoolId, updatedUser, attributeName);
                updatedUser.getAttributes().put(attributeName, value);
                if (contact && isExplicitlyVerified(attributes, attributeName)) {
                    updatedUser.getAttributes().put(attributeName + "_verified", "true");
                    updatedUser.getPendingAttributes().remove(attributeName);
                }
            }
        }
        completeContactAttributeUpdate(pool, null, currentUser, updatedUser, contacts,
                "CustomEmailSender_AdminUpdateUserAttribute", clientMetadata, messages);
    }

    private boolean isExplicitlyVerified(Map<String, String> attributes, String attributeName) {
        return "true".equalsIgnoreCase(attributes.get(attributeName + "_verified"));
    }

    private boolean shouldVerifyAttribute(UserPool pool, String attributeName) {
        return pool.getAutoVerifiedAttributes() != null
                && pool.getAutoVerifiedAttributes().contains(attributeName);
    }

    public void adminDeleteUserAttributes(String userPoolId, String username, List<String> attributeNames) {
        requireMutableAttributes(attributeNames);
        requireMutableInPool(describeUserPool(userPoolId), attributeNames);
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminDeleteUserAttributesUnderUserLock(
                    userPoolId, resolvedUser.getUsername(), attributeNames);
        }
    }

    private void adminDeleteUserAttributesUnderUserLock(
            String userPoolId, String username, List<String> attributeNames) {
        CognitoUser user = adminGetUser(userPoolId, username);
        for (String attrName : attributeNames) {
            user.getAttributes().remove(attrName);
            clearPendingAttributeVerification(userPoolId, user, attrName);
        }
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        LOG.infov("Deleted attributes {0} for user {1} in pool {2}", attributeNames, username, userPoolId);
    }

    public void adminEnableUser(String userPoolId, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminEnableUserUnderUserLock(userPoolId, resolvedUser.getUsername());
        }
    }

    private void adminEnableUserUnderUserLock(String userPoolId, String username) {
        CognitoUser user = adminGetUser(userPoolId, username);
        boolean wasDisabled = !user.isEnabled();
        user.setEnabled(true);
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        // A user disabled before the disable revoked its tokens has no revocation record: enabling it revokes the tokens
        // issued before now, which the user could not have been sent while it was disabled.
        if (wasDisabled && revokedTokenStore.get(revokedTokenKey(userPoolId, "global:" + user.getUsername())).isEmpty()) {
            revokeAllUserTokens(userPoolId, user.getUsername());
        }
        LOG.infov("Enabled user {0} in pool {1}", user.getUsername(), userPoolId);
    }

    public void adminDisableUser(String userPoolId, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminDisableUserUnderUserLock(userPoolId, resolvedUser.getUsername());
        }
    }

    private void adminDisableUserUnderUserLock(String userPoolId, String username) {
        CognitoUser user = adminGetUser(userPoolId, username);
        user.setEnabled(false);
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        // AWS revokes the user's access tokens and refresh tokens issued so far, and they stay revoked after the user is
        // enabled again. The revocation is the pool's global one, which never expires.
        revokeAllUserTokens(userPoolId, user.getUsername());
        LOG.infov("Disabled user {0} in pool {1}", user.getUsername(), userPoolId);
    }

    /**
     * Refuses a user the pool has disabled, with AWS's {@code User is disabled.}, before the user's tokens are checked
     * for revocation. A user that does not exist is not refused here: the caller answers that as it always has.
     */
    void requireNotDisabled(String poolId, String username) {
        userStore.get(userKey(poolId, username))
                .filter(user -> !user.isEnabled())
                .ifPresent(user -> {
                    throw new AwsException("NotAuthorizedException", "User is disabled.", 400);
                });
    }

    /**
     * Refuses, with {@code refusal}, the tokens of a user whose password an administrator has reset, before they are
     * checked for revocation. AWS doesn't revoke them: they are good again once there is a password.
     */
    void requireNoPasswordReset(String poolId, String username, Supplier<AwsException> refusal) {
        if (userStore.get(userKey(poolId, username)).filter(CognitoService::isPasswordReset).isPresent()) {
            throw refusal.get();
        }
    }

    static boolean isPasswordReset(CognitoUser user) {
        return "RESET_REQUIRED".equals(user.getUserStatus());
    }

    /** The key of the cutoff a user's deletion leaves: refresh tokens issued before it do not belong to a user since made. */
    private static String deletedCutoffJti(String username) {
        return "deleted:" + username;
    }

    /**
     * Refuses a refresh token issued before its user was deleted, once a user of that name exists again: the token was
     * the deleted user's, not the new user's. Nothing is refused while no user of the name exists.
     */
    void requireNotIssuedBeforeDelete(String poolId, String username, long issuedAtMs) {
        if (userStore.get(userKey(poolId, username)).isEmpty()) {
            return;
        }
        revokedTokenStore.get(revokedTokenKey(poolId, deletedCutoffJti(username))).ifPresent(cutoff -> {
            if (issuedAtMs > 0 && issuedAtMs <= cutoff.getRevokedAt()) {
                throw new AwsException("NotAuthorizedException", "Refresh Token has been revoked", 400);
            }
        });
    }

    public void adminResetUserPassword(String userPoolId, String username) {
        adminResetUserPassword(userPoolId, username, Map.of());
    }

    public void adminResetUserPassword(String userPoolId, String username, Map<String, String> clientMetadata) {
        UserPool pool = describeUserPool(userPoolId);
        if (!allowsPasswordRecovery(pool)) {
            throw new AwsException("NotAuthorizedException",
                    "This userpool does not have password recovery mechanism, the administrator must set a new password.",
                    400);
        }
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        PasswordResetSending sending;
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            sending = adminResetUserPasswordUnderUserLock(userPoolId, resolvedUser.getUsername());
        }
        try {
            deliverPasswordResetCode(pool, null, sending.user(), sending.deliveryTarget(),
                    sending.issued().code(), clientMetadata);
        } catch (RuntimeException e) {
            verificationCodeService.invalidateIfCurrent(userPoolId, sending.user().getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET, sending.issued());
            throw e;
        }
    }

    /** An invited user has no password of their own to reset: the temporary one comes first. */
    private static void requireResettablePassword(CognitoUser user) {
        if ("FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            throw new AwsException("NotAuthorizedException", "User password cannot be reset in the current state.",
                    400);
        }
    }

    /**
     * Issues the code before the password is cleared, so a refused issuance leaves the user able to sign in. The
     * code is sent once the lock is released, since a trigger's function may call the pool back, to the user as
     * stored here.
     */
    private PasswordResetSending adminResetUserPasswordUnderUserLock(String userPoolId, String username) {
        CognitoUser user = adminGetUser(userPoolId, username);
        UserPool pool = describeUserPool(userPoolId);
        requireResettablePassword(user);
        // AWS sends the reset code where ForgotPassword would, so a user with no verified contact cannot be reset.
        DeliveryTarget deliveryTarget = resolvePasswordResetDeliveryTarget(pool, user);
        ensureVerificationWiring();
        VerificationCodeService.IssuedCode issued;
        try {
            issued = verificationCodeService.issueTrackedFor(userPoolId, user.getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET, RESET_CODE_VALIDITY, subjectOf(user));
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
        String outgoingPasswordHash = user.getPasswordHash();
        user.setUserStatus("RESET_REQUIRED");
        user.setPasswordHash(null);
        user.setSrpVerifier(null);
        user.setSrpSalt(null);
        // Archive the outgoing password now that the current slot is actually clear, so
        // updatePasswordHistory retains a full PasswordHistorySize entries rather than n-1 --
        // otherwise the reset would itself age the oldest still-protected password out of the
        // window. A reset cannot be used to bypass PasswordHistorySize this way.
        updatePasswordHistory(pool, user, outgoingPasswordHash);
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        LOG.infov("Reset password for user {0} in pool {1}", user.getUsername(), userPoolId);
        return new PasswordResetSending(MAPPER.convertValue(user, CognitoUser.class), deliveryTarget, issued);
    }

    private record PasswordResetSending(CognitoUser user, DeliveryTarget deliveryTarget,
                                        VerificationCodeService.IssuedCode issued) {
    }

    // Serializes the check-then-write of every request that gives a user an identity.
    private final Object identityLinkLock = new Object();

    // Identity provider mutations are read-modify-write (update) and check-then-act
    // (create, delete). AWS applies each of those atomically, so two overlapping
    // updates that touch different optional members both survive there. Guarding
    // every mutating path with one lock reproduces that.
    private final Object identityProviderLock = new Object();

    // Domain creation is check-then-act across every account's keys; see createUserPoolDomain.
    private final Object domainLock = new Object();

    public void adminLinkProviderForUser(String userPoolId, String destinationUsername,
            String sourceProviderName, String sourceUserId) {
        if (destinationUsername == null || destinationUsername.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "DestinationUser.ProviderAttributeValue is required.", 400);
        }
        if (sourceProviderName == null || sourceProviderName.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "SourceUser.ProviderName is required.", 400);
        }
        if (sourceUserId == null || sourceUserId.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "SourceUser.ProviderAttributeValue is required.", 400);
        }

        CognitoUser resolvedUser = adminGetUser(userPoolId, destinationUsername);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminLinkProviderForUserUnderUserLock(userPoolId, resolvedUser.getUsername(),
                    sourceProviderName, sourceUserId);
        }
    }

    private void adminLinkProviderForUserUnderUserLock(String userPoolId, String destinationUsername,
            String sourceProviderName, String sourceUserId) {
        // The uniqueness check and the write must not interleave with another
        // link of the same source identity. The UserPool object cannot serve as
        // the monitor — updateUserPool replaces the stored instance — so links
        // serialize on a dedicated lock in addition to the per-user lock above,
        // since the uniqueness check spans every user in the pool, not just this one.
        synchronized (identityLinkLock) {
            CognitoUser user = adminGetUser(userPoolId, destinationUsername);
            String prefix = userPoolId + "::";
            if (userStore.scan(k -> k.startsWith(prefix)).stream()
                    .anyMatch(u -> hasLinkedIdentity(u, sourceProviderName, sourceUserId))) {
                throw new AwsException("AliasExistsException",
                        "Source identity is already linked to a user in this user pool", 400);
            }

            ArrayNode identities = readIdentities(user);
            String providerType = identityProviderStore.get(identityProviderKey(userPoolId, sourceProviderName))
                    .map(IdentityProvider::getProviderType)
                    .orElse(NAMED_PROVIDER_TYPES.contains(sourceProviderName) ? sourceProviderName : null);
            addIdentity(identities, sourceUserId, sourceProviderName, providerType, null, false);

            user.getAttributes().put(IDENTITIES_ATTRIBUTE, identities.toString());
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(userPoolId, user.getUsername()), user);
            LOG.infov("Linked {0} identity {1} to user {2} in pool {3}",
                    sourceProviderName, sourceUserId, user.getUsername(), userPoolId);
        }
    }

    private boolean hasLinkedIdentity(CognitoUser user, String providerName, String userId) {
        for (JsonNode identity : readIdentities(user)) {
            if (isIdentityOf(identity, providerName, userId)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIdentityOf(JsonNode identity, String providerName, String userId) {
        return providerName.equals(JsonNodes.asText(identity.path("providerName")))
                && userId.equals(JsonNodes.asText(identity.path("userId")));
    }

    private static ArrayNode readIdentities(CognitoUser user) {
        return readIdentities(user.getUsername(), user.getAttributes().get(IDENTITIES_ATTRIBUTE));
    }

    private static ArrayNode readIdentities(String username, String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                if (MAPPER.readTree(raw) instanceof ArrayNode stored) {
                    stringifyIdentityFields(stored);
                    return stored;
                }
                LOG.warnv("Discarding non-array identities attribute for user {0}", username);
            } catch (JacksonException e) {
                LOG.warnv(e, "Discarding malformed identities attribute for user {0}", username);
            }
        }
        return MAPPER.createArrayNode();
    }

    /** Storage written by earlier releases holds {@code primary} as a boolean and {@code dateCreated} as a number. */
    private static void stringifyIdentityFields(ArrayNode identities) {
        for (JsonNode identity : identities) {
            for (Map.Entry<String, JsonNode> field : identity.properties()) {
                JsonNode value = field.getValue();
                if (value.isBoolean() || value.isNumber()) {
                    field.setValue(StringNode.valueOf(JsonNodes.asText(value)));
                }
            }
        }
    }

    /**
     * A user pool writes {@code primary} and {@code dateCreated} as strings. {@code dateCreated} is in epoch
     * milliseconds, unlike the seconds this service uses for its own user timestamps.
     */
    private static void addIdentity(ArrayNode identities, String userId, String providerName, String providerType,
                                    String issuer, boolean primary) {
        identities.addObject()
                .put("dateCreated", Long.toString(System.currentTimeMillis()))
                .put("userId", userId)
                .put("providerName", providerName)
                .put("providerType", providerType)
                .put("issuer", issuer)
                .put("primary", Boolean.toString(primary));
    }

    public Optional<CognitoUser> findFederatedUser(String userPoolId, String providerName, String subject) {
        describeUserPool(userPoolId);
        String prefix = userPoolId + "::";
        return userStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(user -> hasIdentity(user, providerName, subject))
                .findFirst();
    }

    /** Whether {@code user} signs in with the identity: created from it, or linked to it. */
    private boolean hasIdentity(CognitoUser user, String providerName, String subject) {
        return (providerName.equals(user.getFederatedProviderName()) && subject.equals(user.getFederatedSubject()))
                || hasLinkedIdentity(user, providerName, subject);
    }

    /**
     * Signs in the user a provider's identity belongs to. A first sign-in, one no user holds the identity for yet,
     * runs the pool's pre sign-up trigger with {@code PreSignUp_ExternalProvider} before it creates the user, as
     * "Immediately before Amazon Cognito completes creation of a new local or federated user, it activates the pre
     * sign-up Lambda function" describes. The trigger runs outside the user and identity locks, so the function can
     * link the identity to an existing profile with {@code AdminLinkProviderForUser}: the sign-in then lands on that
     * profile, and no user is created. A trigger that fails refuses the sign-in with {@link PreSignUpRejected} and
     * creates nothing. Later sign-ins don't run it.
     */
    public CognitoUser provisionFederatedUser(String userPoolId, String clientId, IdentityProvider provider,
                                               String subject, String issuer, Map<String, String> mappedAttributes) {
        UserPool pool = describeUserPool(userPoolId);
        UserPoolClient client = clientId == null ? null : clientStore.get(clientId).orElse(null);
        Map<String, String> writtenAttributes = writableByClient(pool, client, mappedAttributes);
        synchronized (federatedSignInLock(userPoolId, provider.getProviderName(), subject)) {
            return signInFederatedUser(pool, client, provider, subject, issuer, writtenAttributes);
        }
    }

    /**
     * Held across one identity's sign-in, its pre sign-up trigger included, so overlapping first sign-ins run the
     * trigger once: the next one finds the user the first created or linked. The function's own requests take the
     * user and identity-link locks, never this one.
     */
    private Object federatedSignInLock(String poolId, String providerName, String subject) {
        String key = poolId + "::" + providerName + "::" + subject;
        return federatedSignInLocks.lockFor(key);
    }

    private CognitoUser signInFederatedUser(UserPool pool, UserPoolClient client, IdentityProvider provider,
                                            String subject, String issuer, Map<String, String> mappedAttributes) {
        CognitoUser signedIn = reconcileFederatedUser(pool, provider, subject, issuer, mappedAttributes, null);
        if (signedIn != null) {
            return signedIn;
        }
        FederatedSignUp signUp = federatedSignUp(pool, client, provider, subject, mappedAttributes);
        // Whatever moves an alias in one pool takes turns from finding its holder to storing its new one, so two
        // changes cannot both find an alias free.
        synchronized (aliasLocks.lockFor(pool.getId())) {
            // A profile the function linked the identity to keeps its own contacts.
            List<MovedAlias> moved = findFederatedUser(pool.getId(), provider.getProviderName(), subject).isEmpty()
                    ? moveVerifiedAliases(pool, signUp)
                    : List.of();
            CognitoUser user = null;
            try {
                user = reconcileFederatedUser(pool, provider, subject, issuer, mappedAttributes, signUp);
                return user;
            } finally {
                // Only the user this sign-in created keeps the aliases moved for it.
                if (user != signUp.user()) {
                    restoreAliases(pool, moved);
                }
            }
        }
    }

    /**
     * Signs the identity in to the user holding it or, given the pre sign-up function's answer, to the user that
     * answer creates. Null when no user holds the identity and there is no answer yet.
     */
    private CognitoUser reconcileFederatedUser(UserPool pool, IdentityProvider provider, String subject, String issuer,
                                               Map<String, String> mappedAttributes, FederatedSignUp signUp) {
        String userPoolId = pool.getId();
        while (true) {
            Optional<CognitoUser> found = findFederatedUser(userPoolId, provider.getProviderName(), subject);
            if (found.isEmpty() && signUp == null) {
                return null;
            }
            String targetUsername = found.isPresent() ? found.get().getUsername() : signUp.user().getUsername();
            Object lock = userLock(userPoolId, targetUsername);
            synchronized (lock) {
                synchronized (identityLinkLock) {
                    Optional<CognitoUser> existing = findFederatedUser(userPoolId, provider.getProviderName(), subject);
                    if (existing.isPresent() && !existing.get().getUsername().equals(targetUsername)) {
                        // Another thread linked this identity to a different destination user concurrently.
                        // Release locks and retry with the new destination user's lock stripe.
                        continue;
                    }
                    if (existing.isEmpty() && signUp == null) {
                        // The user found before the locks is gone, so this is a first sign-in after all.
                        return null;
                    }
                    CognitoUser user;
                    if (existing.isPresent()) {
                        user = existing.get();
                        if (!user.isEnabled()) {
                            throw new AwsException("NotAuthorizedException", "User is disabled.", 400);
                        }
                    } else {
                        if (userStore.get(userKey(userPoolId, targetUsername)).isPresent()) {
                            throw new AwsException("UsernameExistsException", "User already exists", 400);
                        }
                        user = signUp.user();
                        user.setFederatedAutoProvisioned(true);
                    }
                    // Determine whether this is a linked local profile or a federated profile
                    // with a permanent password before reconciliation overwrites identities.
                    boolean linkedOrPermanent = existing.isPresent()
                            && (!user.isFederatedAutoProvisioned()
                                    || (user.getPasswordHash() != null && !user.isTemporaryPassword()));
                    putFederatedAttributes(user, mappedAttributes);
                    if (existing.isEmpty()) {
                        verifyNewContact(pool, user, "email", signUp.response().autoVerifyEmail());
                        verifyNewContact(pool, user, "phone_number", signUp.response().autoVerifyPhone());
                    }
                    user.setFederatedProviderName(provider.getProviderName());
                    user.setFederatedSubject(subject);
                    updateFederatedIdentity(user, provider, subject, issuer);
                    user.setEnabled(true);
                    // Preserve the status of linked local profiles and of federated profiles
                    // that had a permanent password assigned; only auto-provisioned passwordless
                    // federated profiles get EXTERNAL_PROVIDER.
                    if (!linkedOrPermanent) {
                        user.setUserStatus("EXTERNAL_PROVIDER");
                        user.setFederatedAutoProvisioned(true);
                    }
                    user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
                    userStore.put(userKey(userPoolId, user.getUsername()), user);
                    LOG.infov("Reconciled federated user {0} from provider {1} in pool {2}",
                            user.getUsername(), provider.getProviderName(), userPoolId);
                    return user;
                }
            }
        }
    }

    /**
     * The user a first sign-in would create, and what the pre sign-up function answered for it. A federated user is
     * {@code EXTERNAL_PROVIDER} whatever {@code autoConfirmUser} says.
     */
    private record FederatedSignUp(CognitoUser user, CognitoAuthFlowHandler.PreSignUpResponse response) {
    }

    /** An alias taken from a user for a first sign-in, to give back if that sign-in creates no user. */
    private record MovedAlias(String username, String sub, String attribute, String value) {
    }

    /**
     * "If the email attribute is selected as an alias, an alias is created for the user's email address when
     * autoVerifyEmail is set. If an alias with that email address already exists, the alias is moved to the new user
     * and the previous user's email address is marked as unverified." The phone number moves the same way. Each
     * previous holder gives it up under its own lock before the new user is created already holding it, so no two
     * users hold one alias at any point.
     */
    private List<MovedAlias> moveVerifiedAliases(UserPool pool, FederatedSignUp signUp) {
        List<MovedAlias> moved = new ArrayList<>();
        moveVerifiedAlias(pool, signUp.user(), "email", signUp.response().autoVerifyEmail(), moved);
        moveVerifiedAlias(pool, signUp.user(), "phone_number", signUp.response().autoVerifyPhone(), moved);
        return moved;
    }

    /** Whether {@code attributes} give {@code username} an address or number verified that is another user's alias. */
    private boolean holdsAliasOfAnother(UserPool pool, String username, Map<String, String> attributes) {
        return VERIFIED_ALIASES.stream().filter(attribute -> isVerified(attributes, attribute))
                .anyMatch(attribute -> !aliasHolders(pool, username, attribute, attributes.get(attribute)).isEmpty());
    }

    /**
     * Whether {@code name}, in a pool with {@code preferred_username} as an alias, is the username or the
     * {@code preferred_username} of a user other than {@code username}: "Alias values must be unique in a user pool",
     * and usernames count among them.
     */
    private boolean namesAnotherUser(UserPool pool, String username, String name) {
        if (blankToNull(name) == null || !pool.getAliasAttributes().contains("preferred_username")) {
            return false;
        }
        String prefix = pool.getId() + "::";
        String key = signInKey(pool, name);
        return userStore.scan(stored -> stored.startsWith(prefix)).stream()
                .filter(other -> !other.getUsername().equals(username))
                .anyMatch(other -> key.equals(signInKey(pool, other.getUsername()))
                        || key.equals(signInKey(pool, other.getAttributes().get("preferred_username"))));
    }

    /** Takes each address and number {@code user} now holds verified from the user whose alias it was. */
    private List<MovedAlias> takeVerifiedAliases(UserPool pool, CognitoUser user) {
        List<MovedAlias> moved = new ArrayList<>();
        for (String attribute : VERIFIED_ALIASES) {
            moveVerifiedAlias(pool, user, attribute, isActiveAliasAttribute(user, attribute), moved);
        }
        return moved;
    }

    /**
     * As {@link #takeVerifiedAliases}, after a request that changed the attributes {@code changed} of a user: an
     * address or number belongs to whoever verified it last. Another change of the user moves no alias.
     */
    private void takeChangedAliases(String poolId, String username, Set<String> changed) {
        UserPool pool = describeUserPool(poolId);
        userStore.get(userKey(poolId, username)).ifPresent(user -> {
            for (String attribute : VERIFIED_ALIASES) {
                if (changed.contains(attribute) || changed.contains(attribute + "_verified")) {
                    moveVerifiedAlias(pool, user, attribute, isActiveAliasAttribute(user, attribute),
                            new ArrayList<>());
                }
            }
        });
    }

    private static AwsException aliasExists() {
        return new AwsException("AliasExistsException", "User account already exists for the alias.", 400);
    }

    private void moveVerifiedAlias(UserPool pool, CognitoUser created, String attribute, boolean verify,
                                   List<MovedAlias> moved) {
        if (!verify) {
            return;
        }
        String value = created.getAttributes().get(attribute);
        for (CognitoUser holder : aliasHolders(pool, created.getUsername(), attribute, value)) {
            synchronized (userLock(pool.getId(), holder.getUsername())) {
                userStore.get(userKey(pool.getId(), holder.getUsername()))
                        .filter(current -> holdsAlias(pool, current, attribute, value))
                        .ifPresent(current -> {
                            setContactVerified(pool, current, attribute, "false");
                            moved.add(new MovedAlias(current.getUsername(), current.getAttributes().get("sub"),
                                    attribute, value));
                        });
            }
        }
    }

    /**
     * Gives the aliases back when the sign-in created no user: to a holder that is still the same user, still has
     * the address or number unverified, and that nobody else has verified since.
     */
    private void restoreAliases(UserPool pool, List<MovedAlias> moved) {
        for (MovedAlias alias : moved) {
            synchronized (userLock(pool.getId(), alias.username())) {
                userStore.get(userKey(pool.getId(), alias.username()))
                        .filter(current -> Objects.equals(alias.sub(), current.getAttributes().get("sub")))
                        .filter(current -> matchesSignInAttribute(pool, alias.attribute(), alias.value(),
                                Objects.requireNonNullElse(current.getAttributes().get(alias.attribute()), "")))
                        .filter(current -> !isActiveAliasAttribute(current, alias.attribute()))
                        .filter(current -> aliasHolders(pool, alias.username(), alias.attribute(), alias.value())
                                .isEmpty())
                        .ifPresent(current -> setContactVerified(pool, current, alias.attribute(), "true"));
            }
        }
    }

    private void setContactVerified(UserPool pool, CognitoUser user, String attribute, String verified) {
        user.getAttributes().put(attribute + "_verified", verified);
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(pool.getId(), user.getUsername()), user);
    }

    /**
     * {@code autoVerifyEmail} and {@code autoVerifyPhone} verify the new user's contact, unless someone verified it
     * as their alias after it moved, in which case it stays theirs.
     */
    private void verifyNewContact(UserPool pool, CognitoUser user, String attribute, boolean verify) {
        if (verify && aliasHolders(pool, user.getUsername(), attribute, user.getAttributes().get(attribute))
                .isEmpty()) {
            user.getAttributes().put(attribute + "_verified", "true");
        }
    }

    /** The users other than {@code username} holding {@code value} of an alias attribute verified: none when no alias. */
    private List<CognitoUser> aliasHolders(UserPool pool, String username, String attribute, String value) {
        if (value == null || !pool.getAliasAttributes().contains(attribute)) {
            return List.of();
        }
        String prefix = pool.getId() + "::";
        return userStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(candidate -> !candidate.getUsername().equals(username))
                .filter(candidate -> holdsAlias(pool, candidate, attribute, value))
                .toList();
    }

    private boolean holdsAlias(UserPool pool, CognitoUser user, String attribute, String value) {
        String stored = user.getAttributes().get(attribute);
        return stored != null && matchesSignInAttribute(pool, attribute, value, stored)
                && isActiveAliasAttribute(user, attribute);
    }

    /**
     * Runs the pre sign-up trigger for the user a first sign-in would create, named and given its {@code sub} here
     * so the function sees the user that is then created, with the attributes mapped from the provider.
     */
    private FederatedSignUp federatedSignUp(UserPool pool, UserPoolClient client, IdentityProvider provider,
                                            String subject, Map<String, String> mappedAttributes) {
        CognitoUser user = new CognitoUser();
        user.setUsername(generatedFederatedUsername(pool, provider, subject));
        user.setUserPoolId(pool.getId());
        user.getAttributes().put("sub", UUID.randomUUID().toString());
        putFederatedAttributes(user, mappedAttributes);
        try {
            return new FederatedSignUp(user, authFlowHandler.firePreSignUp(pool, client, user, null, null,
                    "PreSignUp_ExternalProvider"));
        } catch (AwsException e) {
            throw new PreSignUpRejected(e);
        }
    }

    /**
     * A pre sign-up function refused a first federated sign-in. Managed login sends it back to the app's callback
     * URL, as it does the other federation errors.
     */
    static final class PreSignUpRejected extends AwsException {
        PreSignUpRejected(AwsException cause) {
            super(cause.getErrorCode(), cause.getMessage(), cause.getHttpStatus());
        }
    }

    /**
     * A SAML user is named {@code <providerName>_<NameID>}, the whole name in lower case when the pool
     * is case-insensitive, as "Map attributes from IdPs" describes; a Google user after its subject.
     */
    private String generatedFederatedUsername(UserPool pool, IdentityProvider provider, String subject) {
        if (CognitoSamlProtocol.PROVIDER_TYPE.equals(provider.getProviderType())) {
            return signInKey(pool, provider.getProviderName() + "_" + subject);
        }
        return provider.getProviderName() + "_"
                + ("Google".equals(provider.getProviderType()) ? subject : UUID.randomUUID().toString());
    }

    /**
     * An identity the user already has stays as it was recorded: one added by AdminLinkProviderForUser keeps
     * its null {@code issuer} after a sign-in. Only a null {@code providerType} is filled in, left by a link made
     * before the provider was registered. Only the identity a user was created from is {@code primary}.
     */
    private void updateFederatedIdentity(CognitoUser user, IdentityProvider provider, String subject, String issuer) {
        ArrayNode identities = readIdentities(user);
        boolean recorded = false;
        for (JsonNode identity : identities) {
            if (isIdentityOf(identity, provider.getProviderName(), subject)) {
                recorded = true;
                if (identity.path("providerType").isNull()) {
                    ((ObjectNode) identity).put("providerType", provider.getProviderType());
                }
            }
        }
        if (!recorded) {
            addIdentity(identities, subject, provider.getProviderName(), provider.getProviderType(), issuer,
                    user.isFederatedAutoProvisioned());
        }
        user.getAttributes().put(IDENTITIES_ATTRIBUTE, identities.toString());
    }

    public List<CognitoUser> listUsers(String userPoolId, String filter) {
        describeUserPool(userPoolId);
        String prefix = userPoolId + "::";
        List<CognitoUser> all = userStore.scan(k -> k.startsWith(prefix));
        if (filter == null || filter.isBlank()) {
            return all;
        }
        return all.stream().filter(u -> matchesUserFilter(u, filter)).toList();
    }

    /**
     * One ListUsers page, ordered by username. The token is a cursor on the last user listed, so
     * creating or deleting a user between two pages does not shift the next page.
     */
    public PaginatedResult<CognitoUser> listUsers(String userPoolId, String filter, Integer limit,
                                                  String paginationToken) {
        int pageSize = queryLimitPageSize(limit, "paginationToken", paginationToken);
        return Pagination.paginateExpiring(listUsers(userPoolId, filter), CognitoUser::getUsername, pageSize,
                paginationToken, "ListUsers:" + userPoolId, clock, LIST_USERS_TOKEN_LIFETIME, listUsersTokens,
                invalid -> new AwsException("InvalidParameterException", "Invalid PaginationToken", 400));
    }

    /**
     * The page size of a {@code QueryLimitType} limit, 0 to 60, where 0 and an omitted limit both mean
     * 60. Refuses the empty token too, which the model gives a minimum length of 1.
     */
    private static int queryLimitPageSize(Integer limit, String tokenName, String token) {
        return pageSize("limit", limit, false, 0, MAX_QUERY_LIMIT, tokenName, token);
    }

    /** The page size of a {@code MaxResults} member bounded {@code min} to {@code max}, paired with a {@code NextToken}. */
    private static int pageSize(Integer maxResults, int min, int max, String nextToken) {
        return pageSize("maxResults", maxResults, false, min, max, "nextToken", nextToken);
    }

    /**
     * Refuses every violation of the size and token at once, as AWS does. An omitted size, and 0 where
     * the bounds admit it, mean {@code max}.
     */
    private static int pageSize(String sizeName, Integer size, boolean sizeRequired, int min, int max,
                                String tokenName, String token) {
        List<String> violations = new ArrayList<>();
        if (size == null && sizeRequired) {
            violations.add(SmithyValidationErrors.notNull(sizeName));
        }
        if (size != null) {
            String range = SmithyValidationErrors.outOfRange(sizeName, size, min, max);
            if (range != null) {
                violations.add(range);
            }
        }
        addPaginationTokenViolations(violations, tokenName, token);
        if (!violations.isEmpty()) {
            throw validationErrors(violations);
        }
        return size == null || size == 0 ? max : size;
    }

    /** A pagination token's {@code [\S]+} pattern and minimum length of 1, in the order AWS reports them. */
    private static void addPaginationTokenViolations(List<String> violations, String path, String token) {
        if (token == null) {
            return;
        }
        if (!PAGINATION_TOKEN_PATTERN.matcher(token).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, token, PAGINATION_TOKEN_PATTERN.pattern()));
        }
        if (token.isEmpty()) {
            violations.add(SmithyValidationErrors.lengthTooShort(path, token, 1));
        }
    }

    private boolean matchesUserFilter(CognitoUser user, String filter) {
        String originalFilter = filter;
        filter = filter.trim();
        boolean startsWithOp = filter.contains("^=");
        int opIdx = startsWithOp ? filter.indexOf("^=") : filter.indexOf('=');
        if (opIdx < 0) {
            throw new AwsException("InvalidParameterException", "Invalid filter expression: " + filter, 400);
        }
        String attrName = filter.substring(0, opIdx).trim();
        String rawValue = filter.substring(opIdx + (startsWithOp ? 2 : 1)).trim();
        if (rawValue.length() >= 2 && rawValue.startsWith("\"") && rawValue.endsWith("\"")) {
            rawValue = rawValue.substring(1, rawValue.length() - 1);
        }
        String attrValue = getUserAttribute(user, attrName);
        boolean matches = false;
        if (attrValue != null) {
            // cognito:user_status is the one operand ListUsers matches case-insensitively.
            boolean ignoreCase = "cognito:user_status".equals(attrName);
            if (startsWithOp) {
                matches = attrValue.regionMatches(ignoreCase, 0, rawValue, 0, rawValue.length());
            } else {
                matches = ignoreCase ? attrValue.equalsIgnoreCase(rawValue) : attrValue.equals(rawValue);
            }
        }
        LOG.infov("Matching user {0} against filter [{1}]: attrName=[{2}], rawValue=[{3}], attrValue=[{4}], matches={5}",
                user.getUsername(), originalFilter, attrName, rawValue, attrValue, matches);
        return matches;
    }

    private String getUserAttribute(CognitoUser user, String attrName) {
        return switch (attrName) {
            case "username" -> user.getUsername();
            case "cognito:user_status" -> user.getUserStatus();
            // "Enabled" in the console: the user's enabled flag, not its status.
            case "status" -> user.isEnabled() ? "Enabled" : "Disabled";
            default -> user.getAttributes().get(attrName);
        };
    }

    // ──────────────────────────── Terms, classic branding, threat protection ────────────────────────────

    CognitoTermsDocuments termsDocuments() {
        return termsDocuments;
    }

    public CognitoUiCustomizations uiCustomizations() {
        return uiCustomizations;
    }

    public CognitoRiskConfigurations riskConfigurations() {
        return riskConfigurations;
    }

    /**
     * Where Floci serves the logo of a customization. Its version is part of the path, as on AWS, so a replaced logo
     * gets another URL.
     */
    String uiLogoUrl(String userPoolId, CognitoUiCustomizations.Applied applied) {
        return baseUrl + "/cognito-idp/" + userPoolId + "/" + applied.clientId() + "/"
                + applied.customization().cssVersion() + "/assets/images/image.jpg";
    }

    // ──────────────────────────── Managed Login Branding ────────────────────────────

    private static final Pattern BRANDING_ID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[4][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$");
    private static final int MAX_BRANDING_ASSETS = 40;
    /** The {@code ManagedLoginVersion} of a domain that serves managed login; 1 is the classic hosted UI. */
    private static final int MANAGED_LOGIN_PAGES = 2;

    public ManagedLoginBranding createManagedLoginBranding(String userPoolId, String clientId,
                                                           Boolean useCognitoProvidedValues,
                                                           Map<String, Object> settings,
                                                           List<Map<String, Object>> assets) {
        List<String> errors = new ArrayList<>();
        collectAssetsLengthError(errors, assets);
        throwBrandingValidationErrors(errors);

        validateBrandingSource(useCognitoProvidedValues, settings);
        synchronized (poolLock(userPoolId)) {
            UserPoolClient client = copyOf(describeUserPoolClient(userPoolId, clientId));
            if (client.getManagedLoginBranding() != null) {
                throw new AwsException("ManagedLoginBrandingExistsException",
                        "A ManagedLoginBranding already exists for client " + clientId, 400);
            }

            ManagedLoginBranding branding = new ManagedLoginBranding();
            branding.setManagedLoginBrandingId(UUID.randomUUID().toString());
            branding.setUserPoolId(userPoolId);
            branding.setUseCognitoProvidedValues(Boolean.TRUE.equals(useCognitoProvidedValues));
            branding.setSettings(settings);
            branding.setAssets(assets);
            client.setManagedLoginBranding(branding);
            clientStore.put(clientId, client);
            return branding;
        }
    }

    public ManagedLoginBranding describeManagedLoginBranding(String userPoolId, String brandingId) {
        List<String> errors = new ArrayList<>();
        collectBrandingIdError(errors, brandingId);
        throwBrandingValidationErrors(errors);

        describeUserPool(userPoolId);
        return findBrandingClient(userPoolId, brandingId).getManagedLoginBranding();
    }

    public ManagedLoginBranding describeManagedLoginBrandingByClient(String userPoolId, String clientId) {
        UserPoolClient client = describeUserPoolClient(userPoolId, clientId);
        ManagedLoginBranding branding = client.getManagedLoginBranding();
        if (branding == null) {
            throw new AwsException("ResourceNotFoundException",
                    "ManagedLoginBranding for client " + clientId + " does not exist.", 400);
        }
        return branding;
    }

    /**
     * Members the request omits are left as they were, matching the identity provider update
     * semantics; an explicitly empty list or map is what clears them.
     */
    public ManagedLoginBranding updateManagedLoginBranding(String userPoolId, String brandingId,
                                                           Boolean useCognitoProvidedValues,
                                                           Map<String, Object> settings,
                                                           List<Map<String, Object>> assets) {
        List<String> errors = new ArrayList<>();
        collectAssetsLengthError(errors, assets);
        collectBrandingIdError(errors, brandingId);
        throwBrandingValidationErrors(errors);

        describeManagedLoginBranding(userPoolId, brandingId);
        validateBrandingSource(useCognitoProvidedValues, settings);
        synchronized (poolLock(userPoolId)) {
            UserPoolClient client = copyOf(findBrandingClient(userPoolId, brandingId));
            ManagedLoginBranding branding = client.getManagedLoginBranding();

            // The one source given replaces the other: Cognito's own values leave no settings and no assets.
            boolean cognitoValues = Boolean.TRUE.equals(useCognitoProvidedValues);
            branding.setUseCognitoProvidedValues(cognitoValues);
            branding.setSettings(settings);
            if (cognitoValues || assets != null) {
                branding.setAssets(assets);
            }
            branding.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            clientStore.put(client.getClientId(), client);
            return branding;
        }
    }

    /**
     * A branding request must select exactly one source of branding, and the same rule
     * applies to create and to update. Measured against Cognito in ap-southeast-1:
     *
     * <pre>
     * useCognitoProvidedValues  settings   result
     * absent                    absent     InvalidParameterException
     * true                      absent     accepted
     * false                     absent     InvalidParameterException
     * absent                    present    accepted
     * true                      present    InvalidParameterException
     * false                     present    accepted
     * </pre>
     *
     * <p>So the member being present is not what counts: {@code false} selects no source,
     * which is why it is rejected unless settings supply one.
     */
    private void validateBrandingSource(Boolean useCognitoProvidedValues, Map<String, Object> settings) {
        if (Boolean.TRUE.equals(useCognitoProvidedValues) == (settings != null)) {
            throw new AwsException("InvalidParameterException",
                    "useCognitoProvidedValues or settings should be specified (but not both)", 400);
        }
    }

    /**
     * The shape checks AWS runs before it looks anything up, so an oversized asset list against a
     * client or a branding id that does not exist reports the request problem rather than the
     * missing resource. Measured against Cognito in ap-southeast-1: 41 assets with an unknown
     * client reports the asset list, and 41 assets with a malformed branding id reports both, the
     * asset list first.
     */
    private void collectAssetsLengthError(List<String> errors, List<Map<String, Object>> assets) {
        if (assets != null && assets.size() > MAX_BRANDING_ASSETS) {
            errors.add("Value '" + renderAssets(assets) + "' at 'assets' failed to satisfy constraint: "
                    + "Member must have length less than or equal to " + MAX_BRANDING_ASSETS);
        }
    }

    private void collectBrandingIdError(List<String> errors, String brandingId) {
        if (brandingId == null || !BRANDING_ID_PATTERN.matcher(brandingId).matches()) {
            errors.add("Value '" + brandingId + "' at 'managedLoginBrandingId' failed to satisfy "
                    + "constraint: Member must satisfy regular expression pattern: "
                    + BRANDING_ID_PATTERN.pattern());
        }
    }

    private void throwBrandingValidationErrors(List<String> errors) {
        if (errors.isEmpty()) {
            return;
        }
        throw validationErrors(errors);
    }

    /** Mirrors the request model's {@code toString}, which AWS embeds in the length-constraint message. */
    private String renderAssets(List<Map<String, Object>> assets) {
        List<String> rendered = new ArrayList<>();
        for (Map<String, Object> asset : assets) {
            rendered.add("AssetType(category=" + asset.get("Category")
                    + ", colorMode=" + asset.get("ColorMode")
                    + ", extension=" + asset.get("Extension")
                    + ", bytes=" + renderAssetBytes(asset.get("Bytes"))
                    + ", resourceId=" + asset.get("ResourceId") + ")");
        }
        return "[" + String.join(", ", rendered) + "]";
    }

    /**
     * AWS renders the blob as the buffer it decoded, so the reported length is the decoded byte
     * count rather than the base64 string's. The lenient decoder is deliberate: this runs while
     * building a rejection, and must not raise a second failure of its own.
     */
    private String renderAssetBytes(Object bytes) {
        if (bytes == null) {
            return "null";
        }
        int length = Base64.getMimeDecoder().decode(String.valueOf(bytes)).length;
        return "java.nio.HeapByteBuffer[pos=0 lim=" + length + " cap=" + length + "]";
    }

    public void deleteManagedLoginBranding(String userPoolId, String brandingId) {
        describeManagedLoginBranding(userPoolId, brandingId);
        synchronized (poolLock(userPoolId)) {
            UserPoolClient client = copyOf(findBrandingClient(userPoolId, brandingId));
            client.setManagedLoginBranding(null);
            clientStore.put(client.getClientId(), client);
        }
    }

    /** The branding with an id that a stack knows without its user pool, as a copy. */
    public ManagedLoginBranding managedLoginBranding(String brandingId) {
        return copyOf(findBrandingClient(null, brandingId)).getManagedLoginBranding();
    }

    /** Puts back a branding as it was, with the members that {@link #updateManagedLoginBranding} can't take away. */
    public void restoreManagedLoginBranding(ManagedLoginBranding held) {
        synchronized (poolLock(held.getUserPoolId())) {
            UserPoolClient client =
                    copyOf(findBrandingClient(held.getUserPoolId(), held.getManagedLoginBrandingId()));
            client.setManagedLoginBranding(held);
            clientStore.put(client.getClientId(), client);
        }
    }

    /** The client that has the branding, in any pool of the account when {@code userPoolId} is null. */
    private UserPoolClient findBrandingClient(String userPoolId, String brandingId) {
        return clientStore.scan(k -> true).stream()
                .filter(c -> (userPoolId == null || userPoolId.equals(c.getUserPoolId()))
                        && c.getManagedLoginBranding() != null
                        && brandingId.equals(c.getManagedLoginBranding().getManagedLoginBrandingId()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "ManagedLoginBranding does not exist.", 400));
    }

    // ──────────────────────────── Groups ────────────────────────────

    public CognitoGroup createGroup(String userPoolId, String groupName, String description,
                                     Integer precedence, String roleArn) {
        describeUserPool(userPoolId);
        validateGroupName(groupName);
        if (groupStore.get(groupKey(userPoolId, groupName)).isPresent()) {
            throw new AwsException("GroupExistsException",
                    "A group with the name " + groupName + " already exists.", 400);
        }
        CognitoGroup group = new CognitoGroup();
        group.setGroupName(groupName);
        group.setUserPoolId(userPoolId);
        group.setDescription(description);
        group.setPrecedence(precedence);
        group.setRoleArn(roleArn);
        groupStore.put(groupKey(userPoolId, groupName), group);
        LOG.infov("Created Cognito group: {0} in pool {1}", groupName, userPoolId);
        return group;
    }

    public CognitoGroup getGroup(String userPoolId, String groupName) {
        describeUserPool(userPoolId);
        validateGroupName(groupName);
        return groupStore.get(groupKey(userPoolId, groupName))
                .orElseThrow(CognitoErrors::groupNotFound);
    }

    public List<CognitoGroup> listGroups(String userPoolId) {
        describeUserPool(userPoolId);
        String prefix = userPoolId + "::";
        List<CognitoGroup> groups = new ArrayList<>(groupStore.scan(k -> k.startsWith(prefix)));
        groups.sort(Comparator.comparing(CognitoGroup::getGroupName));
        return groups;
    }

    /** One ListGroups page, ordered by group name. The token is a cursor on the last group listed. */
    public PaginatedResult<CognitoGroup> listGroups(String userPoolId, Integer limit, String nextToken) {
        int pageSize = queryLimitPageSize(limit, "nextToken", nextToken);
        return Pagination.paginate(listGroups(userPoolId), CognitoGroup::getGroupName, pageSize, nextToken,
                "ListGroups:" + userPoolId, invalid -> new AwsException("InvalidParameterException",
                        "Provided pagination token is invalid. Check the token and try your request again.", 400));
    }

    public void deleteGroup(String userPoolId, String groupName) {
        CognitoGroup group = getGroup(userPoolId, groupName);
        long now = System.currentTimeMillis() / 1000L;
        // Each member is locked individually, one at a time, rather than holding every
        // member's lock for the duration of the loop: this method never needs more than one
        // user's invariant held at once, and locking them one at a time avoids having to
        // reason about lock ordering across members.
        for (String username : new ArrayList<>(group.getUserNames())) {
            synchronized (userLock(userPoolId, username)) {
                userStore.get(userKey(userPoolId, username)).ifPresent(user -> {
                    if (user.getGroupNames().remove(groupName)) {
                        user.setLastModifiedDate(now);
                        userStore.put(userKey(userPoolId, user.getUsername()), user);
                    }
                });
            }
        }
        groupStore.delete(groupKey(userPoolId, groupName));
        LOG.infov("Deleted Cognito group: {0} from pool {1}", groupName, userPoolId);
    }

    public CognitoGroup updateGroup(String userPoolId, String groupName, String description,
                                     Integer precedence, String roleArn) {
        CognitoGroup group = rewriteGroup(userPoolId, groupName, stored -> {
            if (description != null) stored.setDescription(description);
            if (precedence != null) stored.setPrecedence(precedence);
            if (roleArn != null) stored.setRoleArn(roleArn);
        });
        LOG.infov("Updated Cognito group: {0} in pool {1}", groupName, userPoolId);
        return group;
    }

    /**
     * Writes the group description exactly as given, null included, which {@link #updateGroup} reads
     * as "keep". Only a CloudFormation update that drops the description calls it.
     */
    public CognitoGroup replaceGroupDescription(String userPoolId, String groupName, String description) {
        CognitoGroup group = rewriteGroup(userPoolId, groupName, stored -> stored.setDescription(description));
        LOG.infov("Replaced Cognito group description: {0} in pool {1}", groupName, userPoolId);
        return group;
    }

    /** Gives a group the description, the precedence and the role it had {@code before} an update. */
    public void restoreGroupSettings(CognitoGroup before) {
        rewriteGroup(before.getUserPoolId(), before.getGroupName(), stored -> {
            stored.setDescription(before.getDescription());
            stored.setPrecedence(before.getPrecedence());
            stored.setRoleArn(before.getRoleArn());
        });
    }

    /** Reads the stored group, applies {@code change} to it, stamps the modification date and stores it. */
    private CognitoGroup rewriteGroup(String userPoolId, String groupName, Consumer<CognitoGroup> change) {
        CognitoGroup group = getGroup(userPoolId, groupName);
        change.accept(group);
        group.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        groupStore.put(groupKey(userPoolId, groupName), group);
        return group;
    }

    public List<CognitoUser> listUsersInGroup(String userPoolId, String groupName) {
        CognitoGroup group = getGroup(userPoolId, groupName);
        return group.getUserNames().stream()
                .flatMap(username -> userStore.get(userKey(userPoolId, username)).stream())
                .toList();
    }

    /**
     * One ListUsersInGroup page, ordered by username. The token is a cursor on the last member listed.
     * The group name is encoded in the token's scope because it may contain the scope's {@code :}
     * separator, which would let group {@code team} accept a token minted for {@code team:blue}.
     */
    public PaginatedResult<CognitoUser> listUsersInGroup(String userPoolId, String groupName, Integer limit,
                                                         String nextToken) {
        int pageSize = queryLimitPageSize(limit, "nextToken", nextToken);
        return Pagination.paginate(listUsersInGroup(userPoolId, groupName), CognitoUser::getUsername, pageSize,
                nextToken, "ListUsersInGroup:" + userPoolId + ":" + Base64Url.encode(groupName),
                CognitoService::invalidNextToken);
    }

    /**
     * The token scope of a list inside one pool. The pool id is encoded because an override id may
     * contain the scope's {@code :} separator, which would let pool {@code demo} accept a token minted
     * for {@code demo:zzz}.
     */
    String poolPageScope(String operation, String userPoolId) {
        return operation + ":" + regionResolver.getAccountId() + ":" + Base64Url.encode(userPoolId);
    }

    private static AwsException invalidNextToken(String token) {
        return new AwsException("InvalidParameterException", "Invalid NextToken", 400);
    }

    public void adminAddUserToGroup(String userPoolId, String groupName, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminAddUserToGroupUnderUserLock(userPoolId, groupName, resolvedUser.getUsername());
        }
    }

    private void adminAddUserToGroupUnderUserLock(String userPoolId, String groupName, String username) {
        CognitoGroup group = getGroup(userPoolId, groupName);
        CognitoUser user = adminGetUser(userPoolId, username);
        long now = System.currentTimeMillis() / 1000L;
        if (group.addUserName(user.getUsername())) {
            group.setLastModifiedDate(now);
            groupStore.put(groupKey(userPoolId, groupName), group);
        }
        if (!user.getGroupNames().contains(groupName)) {
            user.getGroupNames().add(groupName);
            user.setLastModifiedDate(now);
            userStore.put(userKey(userPoolId, user.getUsername()), user);
        }
    }

    public void adminRemoveUserFromGroup(String userPoolId, String groupName, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            adminRemoveUserFromGroupUnderUserLock(userPoolId, groupName, resolvedUser.getUsername());
        }
    }

    private void adminRemoveUserFromGroupUnderUserLock(String userPoolId, String groupName, String username) {
        CognitoGroup group = getGroup(userPoolId, groupName);
        CognitoUser user = adminGetUser(userPoolId, username);
        long now = System.currentTimeMillis() / 1000L;
        if (group.removeUserName(user.getUsername())) {
            group.setLastModifiedDate(now);
            groupStore.put(groupKey(userPoolId, groupName), group);
        }
        if (user.getGroupNames().remove(groupName)) {
            user.setLastModifiedDate(now);
            userStore.put(userKey(userPoolId, user.getUsername()), user);
        }
    }

    public List<CognitoGroup> adminListGroupsForUser(String userPoolId, String username) {
        describeUserPool(userPoolId);
        CognitoUser user = adminGetUser(userPoolId, username);
        return user.getGroupNames().stream()
                .flatMap(gn -> groupStore.get(groupKey(userPoolId, gn)).stream())
                .toList();
    }

    // ──────────────────────────── Self-Service Registration ────────────────────────────

    public CognitoUser signUp(String clientId, String username, String password, Map<String, String> attributes,
            Map<String, String> validationData, Map<String, String> clientMetadata) {
        UserPoolClient client = describeUserPoolClient(clientId);
        String userPoolId = client.getUserPoolId();
        UserPool pool = describeUserPool(userPoolId);
        if (onlyAdministratorsCreateUsers(pool)) {
            throw new AwsException("NotAuthorizedException", "SignUp is not permitted for this user pool", 400);
        }
        String inFlightKey = regionResolver.getAccountId() + "::" + userKey(userPoolId, signInKey(pool, username));
        if (!userCreatesInFlight.add(inFlightKey)) {
            throw new AwsException("UsernameExistsException", "User already exists", 400);
        }
        try {
            return signUpWithReservedUsername(client, userPoolId, username, password, attributes,
                    validationData, clientMetadata);
        } finally {
            userCreatesInFlight.remove(inFlightKey);
        }
    }

    /** {@code AllowAdminCreateUserOnly}, which a request or a template may have given as a text. */
    static boolean onlyAdministratorsCreateUsers(UserPool pool) {
        Map<String, Object> config = pool.getAdminCreateUserConfig();
        return config != null && Boolean.parseBoolean(String.valueOf(config.get("AllowAdminCreateUserOnly")));
    }

    private CognitoUser signUpWithReservedUsername(UserPoolClient client, String userPoolId,
            String username, String password, Map<String, String> attributes,
            Map<String, String> validationData, Map<String, String> clientMetadata) {
        UserPool pool = describeUserPool(userPoolId);
        requireNoAliasFormat(pool, username);
        requireAvailableSignUpUsername(pool, username);

        boolean aliasPool = usesAliasUsernames(pool);
        Map<String, String> resolvedAttributes = attributes == null
                ? new HashMap<>() : new HashMap<>(attributes);
        requireMutableAttributes(resolvedAttributes.keySet());
        requireWritableByClient(pool, client, resolvedAttributes);
        requireNoVerificationFlag(resolvedAttributes);
        if (pool.getAliasAttributes().contains("preferred_username")
                && blankToNull(resolvedAttributes.get("preferred_username")) != null) {
            throw new AwsException("InvalidParameterException",
                    "Preferred username cannot be provided for unconfirmed account, since user pool is configured for "
                            + "preferred username alias.", 400);
        }
        String canonicalUsername = username;
        if (aliasPool) {
            String aliasAttribute = aliasAttributeForValue(pool, username);
            resolvedAttributes.put(aliasAttribute, username);
            canonicalUsername = UUID.randomUUID().toString();
            resolvedAttributes.put("sub", canonicalUsername);
        }

        validateSchemaAttributes(pool, resolvedAttributes);
        requireNoAliasFormatPreferred(pool, resolvedAttributes);
        validateEmailAttribute(resolvedAttributes, false);

        String key = userKey(userPoolId, canonicalUsername);

        CognitoUser user = new CognitoUser();
        user.setUsername(canonicalUsername);
        user.setUserPoolId(userPoolId);
        updateUserPassword(user, password, SIGN_UP_PASSWORD_REFUSED);
        user.setUserStatus("UNCONFIRMED");
        user.getAttributes().putAll(resolvedAttributes);

        // Ensure sub attribute is present (required by PreSignUp event)
        if (!user.getAttributes().containsKey("sub")) {
            user.getAttributes().put("sub", UUID.randomUUID().toString());
        }

        // Fire PreSignUp BEFORE persisting: allows the trigger to block signup
        // (via lambda error) or auto-confirm/auto-verify the user (via response).
        CognitoAuthFlowHandler.PreSignUpResponse preSignUp = authFlowHandler.firePreSignUp(
                pool, client, user, validationData, clientMetadata, "PreSignUp_SignUp");
        if (preSignUp.autoConfirmUser()) {
            user.setUserStatus("CONFIRMED");
        }
        if (preSignUp.autoVerifyEmail()) {
            user.getAttributes().put("email_verified", "true");
        }
        if (preSignUp.autoVerifyPhone()) {
            user.getAttributes().put("phone_number_verified", "true");
        }

        // A user without an auto-verified attribute signs up too, and is sent no code.
        DeliveryTarget deliveryTarget = !preSignUp.autoConfirmUser() && verificationCodeService != null
                && messageDispatcher != null ? resolveSignUpDeliveryTarget(pool, user) : null;

        // Capture trigger data before publishing the live, mutable user to admin requests.
        CognitoUser triggerUser = MAPPER.convertValue(user, CognitoUser.class);
        List<MovedAlias> moved;
        synchronized (aliasLocks.lockFor(userPoolId)) {
            synchronized (userLock(userPoolId, username)) {
                UserPool currentPool = describeUserPool(userPoolId);
                if (clientStore.get(client.getClientId()).isEmpty()) {
                    throw CognitoErrors.userPoolClientNotFound(client.getClientId());
                }
                requireAvailableSignUpUsername(currentPool, username);
                userStore.put(key, user);
            }
            moved = takeVerifiedAliases(pool, user);
        }
        LOG.infov("Signed up user {0} in pool {1} (status={2})",
                username, userPoolId, user.getUserStatus());

        if (deliveryTarget != null) {
            try {
                String code = issueSignUpCode(pool, triggerUser, deliveryTarget);
                if (!sendThroughCustomEmailSender(pool, client.getClientId(), triggerUser,
                        deliveryTarget.deliveryMedium(), "CustomEmailSender_SignUp",
                        VerificationCode.Purpose.SIGNUP_CONFIRMATION, code, clientMetadata)) {
                    Map<String, Object> customMessage = authFlowHandler.fireCustomMessage(
                            pool, client, triggerUser, "CustomMessage_SignUp", clientMetadata);
                    messageDispatcher.dispatch(pool, triggerUser, VerificationCode.Purpose.SIGNUP_CONFIRMATION,
                            code, List.of(deliveryTarget.deliveryMedium()), customMessage,
                            () -> signUpConfirmationLink(client, triggerUser, code));
                }
            } catch (VerificationCodeException e) {
                rollbackSignUp(pool, user, moved);
                throw mapVerificationCodeException(e);
            } catch (CustomEmailSenderException e) {
                throw e;
            } catch (CognitoTriggerInvoker.NotPermittedException e) {
                // As with a custom sender, the user stays signed up and may ask for another code at once.
                verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(),
                        VerificationCode.Purpose.SIGNUP_CONFIRMATION);
                throw e;
            } catch (CognitoSmsRole.RefusedException e) {
                rollbackSignUp(pool, user, moved);
                throw e;
            } catch (RuntimeException e) {
                rollbackSignUp(pool, user, moved);
                throw new AwsException("CodeDeliveryFailureException",
                        "Failed to deliver the message.", 400);
            }
        }

        // When PreSignUp auto-confirms, AWS Cognito also fires PostConfirmation.
        // See: docs.aws.amazon.com/cognito/latest/developerguide/user-pool-lambda-pre-sign-up.html
        if (preSignUp.autoConfirmUser()) {
            authFlowHandler.firePostConfirmation(pool, client, triggerUser, clientMetadata, "PostConfirmation_ConfirmSignUp");
        }
        synchronized (userLock(userPoolId, user.getUsername())) {
            triggerUser.setUserStatus(user.getUserStatus());
        }
        return triggerUser;
    }

    private void requireAvailableSignUpUsername(UserPool pool, String username) {
        boolean exists = usesAliasUsernames(pool)
                ? findUserByAlias(pool.getId(), aliasAttributeForValue(pool, username), username) != null
                : findUserByUsername(pool, username) != null || namesAnotherUser(pool, username, username);
        if (exists) {
            throw new AwsException("UsernameExistsException", "User already exists", 400);
        }
    }

    private String issueSignUpCode(UserPool pool, CognitoUser user, DeliveryTarget target) {
        Map<String, Object> template = pool.getVerificationMessageTemplate();
        boolean link = "EMAIL".equals(target.deliveryMedium()) && template != null
                && "CONFIRM_WITH_LINK".equals(template.get("DefaultEmailOption"));
        return verificationCodeService.issueTo(pool.getId(), user.getUsername(),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION, Duration.ofHours(24),
                link ? null : user.getAttributes().get(target.attributeName()));
    }

    public void confirmSignUp(String clientId, String username) {
        confirmSignUp(clientId, username, null, Map.of());
    }

    public void confirmSignUp(String clientId, String username, String confirmationCode) {
        confirmSignUp(clientId, username, confirmationCode, Map.of());
    }

    public String confirmSignUp(String clientId, String username, String confirmationCode,
                                Map<String, String> clientMetadata) {
        return confirmSignUp(clientId, username, confirmationCode, false, clientMetadata);
    }

    /**
     * ConfirmSignUp. Where the address or number it verifies is another user's alias, "a value of true [for
     * ForceAliasCreation] migrates the alias from an existing user to the new user". "If false and an attribute
     * belongs to an existing alias, this request returns an AliasExistsException error", and the code stays usable.
     */
    public String confirmSignUp(String clientId, String username, String confirmationCode,
                                boolean forceAliasCreation, Map<String, String> clientMetadata) {
        UserPoolClient client = describeUserPoolClient(clientId);
        String userPoolId = client.getUserPoolId();
        CognitoUser resolvedUser = userUnlessHidden(client, username);
        if (resolvedUser == null) {
            throw CognitoErrors.hiddenUserNotConfirmed();
        }
        UserPool pool;
        SignUpConfirmation confirmation;
        synchronized (aliasLocks.lockFor(userPoolId)) {
            synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
                pool = poolStore.get(userPoolId).orElseThrow(() -> userPoolNotFound(userPoolId));
                confirmation = confirmSignUpUnderUserLock(client, pool, resolvedUser.getUsername(), confirmationCode,
                        forceAliasCreation);
            }
            takeVerifiedAliases(pool, confirmation.user());
        }
        authFlowHandler.firePostConfirmation(pool, client, confirmation.user(),
                clientMetadata, "PostConfirmation_ConfirmSignUp");
        return confirmation.attribute() == null ? null
                : authFlowHandler.confirmedSignUpSession(pool, client, confirmation.user(), confirmation.attribute());
    }

    /**
     * Confirms a sign-up opened from a shared-host link. The request carries no AWS credential,
     * so it arrives in the default account. The client id is unique across accounts, and the
     * confirmation runs in the account that owns that client. A custom domain pins its account
     * before the controller calls {@link #confirmSignUp} instead of this method.
     */
    void confirmSignUpFromSharedHost(String clientId, String username, String confirmationCode) {
        if (clientStore instanceof AccountAwareStorageBackend<UserPoolClient> aware) {
            String accountId = aware.findAnyAccountEntry(clientId)
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Client not found", 400))
                    .account();
            RequestScopes.runAs(accountId, () ->
                    confirmSignUp(clientId, username, confirmationCode, Map.of()));
            return;
        }
        confirmSignUp(clientId, username, confirmationCode, Map.of());
    }

    private record SignUpConfirmation(CognitoUser user, String attribute) {}

    private SignUpConfirmation confirmSignUpUnderUserLock(UserPoolClient client, UserPool pool, String username,
            String confirmationCode, boolean forceAliasCreation) {
        CognitoUser user = adminGetUser(client.getUserPoolId(), username);
        requireUnconfirmed(user);
        String attribute = null;
        if (verificationCodeService != null) {
            DeliveryTarget target = resolveSignUpDeliveryTarget(pool, user);
            String destination = wrongCodes.redeem(CognitoWrongCodes.Operation.CONFIRM_SIGN_UP, pool.getId(),
                    subjectOf(user), () -> redeemSignUpCode(pool, user, target, confirmationCode, forceAliasCreation));

            if (target != null) {
                String name = target.attributeName();
                if (verifiesSentTo(user, name, destination)) {
                    user.getAttributes().put(name + "_verified", "true");
                    attribute = destination == null ? null : name;
                }
            }
        }
        user.setUserStatus("CONFIRMED");
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(client.getUserPoolId(), user.getUsername()), user);
        return new SignUpConfirmation(MAPPER.convertValue(user, CognitoUser.class), attribute);
    }

    /** Spends the code a sign-up was sent, and returns where it was sent to. */
    private String redeemSignUpCode(UserPool pool, CognitoUser user, DeliveryTarget target, String confirmationCode,
                                    boolean forceAliasCreation) {
        try {
            return verificationCodeService.consume(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.SIGNUP_CONFIRMATION,
                    confirmationCode == null ? "" : confirmationCode, sentTo -> {
                        if (!forceAliasCreation && target != null
                                && verifiesSentTo(user, target.attributeName(), sentTo)) {
                            requireAliasFree(pool, user, target.attributeName(),
                                    user.getAttributes().get(target.attributeName()));
                        }
                    });
        } catch (VerificationCodeException e) {
            // Who was sent no code is confirmed by an administrator or the pre sign-up function.
            boolean spent = switch (e.getKind()) {
                case SPENT -> true;
                case EXPIRED, NOT_FOUND -> wrongCodes.count(CognitoWrongCodes.Operation.CONFIRM_SIGN_UP,
                        pool.getId(), subjectOf(user)) > VerificationCodeService.MAX_ATTEMPTS;
                case MISMATCH, RATE_LIMIT -> false;
            };
            throw spent ? new AwsException("CodeMismatchException",
                    "Exceed max confirmation code attempts. Please resend confirmation code and retry.", 400)
                    : mapVerificationCodeException(e);
        }
    }

    /**
     * Whether a code sent to {@code destination} verifies the attribute as it is now. Links and codes issued before
     * destination binding can confirm, but cannot start a sign-in.
     */
    private static boolean verifiesSentTo(CognitoUser user, String attribute, String destination) {
        return destination == null || destination.equals(user.getAttributes().get(attribute));
    }

    private void requireAliasFree(UserPool pool, CognitoUser user, String attribute, String value) {
        if (!aliasHolders(pool, user.getUsername(), attribute, value).isEmpty()) {
            throw aliasExists();
        }
    }

    Map<String, String> signUpCodeDeliveryDetails(CognitoUser user) {
        UserPool pool = describeUserPool(user.getUserPoolId());
        if (!isSignUpConfirmationEnabled(pool)) {
            return Map.of();
        }
        DeliveryTarget deliveryTarget = resolveSignUpDeliveryTarget(pool, user);
        if (deliveryTarget == null) {
            return Map.of();
        }
        return deliveryTarget.details();
    }

    public Map<String, String> resendConfirmationCode(String clientId, String username) {
        return resendConfirmationCode(clientId, username, Map.of());
    }

    public Map<String, String> resendConfirmationCode(String clientId, String username,
                                                      Map<String, String> clientMetadata) {
        UserPoolClient client = describeUserPoolClient(clientId);
        UserPool pool = describeUserPool(client.getUserPoolId());
        CognitoUser user = userUnlessHidden(client, username);
        if (!isSignUpConfirmationEnabled(pool)) {
            throw new AwsException("NotAuthorizedException",
                    "Cannot resend codes. Auto verification not turned on.", 400);
        }
        if (user == null || CognitoErrors.hidesUnknownUsers(client) && !user.isEnabled()) {
            return simulatedSignUpCodeDelivery(pool, username).details();
        }
        requireUnconfirmed(user);

        DeliveryTarget deliveryTarget = resolveSignUpDeliveryTarget(pool, user);
        if (deliveryTarget == null) {
            throw new AwsException("InvalidParameterException",
                    "Cannot confirm user because email or phone_number is missing", 400);
        }

        ensureVerificationWiring();
        verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION);
        try {
            String code = issueSignUpCode(pool, user, deliveryTarget);
            if (!sendThroughCustomEmailSender(pool, client.getClientId(), user,
                    deliveryTarget.deliveryMedium(), "CustomEmailSender_ResendCode",
                    VerificationCode.Purpose.SIGNUP_CONFIRMATION, code, clientMetadata)) {
                Map<String, Object> customMessage = authFlowHandler.fireCustomMessage(
                        pool, client, user, "CustomMessage_ResendCode", clientMetadata);
                messageDispatcher.dispatch(pool, user, VerificationCode.Purpose.SIGNUP_CONFIRMATION,
                        code, List.of(deliveryTarget.deliveryMedium()), customMessage,
                        () -> signUpConfirmationLink(client, user, code));
            }
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        } catch (CustomEmailSenderException e) {
            throw e;
        } catch (CognitoSmsRole.RefusedException | CognitoTriggerInvoker.NotPermittedException e) {
            verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.SIGNUP_CONFIRMATION);
            throw e;
        } catch (RuntimeException e) {
            verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.SIGNUP_CONFIRMATION);
            throw new AwsException("CodeDeliveryFailureException",
                    "Failed to deliver the message.", 400);
        }

        return deliveryTarget.details();
    }

    /**
     * What ResendConfirmationCode reports for a user who is unknown or disabled when the client hides that: AWS
     * returns "a response indicating a code was sent to a simulated destination". It is one the pool verifies.
     */
    private DeliveryTarget simulatedSignUpCodeDelivery(UserPool pool, String username) {
        List<String> verified = pool.getAutoVerifiedAttributes();
        return simulatedDeliveryTarget(pool, username, verified.contains("phone_number")
                && !(verified.contains("email") && isEmailShaped(username)));
    }

    public void adminConfirmSignUp(String userPoolId, String username) {
        adminConfirmSignUp(userPoolId, username, Map.of());
    }

    public void adminConfirmSignUp(String userPoolId, String username, Map<String, String> clientMetadata) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        CognitoUser user;
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            user = adminConfirmSignUpUnderUserLock(userPoolId, resolvedUser.getUsername());
        }
        authFlowHandler.firePostConfirmation(describeUserPool(userPoolId), null, user,
                clientMetadata, "PostConfirmation_ConfirmSignUp");
    }

    private CognitoUser adminConfirmSignUpUnderUserLock(String userPoolId, String username) {
        CognitoUser user = adminGetUser(userPoolId, username);
        requireUnconfirmed(user);
        user.setUserStatus("CONFIRMED");
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(userPoolId, user.getUsername()), user);
        LOG.infov("Admin confirmed sign up for user {0} in pool {1}", username, userPoolId);
        return user;
    }

    private static void requireUnconfirmed(CognitoUser user) {
        if (!"UNCONFIRMED".equals(user.getUserStatus())) {
            throw new AwsException("NotAuthorizedException",
                    "User cannot be confirmed. Current status is " + user.getUserStatus(), 400);
        }
    }

    // ──────────────────────────── Auth ────────────────────────────

    public Map<String, Object> initiateAuth(String clientId, String authFlow, Map<String, String> authParameters) {
        return initiateAuth(clientId, authFlow, authParameters, Map.of());
    }

    public Map<String, Object> initiateAuth(String clientId, String authFlow, Map<String, String> authParameters,
                                             Map<String, String> clientMetadata) {
        return initiateAuth(clientId, authFlow, authParameters, null, clientMetadata);
    }

    Map<String, Object> initiateAuth(String clientId, String authFlow, Map<String, String> authParameters,
                                      String session, Map<String, String> clientMetadata) {
        return authFlowHandler.initiateAuth(clientId, authFlow, authParameters, session, clientMetadata);
    }

    public Map<String, Object> adminInitiateAuth(String userPoolId, String clientId, String authFlow,
                                                  Map<String, String> authParameters) {
        return adminInitiateAuth(userPoolId, clientId, authFlow, authParameters, Map.of());
    }

    public Map<String, Object> adminInitiateAuth(String userPoolId, String clientId, String authFlow,
                                                  Map<String, String> authParameters,
                                                  Map<String, String> clientMetadata) {
        return adminInitiateAuth(userPoolId, clientId, authFlow, authParameters, null, clientMetadata);
    }

    Map<String, Object> adminInitiateAuth(String userPoolId, String clientId, String authFlow,
                                           Map<String, String> authParameters, String session,
                                           Map<String, String> clientMetadata) {
        return authFlowHandler.adminInitiateAuth(userPoolId, clientId, authFlow, authParameters, session,
                clientMetadata);
    }

    CognitoUser signInAfterConfirmation(UserPoolClient client, String session) {
        return authFlowHandler.signInAfterConfirmation(describeUserPool(client.getUserPoolId()), client, session);
    }

    Map<String, Object> answerManagedLoginMfa(UserPoolClient client, String username, String challenge,
                                              String session, String code) {
        refuseBlockedAddress(client, username);
        return authFlowHandler.answerManagedLoginMfa(describeUserPool(client.getUserPoolId()), client, username,
                challenge, session, code);
    }

    /** Managed login's username and password check; see {@link CognitoAuthFlowHandler#authenticateManagedLogin}. */
    Map<String, Object> authenticateManagedLogin(UserPoolClient client, String username, String password) {
        refuseBlockedAddress(client, username);
        return authFlowHandler.authenticateManagedLogin(describeUserPool(client.getUserPoolId()), client,
                username, password);
    }

    /** Managed login's choice-based sign-in; see {@link CognitoAuthFlowHandler#managedLoginFirstFactors}. */
    List<String> managedLoginFirstFactors(UserPoolClient client) {
        return authFlowHandler.managedLoginFirstFactors(describeUserPool(client.getUserPoolId()), client);
    }

    /** See {@link CognitoAuthFlowHandler#startManagedLoginEmailOtp}. */
    String startManagedLoginEmailOtp(UserPoolClient client, String username) {
        refuseBlockedAddress(client, username);
        return authFlowHandler.startManagedLoginEmailOtp(describeUserPool(client.getUserPoolId()), client, username);
    }

    /** See {@link CognitoAuthFlowHandler#completeManagedLoginEmailOtp}. */
    CognitoUser completeManagedLoginEmailOtp(UserPoolClient client, String session, String code) {
        refuseBlockedAddress(client, null);
        return authFlowHandler.completeManagedLoginEmailOtp(describeUserPool(client.getUserPoolId()), client,
                session, code);
    }

    public Map<String, Object> respondToAuthChallenge(String clientId, String challengeName,
                                                       String session, Map<String, String> responses) {
        return authFlowHandler.respondToAuthChallenge(clientId, challengeName, session, responses, Map.of());
    }

    public Map<String, Object> respondToAuthChallenge(String clientId, String challengeName,
                                                       String session, Map<String, String> responses,
                                                       Map<String, String> clientMetadata) {
        return authFlowHandler.respondToAuthChallenge(clientId, challengeName, session, responses, clientMetadata);
    }

    public Map<String, Object> adminRespondToAuthChallenge(String userPoolId, String clientId,
                                                             String challengeName, String session,
                                                             Map<String, String> responses) {
        return authFlowHandler.adminRespondToAuthChallenge(userPoolId, clientId, challengeName, session, responses, Map.of());
    }

    public Map<String, Object> adminRespondToAuthChallenge(String userPoolId, String clientId,
                                                             String challengeName, String session,
                                                             Map<String, String> responses,
                                                             Map<String, String> clientMetadata) {
        return authFlowHandler.adminRespondToAuthChallenge(userPoolId, clientId, challengeName, session, responses, clientMetadata);
    }

    public Map<String, Object> associateSoftwareToken(String accessToken, String session) {
        return authFlowHandler.associateSoftwareToken(accessToken, session);
    }

    public Map<String, Object> verifySoftwareToken(String accessToken, String session, String userCode) {
        return verifySoftwareToken(accessToken, session, userCode, null);
    }

    public Map<String, Object> verifySoftwareToken(String accessToken, String session, String userCode,
                                                   String friendlyDeviceName) {
        return authFlowHandler.verifySoftwareToken(accessToken, session, userCode, friendlyDeviceName);
    }

    void beginSoftwareTokenMfa(String poolId, String username, String secret) {
        synchronized (userLock(poolId, username)) {
            CognitoUser user = adminGetUser(poolId, username);
            user.setPendingSoftwareTokenMfaSecret(secret);
            user.setPendingSoftwareTokenMfaAttemptsRemaining(CognitoTotp.MAX_FAILED_ATTEMPTS);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(poolId, user.getUsername()), user);
        }
    }

    boolean activateSoftwareTokenMfa(String poolId, String username, String expectedSecret,
                                     String code, String friendlyDeviceName, Instant now) {
        synchronized (userLock(poolId, username)) {
            CognitoUser user = adminGetUser(poolId, username);
            String pending = user.getPendingSoftwareTokenMfaSecret();
            if (pending == null) {
                throw new AwsException("InvalidParameterException", "No software token is awaiting verification", 400);
            }
            if (expectedSecret != null && !expectedSecret.equals(pending)) {
                throw new AwsException("NotAuthorizedException", "Software token association has changed", 400);
            }
            Integer storedAttempts = user.getPendingSoftwareTokenMfaAttemptsRemaining();
            int attemptsRemaining = storedAttempts == null ? CognitoTotp.MAX_FAILED_ATTEMPTS : storedAttempts;
            if (attemptsRemaining <= 0) {
                return false;
            }
            if (!CognitoTotp.validCode(pending, code, now)) {
                user.setPendingSoftwareTokenMfaAttemptsRemaining(attemptsRemaining - 1);
                userStore.put(userKey(poolId, user.getUsername()), user);
                return false;
            }
            user.setSoftwareTokenMfaSecret(pending);
            user.setLastSoftwareTokenMfaStep(null);
            user.setSoftwareTokenMfaDeviceName(friendlyDeviceName == null || friendlyDeviceName.isEmpty()
                    ? null : friendlyDeviceName);
            user.setPendingSoftwareTokenMfaSecret(null);
            user.setPendingSoftwareTokenMfaAttemptsRemaining(null);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(poolId, user.getUsername()), user);
            return true;
        }
    }

    /**
     * AdminDeleteSoftwareToken: removes the user's verified TOTP authenticator, which turns software-token MFA
     * off for them until they associate and verify a new one. A user with no verified authenticator is refused,
     * as AWS refuses them.
     */
    public void adminDeleteSoftwareToken(String userPoolId, String username) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            CognitoUser user = adminGetUser(userPoolId, resolvedUser.getUsername());
            if (user.getSoftwareTokenMfaSecret() == null) {
                throw new AwsException("ResourceNotFoundException",
                        "Software token MFA has not been configured for this user.", 400);
            }
            user.setSoftwareTokenMfaSecret(null);
            user.setSoftwareTokenMfaDeviceName(null);
            user.setLastSoftwareTokenMfaStep(null);
            user.setSoftwareTokenMfaSettings(null);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(userPoolId, user.getUsername()), user);
        }
    }

    /**
     * Records {@code step} as the user's last accepted software-token step, refusing it when a code
     * from that step or an earlier one already answered a challenge (RFC 6238 section 5.2).
     */
    boolean consumeSoftwareTokenStep(String poolId, String username, long step) {
        synchronized (userLock(poolId, username)) {
            CognitoUser user = adminGetUser(poolId, username);
            Long last = user.getLastSoftwareTokenMfaStep();
            if (last != null && step <= last) {
                return false;
            }
            user.setLastSoftwareTokenMfaStep(step);
            userStore.put(userKey(poolId, user.getUsername()), user);
            return true;
        }
    }

    // ──────────────────────────── Passkeys (WebAuthn) ────────────────────────────

    /** StartWebAuthnRegistration: creation options for the access token's user, whose challenge the app client must answer. */
    public Map<String, Object> startWebAuthnRegistration(String accessToken) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        UserPool pool = describeUserPool(token.poolId());
        requireWebAuthnEnabled(pool);
        String relyingPartyId = webAuthnRelyingPartyId(pool);
        CognitoUser user = adminGetUser(token.poolId(), token.username());
        if (user.getWebAuthnCredentials().size() >= CognitoWebAuthn.MAX_CREDENTIALS_PER_USER) {
            throw new AwsException("LimitExceededException",
                    "A user can register at most " + CognitoWebAuthn.MAX_CREDENTIALS_PER_USER + " passkeys.", 400);
        }
        String userHandle = subjectOf(user);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("CredentialCreationOptions", webAuthn.startRegistration(pool.getId(), user.getUsername(),
                userHandle, token.clientId(), relyingPartyId, webAuthnUserVerification(pool),
                user.getWebAuthnCredentials()));
        return response;
    }

    /** CompleteWebAuthnRegistration: verifies the {@code RegistrationResponseJSON} and stores the passkey. */
    public void completeWebAuthnRegistration(String accessToken, JsonNode credential) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        if (credential == null || !credential.isObject()) {
            throw new AwsException("InvalidParameterException", "Credential is required", 400);
        }
        UserPool pool = describeUserPool(token.poolId());
        requireWebAuthnEnabled(pool);
        WebAuthnCredential registered = webAuthn.completeRegistration(pool.getId(), token.username(),
                token.clientId(), credential);
        synchronized (userLock(token.poolId(), token.username())) {
            CognitoUser user = adminGetUser(token.poolId(), token.username());
            List<WebAuthnCredential> credentials = user.getWebAuthnCredentials();
            if (credentials.size() >= CognitoWebAuthn.MAX_CREDENTIALS_PER_USER) {
                throw new AwsException("LimitExceededException",
                        "A user can register at most " + CognitoWebAuthn.MAX_CREDENTIALS_PER_USER + " passkeys.",
                        400);
            }
            if (credentials.stream().anyMatch(c -> c.getCredentialId().equals(registered.getCredentialId()))) {
                throw new AwsException("InvalidParameterException", "This passkey is already registered.", 400);
            }
            credentials.add(registered);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(token.poolId(), user.getUsername()), user);
        }
    }

    /**
     * ListWebAuthnCredentials: the access token's user's passkeys, oldest first, a page of at most 20 at
     * a time. {@code NextToken} is a cursor on the last passkey listed, so deleting a passkey between two
     * pages does not shift the next page past one.
     */
    public Map<String, Object> listWebAuthnCredentials(String accessToken, Integer maxResults, String nextToken) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        if (maxResults != null && (maxResults < 0 || maxResults > CognitoWebAuthn.MAX_CREDENTIALS_PER_USER)) {
            String constraint = maxResults < 0
                    ? "greater than or equal to 0"
                    : "less than or equal to " + CognitoWebAuthn.MAX_CREDENTIALS_PER_USER;
            throw validationError(
                    "Value '" + maxResults + "' at 'maxResults' failed to satisfy "
                            + "constraint: Member must have value " + constraint);
        }
        int pageSize = maxResults == null || maxResults == 0 ? CognitoWebAuthn.MAX_CREDENTIALS_PER_USER : maxResults;
        List<WebAuthnCredential> credentials = adminGetUser(token.poolId(), token.username()).getWebAuthnCredentials();
        PaginatedResult<WebAuthnCredential> listed = Pagination.paginate(credentials,
                CognitoService::webAuthnCredentialCursor, pageSize, nextToken, "ListWebAuthnCredentials",
                invalid -> new AwsException("InvalidParameterException", "Invalid NextToken", 400));
        List<Map<String, Object>> page = new ArrayList<>();
        for (WebAuthnCredential credential : listed.items()) {
            Map<String, Object> description = new LinkedHashMap<>();
            if (credential.getAuthenticatorAttachment() != null) {
                description.put("AuthenticatorAttachment", credential.getAuthenticatorAttachment());
            }
            description.put("AuthenticatorTransports", credential.getTransports());
            description.put("CreatedAt", EpochSeconds.fromMillis(credential.getCreatedAtMillis()));
            description.put("CredentialId", credential.getCredentialId());
            description.put("FriendlyCredentialName", credential.getFriendlyCredentialName());
            description.put("RelyingPartyId", credential.getRelyingPartyId());
            page.add(description);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Credentials", page);
        if (listed.nextToken() != null) {
            response.put("NextToken", listed.nextToken());
        }
        return response;
    }

    /** Orders passkeys by registration time, the credential ID telling apart two registered in one millisecond. */
    private static String webAuthnCredentialCursor(WebAuthnCredential credential) {
        return String.format(Locale.ROOT, "%019d/%s", credential.getCreatedAtMillis(), credential.getCredentialId());
    }

    // ──────────────────────────── Devices ────────────────────────────

    /**
     * AdminListDevices: the user's remembered devices. Floci does not track devices: a sign-in returns no
     * {@code NewDeviceMetadata} and {@code ConfirmDevice} is not served, so no user has one and the list is
     * empty. A pool without a {@code DeviceConfiguration} is refused, as AWS refuses it. No page carries a
     * {@code PaginationToken}, so a token sent back is one AWS would fail to decode.
     */
    public Map<String, Object> adminListDevices(String userPoolId, String username, Integer limit,
                                                String paginationToken) {
        List<String> violations = new ArrayList<>();
        if (limit != null) {
            String range = SmithyValidationErrors.outOfRange("limit", limit, 0, MAX_DEVICES_PAGE);
            if (range != null) {
                violations.add(range);
            }
        }
        addPaginationTokenViolations(violations, "paginationToken", paginationToken);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violations);
        }
        UserPool pool = poolStore.get(userPoolId).orElseThrow(() -> userPoolNotFound(userPoolId));
        if (pool.getDeviceConfiguration() == null || pool.getDeviceConfiguration().isEmpty()) {
            throw new AwsException("InvalidUserPoolConfigurationException",
                    "Device tracking not currently enabled for this pool.", 400);
        }
        adminGetUser(userPoolId, username);
        if (paginationToken != null) {
            throw new AwsException("InvalidParameterException",
                    "Pagination token exception in operation 'ListDevices': decoding error; possible tampering "
                            + "detected", 400);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Devices", List.of());
        return response;
    }

    // ──────────────────────────── Sign-in events ────────────────────────────

    /**
     * Whether the pool records sign-in events: AWS offers them with threat protection, which needs the
     * Plus feature plan and an {@code AdvancedSecurityMode} of AUDIT or ENFORCED. Floci stores both
     * settings without checking one against the other, so a pool can hold a mode its plan never allows.
     */
    static boolean signInEventsEnabled(UserPool pool) {
        if (!"PLUS".equals(pool.getUserPoolTier()) || pool.getUserPoolAddOns() == null) {
            return false;
        }
        Object mode = pool.getUserPoolAddOns().get("AdvancedSecurityMode");
        return "AUDIT".equals(mode) || "ENFORCED".equals(mode);
    }

    /** Refuses a threat-protection operation on a pool that does not record sign-in events, as AWS refuses it. */
    static void requireThreatProtection(UserPool pool) {
        if (!signInEventsEnabled(pool)) {
            throw CognitoErrors.threatProtectionNotEnabled();
        }
    }

    /** {@link CognitoSesIdentityAccess#checkIdentity} for a setting of the pool other than its email configuration. */
    void requireSesIdentity(String structure, String sourceArn, String poolArn) {
        sesIdentityAccess.checkIdentity(structure, sourceArn, poolArn);
    }

    /**
     * Records a SignIn event for a user who gave the right ({@code passwordVerified}) or wrong password,
     * when the pool records events. A right password is {@code InProgress} until the sign-in ends in
     * tokens, which {@link #completeSignInEvent} then marks Pass. Returns the event id, or null when
     * nothing was recorded. A failure here is logged and never reaches the sign-in.
     */
    String recordSignInEvent(UserPool pool, CognitoUser user, boolean passwordVerified) {
        return recordSignInEvent(pool, user, event -> {
            event.setEventResponse(passwordVerified ? "InProgress" : "Fail");
            event.getChallengeResponses().add(new CognitoAuthEvent.Challenge("Password",
                    passwordVerified ? "Success" : "Failure"));
        });
    }

    private String recordSignInEvent(UserPool pool, CognitoUser user, Consumer<CognitoAuthEvent> outcome) {
        if (!signInEventsEnabled(pool)) {
            return null;
        }
        try {
            CognitoAuthEvent event = new CognitoAuthEvent();
            event.setEventId(UUID.randomUUID().toString());
            event.setUserPoolId(pool.getId());
            event.setUserSub(authEventSubject(user));
            event.setEventType("SignIn");
            event.setCreationMillis(clock.millis());
            event.setSequence(authEventSequence.incrementAndGet());
            outcome.accept(event);
            synchronized (userLock(pool.getId(), user.getUsername())) {
                if (!userStillOwnsAuthEvents(pool.getId(), user)) {
                    return null;
                }
                authEventStore.put(authEventKey(pool.getId(), event.getUserSub(), event.getEventId()), event);
            }
            return event.getEventId();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not record a sign-in event for user {0} in pool {1}", user.getUsername(),
                    pool.getId());
            return null;
        }
    }

    /**
     * Refuses a sign-in or sign-up through the client from an address its threat protection settings always block, and
     * records the refusal for {@code username} when that is a user of the pool. Custom authentication is enforced in
     * its own mode where the pool gives it one.
     */
    private void refuseBlockedAddress(UserPoolClient client, String username, String address,
                                      boolean customAuthentication) {
        UserPool pool = describeUserPool(client.getUserPoolId());
        if (!CognitoRiskConfigurations.blocks(pool, client, address, customAuthentication)) {
            return;
        }
        findUser(pool, username).ifPresent(user -> recordSignInEvent(pool, user, event -> {
            event.setEventResponse("Fail");
            event.setIpAddress(address);
            event.setRiskDecision("Block");
        }));
        throw new AwsException("NotAuthorizedException", "Request not allowed due to security reasons.", 400);
    }

    /** As above, for the address the current request came from. */
    void refuseBlockedAddress(UserPoolClient client, String username) {
        refuseBlockedAddress(client, username, requestAddress.get(), false);
    }

    /**
     * As above, for a request any app can make, which may name its user's address in {@code UserContextData}. AWS takes
     * that address only through a client with {@code EnablePropagateAdditionalUserContextData}. An unknown client has
     * nothing to check: the operation itself refuses it, in its own order.
     */
    void refuseBlockedUserContext(String clientId, String username, String userContextAddress,
                                  boolean customAuthentication) {
        UserPoolClient client = clientStore.get(clientId).orElse(null);
        if (client == null) {
            return;
        }
        boolean propagates = Boolean.TRUE.equals(client.getEnablePropagateAdditionalUserContextData());
        if (userContextAddress != null && !propagates
                && signInEventsEnabled(describeUserPool(client.getUserPoolId()))) {
            throw new AwsException("InvalidParameterException",
                    "Cannot use IP Address passed into UserContextData", 400);
        }
        refuseBlockedAddress(client, username,
                userContextAddress != null && propagates ? userContextAddress : requestAddress.get(),
                customAuthentication);
    }

    /**
     * As above, for an administrative sign-in, whose {@code ContextData} may name its user's address. Without one the
     * address of the request itself is checked, so that a list of blocked addresses is never passed over.
     */
    void refuseBlockedAdminContext(String clientId, String username, String contextAddress,
                                   boolean customAuthentication) {
        clientStore.get(clientId).ifPresent(client -> refuseBlockedAddress(client, username,
                contextAddress != null ? contextAddress : requestAddress.get(), customAuthentication));
    }

    private Optional<CognitoUser> findUser(UserPool pool, String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(adminGetUser(pool.getId(), username));
        } catch (AwsException e) {
            if (!"UserNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return Optional.empty();
        }
    }

    /** Marks a SignIn event Pass once its sign-in ended in tokens, with the MFA code that was verified on the way. */
    void completeSignInEvent(String poolId, CognitoUser user, String eventId, boolean mfaVerified) {
        if (eventId == null) {
            return;
        }
        try {
            String key = authEventKey(poolId, authEventSubject(user), eventId);
            // The user's lock is the one its deletion sweeps the events under, so a sign-in that finishes
            // after the user is gone cannot write the event back.
            synchronized (userLock(poolId, user.getUsername())) {
                if (!userStillOwnsAuthEvents(poolId, user)) {
                    return;
                }
                authEventStore.get(key).ifPresent(event -> {
                    event.setEventResponse("Pass");
                    if (mfaVerified) {
                        event.getChallengeResponses().add(new CognitoAuthEvent.Challenge("Mfa", "Success"));
                    }
                    authEventStore.put(key, event);
                });
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not complete sign-in event {0} in pool {1}", eventId, poolId);
        }
    }

    private boolean userStillOwnsAuthEvents(String poolId, CognitoUser user) {
        return userStore.get(userKey(poolId, user.getUsername()))
                .map(stored -> authEventSubject(stored).equals(authEventSubject(user)))
                .orElse(false);
    }

    private static String authEventSubject(CognitoUser user) {
        String sub = user.getAttributes() == null ? null : user.getAttributes().get("sub");
        return sub != null ? sub : user.getUsername();
    }

    private static String authEventKey(String poolId, String userSub, String eventId) {
        return poolId + "::" + userSub + "::" + eventId;
    }

    /**
     * The keys of the events a pool, or one of its users when {@code userSub} is given, owns. Pool ids and
     * subs are caller-chosen and may contain the key delimiter, so a key prefix can also match another
     * pool's or user's events; the stored event's own fields settle ownership.
     */
    private List<String> authEventKeysOwnedBy(String poolId, String userSub) {
        String prefix = userSub == null ? poolId + "::" : authEventKey(poolId, userSub, "");
        return authEventStore.keys().stream()
                .filter(k -> k.startsWith(prefix))
                .filter(k -> authEventStore.get(k)
                        .map(e -> poolId.equals(e.getUserPoolId())
                                && (userSub == null || userSub.equals(e.getUserSub())))
                        .orElse(false))
                .toList();
    }

    private void deleteAuthEventsOfUser(String poolId, CognitoUser user) {
        authEventKeysOwnedBy(poolId, authEventSubject(user)).forEach(authEventStore::delete);
    }

    private void deleteAuthEventsOfPool(String poolId) {
        authEventKeysOwnedBy(poolId, null).forEach(authEventStore::delete);
    }

    /**
     * AdminListUserAuthEvents: the user's recorded sign-ins, newest first, a page of at most 60 at a time.
     * {@code NextToken} is a cursor on the last event listed, so an event recorded between two pages does
     * not shift the next page.
     */
    public Map<String, Object> adminListUserAuthEvents(String userPoolId, String username, Integer maxResults,
                                                       String nextToken) {
        if (maxResults != null && (maxResults < 0 || maxResults > MAX_AUTH_EVENTS_PAGE)) {
            String constraint = maxResults < 0
                    ? "greater than or equal to 0"
                    : "less than or equal to " + MAX_AUTH_EVENTS_PAGE;
            throw validationError(
                    "Value '" + maxResults + "' at 'maxResults' failed to satisfy "
                            + "constraint: Member must have value " + constraint);
        }
        UserPool pool = poolStore.get(userPoolId).orElseThrow(() -> userPoolNotFound(userPoolId));
        requireThreatProtection(pool);
        CognitoUser user = adminGetUser(userPoolId, username);
        int pageSize = maxResults == null || maxResults == 0 ? MAX_AUTH_EVENTS_PAGE : maxResults;
        List<CognitoAuthEvent> events = authEventKeysOwnedBy(userPoolId, authEventSubject(user)).stream()
                .flatMap(k -> authEventStore.get(k).stream())
                .toList();
        PaginatedResult<CognitoAuthEvent> listed = Pagination.paginate(events,
                CognitoService::authEventCursor, pageSize, nextToken, "AdminListUserAuthEvents",
                invalid -> new AwsException("InvalidParameterException", "Invalid NextToken", 400));
        List<Map<String, Object>> page = new ArrayList<>();
        for (CognitoAuthEvent event : listed.items()) {
            Map<String, Object> description = new LinkedHashMap<>();
            description.put("EventId", event.getEventId());
            description.put("EventType", event.getEventType());
            description.put("CreationDate", EpochSeconds.fromMillis(event.getCreationMillis()));
            description.put("EventResponse", event.getEventResponse());
            List<Map<String, Object>> challenges = new ArrayList<>();
            for (CognitoAuthEvent.Challenge challenge : event.getChallengeResponses()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("ChallengeName", challenge.getChallengeName());
                entry.put("ChallengeResponse", challenge.getChallengeResponse());
                challenges.add(entry);
            }
            description.put("ChallengeResponses", challenges);
            if (event.getRiskDecision() != null) {
                description.put("EventRisk", Map.of("RiskDecision", event.getRiskDecision()));
            }
            if (event.getIpAddress() != null) {
                description.put("EventContextData", Map.of("IpAddress", event.getIpAddress()));
            }
            CognitoAuthEvent.Feedback given = event.getFeedback();
            if (given != null) {
                Map<String, Object> feedback = new LinkedHashMap<>();
                feedback.put("FeedbackValue", given.feedbackValue());
                feedback.put("Provider", given.provider());
                feedback.put("FeedbackDate", EpochSeconds.fromMillis(given.feedbackMillis()));
                description.put("EventFeedback", feedback);
            }
            page.add(description);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("AuthEvents", page);
        if (listed.nextToken() != null) {
            response.put("NextToken", listed.nextToken());
        }
        return response;
    }

    /**
     * Sorts ascending as newest first: both times are inverted, and the event id settles two events
     * created in the same millisecond with the same sequence, which only a restart can produce.
     */
    private static String authEventCursor(CognitoAuthEvent event) {
        return String.format(Locale.ROOT, "%019d/%019d/%s", Long.MAX_VALUE - event.getCreationMillis(),
                Long.MAX_VALUE - event.getSequence(), event.getEventId());
    }

    /**
     * AdminUpdateAuthEventFeedback: records an administrator's {@code Valid} or {@code Invalid} verdict on one of
     * the user's sign-in events, which AdminListUserAuthEvents then returns as the event's {@code EventFeedback},
     * from the {@code Admin} provider. A username the pool does not have is refused without saying whether the
     * user exists, and an event that is not the user's as an invalid id.
     */
    public void adminUpdateAuthEventFeedback(String userPoolId, String username, String eventId,
                                             String feedbackValue) {
        validateAuthEventFeedback(eventId, false, null, feedbackValue);
        UserPool pool = poolStore.get(userPoolId).orElseThrow(() -> userPoolNotFound(userPoolId));
        requireThreatProtection(pool);
        CognitoUser user;
        try {
            user = adminGetUser(userPoolId, username);
        } catch (AwsException e) {
            if ("UserNotFoundException".equals(e.getErrorCode())) {
                throw CognitoErrors.incorrectCredentials();
            }
            throw e;
        }
        String userSub = authEventSubject(user);
        String key = authEventKey(userPoolId, userSub, eventId);
        // The lock a sign-in completes its event under and the user's deletion sweeps the events under.
        synchronized (userLock(userPoolId, user.getUsername())) {
            if (!userStillOwnsAuthEvents(userPoolId, user)) {
                throw CognitoErrors.incorrectCredentials();
            }
            CognitoAuthEvent event = authEventStore.get(key)
                    .filter(e -> userPoolId.equals(e.getUserPoolId()) && userSub.equals(e.getUserSub()))
                    .orElseThrow(() -> new AwsException("InvalidParameterException", "EventId is invalid", 400));
            // Listing reads events without the user's lock, so the verdict is swapped in whole.
            event.setFeedback(new CognitoAuthEvent.Feedback(feedbackValue, "Admin", clock.millis()));
            authEventStore.put(key, event);
        }
    }

    /**
     * UpdateAuthEventFeedback: the user's own verdict on a sign-in event, authorized by the {@code FeedbackToken}
     * that AWS puts in the links of a threat-protection notification email. Floci evaluates no risk and sends no
     * such email, so it has issued no token to accept: after the checks AWS makes first, every token is refused
     * as AWS refuses one it did not issue, before the user is looked up.
     */
    public void updateAuthEventFeedback(String userPoolId, String username, String eventId, String feedbackToken,
                                        String feedbackValue) {
        validateAuthEventFeedback(eventId, true, feedbackToken, feedbackValue);
        UserPool pool = poolStore.get(userPoolId).orElseThrow(() -> userPoolNotFound(userPoolId));
        requireThreatProtection(pool);
        throw new AwsException("NotAuthorizedException", "Invalid session provided", 400);
    }

    /**
     * The model's constraints on the feedback members, in the order AWS lists them: {@code EventId} 1 to 50
     * characters of {@code [\w+-]+}, the {@code FeedbackToken} pattern (its value left out, as the member is
     * sensitive), and {@code FeedbackValue} {@code Valid} or {@code Invalid}.
     */
    private static void validateAuthEventFeedback(String eventId, boolean takesToken, String feedbackToken,
                                                  String feedbackValue) {
        List<String> violations = new ArrayList<>();
        if (eventId == null) {
            violations.add(SmithyValidationErrors.notNull("eventId"));
        } else {
            String length = SmithyValidationErrors.lengthOutOfRange("eventId", eventId, 1, EVENT_ID_MAX_LENGTH);
            if (length != null) {
                violations.add(length);
            }
            if (!EVENT_ID_PATTERN.matcher(eventId).matches()) {
                violations.add(SmithyValidationErrors.pattern("eventId", eventId, EVENT_ID_PATTERN.pattern()));
            }
        }
        if (takesToken) {
            if (feedbackToken == null) {
                violations.add(SmithyValidationErrors.notNull("feedbackToken"));
            } else if (!FEEDBACK_TOKEN_PATTERN.matcher(feedbackToken).matches()) {
                violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.pattern("feedbackToken",
                        feedbackToken, FEEDBACK_TOKEN_PATTERN.pattern()));
            }
        }
        if (feedbackValue == null) {
            violations.add(SmithyValidationErrors.notNull("feedbackValue"));
        } else if (!FEEDBACK_VALUES.contains(feedbackValue)) {
            violations.add(SmithyValidationErrors.notInEnum(feedbackValue, "feedbackValue", FEEDBACK_VALUES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violations);
        }
    }

    /** DeleteWebAuthnCredential: removes one of the access token's user's passkeys. */
    public void deleteWebAuthnCredential(String accessToken, String credentialId) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        synchronized (userLock(token.poolId(), token.username())) {
            CognitoUser user = adminGetUser(token.poolId(), token.username());
            List<WebAuthnCredential> credentials = user.getWebAuthnCredentials();
            if (!credentials.removeIf(c -> c.getCredentialId().equals(credentialId))) {
                throw new AwsException("ResourceNotFoundException", "Passkey credential not found", 400);
            }
            user.setWebAuthnCredentials(credentials);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(token.poolId(), user.getUsername()), user);
        }
    }

    /** Passkeys are on for a pool whose sign-in policy allows {@code WEB_AUTHN} as a first factor. */
    private static void requireWebAuthnEnabled(UserPool pool) {
        if (!passkeysInFeaturePlan(pool)
                || !CognitoAuthFlowHandler.allowedFirstAuthFactors(pool).contains("WEB_AUTHN")) {
            throw new AwsException("WebAuthnNotEnabledException",
                    "Passkey sign-in is not enabled for this user pool. Add WEB_AUTHN to the pool's "
                            + "SignInPolicy AllowedFirstAuthFactors.", 400);
        }
    }

    /** AWS offers passkeys, and passkey MFA with them, in every feature plan but Lite. */
    private static boolean passkeysInFeaturePlan(UserPool pool) {
        return !"LITE".equals(pool.getUserPoolTier());
    }

    /**
     * The relying party ID passkeys are registered for: the configured one, or as AWS defaults it,
     * the pool's custom domain, then its prefix domain.
     */
    String webAuthnRelyingPartyId(UserPool pool) {
        WebAuthnConfiguration configuration = pool.getWebAuthnConfiguration();
        if (configuration != null && configuration.getRelyingPartyId() != null) {
            return configuration.getRelyingPartyId();
        }
        List<UserPoolDomain> domains = domainsOf(pool.getId());
        for (UserPoolDomain domain : domains) {
            if (domain.isCustomDomain()) {
                return domain.getDomain();
            }
        }
        if (!domains.isEmpty()) {
            return prefixDomainName(domains.getFirst(), regionResolver.regionOf(pool.getArn()));
        }
        throw new AwsException("WebAuthnConfigurationMissingException",
                "The user pool has no relying party ID and no domain to default it to. Set "
                        + "WebAuthnConfiguration.RelyingPartyId with SetUserPoolMfaConfig.", 400);
    }

    /** {@code required} or {@code preferred}, the AWS default. */
    static String webAuthnUserVerification(UserPool pool) {
        WebAuthnConfiguration configuration = pool.getWebAuthnConfiguration();
        return configuration != null && configuration.getUserVerification() != null
                ? configuration.getUserVerification() : "preferred";
    }

    /**
     * The user verification a passkey sign-in by {@code user} needs: the pool's setting, and always for
     * a user whose passkey stands in for MFA, since AWS asks a user who turned passkey MFA on to verify
     * themselves and only a user-verified passkey satisfies MFA.
     */
    private static String webAuthnSignInUserVerification(UserPool pool, CognitoUser user) {
        return CognitoAuthFlowHandler.passkeySatisfiesMfa(pool, user) ? "required" : webAuthnUserVerification(pool);
    }

    /** The {@code CREDENTIAL_REQUEST_OPTIONS} of a {@code WEB_AUTHN} challenge for {@code user}. */
    String webAuthnRequestOptions(UserPool pool, CognitoUser user, byte[] challenge, long timeoutMillis) {
        return webAuthn.requestOptions(webAuthnRelyingPartyId(pool), webAuthnSignInUserVerification(pool, user),
                user.getWebAuthnCredentials(), challenge, timeoutMillis);
    }

    byte[] newWebAuthnChallenge() {
        return webAuthn.newChallenge();
    }

    /**
     * Verifies a {@code WEB_AUTHN} challenge answer for {@code username} and records the
     * authenticator's new signature counter, both under the user's lock, so two sign-ins with one
     * passkey cannot both pass the counter check. Returns whether the authenticator verified the user.
     */
    boolean verifyWebAuthnSignIn(UserPool pool, String username, byte[] challenge, String credentialJson) {
        String relyingPartyId = webAuthnRelyingPartyId(pool);
        CognitoUser resolved = adminGetUser(pool.getId(), username);
        synchronized (userLock(pool.getId(), resolved.getUsername())) {
            CognitoUser user = adminGetUser(pool.getId(), resolved.getUsername());
            boolean userVerificationRequired = "required".equals(webAuthnSignInUserVerification(pool, user));
            CognitoWebAuthn.Assertion assertion = webAuthn.verifyAssertion(relyingPartyId, userVerificationRequired,
                    challenge, user.getWebAuthnCredentials(), credentialJson);
            WebAuthnCredential credential = assertion.credential();
            credential.setSignCount(assertion.signCount());
            credential.setUserVerified(credential.isUserVerified() || assertion.userVerified());
            userStore.put(userKey(pool.getId(), user.getUsername()), user);
            return assertion.userVerified();
        }
    }

    public void changePassword(String accessToken, String previousPassword, String proposedPassword) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();

        synchronized (userLock(poolId, username)) {
            changePasswordUnderUserLock(poolId, username, previousPassword, proposedPassword);
        }
    }

    private void changePasswordUnderUserLock(String poolId, String username, String previousPassword,
            String proposedPassword) {
        CognitoUser user = adminGetUser(poolId, username);
        if (user.getPasswordHash() != null && !user.getPasswordHash().equals(hashPassword(previousPassword))) {
            throw CognitoErrors.incorrectCredentials();
        }

        updateUserPassword(user, proposedPassword, PASSWORD_REFUSED);
        user.setTemporaryPassword(false);
        user.setUserStatus("CONFIRMED");
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(poolId, user.getUsername()), user);
    }

    public Map<String, Object> forgotPassword(String clientId, String username) {
        return forgotPassword(clientId, username, Map.of());
    }

    public Map<String, Object> forgotPassword(String clientId, String username, Map<String, String> clientMetadata) {
        UserPoolClient client = describeUserPoolClient(clientId);
        UserPool pool = describeUserPool(client.getUserPoolId());
        if (!allowsPasswordRecovery(pool)) {
            throw new AwsException("NotAuthorizedException", "Contact administrator to reset password.", 400);
        }
        CognitoUser user;
        DeliveryTarget deliveryTarget;
        try {
            user = adminGetUserForClient(client.getUserPoolId(), username);
        } catch (AwsException e) {
            if (blankToNull(username) == null || !"UserNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            user = migratedForPasswordReset(pool, client, username, clientMetadata, e);
        }
        if (user == null || recoversLikeAnUnknownUser(pool, client, user)) {
            deliveryTarget = simulatedPasswordResetDeliveryTarget(pool, username);
            holdSimulatedCode(pool, username, VerificationCode.Purpose.PASSWORD_RESET, RESET_CODE_VALIDITY);
        } else {
            deliveryTarget = resolvePasswordResetDeliveryTarget(pool, user);
            sendPasswordResetCode(pool, client, user, deliveryTarget, clientMetadata);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("AttributeName", deliveryTarget.attributeName());
        response.put("DeliveryMedium", deliveryTarget.deliveryMedium());
        response.put("Destination", deliveryTarget.destination());
        return response;
    }

    /**
     * Whether ForgotPassword answers {@code user} with a simulated delivery. With PreventUserExistenceErrors AWS does
     * when a user "isn't found, is deactivated, or doesn't have a verified delivery mechanism".
     */
    private boolean recoversLikeAnUnknownUser(UserPool pool, UserPoolClient client, CognitoUser user) {
        boolean hides = CognitoErrors.hidesUnknownUsers(client);
        if (hides && !user.isEnabled()) {
            return true;
        }
        requireResettablePassword(user);
        return hides && passwordResetDeliveryTarget(pool, user).isEmpty();
    }

    /**
     * The user the pool's UserMigration trigger finds for a username the pool does not hold, or null when there
     * is none and the client's PreventUserExistenceErrors hides that.
     */
    private CognitoUser migratedForPasswordReset(UserPool pool, UserPoolClient client, String username,
            Map<String, String> clientMetadata, AwsException notInThePool) {
        AwsException refusal = notInThePool;
        try {
            CognitoUser migrated = authFlowHandler.migrateUserForForgotPassword(pool, client, username, clientMetadata);
            if (migrated != null) {
                return migrated;
            }
        } catch (AwsException e) {
            refusal = e;
        }
        if (CognitoErrors.hidesUnknownUser(client, refusal)) {
            return null;
        }
        throw refusal;
    }

    /**
     * The code delivery ForgotPassword reports for a user who is unknown, disabled or without a verified email
     * address and phone number when the client prevents user existence errors. AWS returns "CodeDeliveryDetails with a simulated delivery medium", which "is determined by the
     * input username format and verification settings of the user pool": an email address or a phone number
     * names its own medium, and any other username takes the pool's first recovery mechanism. An invented
     * address keeps the username's first character, as AWS's does. No message or trigger is sent. The
     * destination is stable for the same username.
     */
    private DeliveryTarget simulatedPasswordResetDeliveryTarget(UserPool pool, String username) {
        boolean sms = isPhoneShaped(username) || !isEmailShaped(username) && accountRecoveryMechanisms(pool).stream()
                .findFirst().filter("verified_phone_number"::equals).isPresent();
        return simulatedDeliveryTarget(pool, username, sms);
    }

    private static boolean isEmailShaped(String username) {
        return username.matches("[^@]+@[^@]+");
    }

    private static boolean isPhoneShaped(String username) {
        return username.matches("\\+[0-9]{5,}");
    }

    /** The phone number or email address of an unknown user, the same for a reset and for a sign-in. */
    private DeliveryTarget simulatedDeliveryTarget(UserPool pool, String username, boolean sms) {
        byte[] bytes = simulatedUserBytes(pool, username, "reset-destination");
        if (sms) {
            int lastDigits = Math.floorMod(ByteBuffer.wrap(bytes).getInt(), 10_000);
            return new DeliveryTarget("phone_number", "SMS", maskPhoneNumber(isPhoneShaped(username) ? username
                    : "+1555555%04d".formatted(lastDigits)));
        }
        if (isEmailShaped(username)) {
            return new DeliveryTarget("email", "EMAIL", maskEmail(username));
        }
        String signInKey = signInKey(pool, username);
        String local = isPhoneShaped(username) ? letter(bytes[1])
                : signInKey.substring(0, signInKey.offsetByCodePoints(0, 1));
        return new DeliveryTarget("email", "EMAIL", local + "***@" + letter(bytes[0]) + "***");
    }

    private static String letter(byte source) {
        return String.valueOf((char) ('a' + Math.floorMod(source, 26)));
    }

    /**
     * 32 bytes behind one value of the simulated user AWS answers an unknown {@code username} with: the same
     * for the same pool, sign-in key and {@code purpose}, and keyed with a secret drawn when Floci starts, so
     * they cannot be computed from the pool id and username a caller already knows. Each value takes its own
     * {@code purpose}: two that shared bytes would show the caller that the user is simulated.
     */
    byte[] simulatedUserBytes(UserPool pool, String username, String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(simulatedUserKey, "HmacSHA256"));
            return mac.doFinal((purpose + "|" + pool.getId() + "|" + signInKey(pool, username))
                    .getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    private static byte[] newSimulatedUserKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    /** A version 4 UUID made from the first 16 of {@code source}, shaped like {@link UUID#randomUUID()}'s. */
    static UUID randomStyleUuid(byte[] source) {
        byte[] bytes = Arrays.copyOf(source, 16);
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x40);
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /**
     * Keeps a code that nobody was told for an unknown user, so that its confirmation and the next request for
     * one answer as for a user who was sent one.
     */
    private void holdSimulatedCode(UserPool pool, String username, VerificationCode.Purpose purpose,
                                   Duration validity) {
        try {
            unknownUsersCodes.issue(pool.getId(), signInKey(pool, username), purpose, validity);
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
    }

    /** What ConfirmForgotPassword answers for an unknown user: the same as for a known one with a wrong code. */
    private AwsException simulatedResetCodeRefusal(UserPool pool, String username, String code) {
        try {
            unknownUsersCodes.consume(pool.getId(), signInKey(pool, username),
                    VerificationCode.Purpose.PASSWORD_RESET, code);
            return codeMismatch();
        } catch (VerificationCodeException e) {
            return mapVerificationCodeException(e);
        }
    }

    private void sendPasswordResetCode(UserPool pool, UserPoolClient client, CognitoUser user,
            DeliveryTarget deliveryTarget, Map<String, String> clientMetadata) {
        ensureVerificationWiring();
        VerificationCodeService.IssuedCode issued;
        try {
            issued = verificationCodeService.issueTrackedFor(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET, RESET_CODE_VALIDITY, subjectOf(user));
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
        try {
            deliverPasswordResetCode(pool, client, user, deliveryTarget, issued.code(), clientMetadata);
        } catch (RuntimeException e) {
            // Nobody got the code, so it does not hold up the next one.
            verificationCodeService.invalidateIfCurrent(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET, issued);
            throw e;
        }
    }

    private void deliverPasswordResetCode(UserPool pool, UserPoolClient client, CognitoUser user,
            DeliveryTarget deliveryTarget, String code, Map<String, String> clientMetadata) {
        try {
            if (!sendThroughCustomEmailSender(pool, client == null ? null : client.getClientId(), user,
                    deliveryTarget.deliveryMedium(), "CustomEmailSender_ForgotPassword",
                    VerificationCode.Purpose.PASSWORD_RESET, code, clientMetadata)) {
                Map<String, Object> customMessage = authFlowHandler.fireCustomMessage(
                        pool, client, user, "CustomMessage_ForgotPassword", clientMetadata);
                messageDispatcher.dispatch(pool, user, VerificationCode.Purpose.PASSWORD_RESET, code,
                        List.of(deliveryTarget.deliveryMedium()), customMessage);
            }
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
    }

    public void confirmForgotPassword(String clientId, String username, String confirmationCode, String newPassword) {
        confirmForgotPassword(clientId, username, confirmationCode, newPassword, Map.of());
    }

    public void confirmForgotPassword(String clientId, String username, String confirmationCode, String newPassword,
                                      Map<String, String> clientMetadata) {
        UserPoolClient client = describeUserPoolClient(clientId);
        UserPool pool = describeUserPool(client.getUserPoolId());
        ensureVerificationWiring();
        CognitoUser user = userUnlessHidden(client, username);
        if (user == null) {
            throw wrongCodes.<AwsException>redeemOfUnknownUser(CognitoWrongCodes.Operation.CONFIRM_FORGOT_PASSWORD,
                    pool.getId(), signInKey(pool, username), () -> {
                        throw simulatedResetCodeRefusal(pool, username, confirmationCode);
                    });
        }
        wrongCodes.redeem(CognitoWrongCodes.Operation.CONFIRM_FORGOT_PASSWORD, pool.getId(), subjectOf(user),
                () -> redeemResetCode(client, pool, user, username, confirmationCode, newPassword));
        adminSetUserPassword(client.getUserPoolId(), user.getUsername(), newPassword, true);
        authFlowHandler.firePostConfirmation(describeUserPool(client.getUserPoolId()), client,
                adminGetUser(client.getUserPoolId(), user.getUsername()), clientMetadata,
                "PostConfirmation_ConfirmForgotPassword");
    }

    /** Spends the code ForgotPassword sent, and returns where it was sent to. */
    private String redeemResetCode(UserPoolClient client, UserPool pool, CognitoUser user, String username,
                                   String confirmationCode, String newPassword) {
        // A code issued to a deleted user of the same name is withdrawn, and is no code of this user.
        Optional<VerificationCode> held = verificationCodeService.peek(client.getUserPoolId(), user.getUsername(),
                VerificationCode.Purpose.PASSWORD_RESET).filter(code -> !code.isExpired(clock.instant()));
        if (held.isPresent() && issuedToAnotherUser(client.getUserPoolId(), user.getUsername(),
                held.get().getSubject(), held.get().getIssuedAt())) {
            verificationCodeService.invalidatePrevious(client.getUserPoolId(), user.getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET);
            throw expiredCode();
        }
        if (CognitoErrors.hidesUnknownUsers(client) && (!user.isEnabled() || held.isEmpty())) {
            // Whatever ForgotPassword simulated for this user goes on here.
            throw held.isPresent() ? codeMismatch() : simulatedResetCodeRefusal(pool, username, confirmationCode);
        }
        try {
            // A password that is refused leaves the code usable.
            return verificationCodeService.consume(client.getUserPoolId(), user.getUsername(),
                    VerificationCode.Purpose.PASSWORD_RESET, confirmationCode,
                    sentTo -> validatePasswordAgainstPolicy(pool, user, newPassword, PASSWORD_REFUSED));
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
    }

    public Map<String, Object> getUser(String accessToken) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();

        CognitoUser user = adminGetUser(poolId, username);
        UserPoolClient client = clientStore.get(token.clientId()).orElse(null);
        Map<String, Object> result = new HashMap<>();
        result.put("Username", user.getUsername());
        List<Map<String, String>> attrs = new ArrayList<>();
        // sub is always returned, as the ID token always carries it; the client's ReadAttributes filters the rest.
        user.getAttributes().forEach((k, v) -> {
            if ("sub".equals(k) || isReadableByClient(client, k)) {
                attrs.add(Map.of("Name", k, "Value", v));
            }
        });
        result.put("UserAttributes", attrs);
        putMfaSettings(result, describeUserPool(token.poolId()), user);
        return result;
    }

    /**
     * GetUserAuthFactors. The MFA members come from the email and software-token MFA preferences;
     * SetUserMFAPreference accepts SMS settings without keeping them.
     */
    public Map<String, Object> getUserAuthFactors(String accessToken) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);

        CognitoUser user = adminGetUser(token.poolId(), token.username());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("Username", user.getUsername());
        List<String> factors = authFlowHandler.configuredUserAuthFactors(user);
        if (!factors.isEmpty()) {
            result.put("ConfiguredUserAuthFactors", factors);
        }
        putMfaSettings(result, describeUserPool(token.poolId()), user);
        return result;
    }

    public Map<String, Object> getUserAttributeVerificationCode(String accessToken, String attributeName) {
        return getUserAttributeVerificationCode(accessToken, attributeName, Map.of());
    }

    public Map<String, Object> getUserAttributeVerificationCode(String accessToken, String attributeName,
                                                                Map<String, String> clientMetadata) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();

        List<AttributeCodeMessage> messages = new ArrayList<>();
        Map<String, Object> response;
        AttributeCodeSending sending;
        synchronized (userLock(poolId, username)) {
            UserPoolClient client = describeUserPoolClient(token.clientId());
            response = getUserAttributeVerificationCodeUnderUserLock(poolId, username, token.clientId(), attributeName,
                    clientMetadata, messages);
            sending = attributeCodeSending(poolId, username, client);
        }
        sendAttributeCodeMessages(sending, "CustomMessage_VerifyUserAttribute", clientMetadata, messages);
        return response;
    }

    private Map<String, Object> getUserAttributeVerificationCodeUnderUserLock(
            String poolId, String username, String clientId, String attributeName, Map<String, String> clientMetadata,
            List<AttributeCodeMessage> messages) {
        if (!"email".equals(attributeName) && !"phone_number".equals(attributeName)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid attribute name. Only phone_number and email can be verified.", 400);
        }

        CognitoUser user = adminGetUser(poolId, username);
        UserPool pool = describeUserPool(poolId);
        String destination = attributeVerificationDestination(user, attributeName);
        if (destination == null) {
            throw new AwsException("InvalidParameterException",
                    "email".equals(attributeName)
                            ? "User does not have a valid registered email address"
                            : "User does not have a valid registered phone number",
                    400);
        }

        String deliveryMedium = "email".equals(attributeName) ? "EMAIL" : "SMS";
        VerificationCode.Purpose purpose = "email".equals(attributeName)
                ? VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION
                : VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION;
        ensureVerificationWiring();
        try {
            VerificationCodeService.IssuedCode code = verificationCodeService.issueTracked(poolId, user.getUsername(),
                    purpose, Duration.ofHours(24));
            verificationCodeService.bindSubject(poolId, user.getUsername(), purpose, subjectOf(user));
            dispatchAttributeVerificationCode(pool, clientId, user, attributeName, destination, purpose, code,
                    "CustomEmailSender_VerifyUserAttribute", clientMetadata, messages);
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("AttributeName", attributeName);
        response.put("DeliveryMedium", deliveryMedium);
        response.put("Destination",
                "email".equals(attributeName) ? maskEmail(destination) : maskPhoneNumber(destination));
        return response;
    }

    public void verifyUserAttribute(String accessToken, String attributeName, String code) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        String username = token.username();
        String poolId = token.poolId();

        synchronized (aliasLocks.lockFor(poolId)) {
            synchronized (userLock(poolId, username)) {
                verifyUserAttributeUnderUserLock(poolId, username, attributeName, code);
            }
            takeChangedAliases(poolId, username, Set.of(attributeName));
        }
    }

    private void verifyUserAttributeUnderUserLock(
            String poolId, String username, String attributeName, String code) {
        if (!"email".equals(attributeName) && !"phone_number".equals(attributeName)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid attribute name. Only phone_number and email can be verified.", 400);
        }

        CognitoUser user = MAPPER.convertValue(
                adminGetUser(poolId, username), CognitoUser.class);
        if (attributeVerificationDestination(user, attributeName) == null) {
            throw new AwsException("InvalidParameterException",
                    "Unable to verify attribute: " + attributeName + " no value set to verify",
                    400);
        }

        String pendingValue = blankToNull(user.getPendingAttributes().get(attributeName));
        UserPool pool = describeUserPool(poolId);
        if (pendingValue != null && pool.getUsernameAttributes().contains(attributeName)) {
            ensureAliasAvailable(pool, user, attributeName, pendingValue);
        }
        ensureVerificationWiring();
        wrongCodes.redeem(CognitoWrongCodes.Operation.VERIFY_USER_ATTRIBUTE, poolId, subjectOf(user),
                () -> redeemAttributeCode(pool, user, attributeName, pendingValue, code));

        if (pendingValue != null) {
            user.getAttributes().put(attributeName, pendingValue);
            user.getPendingAttributes().remove(attributeName);
        }
        user.getAttributes().put(attributeName + "_verified", "true");
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(poolId, user.getUsername()), user);
    }

    /** Spends the code an attribute's address was sent, and returns that address. */
    private String redeemAttributeCode(UserPool pool, CognitoUser user, String attributeName, String pendingValue,
                                       String code) {
        VerificationCode.Purpose purpose = verificationPurpose(attributeName);
        // A code issued to a deleted user of the same name is withdrawn, and is no code of this user.
        Optional<VerificationCode> held = verificationCodeService.peek(pool.getId(), user.getUsername(), purpose);
        if (held.isPresent() && issuedToAnotherUser(pool.getId(), user.getUsername(), held.get().getSubject(),
                held.get().getIssuedAt())) {
            verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(), purpose);
            throw expiredCode();
        }
        try {
            // A value held back until it is verified does not take another user's alias; one that applied at once
            // does, when its code comes.
            return verificationCodeService.consume(pool.getId(), user.getUsername(), purpose, code, sentTo -> {
                if (pendingValue != null) {
                    requireAliasFree(pool, user, attributeName, pendingValue);
                }
            });
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        }
    }

    public List<Map<String, Object>> updateUserAttributes(String accessToken, Map<String, String> attributes) {
        return updateUserAttributes(accessToken, attributes, Map.of());
    }

    public List<Map<String, Object>> updateUserAttributes(String accessToken, Map<String, String> attributes,
                                                          Map<String, String> clientMetadata) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        requireMutableAttributes(attributes.keySet());
        UserPool pool = describeUserPool(token.poolId());
        requireMutableInPool(pool, attributes.keySet());
        requireWritableByClient(pool, describeUserPoolClient(token.clientId()), attributes);
        requireNoVerificationFlag(attributes);
        return changeUserAttributes(token.poolId(), token.username(), token.clientId(), attributes, clientMetadata);
    }

    /** Checks what a NEW_PASSWORD_REQUIRED answer would change, before the answer sets the password. */
    void validateNewPasswordAttributes(String userPoolId, UserPoolClient client, String username,
                                       Map<String, String> attributes) {
        requireMutableAttributes(attributes.keySet());
        UserPool pool = describeUserPool(userPoolId);
        requireWritableByClient(pool, client, attributes);
        CognitoUser user = adminGetUser(userPoolId, username);
        requireNewPasswordAttributes(pool, user, attributes);
        validateAttributeChange(pool, user, attributes);
    }

    /** Applies what a NEW_PASSWORD_REQUIRED answer changes, with the rules UpdateUserAttributes applies. */
    void answerNewPasswordAttributes(String userPoolId, String clientId, String username,
                                     Map<String, String> attributes) {
        CognitoUser user = adminGetUser(userPoolId, username);
        changeUserAttributes(userPoolId, user.getUsername(), clientId, attributes, Map.of());
    }

    private List<Map<String, Object>> changeUserAttributes(String poolId, String username, String clientId,
                                                          Map<String, String> attributes,
                                                          Map<String, String> clientMetadata) {
        List<AttributeCodeMessage> messages = new ArrayList<>();
        List<Map<String, Object>> deliveryDetails;
        AttributeCodeSending sending;
        synchronized (aliasLocks.lockFor(poolId)) {
            synchronized (userLock(poolId, username)) {
                UserPoolClient client = describeUserPoolClient(clientId);
                deliveryDetails = updateUserAttributesUnderUserLock(poolId, username, clientId, attributes,
                        clientMetadata, messages);
                sending = attributeCodeSending(poolId, username, client);
            }
        }
        sendAttributeCodeMessages(sending, "CustomMessage_UpdateUserAttribute", clientMetadata, messages);
        return deliveryDetails;
    }

    private List<Map<String, Object>> updateUserAttributesUnderUserLock(
            String poolId, String username, String clientId, Map<String, String> attributes,
            Map<String, String> clientMetadata, List<AttributeCodeMessage> messages) {
        UserPool pool = describeUserPool(poolId);
        CognitoUser currentUser = adminGetUser(poolId, username);
        validateAttributeChange(pool, currentUser, attributes);

        CognitoUser updatedUser = MAPPER.convertValue(currentUser, CognitoUser.class);
        Map<String, String> contacts = new LinkedHashMap<>();
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            String attributeName = attribute.getKey();
            String value = attribute.getValue();
            if (blankToNull(value) == null) {
                updatedUser.getAttributes().remove(attributeName);
                updatedUser.getAttributes().remove(attributeName + "_verified");
                updatedUser.getPendingAttributes().remove(attributeName);
            } else if (!isVerifiableContactAttribute(attributeName)) {
                updatedUser.getAttributes().put(attributeName, value);
            } else {
                stageContactAttributeUpdate(pool, updatedUser, attributeName, value);
                contacts.put(attributeName, value);
            }
        }
        return completeContactAttributeUpdate(pool, clientId, currentUser, updatedUser, contacts,
                "CustomEmailSender_UpdateUserAttribute", clientMetadata, messages);
    }

    /**
     * Refuses an attribute change before anything is stored or any verification code is issued: a name the pool's
     * schema does not declare, an e-mail that is not one, and, where contacts are usernames, one of another user. An
     * alias of another user is taken unverified, and moves once its code comes back.
     */
    private void validateAttributeChange(UserPool pool, CognitoUser currentUser, Map<String, String> attributes) {
        validateSchemaAttributes(pool, attributes);
        requireNoAliasFormatPreferred(pool, attributes);
        requirePreferredUsernameFree(pool, currentUser, attributes);
        validateEmailAttribute(attributes, true);
        // Validate every entry (alias availability) before mutating the user or issuing any
        // verification code. Otherwise a later entry failing leaves an earlier entry's code
        // live against a user record that was never actually updated, and the request's
        // attribute order would silently change what gets left behind.
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            String attributeName = attribute.getKey();
            String value = attribute.getValue();
            if (pool.getUsernameAttributes().contains(attributeName) && blankToNull(value) != null) {
                ensureAliasAvailable(pool, currentUser, attributeName, value);
            }
        }
    }

    private void requirePreferredUsernameFree(UserPool pool, CognitoUser user, Map<String, String> attributes) {
        if (namesAnotherUser(pool, user.getUsername(), attributes.get("preferred_username"))) {
            throw aliasExists();
        }
    }

    private void stageContactAttributeUpdate(UserPool pool, CognitoUser user, String attributeName, String value) {
        if (requiresVerificationBeforeUpdate(pool, attributeName)) {
            user.getPendingAttributes().put(attributeName, value);
        } else {
            user.getAttributes().put(attributeName, value);
            user.getAttributes().put(attributeName + "_verified", "false");
            user.getPendingAttributes().remove(attributeName);
        }
    }

    private List<Map<String, Object>> completeContactAttributeUpdate(
            UserPool pool, String clientId, CognitoUser currentUser, CognitoUser updatedUser,
            Map<String, String> contacts, String customEmailSenderSource,
            Map<String, String> clientMetadata, List<AttributeCodeMessage> messages) {
        String poolId = pool.getId();
        List<Map<String, Object>> deliveryDetails = new ArrayList<>();
        boolean issued = false;
        try {
            for (Map.Entry<String, String> attribute : contacts.entrySet()) {
                String attributeName = attribute.getKey();
                String value = attribute.getValue();
                VerificationCode.Purpose purpose = verificationPurpose(attributeName);
                ensureVerificationWiring();
                VerificationCodeService.IssuedCode verificationCode = verificationCodeService.issueTracked(
                        poolId, currentUser.getUsername(), purpose, Duration.ofHours(24));
                verificationCodeService.bindSubject(poolId, currentUser.getUsername(), purpose,
                        subjectOf(currentUser));
                dispatchAttributeVerificationCode(pool, clientId, currentUser, attributeName, value,
                        purpose, verificationCode, customEmailSenderSource, clientMetadata, messages);

                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("AttributeName", attributeName);
                detail.put("DeliveryMedium", deliveryMedium(attributeName));
                detail.put("Destination", maskAttributeDestination(attributeName, value));
                deliveryDetails.add(detail);
            }
            issued = true;
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        } catch (CustomEmailSenderException e) {
            for (String attributeName : List.of("email", "phone_number")) {
                if (!Objects.equals(attributeVerificationDestination(currentUser, attributeName),
                        attributeVerificationDestination(updatedUser, attributeName))) {
                    verificationCodeService.invalidatePrevious(
                            poolId, currentUser.getUsername(), verificationPurpose(attributeName));
                }
            }
            updatedUser.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(poolId, updatedUser.getUsername()), updatedUser);
            throw e;
        } catch (AwsException e) {
            throw e;
        } catch (RuntimeException e) {
            throw codeDeliveryFailure();
        } finally {
            if (!issued) {
                // A failed sender hand-over must not leave earlier queued codes live but unsent.
                messages.forEach(message -> verificationCodeService.invalidateIfCurrent(
                        poolId, currentUser.getUsername(), message.purpose(), message.issued()));
            }
        }

        updatedUser.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(poolId, updatedUser.getUsername()), updatedUser);
        return deliveryDetails;
    }

    /**
     * Refuses a user's own {@code email_verified} or {@code phone_number_verified}: only an administrator, or a
     * trigger's own response, may mark a contact as verified. The text is AWS's recorded answer to
     * UpdateUserAttributes; SignUp and the new-password answer have no recorded answer and take the same one.
     */
    static void requireNoVerificationFlag(Map<String, String> attributes) {
        for (String name : List.of("email_verified", "phone_number_verified")) {
            if (attributes.containsKey(name)) {
                throw new AwsException("InvalidParameterException",
                        "Cannot modify the non-mutable attribute " + name, 400);
            }
        }
    }

    static void validateSchemaAttributes(UserPool pool, Map<String, String> attributes) {
        List<Map<String, Object>> schema = CognitoStandardAttributes.merge(pool.getSchemaAttributes());
        for (String name : attributes.keySet()) {
            if (name != null && schema.stream().noneMatch(attribute -> name.equals(attribute.get("Name")))) {
                throw new AwsException("InvalidParameterException", "Attributes did not conform to the schema: "
                        + name + ": Attribute does not exist in the schema.", 400);
            }
        }
    }

    private static void validateEmailAttribute(Map<String, String> attributes, boolean allowDeletion) {
        if (attributes == null || !attributes.containsKey("email")) {
            return;
        }
        String email = attributes.get("email");
        if (allowDeletion && email != null && email.isBlank()) {
            return;
        }
        // Use Cognito's 2048-character attribute limit, not SES's envelope-address limit.
        if (email == null || email.length() > EMAIL_ATTRIBUTE_MAX_LENGTH || !isEmailAddress(email)) {
            throw new AwsException("InvalidParameterException", "Invalid email address format.", 400);
        }
    }

    private static boolean isEmailAddress(String value) {
        return EMAIL_ATTRIBUTE_PATTERN.matcher(value).matches() && hasEmailSeparator(value);
    }

    private static boolean hasEmailSeparator(String email) {
        boolean quoted = false;
        for (int i = 0; i < email.length(); i++) {
            char character = email.charAt(i);
            if (character == '\\') {
                i++;
            } else if (character == '"') {
                quoted = !quoted;
            } else if (character == '@' && !quoted) {
                return true;
            }
        }
        return false;
    }

    public void deleteUserAttributes(String accessToken, List<String> attributeNames) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        requireMutableAttributes(attributeNames);
        requireWritableByClient(describeUserPool(token.poolId()), describeUserPoolClient(token.clientId()),
                attributeNames.stream().collect(Collectors.toMap(name -> name, name -> "", (first, again) -> first)));
        String username = token.username();
        String poolId = token.poolId();

        adminDeleteUserAttributes(poolId, username, attributeNames);
    }

    /**
     * @param requiredPoolId the pool owning the custom domain the request arrived on, or
     *                       {@code null} on Floci's own host. As on AWS, a client of another pool
     *                       does not exist on that domain.
     */
    public Map<String, Object> issueClientCredentialsToken(String clientId, String clientSecret, String scope,
                                                           String requiredPoolId) {
        return issueClientCredentialsToken(clientId, clientSecret, scope, requiredPoolId, Map.of());
    }

    /**
     * @param clientMetadata the token request's {@code aws_client_metadata}, passed to a V3_0 pre
     *                       token generation trigger
     */
    public Map<String, Object> issueClientCredentialsToken(String clientId, String clientSecret, String scope,
                                                           String requiredPoolId,
                                                           Map<String, String> clientMetadata) {
        UserPoolClient client = clientStore.get(clientId)
                .filter(c -> requiredPoolId == null || requiredPoolId.equals(c.getUserPoolId()))
                .orElseThrow(() -> CognitoErrors.userPoolClientNotFound(clientId));
        UserPool pool = describeUserPool(client.getUserPoolId());
        validateClientAllowsClientCredentials(client);
        validateClientSecret(client, clientSecret);
        String normalizedScope = resolveAuthorizedScopes(client, pool.getId(), scope);
        ClaimsOverride override = authFlowHandler.preTokenGenerationForClientCredentials(pool, client,
                List.of(normalizedScope.split(" ")), clientMetadata);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("access_token", generateClientAccessToken(client, pool, normalizedScope, override));
        response.put("token_type", "Bearer");
        response.put("expires_in", resolveAccessTokenLifetimeSeconds(client));
        return response;
    }

    public String getIssuer(String poolId) {
        return baseUrl + "/" + poolId;
    }

    private String resolveUserPoolId(String region, Map<String, String> tags) {
        String overrideId = ReservedTags.extractOverrideUserPoolId(tags);
        if (overrideId == null) {
            return region + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 9);
        }
        return overrideId;
    }

    public String getJwksUri(String poolId) {
        return getIssuer(poolId) + "/.well-known/jwks.json";
    }

    /**
     * A custom domain is HTTPS-only on AWS, so its endpoints are advertised as {@code https}
     * regardless of Floci's own base URL.
     */
    public String getTokenEndpoint(String poolId) {
        return oauthEndpoint(poolId, "token");
    }

    public String getAuthorizationEndpoint(String poolId) {
        return oauthEndpoint(poolId, "authorize");
    }

    public String getUserInfoEndpoint(String poolId) {
        return oauthEndpoint(poolId, "userInfo");
    }

    /** Where a browser signs in to the pool: the page an Application Load Balancer sends an unauthenticated user to. */
    public String getAuthorizeEndpoint(String poolId) {
        return oauthEndpoint(poolId, "authorize");
    }

    /**
     * Returns the callback endpoint that an external identity provider uses to return its
     * authorization response to Cognito.
     */
    public String getIdentityProviderCallbackEndpoint(String poolId) {
        return findCustomDomainForPool(poolId)
                .map(d -> "https://" + d.getDomain() + "/oauth2/idpresponse")
                .orElse(baseUrl + "/cognito-idp/oauth2/idpresponse");
    }

    /**
     * The assertion consumer service a SAML identity provider posts its response to, the
     * {@code saml2/idpresponse} endpoint of the pool's domain.
     */
    public String getSamlResponseEndpoint(String poolId) {
        return findCustomDomainForPool(poolId)
                .map(d -> "https://" + d.getDomain() + "/saml2/idpresponse")
                .orElse(baseUrl + "/cognito-idp/saml2/idpresponse");
    }

    private String oauthEndpoint(String poolId, String operation) {
        return findCustomDomainForPool(poolId)
                .map(d -> "https://" + d.getDomain() + "/oauth2/" + operation)
                .orElse(baseUrl + "/cognito-idp/oauth2/" + operation);
    }

    /**
     * The URL in a {@code CONFIRM_WITH_LINK} sign-up or resend email. A custom domain serves
     * {@code /confirmUser}. Otherwise the link is on Floci's own host. A prefix domain is stored
     * but not served, so it is not used here.
     */
    private String signUpConfirmationLink(UserPoolClient client, CognitoUser user, String code) {
        String query = "client_id=" + urlEncode(client.getClientId())
                + "&user_name=" + urlEncode(user.getUsername())
                + "&confirmation_code=" + urlEncode(code);
        return findCustomDomainForPool(client.getUserPoolId())
                .map(domain -> "https://" + domain.getDomain() + "/confirmUser?" + query)
                .orElse(baseUrl + "/cognito-idp/confirmUser?" + query);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // ──────────────────────────── Private helpers ────────────────────────────

    private static AwsException userPoolNotFound(String userPoolId) {
        return new AwsException("ResourceNotFoundException",
                "User pool " + userPoolId + " does not exist.", 400);
    }

    /**
     * Mints new access and ID tokens from a refresh token, as the sign-in that issued it did: an OAuth
     * grant's access token keeps the grant's scopes, and has an ID token only with {@code openid}. A client
     * that rotates its refresh tokens gets a new one, which expires when the one it replaces would have.
     * Shared by {@code GetTokensFromRefreshToken} and the OAuth token endpoint's refresh_token grant,
     * which has no {@code ClientMetadata} to pass.
     */
    public Map<String, Object> getTokensFromRefreshToken(String clientId, String refreshToken) {
        return getTokensFromRefreshToken(clientId, refreshToken, Map.of());
    }

    /** As above, with the request's {@code ClientMetadata}, which reaches only the PreTokenGeneration trigger. */
    public Map<String, Object> getTokensFromRefreshToken(String clientId, String refreshToken,
                                                         Map<String, String> clientMetadata) {
        if (refreshToken == null) {
            throw new AwsException("InvalidParameterException", "RefreshToken is required", 400);
        }
        UserPoolClient client = describeUserPoolClient(clientId);
        String[] parts = parseRefreshToken(refreshToken);
        if (parts == null) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
        }
        String poolId = parts[0];
        String username = parts[1];
        String refreshTokenUuid = parts[4]; // UUID from refresh token

        if (!client.getUserPoolId().equals(poolId)) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
        }
        requireRefreshTokenOfClient(client, parts);
        List<String> scopes = refreshTokenScopes(parts);
        requireScopesStillAllowed(client, scopes);
        if (isRefreshTokenExpired(client, parts)) {
            throw new AwsException("NotAuthorizedException", "Refresh Token has expired", 400);
        }

        long issuedAt = 0L;
        try {
            issuedAt = Long.parseLong(parts[3]);
        } catch (NumberFormatException ignored) {}
        requireNotDisabled(poolId, username);
        // GetTokensFromRefreshToken declares no PasswordResetRequiredException.
        requireNoPasswordReset(poolId, username,
                () -> new AwsException("InvalidParameterException", CognitoErrors.PASSWORD_RESET_REQUIRED, 400));
        // Check if refresh token has been revoked
        validateTokenNotRevoked(refreshTokenUuid, poolId, "refresh");
        validateUserNotGloballySignedOut(username, poolId, "refresh", issuedAt);
        requireNotIssuedBeforeDelete(poolId, username, issuedAt);
        String tokenId = refreshTokenId(parts);
        refreshTokenRotation.requireGood(poolId, refreshTokenUuid, tokenId);

        UserPool pool = describeUserPool(poolId);
        CognitoUser user = adminGetUser(poolId, username);
        ClaimsOverride override = authFlowHandler.preTokenGenerationForRefresh(pool, client, user, scopes,
                clientMetadata);

        // Use refresh token UUID as origin_jti for derived tokens
        long authTime = refreshTokenAuthTime(parts, issuedAt);
        Map<String, Object> tokens = accessAndIdTokens(user, pool, client, override, refreshTokenUuid, scopes,
                authTime);
        if (CognitoRefreshTokenRotation.enabled(client)) {
            // Last, so that a refresh that fails, in the pool's trigger too, leaves the token to try again with.
            String next = refreshTokenRotation.rotate(client, poolId, refreshTokenUuid, tokenId);
            tokens.put("RefreshToken", buildRefreshToken(pool, username, clientId, issuedAt, refreshTokenUuid, scopes,
                    authTime, next));
        }
        Map<String, Object> result = new HashMap<>();
        result.put("AuthenticationResult", tokens);
        return result;
    }

    /** Refuses {@code REFRESH_TOKEN_AUTH} with a refresh token that was spent while its client still rotated them. */
    void requireNotRotatedOut(String[] refreshTokenParts) {
        refreshTokenRotation.requireGoodForRefreshFlow(refreshTokenParts[0], refreshTokenParts[4],
                refreshTokenId(refreshTokenParts));
    }

    /**
     * Refuses a refresh token issued to another client of the pool, as AWS does for
     * {@code GetTokensFromRefreshToken} and {@code InitiateAuth} {@code REFRESH_TOKEN_AUTH} alike.
     */
    static void requireRefreshTokenOfClient(UserPoolClient client, String[] refreshTokenParts) {
        if (!client.getClientId().equals(refreshTokenParts[2])) {
            throw new AwsException("NotAuthorizedException", "Refresh Token has different Client", 400);
        }
    }

    /**
     * Refuses to refresh an OAuth grant holding a scope the client no longer allows. AWS refuses
     * rather than narrows the grant, on both APIs and the token endpoint. {@code scopes} null, a
     * sign-in through the API, holds none.
     */
    static void requireScopesStillAllowed(UserPoolClient client, List<String> scopes) {
        if (scopes != null && !allowedScopes(client).containsAll(scopes)) {
            throw new AwsException("NotAuthorizedException", "Client is not allowed to request these scopes", 400);
        }
    }

    public void revokeToken(String clientId, String token, String clientSecret) {
        if (token == null || token.isBlank()) {
            throw new AwsException("InvalidParameterException", "Token is required", 400);
        }
        if (clientId == null || clientId.isBlank()) {
            throw new AwsException("InvalidParameterException", "ClientId is required", 400);
        }

        UserPoolClient client = describeUserPoolClient(clientId);

        // Authenticate the caller before disclosing configuration state: a confidential client must
        // present a valid secret first, matching AWS which validates identity ahead of feature checks.
        if (ClientSecrets.has(client) && !ClientSecrets.matches(client, clientSecret)) {
            throw new AwsException("UnauthorizedException", "Invalid client secret", 403);
        }

        if (!isTokenRevocationEnabled(client)) {
            throw new AwsException("UnsupportedOperationException",
                    "Please enable token revocation before revoking tokens for this client", 400);
        }

        String[] parts = parseRefreshToken(token);
        if (parts == null) {
            throw CognitoErrors.unsupportedTokenType();
        }

        String poolId = parts[0];
        String username = parts[1];
        String tokenClientId = parts[2];
        String familyId = parts.length > 4 && !parts[4].isEmpty() ? parts[4] : null;

        if (!clientId.equals(tokenClientId)) {
            throw new AwsException("UnauthorizedException", "Refresh token was not issued to this client", 403);
        }
        if (familyId == null) {
            return; // Nothing keyed to revoke (legacy token); revocation is idempotent.
        }

        try {
            username = adminGetUser(poolId, username).getUsername();
        } catch (AwsException e) {
            LOG.debugv("RevokeToken: user {0} not resolvable in pool {1} ({2}); using token-embedded username",
                    username, poolId, e.getErrorCode());
        }

        // Never expires: a refresh token may live for years, and the revocation has to outlast it.
        RevokedTokenInfo info = new RevokedTokenInfo(familyId, "refresh", username, poolId,
                System.currentTimeMillis(), Long.MAX_VALUE);
        revokedTokenStore.put(revokedTokenKey(poolId, familyId), info);
        LOG.infov("RevokeToken: revoked refresh token family {0} for user {1} in pool {2}", familyId, username, poolId);
    }

    Map<String, Object> generateAuthResult(CognitoUser user, UserPool pool, UserPoolClient client, ClaimsOverride override) {
        String originJti = UUID.randomUUID().toString();
        return generateAuthResult(user, pool, client, override, originJti);
    }

    /**
     * Mints the tokens the OAuth token endpoint returns for a redeemed authorization code, firing
     * PreTokenGeneration first, as AWS does for a hosted-UI sign-in, so a pool that customises its
     * claims gets the same tokens here as it does from {@code InitiateAuth}.
     *
     * <p>{@code protocolClaims} carries claims the OIDC flow itself owns, currently the request's
     * {@code nonce}. They are applied <em>after</em> the trigger's, so a trigger cannot displace them:
     * AWS likewise refuses to let this trigger override {@code nonce} and the other reserved claims.
     * Passing {@code null} for either side leaves the other's claims untouched.
     *
     * <p>{@code grantedScopes} are the scopes the authorization code was granted at authorize (see
     * {@link #grantedScopes}). The access token carries them, narrowed to the ones the client still
     * allows, rather than the {@code aws.cognito.signin.user.admin} of an API sign-in, and the ID
     * token is minted only when they include {@code openid}, as on AWS. The trigger is told the same
     * scopes, and a V2 trigger's scope changes apply on top of them.
     *
     * <p>{@code authTime} is when the user signed in, which the code kept: the tokens carry it as
     * {@code auth_time}, and so does every token refreshed from them.
     */
    Map<String, Object> generateAuthResultForHostedAuth(CognitoUser user, UserPool pool, UserPoolClient client,
                                                        ClaimsOverride protocolClaims, List<String> grantedScopes,
                                                        Instant authTime) {
        List<String> scopes = scopesStillAllowed(client, grantedScopes);
        ClaimsOverride trigger = authFlowHandler.preTokenGenerationForHostedAuth(pool, client, user, scopes);
        return generateAuthResult(user, pool, client, mergeUnderProtocolClaims(trigger, protocolClaims),
                UUID.randomUUID().toString(), scopes, authTime.getEpochSecond());
    }

    /**
     * The scopes an authorization request is granted at authorize, where the authorization code is
     * bound to them: every scope the client allows when it asked for none, as on AWS, and otherwise
     * the requested scopes the client allows, in the order requested and without duplicates.
     */
    static List<String> grantedScopes(UserPoolClient client, List<String> requestedScopes) {
        List<String> allowed = allowedScopes(client);
        if (requestedScopes == null || requestedScopes.isEmpty()) {
            return List.copyOf(new LinkedHashSet<>(allowed));
        }
        return scopesStillAllowed(client, requestedScopes);
    }

    /** The scopes a grant of the client may hold: none without {@code AllowedOAuthFlowsUserPoolClient}. */
    private static List<String> allowedScopes(UserPoolClient client) {
        return client.isAllowedOAuthFlowsUserPoolClient() && client.getAllowedOAuthScopes() != null
                ? client.getAllowedOAuthScopes() : List.of();
    }

    /**
     * The code's granted scopes that the client still allows, in their order and without duplicates.
     * The client's AllowedOAuthScopes can change between authorize and redemption: a scope removed in
     * between is dropped, and one added in between is never granted. A V2 trigger is free to grant
     * claims or add scopes based on what it is told was granted, so it is told only these.
     */
    private static List<String> scopesStillAllowed(UserPoolClient client, List<String> grantedScopes) {
        if (grantedScopes == null) {
            return List.of();
        }
        List<String> allowed = allowedScopes(client);
        List<String> kept = new ArrayList<>();
        for (String scope : grantedScopes) {
            if (allowed.contains(scope) && !kept.contains(scope)) {
                kept.add(scope);
            }
        }
        return List.copyOf(kept);
    }

    /**
     * Layers {@code protocolClaims} over {@code trigger}, keeping every other field the trigger set
     * (suppressions, groups, roles, scopes), but for the suppression of a protocol claim, which is not the trigger's.
     */
    private static ClaimsOverride mergeUnderProtocolClaims(ClaimsOverride trigger, ClaimsOverride protocolClaims) {
        if (trigger == null) {
            return protocolClaims;
        }
        if (protocolClaims == null) {
            return trigger;
        }
        return new ClaimsOverride(
                claimsWithProtocolLast(trigger.idClaimsToAddOrOverride(), protocolClaims.idClaimsToAddOrOverride()),
                withoutProtocolClaims(trigger.idClaimsToSuppress(), protocolClaims.idClaimsToAddOrOverride()),
                claimsWithProtocolLast(trigger.accessClaimsToAddOrOverride(), protocolClaims.accessClaimsToAddOrOverride()),
                withoutProtocolClaims(trigger.accessClaimsToSuppress(), protocolClaims.accessClaimsToAddOrOverride()),
                trigger.scopesToAdd(), trigger.scopesToSuppress(),
                trigger.groupOverride());
    }

    private static List<String> withoutProtocolClaims(List<String> suppressed, Map<String, Object> protocolClaims) {
        if (suppressed == null || protocolClaims == null) {
            return suppressed;
        }
        return suppressed.stream().filter(claim -> !protocolClaims.containsKey(claim)).toList();
    }

    private static Map<String, Object> claimsWithProtocolLast(Map<String, Object> triggerClaims,
                                                              Map<String, Object> protocolClaims) {
        if (protocolClaims == null || protocolClaims.isEmpty()) {
            return triggerClaims;
        }
        if (triggerClaims == null || triggerClaims.isEmpty()) {
            return protocolClaims;
        }
        Map<String, Object> merged = new HashMap<>(triggerClaims);
        merged.putAll(protocolClaims);
        return merged;
    }

    Map<String, Object> generateAuthResult(CognitoUser user, UserPool pool, UserPoolClient client, ClaimsOverride override, String originJti) {
        return generateAuthResult(user, pool, client, override, originJti, null, null);
    }

    /**
     * @param grantedScopes the scopes of the OAuth grant the tokens are minted for, or null for a
     *                      sign-in through the API. The refresh token keeps them, so that a refresh
     *                      mints the same kind of tokens.
     * @param authTime      when the user signed in, epoch seconds, which the refresh token keeps too;
     *                      null for a sign-in through the API, which the user completes with this request
     */
    private Map<String, Object> generateAuthResult(CognitoUser user, UserPool pool, UserPoolClient client,
                                                   ClaimsOverride override, String originJti,
                                                   List<String> grantedScopes, Long authTime) {
        long issuedAt = System.currentTimeMillis();
        long signedInAt = authTime != null ? authTime : issuedAt / 1000L;
        Map<String, Object> auth = accessAndIdTokens(user, pool, client, override, originJti, grantedScopes,
                signedInAt);
        auth.put("RefreshToken", buildRefreshToken(pool, user.getUsername(), client.getClientId(), issuedAt,
                originJti, grantedScopes, signedInAt));
        return auth;
    }

    /**
     * An OAuth grant's access token carries the grant's scopes, and it has an ID token only when they
     * include {@code openid}, as on AWS. A sign-in through the API, {@code grantedScopes} null, has the
     * {@code aws.cognito.signin.user.admin} scope and always an ID token. {@code authTime} is when the
     * user signed in, which a refresh keeps.
     */
    Map<String, Object> accessAndIdTokens(CognitoUser user, UserPool pool, UserPoolClient client,
                                          ClaimsOverride override, String originJti,
                                          List<String> grantedScopes, long authTime) {
        List<String> accessScopes = grantedScopes == null ? API_SIGN_IN_SCOPES : grantedScopes;
        Map<String, Object> auth = new HashMap<>();
        auth.put("AccessToken", generateSignedJwt(user, pool, "access", client, override, originJti, accessScopes,
                authTime));
        if (grantedScopes == null || grantedScopes.contains("openid")) {
            auth.put("IdToken", generateSignedJwt(user, pool, "id", client, override, originJti, accessScopes,
                    authTime));
        }
        auth.put("ExpiresIn", resolveAccessTokenLifetimeSeconds(client));
        auth.put("TokenType", "Bearer");
        return auth;
    }

    String generateSignedJwt(CognitoUser user, UserPool pool, String type, UserPoolClient client, ClaimsOverride override) {
        return generateSignedJwt(user, pool, type, client, override, null);
    }

    String generateSignedJwt(CognitoUser user, UserPool pool, String type, UserPoolClient client, ClaimsOverride override, String originJti) {
        return generateSignedJwt(user, pool, type, client, override, originJti, API_SIGN_IN_SCOPES, null);
    }

    /**
     * @param accessScopes the access token's {@code scope} claim before any V2 trigger changes, left
     *                     out when empty; ignored for an ID token
     * @param authTime     the {@code auth_time} claim, epoch seconds, or null for now
     */
    private String generateSignedJwt(CognitoUser user, UserPool pool, String type, UserPoolClient client,
                                     ClaimsOverride override, String originJti, List<String> accessScopes,
                                     Long authTime) {
        String header = encodeJwtHeader(pool);
        long now = System.currentTimeMillis() / 1000L;
        long lifetimeSeconds = resolveTokenLifetimeSeconds(client, type);

        Map<String, Object> claims = new LinkedHashMap<>();
        String sub = subjectOf(user);
        claims.put("sub", sub);
        claims.put("event_id", UUID.randomUUID().toString());
        claims.put("token_use", type);
        claims.put("auth_time", authTime != null ? authTime : now);
        claims.put("iss", getIssuer(pool.getId()));
        claims.put("exp", now + lifetimeSeconds);
        claims.put("iat", now);
        if ("access".equals(type)) {
            claims.put("username", user.getUsername());
            if (!accessScopes.isEmpty()) {
                claims.put("scope", String.join(" ", accessScopes));
            }
        } else if ("id".equals(type)) {
            claims.put("cognito:username", user.getUsername());
        }

        // Add JWT ID (jti) claim for token revocation support
        String jti = UUID.randomUUID().toString();
        claims.put("jti", jti);

        if (("access".equals(type) || "id".equals(type)) && originJti != null
                && (isTokenRevocationEnabled(client) || CognitoRefreshTokenRotation.enabled(client))) {
            claims.put("origin_jti", originJti);
        }

        String clientId = client != null ? client.getClientId() : null;
        if (clientId != null && !clientId.isBlank()) {
            if ("access".equals(type)) claims.put("client_id", clientId);
            if ("id".equals(type)) claims.put("aud", clientId);
        }
        putGroupClaims(claims, groupClaims(pool, user), type);
        if ("id".equals(type)) {
            addUserAttributeClaims(claims, user, client, pool);
        }

        applyClaimsOverride(claims, override, type);

        return signJwt(header, encodeJsonBase64Url(claims), getSigningPrivateKey(pool));
    }

    private static void addUserAttributeClaims(Map<String, Object> claims, CognitoUser user,
            UserPoolClient client, UserPool pool) {
        // AWS: "Your user's ID token only contains claims that correspond to the readable attributes."
        Set<String> schemaNames = new HashSet<>();
        for (Map<String, Object> attribute : CognitoStandardAttributes.merge(pool.getSchemaAttributes())) {
            schemaNames.add((String) attribute.get("Name"));
        }
        for (Map.Entry<String, String> e : user.getAttributes().entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (name == null || name.isEmpty() || value == null) continue;
            if (!schemaNames.contains(name) && !IDENTITIES_ATTRIBUTE.equals(name)) continue;
            if (claims.containsKey(name)) continue;
            if (!isReadableByClient(client, name)) continue;
            switch (name) {
                case "email_verified", "phone_number_verified" -> claims.put(name, Boolean.parseBoolean(value));
                case "updated_at" -> {
                    try {
                        claims.put(name, Long.parseLong(value));
                    } catch (NumberFormatException _) {
                        // OIDC requires updated_at to be a JSON number; omit invalid values.
                    }
                }
                case IDENTITIES_ATTRIBUTE -> claims.put(name, readIdentities(user));
                default -> claims.put(name, value);
            }
        }
    }

    /** Whether the client's ReadAttributes lets its user read the attribute; an unset or empty list reads all. */
    static boolean isReadableByClient(UserPoolClient client, String name) {
        List<String> readable = client == null ? null : client.getReadAttributes();
        return readable == null || readable.isEmpty() || isReadableAttribute(name, namesAClientListStands(readable));
    }

    private static boolean isReadableAttribute(String name, Set<String> readable) {
        if (readable.contains(name)) {
            return true;
        }
        // The verification flags travel with their base attribute's read permission.
        return switch (name) {
            case "email_verified" -> readable.contains("email");
            case "phone_number_verified" -> readable.contains("phone_number");
            default -> false;
        };
    }

    private static void applyClaimsOverride(Map<String, Object> claims, ClaimsOverride override, String tokenType) {
        if (override == null) return;
        boolean isAccess = "access".equals(tokenType);
        List<String> suppress = isAccess ? override.accessClaimsToSuppress() : override.idClaimsToSuppress();
        Map<String, Object> addOrOverride = isAccess ? override.accessClaimsToAddOrOverride() : override.idClaimsToAddOrOverride();
        if (addOrOverride != null) {
            addOrOverride.forEach((claim, value) -> {
                if (!isTriggerProtectedClaim(claim, isAccess)) {
                    claims.put(claim, value);
                }
            });
        }
        if (override.groupOverride() != null) {
            removeGroupClaims(claims);
            putGroupClaims(claims, override.groupOverride(), tokenType);
        }
        // Last: a claim a trigger both suppresses and replaces is suppressed.
        if (suppress != null) {
            suppress.stream()
                    .filter(claim -> !isTriggerProtectedClaim(claim, isAccess))
                    .forEach(claims::remove);
            // The roles are the groups', and go with them.
            if (suppress.contains(GROUPS_CLAIM)) {
                removeGroupClaims(claims);
            }
        }
        if (isAccess) {
            applyScopeOverride(claims, override);
        }
    }

    private static void putGroupClaims(Map<String, Object> claims, GroupClaims groups, String tokenType) {
        if (!groups.groups().isEmpty()) {
            claims.put(GROUPS_CLAIM, groups.groups());
        }
        if (!"id".equals(tokenType)) {
            return;
        }
        if (!groups.roles().isEmpty()) {
            claims.put(ROLES_CLAIM, groups.roles());
        }
        if (groups.preferredRole() != null) {
            claims.put(PREFERRED_ROLE_CLAIM, groups.preferredRole());
        }
    }

    private static void removeGroupClaims(Map<String, Object> claims) {
        List.of(GROUPS_CLAIM, ROLES_CLAIM, PREFERRED_ROLE_CLAIM).forEach(claims::remove);
    }

    /** The claims of the user's groups; a membership whose group is gone carries no role. */
    GroupClaims groupClaims(UserPool pool, CognitoUser user) {
        List<String> names = user.getGroupNames() == null ? List.of() : new ArrayList<>(user.getGroupNames());
        List<CognitoGroup> groups = names.stream()
                .flatMap(name -> groupStore.get(groupKey(pool.getId(), name)).stream()).toList();
        return new GroupClaims(names, withRole(groups).map(CognitoGroup::getRoleArn).distinct().toList(),
                preferredRole(groups));
    }

    /**
     * The role of the group with the lowest Precedence among the groups that have a role; a group without a
     * Precedence ranks after every group with one. When the groups tied at that rank name different roles, AWS sets no
     * preferred role.
     */
    static String preferredRole(List<CognitoGroup> groups) {
        Integer best = withRole(groups).map(CognitoGroup::getPrecedence).filter(Objects::nonNull)
                .min(Integer::compare).orElse(null);
        List<String> roles = withRole(groups).filter(group -> Objects.equals(group.getPrecedence(), best))
                .map(CognitoGroup::getRoleArn).distinct().toList();
        return roles.size() == 1 ? roles.getFirst() : null;
    }

    private static Stream<CognitoGroup> withRole(List<CognitoGroup> groups) {
        return groups.stream().filter(group -> group.getRoleArn() != null && !group.getRoleArn().isBlank());
    }

    /** V2/V3 access-token scope mutations. */
    private static void applyScopeOverride(Map<String, Object> claims, ClaimsOverride override) {
        if (override.scopesToAdd() != null || override.scopesToSuppress() != null) {
            Object existing = claims.get("scope");
            List<String> current = new ArrayList<>();
            if (existing instanceof String s && !s.isBlank()) {
                for (String t : s.split(" ")) if (!t.isBlank()) current.add(t);
            }
            if (override.scopesToSuppress() != null) current.removeAll(override.scopesToSuppress());
            if (override.scopesToAdd() != null) {
                for (String s : override.scopesToAdd()) if (!current.contains(s)) current.add(s);
            }
            if (current.isEmpty()) {
                claims.remove("scope");
            } else {
                claims.put("scope", String.join(" ", current));
            }
        }
    }

    /**
     * AWS lets no pre token generation trigger add, modify or suppress the claims that identify
     * the user: {@code sub} in either token, {@code username} in the access token and
     * {@code cognito:username} in the ID token. Nor {@code auth_time}, when the user signed in, in
     * either token.
     */
    private static boolean isTriggerProtectedClaim(String claim, boolean isAccess) {
        return "sub".equals(claim) || "auth_time".equals(claim)
                || (isAccess ? "username" : "cognito:username").equals(claim);
    }

    private String encodeJwtHeader(UserPool pool) {
        String headerJson = String.format(
                "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"%s\"}",
                escapeJson(getSigningKeyId(pool)));
        return Base64Url.encode(headerJson);
    }

    private static String encodeJsonBase64Url(Map<String, Object> claims) {
        try {
            return Base64Url.encode(MAPPER.writeValueAsBytes(claims));
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize JWT claims", e);
        }
    }

    String generateTokenString(String type, String username, UserPool pool, UserPoolClient client) {
        long now = System.currentTimeMillis() / 1000L;
        long lifetimeSeconds = resolveTokenLifetimeSeconds(client, type);
        String headerJson = String.format(
                "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"%s\"}",
                escapeJson(getSigningKeyId(pool)));
        String header = Base64Url.encode(headerJson);
        String clientId = client != null ? client.getClientId() : null;
        String audFragment = (clientId != null && !clientId.isBlank() && "id".equals(type))
                ? ",\"aud\":\"" + escapeJson(clientId) + "\""
                : "";
        String payloadJson = String.format(
                "{\"sub\":\"%s\",\"token_use\":\"%s\",\"iss\":\"%s\"," +
                "\"exp\":%d,\"iat\":%d,\"username\":\"%s\"%s}",
                UUID.randomUUID(), type, escapeJson(getIssuer(pool.getId())), now + lifetimeSeconds, now, username, audFragment
        );
        String payload = Base64Url.encode(payloadJson);
        return signJwt(header, payload, getSigningPrivateKey(pool));
    }

    private String generateClientAccessToken(UserPoolClient client, UserPool pool, String scope,
                                             ClaimsOverride override) {
        long now = System.currentTimeMillis() / 1000L;
        long lifetimeSeconds = resolveAccessTokenLifetimeSeconds(client);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", getIssuer(pool.getId()));
        claims.put("version", 2);
        claims.put("sub", client.getClientId());
        claims.put("client_id", client.getClientId());
        claims.put("token_use", "access");
        claims.put("exp", now + lifetimeSeconds);
        claims.put("iat", now);
        claims.put("jti", UUID.randomUUID().toString());
        if (scope != null && !scope.isBlank()) {
            claims.put("scope", scope);
        }
        applyClientCredentialsOverride(claims, override, client.getClientId());
        return signJwt(encodeJwtHeader(pool), encodeJsonBase64Url(claims), getSigningPrivateKey(pool));
    }

    /**
     * Applies a V3_0 pre token generation response to a client-credentials access token. Only
     * {@code accessTokenGeneration} reaches a machine identity: it has no ID token and no groups, so
     * {@code idTokenGeneration} and {@code groupOverrideDetails} are ignored, as on AWS.
     */
    private static void applyClientCredentialsOverride(Map<String, Object> claims, ClaimsOverride override,
                                                       String clientId) {
        if (override == null) {
            return;
        }
        if (override.accessClaimsToSuppress() != null) {
            override.accessClaimsToSuppress().stream()
                    .filter(claim -> !isMachineTokenProtectedClaim(claim))
                    .forEach(claims::remove);
        }
        if (override.accessClaimsToAddOrOverride() != null) {
            override.accessClaimsToAddOrOverride().forEach((claim, value) -> {
                if (isMachineTokenProtectedClaim(claim)) {
                    return;
                }
                // AWS accepts an aud claim only when it names the client the token is issued to.
                if ("aud".equals(claim) && !clientId.equals(value)) {
                    return;
                }
                claims.put(claim, value);
            });
        }
        applyScopeOverride(claims, override);
    }

    /**
     * The claims AWS lets no pre token generation trigger add, modify or suppress in an access token
     * issued to a machine identity, and any claim in the reserved {@code cognito:} namespace.
     */
    private static boolean isMachineTokenProtectedClaim(String claim) {
        return MACHINE_TOKEN_PROTECTED_CLAIMS.contains(claim) || claim.startsWith("cognito:");
    }

    private void validateClientSecret(UserPoolClient client, String clientSecret) {
        String expectedSecret = client.getClientSecret();
        if (client.getUserPoolClientSecrets().isEmpty()
                && (expectedSecret == null || expectedSecret.isBlank() || !client.isGenerateSecret())) {
            throw new AwsException("InvalidClientException", "Client must have a secret for client_credentials", 400);
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            throw new AwsException("InvalidClientException", "Client secret is required", 400);
        }
        if (!ClientSecrets.matches(client, clientSecret)) {
            throw new AwsException("InvalidClientException", "Client secret is invalid", 400);
        }
    }

    private void validateClientAllowsClientCredentials(UserPoolClient client) {
        if (!client.isAllowedOAuthFlowsUserPoolClient()) {
            throw new AwsException("UnauthorizedClientException", "Client is not enabled for OAuth flows", 400);
        }
        if (!client.getAllowedOAuthFlows().contains("client_credentials")) {
            throw new AwsException("UnauthorizedClientException", "Client is not allowed to use client_credentials", 400);
        }
    }

    private String resolveAuthorizedScopes(UserPoolClient client, String userPoolId, String requestedScope) {
        List<String> allowedScopes = normalizeStringList(client.getAllowedOAuthScopes());
        if (allowedScopes.isEmpty()) {
            throw new AwsException("InvalidScopeException", "Client has no allowed OAuth scopes", 400);
        }

        List<String> effectiveScopes;
        if (requestedScope == null || requestedScope.isBlank()) {
            effectiveScopes = allowedScopes;
        } else {
            effectiveScopes = Arrays.asList(normalizeRequestedScope(requestedScope).split(" "));
            for (String scope : effectiveScopes) {
                if (!allowedScopes.contains(scope)) {
                    throw new AwsException("InvalidScopeException", "Scope is not allowed for this client: " + scope, 400);
                }
            }
        }

        Set<String> validCustomScopes = resourceServerScopes(userPoolId);
        for (String scope : effectiveScopes) {
            if (isBuiltInScope(scope)) {
                continue;
            }
            if (!validCustomScopes.contains(scope)) {
                throw new AwsException("InvalidScopeException", "Scope is invalid: " + scope, 400);
            }
        }

        return String.join(" ", effectiveScopes);
    }

    private String normalizeRequestedScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return null;
        }

        List<String> normalized = new ArrayList<>();
        for (String part : scope.trim().split("\\s+")) {
            if (!part.isBlank()) {
                normalized.add(part);
            }
        }
        return normalized.isEmpty() ? null : String.join(" ", normalized);
    }

    private Map<String, Object> copyObjectMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        return new LinkedHashMap<>(source);
    }

    private Map<String, String> copyStringMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        return new LinkedHashMap<>(source);
    }

    private void validateUserPoolClientConfiguration(boolean allowedOAuthFlowsUserPoolClient,
                                                     List<String> allowedOAuthFlows,
                                                     List<String> callbackURLs,
                                                     String defaultRedirectURI,
                                                     Integer accessTokenValidity,
                                                     Integer idTokenValidity,
                                                     Integer refreshTokenValidity,
                                                     List<String> logoutURLs,
                                                     Map<String, String> tokenValidityUnits) {
        validateTokenValidityUnits(tokenValidityUnits);
        validateTokenValidityValue("AccessTokenValidity", accessTokenValidity);
        validateTokenValidityValue("IdTokenValidity", idTokenValidity);
        validateRefreshTokenValidityValue(refreshTokenValidity);

        List<String> effectiveFlows = allowedOAuthFlows != null ? allowedOAuthFlows : List.of();
        List<String> effectiveCallbackUrls = callbackURLs != null ? callbackURLs : List.of();
        List<String> effectiveLogoutUrls = logoutURLs != null ? logoutURLs : List.of();

        if (!allowedOAuthFlowsUserPoolClient) {
            // AWS stores callback URLs and scopes without the flag. They have no effect until it is set.
            if (!effectiveFlows.isEmpty() || !effectiveLogoutUrls.isEmpty() || defaultRedirectURI != null) {
                throw new AwsException("InvalidParameterException",
                        "To use authorization server features, set AllowedOAuthFlowsUserPoolClient to true.",
                        400);
            }
            return;
        }

        if (defaultRedirectURI != null && !effectiveCallbackUrls.contains(defaultRedirectURI)) {
            throw new AwsException("InvalidParameterException",
                    "DefaultRedirectURI must be in the CallbackURLs list.", 400);
        }

        if ((effectiveFlows.contains("code") || effectiveFlows.contains("implicit"))
                && effectiveCallbackUrls.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "CallbackURLs must contain at least one URI when code or implicit OAuth flows are enabled.",
                    400);
        }
    }

    private void validateTokenValidityUnits(Map<String, String> tokenValidityUnits) {
        if (tokenValidityUnits == null || tokenValidityUnits.isEmpty()) {
            return;
        }

        Set<String> supportedKeys = Set.of("AccessToken", "IdToken", "RefreshToken");
        Set<String> supportedUnits = Set.of("seconds", "minutes", "hours", "days");
        for (Map.Entry<String, String> entry : tokenValidityUnits.entrySet()) {
            if (!supportedKeys.contains(entry.getKey())) {
                throw new AwsException("InvalidParameterException",
                        "TokenValidityUnits contains an unsupported key: " + entry.getKey() + ".", 400);
            }
            String normalizedUnit = normalizeOptionalString(entry.getValue());
            if (normalizedUnit == null || !supportedUnits.contains(normalizedUnit)) {
                throw new AwsException("InvalidParameterException",
                        "TokenValidityUnits contains an unsupported unit value: " + entry.getValue() + ".", 400);
            }
        }
    }

    private void validateTokenValidityValue(String fieldName, Integer value) {
        if (value != null && value <= 0) {
            throw new AwsException("InvalidParameterException", fieldName + " must be greater than 0.", 400);
        }
    }

    private void validateRefreshTokenValidityValue(Integer value) {
        if (value != null && value < 0) {
            throw new AwsException("InvalidParameterException", "RefreshTokenValidity must be greater than or equal to 0.", 400);
        }
    }

    /**
     * AWS: access and ID tokens "Must be set to a value between 5 minutes and 1 day", refresh tokens
     * "between 60 minutes and 3,650 days", each in its TokenValidityUnits unit: hours for access and ID
     * tokens and days for refresh tokens when the client names none. Runs after
     * {@link #validateTokenValidityUnits}, so every unit is a known one, and after
     * {@link #normalizeRefreshTokenValidity}, so a refresh token validity of 0 is already AWS's 30-day
     * default. {@code floci.services.cognito.enforce-token-validity-limits=false} turns it off.
     */
    private void validateTokenValidityLimits(Integer accessTokenValidity, Integer idTokenValidity,
                                             Integer refreshTokenValidity, Map<String, String> tokenValidityUnits) {
        if (!enforceTokenValidityLimits) {
            return;
        }
        boolean outOfRange = outsideLimits(accessTokenValidity,
                        tokenValidityUnit(tokenValidityUnits, "AccessToken", "hours"),
                        MIN_ACCESS_AND_ID_TOKEN_VALIDITY, MAX_ACCESS_AND_ID_TOKEN_VALIDITY)
                || outsideLimits(idTokenValidity, tokenValidityUnit(tokenValidityUnits, "IdToken", "hours"),
                        MIN_ACCESS_AND_ID_TOKEN_VALIDITY, MAX_ACCESS_AND_ID_TOKEN_VALIDITY)
                || outsideLimits(refreshTokenValidity, tokenValidityUnit(tokenValidityUnits, "RefreshToken", "days"),
                        MIN_REFRESH_TOKEN_VALIDITY, MAX_REFRESH_TOKEN_VALIDITY);
        if (outOfRange) {
            // AWS's message names neither the token nor the limit.
            throw new AwsException("InvalidParameterException", "Invalid range for token validity.", 400);
        }
    }

    private static String tokenValidityUnit(Map<String, String> tokenValidityUnits, String token, String defaultUnit) {
        String unit = tokenValidityUnits == null ? null : tokenValidityUnits.get(token);
        return unit == null || unit.isBlank() ? defaultUnit : unit.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean outsideLimits(Integer value, String unit, Duration min, Duration max) {
        if (value == null) {
            return false;
        }
        Duration validity = switch (unit) {
            case "seconds" -> Duration.ofSeconds(value);
            case "minutes" -> Duration.ofMinutes(value);
            case "hours" -> Duration.ofHours(value);
            default -> Duration.ofDays(value);
        };
        return validity.compareTo(min) < 0 || validity.compareTo(max) > 0;
    }

    /**
     * AWS: "You can't set RefreshTokenValidity to 0. If you do, Amazon Cognito overrides the value with the
     * default value of 30 days." The 30 days are kept in the client's refresh token unit, so a client in
     * minutes stores 43200 rather than 30 minutes.
     */
    private Integer normalizeRefreshTokenValidity(Integer value, Map<String, String> tokenValidityUnits) {
        if (value == null || value != 0) {
            return value;
        }
        Duration defaultValidity = Duration.ofDays(DEFAULT_REFRESH_TOKEN_VALIDITY_DAYS);
        return switch (tokenValidityUnit(tokenValidityUnits, "RefreshToken", "days")) {
            case "seconds" -> (int) defaultValidity.toSeconds();
            case "minutes" -> (int) defaultValidity.toMinutes();
            case "hours" -> (int) defaultValidity.toHours();
            default -> DEFAULT_REFRESH_TOKEN_VALIDITY_DAYS;
        };
    }

    private List<ResourceServerScope> normalizeScopes(List<ResourceServerScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }

        List<ResourceServerScope> normalized = new ArrayList<>();
        Set<String> scopeNames = new HashSet<>();
        for (ResourceServerScope scope : scopes) {
            if (scope == null || scope.getScopeName() == null || scope.getScopeName().isBlank()) {
                throw new AwsException("InvalidParameterException", "ScopeName is required", 400);
            }
            if (!scopeNames.add(scope.getScopeName())) {
                throw new AwsException("InvalidParameterException", "Duplicate scope name: " + scope.getScopeName(), 400);
            }
            ResourceServerScope normalizedScope = new ResourceServerScope();
            normalizedScope.setScopeName(scope.getScopeName());
            normalizedScope.setScopeDescription(scope.getScopeDescription());
            normalized.add(normalizedScope);
        }
        return normalized;
    }

    /**
     * A client's read and write lists name the pool's attributes (standard and custom), and a write list cannot name a
     * verification flag. A name the stored client already lists is not checked again, so an update that keeps a list
     * still works. Blank names are left to {@link #requireNamedAttributes}. Only the create texts are recorded.
     */
    private static void requireKnownClientAttributes(UserPool pool, List<String> readAttributes,
                                                     List<String> writeAttributes, UserPoolClient stored,
                                                     String action) {
        Set<String> known = CognitoStandardAttributes.merge(pool.getSchemaAttributes()).stream()
                .map(attribute -> (String) attribute.get("Name"))
                .collect(Collectors.toSet());
        for (String name : namesNotIn(readAttributes, stored == null ? null : stored.getReadAttributes())) {
            if (!known.contains(name) && !"oidc:profile".equals(name)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid read attributes specified while " + action + " a client", 400);
            }
        }
        for (String name : namesNotIn(writeAttributes, stored == null ? null : stored.getWriteAttributes())) {
            boolean verificationFlag = List.of("email_verified", "phone_number_verified").contains(name);
            if (verificationFlag || (!known.contains(name) && !"oidc:profile".equals(name))) {
                throw new AwsException("InvalidParameterException",
                        "Invalid write attributes specified while " + action + " a client", 400);
            }
        }
    }

    private static List<String> namesNotIn(List<String> names, List<String> stored) {
        if (names == null) {
            return List.of();
        }
        return names.stream()
                .filter(name -> name != null && !name.isBlank() && (stored == null || !stored.contains(name)))
                .toList();
    }

    /**
     * AWS refuses a blank name in a client's WriteAttributes when the client is created or updated; the text is AWS's
     * validation message for a list with an empty member, recorded for WriteAttributes only. ReadAttributes takes the
     * same validation message, unrecorded. An unset or empty list is not refused.
     */
    private static void requireNamedAttributes(List<String> names, String member) {
        if (names == null || names.stream().allMatch(name -> name != null && !name.isBlank())) {
            return;
        }
        String named = names.stream()
                .filter(name -> name != null && !name.isBlank())
                .collect(Collectors.joining(", "));
        throw new AwsException("InvalidParameterException", "1 validation error detected: Value '[" + named
                + "]' at '" + member + "' failed to satisfy constraint: Member must satisfy constraint: [Member must "
                + "have length less than or equal to 2048, Member must have length greater than or equal to 1]", 400);
    }

    private List<String> normalizeStringList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }

        List<String> normalized = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.trim();
            if (!trimmed.isEmpty() && seen.add(trimmed)) {
                normalized.add(trimmed);
            }
        }
        return normalized;
    }

    private String normalizeOptionalString(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private boolean isBuiltInScope(String scope) {
        return switch (scope) {
            case "phone", "email", "openid", "profile", "aws.cognito.signin.user.admin" -> true;
            default -> false;
        };
    }

    private String signJwt(String header, String payload, PrivateKey signingKey) {
        String signingInput = header + "." + payload;
        String signature = rsaSha256(signingInput, signingKey);
        return signingInput + "." + signature;
    }

    private String rsaSha256(String data, PrivateKey signingKey) {
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(signingKey);
            signature.update(data.getBytes(StandardCharsets.UTF_8));
            byte[] sig = signature.sign();
            return Base64Url.encode(sig);
        } catch (Exception e) {
            throw new RuntimeException("JWT signing failed", e);
        }
    }

    String getSigningKeyId(UserPool pool) {
        ensureSigningKeyId(pool);
        return pool.getSigningKeyId();
    }

    RSAPublicKey getSigningPublicKey(UserPool pool) {
        ensureJwtSigningKeys(pool);

        try {
            byte[] encoded = Base64.getDecoder().decode(pool.getSigningPublicKey());
            X509EncodedKeySpec keySpec = new X509EncodedKeySpec(encoded);
            PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(keySpec);
            return (RSAPublicKey) publicKey;
        } catch (Exception e) {
            throw new RuntimeException("Failed to load Cognito RSA public key", e);
        }
    }

    private PrivateKey getSigningPrivateKey(UserPool pool) {
        ensureJwtSigningKeys(pool);

        try {
            byte[] encoded = Base64.getDecoder().decode(pool.getSigningPrivateKey());
            PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(encoded);
            return KeyFactory.getInstance("RSA").generatePrivate(keySpec);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load Cognito RSA private key", e);
        }
    }

    private boolean ensureSigningKeyId(UserPool pool) {
        synchronized (pool) {
            if (pool.getSigningKeyId() != null && !pool.getSigningKeyId().isBlank()) {
                return false;
            }
            pool.setSigningKeyId(pool.getId());
            if (pool.getId() != null) {
                pool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            }
            return true;
        }
    }

    /**
     * Generates the pool's RSA signing key pair the first time a token is signed or its JWKS is read,
     * rather than on CreateUserPool, since a 2048-bit key costs tens of milliseconds. The pool lock
     * serialises this with UpdateUserPool, which replaces the stored pool with a copy: the key pair
     * goes on the stored pool and on the caller's instance, so the JWKS and every token share it.
     * Generating it is not a change the caller made, so it leaves LastModifiedDate alone.
     */
    private void ensureJwtSigningKeys(UserPool pool) {
        if (hasSigningKeyPair(pool)) {
            return;
        }
        Object lock = pool.getId() != null ? poolLock(pool.getId()) : pool;
        synchronized (lock) {
            UserPool stored = pool.getId() != null
                    ? poolStore.get(pool.getId()).filter(p -> Objects.equals(p.getArn(), pool.getArn())).orElse(null)
                    : null;
            if (stored != null && stored != pool && hasSigningKeyPair(stored)) {
                copySigningKeyPair(stored, pool);
                return;
            }
            if (hasSigningKeyPair(pool)) {
                return;
            }
            ensureSigningKeyId(pool);
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                KeyPair keyPair = generator.generateKeyPair();
                synchronized (pool) {
                    pool.setSigningPublicKey(
                            Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
                    pool.setSigningPrivateKey(
                            Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
                }
            } catch (Exception e) {
                throw new RuntimeException("Failed to generate Cognito RSA signing keypair", e);
            }
            if (stored != null) {
                if (stored != pool) {
                    copySigningKeyPair(pool, stored);
                }
                poolStore.put(stored.getId(), stored);
            }
        }
    }

    private static boolean hasSigningKeyPair(UserPool pool) {
        synchronized (pool) {
            return pool.getSigningPrivateKey() != null && !pool.getSigningPrivateKey().isBlank()
                    && pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank();
        }
    }

    private static void copySigningKeyPair(UserPool from, UserPool to) {
        synchronized (to) {
            to.setSigningKeyId(from.getSigningKeyId());
            to.setSigningPublicKey(from.getSigningPublicKey());
            to.setSigningPrivateKey(from.getSigningPrivateKey());
        }
    }

    private boolean ensureRefreshTokenSecret(UserPool pool) {
        synchronized (pool) {
            if (pool.getSigningSecret() != null && !pool.getSigningSecret().isBlank()) {
                return false;
            }
            byte[] secretBytes = new byte[32];
            new SecureRandom().nextBytes(secretBytes);
            pool.setSigningSecret(Base64.getEncoder().encodeToString(secretBytes));
            if (pool.getId() != null) {
                pool.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            }
            return true;
        }
    }

    static String hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute refresh token HMAC", e);
        }
    }

    String hashPassword(String password) {
        return Digests.sha256Hex(password);
    }

    private void updateUserPassword(CognitoUser user, String password, String refused) {
        UserPool pool = describeUserPool(user.getUserPoolId());
        validatePasswordAgainstPolicy(pool, user, password, refused);
        setUserPassword(pool, user, password);
    }

    private void setUserPassword(UserPool pool, CognitoUser user, String password) {
        String previousPasswordHash = user.getPasswordHash();
        String passwordHash = hashPassword(password);
        String saltHex = CognitoSrpHelper.generateSalt();
        String verifierHex = CognitoSrpHelper.computeVerifier(
                CognitoSrpHelper.extractPoolName(user.getUserPoolId()),
                user.getUsername(),
                password,
                saltHex
        );
        user.setPasswordHash(passwordHash);
        user.setPasswordSetDate(clock.instant().getEpochSecond());
        updatePasswordHistory(pool, user, previousPasswordHash);
        user.setSrpSalt(saltHex);
        user.setSrpVerifier(verifierHex);
    }

    /**
     * Refuses a user whose temporary password is older than the pool's {@code TemporaryPasswordValidityDays}: "If the
     * user doesn't sign in during this time, an administrator must reset their password"
     * (<a href="https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_PasswordPolicyType.html">
     * PasswordPolicyType</a>).
     */
    void requireTemporaryPasswordNotExpired(UserPool pool, CognitoUser user) {
        // The start dates a stored one that has no date; until it could, the password doesn't expire.
        if (!hasTemporaryPassword(user) || user.getPasswordSetDate() == null) {
            return;
        }
        long validity = Duration.ofDays(temporaryPasswordValidityDays(pool)).toSeconds();
        if (clock.instant().getEpochSecond() >= user.getPasswordSetDate() + validity) {
            throw new AwsException("NotAuthorizedException",
                    "Temporary password has expired and must be reset by an administrator.", 400);
        }
    }

    static boolean hasTemporaryPassword(CognitoUser user) {
        return user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus());
    }

    /**
     * The policy's days. AWS reads 0 as not given, and the older {@code UnusedAccountValidityDays} "is effective until
     * you set a value for TemporaryPasswordValidityDays"
     * (<a href="https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_AdminCreateUserConfigType.html">
     * AdminCreateUserConfigType</a>). A policy given without days is stored with the default, which can't be told from
     * a chosen 7: the longer of the two counts then.
     */
    @SuppressWarnings("unchecked")
    static int temporaryPasswordValidityDays(UserPool pool) {
        int days = pool.getPolicies() != null && pool.getPolicies().get("PasswordPolicy") instanceof Map<?, ?> policy
                ? policyInt((Map<String, Object>) policy, "TemporaryPasswordValidityDays") : 0;
        int unused = pool.getAdminCreateUserConfig() == null ? 0
                : policyInt(pool.getAdminCreateUserConfig(), "UnusedAccountValidityDays");
        if (days == 0) {
            return unused > 0 ? unused : DEFAULT_TEMPORARY_PASSWORD_DAYS;
        }
        return days == DEFAULT_TEMPORARY_PASSWORD_DAYS ? Math.max(days, unused) : days;
    }

    @SuppressWarnings("unchecked")
    private void validatePasswordAgainstPolicy(UserPool pool, CognitoUser user, String password, String refused) {
        Map<String, Object> policies = pool.getPolicies();
        if (policies == null || !(policies.get("PasswordPolicy") instanceof Map<?, ?> rawPolicy)) {
            return;
        }

        Map<String, Object> policy = (Map<String, Object>) rawPolicy;
        String missing = missingFromPassword(policy, password);
        if (missing != null) {
            throw new AwsException("InvalidPasswordException", refused + missing, 400);
        }

        String passwordHash = password == null ? "" : hashPassword(password);
        int historySize = policyInt(policy, "PasswordHistorySize");
        // AWS counts the current password as one of the `n` in PasswordHistorySize, so only
        // n-1 additional prior passwords are blocked alongside it: "users can't set a password
        // that matches any of n previous passwords, where n is PasswordHistorySize" together
        // with the documented max of "current password or any of up to 23 additional previous
        // passwords, for a maximum total of 24" (PasswordHistorySize's max value is 24). This
        // runs before any mutation, so a null current here means a prior admin reset left no
        // password occupying that slot — the full n entries in history are then still live,
        // not n-1 (mirrors the same condition in updatePasswordHistory).
        long historyCheckLimit = user.getPasswordHash() == null ? historySize : historySize - 1L;
        boolean reused = historySize > 0 && (passwordHash.equals(user.getPasswordHash())
                || user.getPasswordHistory().stream().limit(historyCheckLimit).anyMatch(passwordHash::equals));

        if (reused) {
            throw new AwsException(
                    "PasswordHistoryPolicyViolationException",
                    "Password matches a previously used password and does not comply with the "
                            + "password history policy.",
                    400
            );
        }
    }

    /** The first rule of the policy the password breaks, in AWS's words, or null. */
    private static String missingFromPassword(Map<String, Object> policy, String password) {
        if (password == null || password.length() < policyInt(policy, "MinimumLength")) {
            return "Password not long enough";
        }
        if (policyBoolean(policy, "RequireUppercase") && password.codePoints().noneMatch(Character::isUpperCase)) {
            return "Password must have uppercase characters";
        }
        if (policyBoolean(policy, "RequireLowercase") && password.codePoints().noneMatch(Character::isLowerCase)) {
            return "Password must have lowercase characters";
        }
        if (policyBoolean(policy, "RequireNumbers") && password.codePoints().noneMatch(Character::isDigit)) {
            return "Password must have numeric characters";
        }
        // "Non-leading, non-trailing space characters" count among the symbols.
        if (policyBoolean(policy, "RequireSymbols") && password.strip().codePoints().noneMatch(
                codePoint -> codePoint == ' ' || COGNITO_PASSWORD_SYMBOLS.indexOf(codePoint) >= 0)) {
            return "Password must have symbol characters";
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private void updatePasswordHistory(UserPool pool, CognitoUser user, String previousPasswordHash) {
        Map<String, Object> policies = pool.getPolicies();
        if (policies == null || !(policies.get("PasswordPolicy") instanceof Map<?, ?> rawPolicy)) {
            return;
        }

        int historySize = policyInt((Map<String, Object>) rawPolicy, "PasswordHistorySize");
        if (historySize <= 0) {
            return;
        }

        List<String> history = new ArrayList<>(user.getPasswordHistory());
        if (previousPasswordHash != null) {
            history.add(0, previousPasswordHash);
        }
        // Callers set the user's new current password hash (or null, for an admin reset that
        // clears it) before calling this, so the state read here already reflects it. A current
        // password occupies one of the n slots, leaving n-1 for history; a reset leaves none
        // occupied, so the freed slot goes to history until a new password takes it — otherwise
        // the outgoing password would fall out of the window a reset alone should not shrink.
        long retain = user.getPasswordHash() == null ? historySize : historySize - 1L;
        user.setPasswordHistory(history.stream().limit(Math.max(0, retain)).toList());
    }

    static int policyInt(Map<String, Object> policy, String key) {
        Object value = policy.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String stringValue) {
            try {
                return Integer.parseInt(stringValue);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * Reads a password policy integer without narrowing it, so range checks see the real value.
     * A value that is not a whole-number type or string is rejected: falling back to zero would
     * let it pass the 0-based ranges of {@code TemporaryPasswordValidityDays} and
     * {@code PasswordHistorySize} and be stored as-is.
     */
    private BigInteger policyInteger(Map<String, Object> policy, String key, String member) {
        Object value = policy.get(key);
        try {
            if (value instanceof BigInteger integer) {
                return integer;
            }
            if (value instanceof Number number) {
                return new BigDecimal(number.toString()).toBigInteger();
            }
            if (value instanceof String stringValue) {
                return new BigInteger(stringValue);
            }
        } catch (NumberFormatException e) {
            throw notAnInteger(value, member);
        }
        throw notAnInteger(value, member);
    }

    private static AwsException notAnInteger(Object value, String member) {
        return validationError(
                "Value '" + value + "' at 'policies.passwordPolicy." + member
                        + "' failed to satisfy constraint: Member must be an integer");
    }

    private static boolean policyBoolean(Map<String, Object> policy, String key) {
        Object value = policy.get(key);
        return value instanceof Boolean booleanValue
                ? booleanValue
                : Boolean.parseBoolean(String.valueOf(value));
    }

    private int resolveAccessTokenLifetimeSeconds(UserPoolClient client) {
        return resolveTokenLifetimeSeconds(client, "access");
    }

    private int resolveTokenLifetimeSeconds(UserPoolClient client, String tokenType) {
        String normalizedType = tokenType == null ? "" : tokenType.toLowerCase(Locale.ROOT);
        int defaultValue;
        String defaultUnit;
        Integer configuredValue;
        if ("refresh".equals(normalizedType)) {
            defaultValue = 30;
            defaultUnit = "days";
            configuredValue = client != null ? client.getRefreshTokenValidity() : null;
        } else if ("id".equals(normalizedType)) {
            defaultValue = 1;
            defaultUnit = "hours";
            configuredValue = client != null ? client.getIdTokenValidity() : null;
        } else {
            defaultValue = 1;
            defaultUnit = "hours";
            configuredValue = client != null ? client.getAccessTokenValidity() : null;
        }

        int value = configuredValue == null ? defaultValue : configuredValue;
        if ("refresh".equals(normalizedType) && value == 0) {
            value = defaultValue;
        } else if (value <= 0) {
            value = defaultValue;
        }
        String unit = resolveTokenValidityUnit(client, normalizedType, defaultUnit);
        long seconds = switch (unit) {
            case "seconds" -> value;
            case "minutes" -> value * 60L;
            case "hours" -> value * 3600L;
            case "days" -> value * 86400L;
            default -> throw new AwsException("InvalidParameterException", "Unsupported token validity unit: " + unit, 400);
        };
        if (seconds > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) seconds;
    }

    private String resolveTokenValidityUnit(UserPoolClient client, String tokenType, String defaultUnit) {
        Map<String, String> units = client != null ? client.getTokenValidityUnits() : null;
        if (units == null || units.isEmpty()) {
            return defaultUnit;
        }
        String key = switch (tokenType) {
            case "refresh" -> "RefreshToken";
            case "id" -> "IdToken";
            default -> "AccessToken";
        };
        String configured = units.get(key);
        return configured == null || configured.isBlank() ? defaultUnit : configured.trim().toLowerCase(Locale.ROOT);
    }

    boolean isRefreshTokenExpired(UserPoolClient client, String[] parts) {
        if (parts.length < 5) {
            return false;
        }
        try {
            // buildRefreshToken writes issued-at as epoch milliseconds, but the lifetime and
            // the comparison clock below are in seconds — convert before comparing so the check
            // is not off by a factor of ~1000 (which made it never fire for real tokens).
            long issuedAtSeconds = Long.parseLong(parts[3]) / 1000L;
            long expiresAtSeconds = issuedAtSeconds + resolveTokenLifetimeSeconds(client, "refresh");
            return System.currentTimeMillis() / 1000L >= expiresAtSeconds;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * A signed {@code poolId|username|clientId|issuedAt|familyId|authTime} token, {@code authTime} being
     * when the user signed in, which a managed login session can put well before the token is issued.
     * An OAuth grant's token adds a field holding its scopes, base64url-encoded because a scope may
     * contain the pipe that separates the fields; a sign-in through the API, {@code grantedScopes}
     * null, has none.
     */
    String buildRefreshToken(UserPool pool, String username, String clientId, long issuedAt, String originJti,
                             List<String> grantedScopes, long authTime) {
        return buildRefreshToken(pool, username, clientId, issuedAt, originJti, grantedScopes, authTime, "");
    }

    /**
     * As above, with a last field for the ID a rotation gave the token, which the sign-in's own does without.
     * {@code issuedAt} is then still when the sign-in issued its token: a rotated token has only the time that one
     * has left.
     */
    private String buildRefreshToken(UserPool pool, String username, String clientId, long issuedAt, String originJti,
                                     List<String> grantedScopes, long authTime, String tokenId) {
        if (ensureRefreshTokenSecret(pool)) {
            poolStore.put(pool.getId(), pool);
        }
        String familyId = originJti != null ? originJti : UUID.randomUUID().toString();
        String raw = pool.getId() + "|" + username + "|" + clientId + "|" + issuedAt + "|" + familyId
                + "|" + REFRESH_TOKEN_AUTH_TIME_FIELD + authTime;
        if (grantedScopes != null) {
            raw += "|" + REFRESH_TOKEN_SCOPE_FIELD + Base64Url.encode(String.join(" ", grantedScopes));
        }
        if (!tokenId.isEmpty()) {
            raw += "|" + REFRESH_TOKEN_ID_FIELD + tokenId;
        }
        String signature = hmacSha256(refreshTokenSecretBytes(pool), raw);
        return Base64.getEncoder().withoutPadding()
                .encodeToString((raw + "|" + signature).getBytes(StandardCharsets.UTF_8));
    }

    static byte[] refreshTokenSecretBytes(UserPool pool) {
        return Base64.getDecoder().decode(pool.getSigningSecret());
    }

    private boolean isTokenRevocationEnabled(UserPoolClient client) {
        return client == null || client.getEnableTokenRevocation() == null
                || Boolean.TRUE.equals(client.getEnableTokenRevocation());
    }

    /**
     * The fields of a refresh token whose signature verifies: {@code [poolId, username, clientId,
     * issuedAt, familyId, authTime]}, {@code authTime} empty for a token minted before refresh tokens
     * kept it, and for an OAuth grant's token a seventh, its scopes separated by spaces. A token that a
     * rotation issued has an eighth, its ID, with the seventh null for a sign-in through the API. Only the
     * username can hold a pipe, so the fields after it are read from the end of the token.
     */
    String[] parseRefreshToken(String refreshToken) {
        try {
            byte[] decoded = Base64.getDecoder().decode(refreshToken);
            String raw = new String(decoded, StandardCharsets.UTF_8);
            int signatureAt = raw.lastIndexOf('|');
            String payload = raw.substring(0, signatureAt);
            String[] parts = payload.split("\\|", -1);
            int end = parts.length;
            boolean hasId = parts[end - 1].startsWith(REFRESH_TOKEN_ID_FIELD);
            if (hasId) {
                end--;
            }
            int scopesAt = end - 1;
            boolean hasScopes = end > 0 && parts[scopesAt].startsWith(REFRESH_TOKEN_SCOPE_FIELD);
            if (hasScopes) {
                end--;
            }
            boolean hasAuthTime = end > 0 && parts[end - 1].startsWith(REFRESH_TOKEN_AUTH_TIME_FIELD);
            if (hasAuthTime) {
                end--;
            }
            if (end < 5) {
                return null;
            }
            UserPool pool = poolStore.get(parts[0]).orElse(null);
            if (pool == null || pool.getSigningSecret() == null || pool.getSigningSecret().isBlank()) {
                return null;
            }
            byte[] expectedSignature = Base64.getDecoder().decode(hmacSha256(refreshTokenSecretBytes(pool), payload));
            byte[] actualSignature = Base64.getDecoder().decode(raw.substring(signatureAt + 1));
            if (!MessageDigest.isEqual(expectedSignature, actualSignature)) {
                return null;
            }
            int usernameEnd = end - 3;
            String[] fields = new String[hasId ? 8 : hasScopes ? 7 : 6];
            fields[0] = parts[0];
            fields[1] = String.join("|", Arrays.copyOfRange(parts, 1, usernameEnd));
            System.arraycopy(parts, usernameEnd, fields, 2, 3);
            fields[5] = hasAuthTime ? parts[end].substring(REFRESH_TOKEN_AUTH_TIME_FIELD.length()) : "";
            if (hasScopes) {
                fields[6] = Base64Url.decode(parts[scopesAt].substring(REFRESH_TOKEN_SCOPE_FIELD.length()));
            }
            if (hasId) {
                fields[7] = parts[parts.length - 1].substring(REFRESH_TOKEN_ID_FIELD.length());
            }
            return fields;
        } catch (Exception ignored) { }
        return null;
    }

    /** The scopes of the OAuth grant a parsed refresh token belongs to, or null for a sign-in through the API. */
    static List<String> refreshTokenScopes(String[] parts) {
        if (parts.length < 7 || parts[6] == null) {
            return null;
        }
        return parts[6].isEmpty() ? List.of() : List.of(parts[6].split(" "));
    }

    /** The ID the rotation that issued a parsed refresh token gave it, empty for the token of the sign-in itself. */
    private static String refreshTokenId(String[] parts) {
        return parts.length < 8 ? "" : parts[7];
    }

    /**
     * When the user signed in to get a parsed refresh token, in epoch seconds: every token refreshed
     * from it keeps that as its {@code auth_time}, since "Refreshing a token doesn't reset the
     * {@code auth_time} claim" on AWS. A token minted before refresh tokens kept it falls back to when
     * it was issued, {@code issuedAtMillis}.
     */
    static long refreshTokenAuthTime(String[] parts, long issuedAtMillis) {
        return parts[5].isEmpty() ? issuedAtMillis / 1000L : Long.parseLong(parts[5]);
    }

    record VerifiedAccessToken(String username, String poolId, String subject, String clientId) {}

    /** Verified JWT details for services that enforce Cognito user-pool authorizers. */
    public record VerifiedApiGatewayToken(String poolId, String tokenUse, Map<String, Object> claims) {}

    private record VerifiedJwt(String poolId, JsonNode claims) {}

    /**
     * Verifies an access or ID token using the persisted user-pool signing key. This deliberately
     * does not fetch keys over the network because the emulator owns the pool and its key pair.
     */
    public VerifiedApiGatewayToken verifyApiGatewayToken(String token) {
        try {
            VerifiedJwt verified = verifyJwtSignatureAndIssuer(token);
            JsonNode claims = verified.claims();
            String poolId = verified.poolId();
            String tokenUse = textClaim(claims, "token_use");
            long expiresAt = requiredNumericClaim(claims, "exp");
            String subject = textClaim(claims, "sub");
            if (!("access".equals(tokenUse) || "id".equals(tokenUse))
                    || subject == null || expiresAt <= System.currentTimeMillis() / 1000L) {
                throw new IllegalArgumentException("invalid token claims");
            }
            String clientId = "access".equals(tokenUse)
                    ? textClaim(claims, "client_id") : textClaim(claims, "aud");
            if (clientId == null || clientStore.get(clientId)
                    .filter(c -> poolId.equals(c.getUserPoolId())).isEmpty()) {
                throw new IllegalArgumentException("invalid client");
            }
            String jti = textClaim(claims, "jti");
            validateTokenNotRevoked(jti, poolId, tokenUse);
            String originJti = textClaim(claims, "origin_jti");
            if (originJti != null) {
                validateTokenNotRevoked(originJti, poolId, tokenUse);
            }
            String username = "access".equals(tokenUse)
                    ? textClaim(claims, "username") : textClaim(claims, "cognito:username");
            if (username != null) {
                validateUserNotGloballySignedOut(username, poolId, tokenUse,
                        requiredNumericClaim(claims, "iat"));
            }
            boolean clientCredentialsToken = "access".equals(tokenUse) && subject.equals(clientId);
            if (!clientCredentialsToken) {
                requireTokenUserExists(poolId, username, subject);
            }
            Map<String, Object> mapped = MAPPER.convertValue(claims, new TypeReference<Map<String, Object>>() {});
            return new VerifiedApiGatewayToken(poolId, tokenUse, Map.copyOf(mapped));
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debug("API Gateway Cognito token verification failed", e);
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
        }
    }

    /**
     * A deleted user's tokens keep a valid signature until they expire, so the authorizer also
     * requires the user to still be in the pool. Every user token names its user, since no pre
     * token generation trigger can remove the username claim, and matching {@code sub} keeps a user
     * re-created under the same name from inheriting the deleted user's tokens.
     */
    private void requireTokenUserExists(String poolId, String username, String subject) {
        CognitoUser user = username == null ? null : userStore.get(userKey(poolId, username)).orElse(null);
        if (user == null || !subject.equals(subjectOf(user))) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
        }
    }

    /**
     * A token of a user the pool deleted, once a user of the same name exists, names the deleted user's {@code sub}, not
     * the new user's. Nothing is refused while no user of the name exists.
     */
    private void requireSameUserAsToken(String poolId, String username, String subject) {
        userStore.get(userKey(poolId, username)).ifPresent(user -> {
            if (!subject.equals(user.getAttributes().getOrDefault("sub", user.getUsername()))) {
                throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
            }
        });
    }

    /**
     * Verifies the Cognito access-token contract before any self-service operation uses its claims.
     * The pool's persisted public key is the trust anchor; claims are never trusted before the
     * signature, issuer, client, token-use, and lifetime checks succeed.
     */
    VerifiedAccessToken verifyAccessToken(String token) {
        try {
            VerifiedJwt verified = verifyJwtSignatureAndIssuer(token);
            JsonNode claims = verified.claims();
            String poolId = verified.poolId();

            String verifiedPoolId = poolId;
            String username = textClaim(claims, "username");
            String subject = textClaim(claims, "sub");
            String jti = textClaim(claims, "jti");
            String clientId = textClaim(claims, "client_id");
            long issuedAt = requiredNumericClaim(claims, "iat");
            long expiresAt = requiredNumericClaim(claims, "exp");
            if (username == null || subject == null || jti == null || clientId == null
                    || !"access".equals(textClaim(claims, "token_use"))
                    || clientStore.get(clientId).filter(c -> verifiedPoolId.equals(c.getUserPoolId())).isEmpty()
                    || expiresAt <= System.currentTimeMillis() / 1000L) {
                throw new IllegalArgumentException("invalid access-token claims");
            }

            requireNotDisabled(verifiedPoolId, username);
            requireSameUserAsToken(verifiedPoolId, username, subject);
            requireNoPasswordReset(verifiedPoolId, username, CognitoErrors::passwordResetRequired);
            String originJti = textClaim(claims, "origin_jti");
            validateTokenNotRevoked(jti, poolId, "access");
            if (originJti != null) {
                validateTokenNotRevoked(originJti, poolId, "access");
            }
            validateUserNotGloballySignedOut(username, poolId, "access", issuedAt);
            return new VerifiedAccessToken(username, poolId, subject, clientId);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debug("Access token verification failed", e);
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_ACCESS_TOKEN, 400);
        }
    }

    /**
     * Runs {@code call} in the account that has the user pool which an identity pool names, by its ID and those of app
     * clients but without an account: the account it runs in already when that has the user pool, else another one.
     * AWS makes up all these IDs. Here tags let an account give its own user pool and app client the IDs of another
     * account's. So a user pool of another account counts only when it has one of the {@code clientIds} and Floci made
     * that ID up.
     */
    public <T> T inAccountOf(String userPoolId, Collection<String> clientIds, Supplier<T> call) {
        if (poolStore.get(userPoolId).isPresent()) {
            return call.get();
        }
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(poolStore, regionResolver.getDefaultAccountId(),
                        userPoolId::equals).stream()
                .filter(owned -> owned.value().getClientIdOverride() == null)
                .filter(owned -> clientIds.stream().anyMatch(clientId -> AccountAwareStorageBackend
                        .readInAccount(clientStore, owned.accountId(), clientId)
                        .filter(client -> userPoolId.equals(client.getUserPoolId())).isPresent()))
                .findFirst()
                .map(owned -> RequestScopes.callAs(owned.accountId(), call))
                .orElseGet(call);
    }

    /**
     * Whether pool {@code userPoolId} no longer stands behind the ID token {@code token}: the pool did not sign it,
     * or it names a user that is gone (a user re-created under the name has another {@code sub}), disabled, or
     * signed out globally since the token was issued, or the token was revoked. What an identity pool asks the user
     * pool when its provider entry turns on {@code ServerSideTokenCheck}, which AWS documents as making sure "that
     * the user has not been globally signed out or deleted".
     */
    public boolean identityTokenIsInactive(String userPoolId, String token) {
        try {
            VerifiedJwt verified = verifyJwtSignatureAndIssuer(token);
            JsonNode claims = verified.claims();
            String username = textClaim(claims, "cognito:username");
            String subject = textClaim(claims, "sub");
            if (!userPoolId.equals(verified.poolId()) || !"id".equals(textClaim(claims, "token_use"))
                    || username == null || subject == null) {
                return true;
            }
            validateTokenNotRevoked(textClaim(claims, "jti"), userPoolId, "id");
            String originJti = textClaim(claims, "origin_jti");
            if (originJti != null) {
                validateTokenNotRevoked(originJti, userPoolId, "id");
            }
            validateUserNotGloballySignedOut(username, userPoolId, "id", requiredNumericClaim(claims, "iat"));
            CognitoUser user = userStore.get(userKey(userPoolId, username)).orElse(null);
            return user == null || !user.isEnabled()
                    || !subject.equals(subjectOf(user));
        } catch (Exception e) {
            LOG.debug("ID token not live in its user pool", e);
            return true;
        }
    }

    /**
     * The id of the Floci pool that issued and signed this token, after the same alg, issuer, kid
     * and signature checks Cognito applies to its own tokens; empty when any of them fails.
     */
    public Optional<String> verifiedIssuingPoolId(String token) {
        try {
            return Optional.of(verifyJwtSignatureAndIssuer(token).poolId());
        } catch (Exception e) {
            LOG.debug("Token not verified as issued by a Floci pool", e);
            return Optional.empty();
        }
    }

    private VerifiedJwt verifyJwtSignatureAndIssuer(String token) throws Exception {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("missing token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || Arrays.stream(parts).anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("malformed JWT");
        }
        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        if (!"RS256".equals(JsonNodes.asText(header.path("alg")))
                || !"JWT".equalsIgnoreCase(JsonNodes.asText(header.path("typ")))) {
            throw new IllegalArgumentException("unsupported JWT algorithm");
        }
        String issuer = textClaim(claims, "iss");
        String poolId = issuer != null && issuer.startsWith(baseUrl + "/")
                ? issuer.substring((baseUrl + "/").length()) : null;
        UserPool pool = poolId == null ? null : poolStore.get(poolId).orElse(null);
        if (pool == null || !getIssuer(poolId).equals(issuer)
                || !getSigningKeyId(pool).equals(textClaim(header, "kid"))) {
            throw new IllegalArgumentException("invalid issuer or key");
        }
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(getSigningPublicKey(pool));
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        if (!verifier.verify(Base64.getUrlDecoder().decode(parts[2]))) {
            throw new IllegalArgumentException("invalid signature");
        }
        return new VerifiedJwt(poolId, claims);
    }

    private static String textClaim(JsonNode claims, String name) {
        JsonNode value = claims.path(name);
        return value.isString() && !JsonNodes.asText(value).isBlank() ? JsonNodes.asText(value) : null;
    }

    private static long requiredNumericClaim(JsonNode claims, String name) {
        JsonNode value = claims.path(name);
        if (!value.isIntegralNumber()) {
            throw new IllegalArgumentException("missing numeric claim");
        }
        return JsonNodes.asLong(value, 0L);
    }


    private void validateGroupName(String groupName) {
        if (groupName == null || groupName.isBlank()) {
            throw new AwsException("InvalidParameterException", "GroupName is required", 400);
        }
    }


    private String userKey(String poolId, String username) {
        return poolId + "::" + username;
    }

    private String groupKey(String poolId, String groupName) {
        return poolId + "::" + groupName;
    }

    private String resourceServerKey(String userPoolId, String identifier) {
        return userPoolId + "::" + identifier;
    }

    private String identityProviderKey(String userPoolId, String providerName) {
        return userPoolId + "::" + providerName;
    }

    private String escapeJson(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
    }

    private String generateSecretValue() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }

    private Map<String, String> mergeUserPoolTags(Map<String, String> existingTags, Map<String, String> tagsToAdd) {
        Map<String, String> merged = new HashMap<>(existingTags != null ? existingTags : Map.of());
        merged.putAll(tagsToAdd);
        return merged;
    }

    private Map<String, String> removeUserPoolTags(Map<String, String> existingTags, List<String> tagKeys) {
        Map<String, String> updated = new HashMap<>(existingTags != null ? existingTags : Map.of());
        tagKeys.forEach(updated::remove);
        return updated;
    }



    /**
     * The scopes in the space-separated {@code scope} claim of an already-verified access token
     * (call after {@link #verifyAccessToken}), empty when the claim is absent or blank. An access
     * token lacks the claim only when a PreTokenGeneration trigger removed it, or when an
     * authorization code was granted no scope because its client allows none, which AWS does not let
     * an OAuth client do. Such a token grants no scope.
     */
    Set<String> extractScopesFromToken(String token) {
        try {
            String[] parts = token.split("\\.", -1);
            JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            String scope = textClaim(claims, "scope");
            Set<String> scopes = new HashSet<>();
            if (scope == null) {
                return scopes;
            }
            for (String s : scope.split(" ")) {
                if (!s.isBlank()) scopes.add(s);
            }
            return scopes;
        } catch (Exception e) {
            LOG.debug("Could not read the scope claim of an access token", e);
            return Set.of();
        }
    }

    /**
     * AWS requires an access token carrying the given scope for some operations (every operation
     * authorized by the user's access token requires aws.cognito.signin.user.admin), and refuses a
     * token with no scope claim. Call after {@link #verifyAccessToken}, which already confirms the
     * token is a valid, unexpired access token; this only adds the scope check on top.
     */
    void requireScope(String accessToken, String requiredScope) {
        Set<String> scopes = extractScopesFromToken(accessToken);
        if (!scopes.contains(requiredScope)) {
            throw new AwsException("NotAuthorizedException", "Access Token does not have required scopes", 400);
        }
    }

    /**
     * Validate that a refresh token has not been revoked, including global user sign-out.
     * Called from CognitoAuthFlowHandler for the REFRESH_TOKEN_AUTH flow.
     */
    void validateRefreshTokenNotRevoked(String jti, String poolId, String username, long iat) {
        validateTokenNotRevoked(jti, poolId, "refresh");
        validateUserNotGloballySignedOut(username, poolId, "refresh", iat);
    }

    /**
     * Validate that a token has not been revoked.
     * @param jti The JWT ID to check
     * @param poolId The user pool ID
     * @param tokenType The type of token (access, id, refresh)
     * @throws AwsException if the token has been revoked
     */
    private void validateTokenNotRevoked(String jti, String poolId, String tokenType) {
        if (jti == null) {
            return; // Skip validation for tokens without jti (legacy tokens)
        }

        // The record's own end isn't read: RevokeToken once stored one a year ahead, which a refresh token can outlive.
        if (revokedTokenStore.get(revokedTokenKey(poolId, jti)).isPresent()) {
            // Token has been revoked
            String errorMessage = switch (tokenType) {
                case "access" -> "Access Token has been revoked";
                case "id" -> "ID Token has been revoked";
                case "refresh" -> "Refresh Token has been revoked";
                default -> "Token has been revoked";
            };
            throw new AwsException("NotAuthorizedException", errorMessage, 400);
        }
    }


    /**
     * Check if a user has been globally signed out (affects all their tokens).
     * This method should be called in addition to validateTokenNotRevoked.
     */
    private void validateUserNotGloballySignedOut(String username, String poolId, String tokenType, long iat) {
        String globalRevokeKey = revokedTokenKey(poolId, "global:" + username);
        Optional<RevokedTokenInfo> globalRevoked = revokedTokenStore.get(globalRevokeKey);

        if (globalRevoked.isPresent()) {
            RevokedTokenInfo globalInfo = globalRevoked.get();
            if (!globalInfo.isExpired()) {
                long revokedAtMs = globalInfo.getRevokedAt();
                boolean revoked = false;

                if (iat > 1000000000000L) {
                    // iat is in milliseconds (refresh token)
                    revoked = iat <= revokedAtMs;
                } else if (iat > 0) {
                    // iat is in seconds (access or id token)
                    // If iat_seconds * 1000 <= revokedAt_ms, then the token was issued at or before the revocation second
                    revoked = (iat * 1000L) <= revokedAtMs;
                }

                if (revoked) {
                    String errorMessage = switch (tokenType) {
                        case "access" -> "Access Token has been revoked";
                        case "id" -> "ID Token has been revoked";
                        case "refresh" -> "Refresh Token has been revoked";
                        default -> "Token has been revoked";
                    };
                    throw new AwsException("NotAuthorizedException", errorMessage, 400);
                }
            } else {
                revokedTokenStore.delete(globalRevokeKey);
            }
        }
    }

    /**
     * Revoke all tokens (refresh, access, ID) for a specific user.
     * This implements the core logic for AdminUserGlobalSignOut.
     */
    private void revokeAllUserTokens(String userPoolId, String username) {
        long nowMs = System.currentTimeMillis();

        // Note: In a real implementation, we would need to track all active tokens for a user.
        // Since Floci doesn't currently maintain a token registry, we implement a simpler
        // approach that marks the user as globally signed out with a future expiration.
        // This covers the most common use case where tokens are checked at validation time.

        // Create a revocation record for the user with a future expiration
        // This will catch any existing tokens when they're next validated
        String globalRevokeKey = revokedTokenKey(userPoolId, "global:" + username);
        // Never expires: a refresh token may live for years, and the revocation has to outlast it.
        long globalExpiration = Long.MAX_VALUE;

        RevokedTokenInfo globalRevocation = new RevokedTokenInfo(
            "global:" + username,
            "global",
            username,
            userPoolId,
            nowMs,
            globalExpiration
        );

        revokedTokenStore.put(globalRevokeKey, globalRevocation);

        LOG.debugv("Created global revocation record for user {0} in pool {1}", username, userPoolId);
    }

    /**
     * Generate a storage key for revoked token information.
     */
    private String revokedTokenKey(String poolId, String jti) {
        return "revoked:" + poolId + ":" + jti;
    }

    private boolean isVerifiableContactAttribute(String attributeName) {
        return "email".equals(attributeName) || "phone_number".equals(attributeName);
    }

    private void clearPendingAttributeVerification(String userPoolId, CognitoUser user,
                                                   String attributeName) {
        if (!isVerifiableContactAttribute(attributeName)) {
            return;
        }
        user.getPendingAttributes().remove(attributeName);
        if (verificationCodeService != null) {
            verificationCodeService.invalidatePrevious(
                    userPoolId, user.getUsername(), verificationPurpose(attributeName));
        }
    }

    private VerificationCode.Purpose verificationPurpose(String attributeName) {
        return "email".equals(attributeName)
                ? VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION
                : VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION;
    }

    private String deliveryMedium(String attributeName) {
        return "email".equals(attributeName) ? "EMAIL" : "SMS";
    }

    private String maskAttributeDestination(String attributeName, String destination) {
        return "email".equals(attributeName)
                ? maskEmail(destination)
                : maskPhoneNumber(destination);
    }

    private String attributeVerificationDestination(CognitoUser user, String attributeName) {
        String pending = blankToNull(user.getPendingAttributes().get(attributeName));
        return pending != null ? pending : blankToNull(user.getAttributes().get(attributeName));
    }

    private boolean requiresVerificationBeforeUpdate(UserPool pool, String attributeName) {
        Object configured = pool.getUserAttributeUpdateSettings()
                .get("AttributesRequireVerificationBeforeUpdate");
        return configured instanceof List<?> attributes && attributes.contains(attributeName);
    }

    /**
     * Hands {@code code} to the pool's CustomEmailSender when it takes the code, and otherwise adds
     * the message that sends it to {@code messages}, for {@link #sendAttributeCodeMessages}.
     */
    private void dispatchAttributeVerificationCode(UserPool pool, String clientId, CognitoUser user,
                                                    String attributeName, String destination,
                                                    VerificationCode.Purpose purpose,
                                                    VerificationCodeService.IssuedCode issued,
                                                    String customEmailSenderSource,
                                                    Map<String, String> clientMetadata,
                                                    List<AttributeCodeMessage> messages) {
        CognitoUser deliveryUser = MAPPER.convertValue(user, CognitoUser.class);
        deliveryUser.getAttributes().put(attributeName, destination);
        if (!sendThroughCustomEmailSender(pool, clientId, deliveryUser, deliveryMedium(attributeName),
                customEmailSenderSource, purpose, issued.code(), clientMetadata)) {
            messages.add(new AttributeCodeMessage(deliveryUser, purpose, issued, deliveryMedium(attributeName)));
        }
    }

    /** An attribute's code, to send as Cognito's own message to the address on {@code deliveryUser}. */
    private record AttributeCodeMessage(CognitoUser deliveryUser, VerificationCode.Purpose purpose,
                                        VerificationCodeService.IssuedCode issued,
                                        String deliveryMedium) {
    }

    /** What the messages of a request's attribute codes are sent with, read under the user lock. */
    private record AttributeCodeSending(UserPool pool, UserPoolClient client, CognitoUser user) {
    }

    /**
     * Reads, while the user lock is held, what the codes' messages go out with once it is released:
     * the pool, the client, and a copy of the user as stored, which another request may change under
     * its own lock in the meantime.
     */
    private AttributeCodeSending attributeCodeSending(String poolId, String username, UserPoolClient client) {
        return new AttributeCodeSending(describeUserPool(poolId), client,
                MAPPER.convertValue(adminGetUser(poolId, username), CognitoUser.class));
    }

    /**
     * Sends each code as Cognito's message, which the CustomMessage trigger shapes. It runs once the
     * user lock is released, since the trigger's function may call the pool back for this user, and
     * hands the trigger the user as stored, which keeps an email that must be verified before it
     * changes (measured, eu-west-1, 2026-10-21 and 2026-10-22). A code that cannot be sent is
     * withdrawn, so a new one can be asked for at once, as Cognito hands one out (measured); the
     * others are still sent, and the request then fails.
     */
    private void sendAttributeCodeMessages(AttributeCodeSending sending, String triggerSource,
                                           Map<String, String> clientMetadata, List<AttributeCodeMessage> messages) {
        RuntimeException failure = null;
        for (AttributeCodeMessage message : messages) {
            try {
                Map<String, Object> customMessage = authFlowHandler.fireCustomMessage(
                        sending.pool(), sending.client(), sending.user(), triggerSource, clientMetadata);
                messageDispatcher.dispatch(sending.pool(), message.deliveryUser(), message.purpose(),
                        message.issued().code(),
                        List.of(message.deliveryMedium()), customMessage);
            } catch (RuntimeException e) {
                LOG.warnv("Cannot send a {0} code for pool {1}: {2}",
                        message.purpose(), sending.pool().getId(), e.getMessage());
                verificationCodeService.invalidateIfCurrent(
                        sending.pool().getId(), sending.user().getUsername(), message.purpose(), message.issued());
                if (failure == null) {
                    failure = e;
                }
            }
        }
        if (failure != null) {
            throw failure instanceof AwsException aws ? aws : codeDeliveryFailure();
        }
    }

    private static AwsException codeDeliveryFailure() {
        return new AwsException("CodeDeliveryFailureException", "Failed to deliver verification code", 400);
    }

    /**
     * Hands {@code code} to the pool's CustomEmailSender function when the pool has one and the
     * code goes by email, in place of the message Cognito would send and of the CustomMessage
     * trigger that would shape it. Returns whether it did. The code is encrypted under the pool's
     * {@code KMSKeyID}; a key that cannot encrypt, or a function that cannot be invoked, fails the
     * delivery and withdraws the code, issued for {@code purpose}, so it can be asked for again at
     * once, as on Cognito (measured).
     */
    private boolean sendThroughCustomEmailSender(UserPool pool, String clientId, CognitoUser user,
                                                 String deliveryMedium, String triggerSource,
                                                 VerificationCode.Purpose purpose, String code,
                                                 Map<String, String> clientMetadata) {
        if (!"EMAIL".equals(deliveryMedium) || !authFlowHandler.hasCustomEmailSender(pool)) {
            return false;
        }
        if (customSenderCodeEncryptor == null) {
            throw new IllegalStateException("custom sender encryption is not configured");
        }
        String encryptedCode;
        try {
            encryptedCode = customSenderCodeEncryptor.encrypt((String) pool.getLambdaConfig().get("KMSKeyID"),
                    pool.getId(), code, regionResolver.regionOf(pool.getArn()));
        } catch (AwsException e) {
            // Measured (eu-west-1, 2026-10-16): a disabled key and one pending deletion fail the
            // request, sign-in included, with these CodeDeliveryFailureExceptions.
            LOG.warnv("Cannot encrypt a {0} code for pool {1}: {2}", triggerSource, pool.getId(), e.getMessage());
            throw undelivered(pool, user, purpose, "CodeDeliveryFailureException",
                    "DisabledException".equals(e.getErrorCode())
                            ? "Caller needs to enable the configured KMS Key"
                            : "Unable to encrypt CustomEmailSender/CustomSMSSender code using the configured KMS Key");
        }
        try {
            authFlowHandler.fireCustomEmailSender(pool, clientId, user, triggerSource, encryptedCode, clientMetadata);
        } catch (AwsException e) {
            // Measured: a function that is gone, or that Cognito may not invoke, answers this.
            LOG.warnv("Cannot invoke the CustomEmailSender of pool {0}: {1}", pool.getId(), e.getMessage());
            throw undelivered(pool, user, purpose, "UnexpectedLambdaException",
                    "CustomEmailSender invocation failed due to error AccessDeniedException.");
        }
        return true;
    }

    private CustomEmailSenderException undelivered(UserPool pool, CognitoUser user, VerificationCode.Purpose purpose,
                                                   String errorCode, String message) {
        verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(), purpose);
        return new CustomEmailSenderException(errorCode, message);
    }

    /**
     * The CustomEmailSender could not take a code: the request fails with this, and unlike a failed
     * SES or SNS delivery a sign-up is kept (measured), since only the code was not delivered.
     */
    private static final class CustomEmailSenderException extends AwsException {
        CustomEmailSenderException(String errorCode, String message) {
            super(errorCode, message, 400);
        }
    }

    private void ensureAliasAvailable(UserPool pool, CognitoUser currentUser,
                                      String attributeName, String value) {
        if (isAliasTaken(pool, currentUser, attributeName, value)) {
            throw new AwsException("AliasExistsException",
                    "An account with the given " + attributeName + " already exists", 400);
        }
    }

    private boolean isAliasTaken(UserPool pool, CognitoUser currentUser, String attributeName, String value) {
        boolean aliasAttribute = pool.getAliasAttributes().contains(attributeName);
        boolean usernameAttribute = pool.getUsernameAttributes().contains(attributeName);
        if (!aliasAttribute && !usernameAttribute) {
            return false;
        }

        String prefix = pool.getId() + "::";
        return userStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(candidate -> !candidate.getUsername().equals(currentUser.getUsername()))
                .filter(candidate -> matchesSignInAttribute(pool, attributeName, value,
                        candidate.getAttributes().get(attributeName)))
                .anyMatch(candidate -> !aliasAttribute
                        || isActiveAliasAttribute(candidate, attributeName));
    }

    private void ensureVerificationWiring() {
        if (verificationCodeService == null || messageDispatcher == null) {
            throw new IllegalStateException("Verification services are not configured");
        }
    }

    private DeliveryTarget resolvePasswordResetDeliveryTarget(UserPool pool, CognitoUser user) {
        return passwordResetDeliveryTarget(pool, user).orElseThrow(() -> new AwsException("InvalidParameterException",
                "Cannot reset password for the user as there is no registered/verified email or phone_number", 400));
    }

    private Optional<DeliveryTarget> passwordResetDeliveryTarget(UserPool pool, CognitoUser user) {
        Map<String, String> attributes = user.getAttributes();
        boolean verifiedEmail =
                Boolean.parseBoolean(attributes.getOrDefault("email_verified", "false"));
        boolean verifiedPhone =
                Boolean.parseBoolean(attributes.getOrDefault("phone_number_verified", "false"));
        String email = blankToNull(attributes.get("email"));
        String phoneNumber = blankToNull(attributes.get("phone_number"));

        for (String mechanism : accountRecoveryMechanisms(pool)) {
            if ("verified_email".equals(mechanism) && verifiedEmail && email != null) {
                return Optional.of(new DeliveryTarget("email", "EMAIL", maskEmail(email)));
            }
            if ("verified_phone_number".equals(mechanism) && verifiedPhone && phoneNumber != null) {
                return Optional.of(new DeliveryTarget("phone_number", "SMS", maskPhoneNumber(phoneNumber)));
            }
        }

        if (verifiedEmail && email != null) {
            return Optional.of(new DeliveryTarget("email", "EMAIL", maskEmail(email)));
        }
        if (verifiedPhone && phoneNumber != null) {
            return Optional.of(new DeliveryTarget("phone_number", "SMS", maskPhoneNumber(phoneNumber)));
        }
        return Optional.empty();
    }

    private static AwsException expiredCode() {
        return new AwsException("ExpiredCodeException", "Invalid code provided, please request a code again.", 400);
    }

    private static AwsException codeMismatch() {
        return new AwsException("CodeMismatchException",
                "Invalid verification code provided, please try again.", 400);
    }

    private boolean isSignUpConfirmationEnabled(UserPool pool) {
        return pool.getAutoVerifiedAttributes() != null
                && !pool.getAutoVerifiedAttributes().isEmpty();
    }

    private DeliveryTarget resolveSignUpDeliveryTarget(UserPool pool, CognitoUser user) {
        Map<String, String> attributes = user.getAttributes();
        List<String> autoVerifiedAttributes =
                pool.getAutoVerifiedAttributes() != null ? pool.getAutoVerifiedAttributes()
                        : List.of();

        String phoneNumber = blankToNull(attributes.get("phone_number"));
        if (autoVerifiedAttributes.contains("phone_number") && phoneNumber != null) {
            return new DeliveryTarget("phone_number", "SMS", maskPhoneNumber(phoneNumber));
        }

        String email = blankToNull(attributes.get("email"));
        if (autoVerifiedAttributes.contains("email") && email != null) {
            return new DeliveryTarget("email", "EMAIL", maskEmail(email));
        }

        return null;
    }

    /** Takes a sign-up back whose code was not sent, and gives the aliases it took back with it. */
    private void rollbackSignUp(UserPool pool, CognitoUser user, List<MovedAlias> moved) {
        synchronized (aliasLocks.lockFor(pool.getId())) {
            rollbackSignUpConfirmationArtifacts(user);
            restoreAliases(pool, moved);
        }
    }

    private void rollbackSignUpConfirmationArtifacts(CognitoUser expectedUser) {
        String poolId = expectedUser.getUserPoolId();
        String username = expectedUser.getUsername();
        synchronized (userLock(poolId, username)) {
            CognitoUser current = userStore.get(userKey(poolId, username)).orElse(null);
            // Admin callbacks can edit sub, so only the stored instance identifies this signup.
            if (current != null && current != expectedUser) {
                return;
            }
            if (current != null) {
                deleteUserRecordAndGroups(poolId, current);
            } else if (verificationCodeService != null) {
                verificationCodeService.invalidatePrevious(poolId, username,
                        VerificationCode.Purpose.SIGNUP_CONFIRMATION);
            }
        }
    }

    private AwsException mapVerificationCodeException(VerificationCodeException e) {
        return switch (e.getKind()) {
            case MISMATCH, SPENT -> codeMismatch();
            case EXPIRED, NOT_FOUND -> expiredCode();
            case RATE_LIMIT -> new AwsException("LimitExceededException",
                    "Attempt limit exceeded, please try again later", 400);
        };
    }

    /** Whether the sign-in verification-code path (EMAIL_OTP/SMS_OTP under USER_AUTH) is wired up. */
    boolean verificationServicesConfigured() {
        return verificationCodeService != null && messageDispatcher != null;
    }

    /**
     * Issues and delivers a one-time code for a USER_AUTH EMAIL_OTP/SMS_OTP challenge, mirroring
     * the SignUp/ForgotPassword code-delivery path. Returns the masked CODE_DELIVERY challenge
     * parameters for the InitiateAuth/RespondToAuthChallenge response.
     */
    Map<String, String> issueSignInOtp(UserPool pool, UserPoolClient client, CognitoUser user,
            VerificationCode.Purpose purpose, String attributeName, String deliveryMedium,
            Map<String, Object> customMessageResponse) {
        ensureVerificationWiring();
        String destination = user.getAttributes().get(attributeName);
        String code;
        try {
            code = verificationCodeService.issue(pool.getId(), user.getUsername(), purpose, SIGN_IN_CODE_VALIDITY);
            verificationCodeService.bindDestination(pool.getId(), user.getUsername(), purpose, destination);
            verificationCodeService.bindSubject(pool.getId(), user.getUsername(), purpose, subjectOf(user));
            if (!sendThroughCustomEmailSender(pool, client.getClientId(), user, deliveryMedium,
                    "CustomEmailSender_Authentication", purpose, code, null)) {
                messageDispatcher.dispatch(pool, user, purpose, code, List.of(deliveryMedium), customMessageResponse);
            }
        } catch (VerificationCodeException e) {
            throw mapVerificationCodeException(e);
        } catch (CustomEmailSenderException e) {
            // Measured: InitiateAuth answers the sender's own error, not InternalErrorException.
            throw e;
        } catch (CognitoSmsRole.RefusedException e) {
            verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(), purpose);
            throw e;
        } catch (RuntimeException e) {
            // The code was already issued and stored before dispatch failed; invalidate it so
            // the rate limiter doesn't block an immediate retry for a code the user never
            // received, matching how signUp's rollback treats the same failure shape.
            verificationCodeService.invalidatePrevious(pool.getId(), user.getUsername(), purpose);
            LOG.warnv(e, "Failed to deliver a USER_AUTH {0} code for pool {1}: {2}",
                    purpose, pool.getId(), e.getMessage());
            // Unlike SignUp/ResendConfirmationCode/ForgotPassword, none of InitiateAuth,
            // AdminInitiateAuth, RespondToAuthChallenge or AdminRespondToAuthChallenge declare
            // CodeDeliveryFailureException; all four declare InternalErrorException instead.
            throw new AwsException("InternalErrorException", "Failed to deliver the message.", 500);
        }
        return codeDelivery(new DeliveryTarget(attributeName, deliveryMedium,
                "email".equals(attributeName) ? maskEmail(destination) : maskPhoneNumber(destination)));
    }

    private static Map<String, String> codeDelivery(DeliveryTarget target) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("CODE_DELIVERY_DELIVERY_MEDIUM", target.deliveryMedium());
        details.put("CODE_DELIVERY_DESTINATION", target.destination());
        return details;
    }

    /** Where a sign-in code of an unknown user would have gone: the parameters {@link #issueSignInOtp} answers with. */
    Map<String, String> simulatedSignInOtpDelivery(UserPool pool, String username, VerificationCode.Purpose purpose) {
        return codeDelivery(simulatedDeliveryTarget(pool, username, purpose == VerificationCode.Purpose.SMS_OTP));
    }

    /** Refuses the next sign-in code of an unknown user as soon after this one as {@link #issueSignInOtp} would. */
    void holdSimulatedSignInOtp(UserPool pool, String username, VerificationCode.Purpose purpose) {
        holdSimulatedCode(pool, username, purpose, SIGN_IN_CODE_VALIDITY);
    }

    /** What {@link #consumeSignInOtp} answers a wrong code, for an unknown user, who has no right one. */
    AwsException simulatedSignInOtpRefusal(UserPool pool, String username, VerificationCode.Purpose purpose,
                                           String code) {
        try {
            unknownUsersCodes.consume(pool.getId(), signInKey(pool, username), purpose, code);
            return codeMismatch();
        } catch (VerificationCodeException e) {
            return signInOtpRefusal(e);
        }
    }

    /**
     * Consumes a USER_AUTH EMAIL_OTP/SMS_OTP or message MFA code, translating a wrong/expired code to the
     * AWS shape, and returns the address or number the code was sent to.
     */
    String consumeSignInOtp(String userPoolId, String username, VerificationCode.Purpose purpose, String code) {
        ensureVerificationWiring();
        // A code issued to a deleted user of the same name is withdrawn, and answered as a wrong code.
        Optional<VerificationCode> held = verificationCodeService.peek(userPoolId, username, purpose);
        if (held.isPresent() && issuedToAnotherUser(userPoolId, username, held.get().getSubject(),
                held.get().getIssuedAt())) {
            verificationCodeService.invalidatePrevious(userPoolId, username, purpose);
            throw codeMismatch();
        }
        try {
            return verificationCodeService.consume(userPoolId, username, purpose, code);
        } catch (VerificationCodeException e) {
            throw signInOtpRefusal(e);
        }
    }

    private AwsException signInOtpRefusal(VerificationCodeException e) {
        return e.getKind() == VerificationCodeException.Kind.NOT_FOUND
                ? codeMismatch() : mapVerificationCodeException(e);
    }

    private boolean matchesAliasOrUsernameAttribute(UserPool pool, CognitoUser user,
            String username) {
        if ((!usesAliasUsernames(pool)
                && signInKey(pool, username).equals(signInKey(pool, user.getUsername())))
                || username.equals(user.getAttributes().get("sub"))) {
            return true;
        }

        for (String attribute : pool.getAliasAttributes()) {
            if (matchesSignInAttribute(pool, attribute, username, user.getAttributes().get(attribute))
                    && isActiveAliasAttribute(user, attribute)) {
                return true;
            }
        }

        for (String attribute : pool.getUsernameAttributes()) {
            if (matchesSignInAttribute(pool, attribute, username, user.getAttributes().get(attribute))) {
                return true;
            }
        }

        return false;
    }

    private boolean isActiveAliasAttribute(CognitoUser user, String attribute) {
        return !VERIFIED_ALIASES.contains(attribute) || isVerified(user.getAttributes(), attribute);
    }

    private static boolean isVerified(Map<String, String> attributes, String attribute) {
        return Boolean.parseBoolean(attributes.get(attribute + "_verified"));
    }

    /**
     * True when the pool is configured with {@code UsernameAttributes} (email and/or
     * phone_number). Such pools mint an immutable, opaque username (a UUID equal to
     * {@code sub}) and treat the caller-supplied email/phone as a mutable sign-in alias.
     * Classic pools (no {@code UsernameAttributes}) keep the caller-supplied username verbatim.
     */
    private boolean usesAliasUsernames(UserPool pool) {
        List<String> attributes = pool.getUsernameAttributes();
        return attributes != null && !attributes.isEmpty();
    }

    /**
     * A pool with email addresses or phone numbers as aliases takes none for a username: it would answer to the
     * address or number by which another user signs in. "If you select email address as an alias, Amazon Cognito
     * doesn't accept a username that matches a valid email address format", and the same for a phone number.
     */
    private static void requireNoAliasFormat(UserPool pool, String username) {
        if (username == null) {
            return;
        }
        if (pool.getAliasAttributes().contains("email") && isEmailAddress(username)) {
            throw new AwsException("InvalidParameterException",
                    "Username cannot be of email format, since user pool is configured for email alias.", 400);
        }
        if (pool.getAliasAttributes().contains("phone_number") && PHONE_USERNAME_PATTERN.matcher(username).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Username cannot be of phone number format, since user pool is configured for phone number alias.",
                    400);
        }
    }

    /** A preferred username that is an alias follows the username's rules; one that is not is any text. */
    private static void requireNoAliasFormatPreferred(UserPool pool, Map<String, String> attributes) {
        if (pool.getAliasAttributes().contains("preferred_username")) {
            requireNoAliasFormat(pool, attributes.get("preferred_username"));
        }
    }

    /**
     * Resolves which alias attribute ("email"/"phone_number") a supplied sign-in value maps
     * to for an alias-configured pool, mirroring AWS's format validation. Throws
     * {@code InvalidParameterException} when the value matches none of the pool's
     * {@code UsernameAttributes}.
     */
    private String aliasAttributeForValue(UserPool pool, String value) {
        List<String> usernameAttributes = pool.getUsernameAttributes();
        boolean allowsEmail = usernameAttributes.contains("email");
        boolean allowsPhone = usernameAttributes.contains("phone_number");
        if (value != null) {
            if (allowsEmail && value.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
                return "email";
            }
            if (allowsPhone && PHONE_USERNAME_PATTERN.matcher(value).matches()) {
                return "phone_number";
            }
        }
        String expected;
        if (allowsEmail && allowsPhone) {
            expected = "Username should be either an email or a phone number.";
        } else if (allowsPhone) {
            expected = "Username should be a phone number.";
        } else {
            expected = "Username should be an email.";
        }
        throw new AwsException("InvalidParameterException", expected, 400);
    }

    private boolean isCaseInsensitive(UserPool pool) {
        return pool.getUsernameConfiguration() != null
                && Boolean.FALSE.equals(pool.getUsernameConfiguration().get("CaseSensitive"));
    }

    String signInKey(UserPool pool, String value) {
        return value != null && isCaseInsensitive(pool) ? value.toLowerCase(Locale.ROOT) : value;
    }

    private boolean matchesSignInAttribute(UserPool pool, String attribute, String supplied, String stored) {
        return switch (attribute) {
            case "email", "preferred_username" -> signInKey(pool, supplied).equals(signInKey(pool, stored));
            default -> supplied.equals(stored);
        };
    }

    private CognitoUser findUserByUsername(UserPool pool, String username) {
        CognitoUser exact = userStore.get(userKey(pool.getId(), username)).orElse(null);
        if (exact != null || usesAliasUsernames(pool) || !isCaseInsensitive(pool)) {
            return exact;
        }
        String prefix = pool.getId() + "::";
        String key = signInKey(pool, username);
        return userStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(user -> key.equals(signInKey(pool, user.getUsername())))
                .findFirst().orElse(null);
    }

    /** Finds the single user in a pool whose {@code aliasAttr} equals {@code aliasValue}, or null. */
    private CognitoUser findUserByAlias(String poolId, String aliasAttr, String aliasValue) {
        UserPool pool = describeUserPool(poolId);
        String prefix = poolId + "::";
        return userStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(u -> matchesSignInAttribute(pool, aliasAttr, aliasValue, u.getAttributes().get(aliasAttr)))
                .findFirst()
                .orElse(null);
    }

    /**
     * Whether {@code attribute} ({@code email} or {@code phone_number}) is <em>not</em> the pool's primary
     * self-service account-recovery destination, i.e. not the highest-priority mechanism of its
     * AccountRecoverySetting. A pool with no AccountRecoverySetting has no primary destination here.
     * AWS does not assign the primary destination as an email or SMS MFA factor, since a recovery code sent
     * there would bypass the factor.
     */
    boolean isNotPrimaryRecoveryAttribute(UserPool pool, String attribute) {
        List<String> mechanisms = accountRecoveryMechanisms(pool);
        if (mechanisms.isEmpty()) {
            return true;
        }
        String primary = mechanisms.get(0);
        return (!"email".equals(attribute) || !"verified_email".equals(primary))
                && (!"phone_number".equals(attribute) || !"verified_phone_number".equals(primary));
    }

    boolean allowsPasswordRecovery(UserPool pool) {
        return !accountRecoveryMechanisms(pool).contains("admin_only");
    }

    private List<String> accountRecoveryMechanisms(UserPool pool) {
        Map<String, Object> setting = pool.getAccountRecoverySetting();
        if (setting == null) {
            return List.of();
        }
        Object mechanisms = setting.get("RecoveryMechanisms");
        if (!(mechanisms instanceof List<?> recoveryMechanisms)) {
            return List.of();
        }
        return recoveryMechanisms.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .sorted(Comparator.comparingInt(this::recoveryPriority))
                .map(m -> String.valueOf(m.get("Name")))
                .toList();
    }

    private int recoveryPriority(Map<?, ?> mechanism) {
        Object priority = mechanism.get("Priority");
        if (priority instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(priority));
        } catch (Exception ignored) {
            return Integer.MAX_VALUE;
        }
    }

    private String maskEmail(String email) {
        int at = email.indexOf('@');
        if (at <= 0 || at == email.length() - 1) {
            return "****";
        }
        return email.charAt(0) + "***@" + email.charAt(at + 1) + "***";
    }

    private String maskPhoneNumber(String phoneNumber) {
        if (phoneNumber.length() <= 4) {
            return "*".repeat(phoneNumber.length());
        }
        if (phoneNumber.charAt(0) == '+') {
            return "+" + "*".repeat(Math.max(0, phoneNumber.length() - 5))
                    + phoneNumber.substring(phoneNumber.length() - 4);
        }
        return "*".repeat(phoneNumber.length() - 4)
                + phoneNumber.substring(phoneNumber.length() - 4);
    }

    private static String trimTrailingSlash(String value) {
        if (value.endsWith("/")) {
            return value.substring(0, value.length() - 1);
        }
        return value;
    }
    /**
     * One factor's settings from an MFA preference request ({@code SMSMfaSettings},
     * {@code EmailMfaSettings}, {@code SoftwareTokenMfaSettings}). A null member leaves the stored value alone.
     */
    public record MfaSettingsUpdate(Boolean enabled, Boolean preferredMfa) {
        public static final MfaSettingsUpdate NONE = new MfaSettingsUpdate(null, null);

        boolean isEmpty() {
            return enabled == null && preferredMfa == null;
        }
    }

    public void adminSetUserMFAPreference(String userPoolId, String username,
                                          MfaSettingsUpdate email, MfaSettingsUpdate softwareToken) {
        adminSetUserMFAPreference(userPoolId, username, email, softwareToken, null);
    }

    /** @param webAuthnMfaEnabled {@code WebAuthnMfaSettings.Enabled}, or null to leave passkey MFA as it is */
    public void adminSetUserMFAPreference(String userPoolId, String username, MfaSettingsUpdate email,
                                          MfaSettingsUpdate softwareToken, Boolean webAuthnMfaEnabled) {
        adminSetUserMFAPreference(userPoolId, username, MfaSettingsUpdate.NONE, email, softwareToken,
                webAuthnMfaEnabled);
    }

    /** @param webAuthnMfaEnabled {@code WebAuthnMfaSettings.Enabled}, or null to leave passkey MFA as it is */
    public void adminSetUserMFAPreference(String userPoolId, String username, MfaSettingsUpdate sms,
                                          MfaSettingsUpdate email, MfaSettingsUpdate softwareToken,
                                          Boolean webAuthnMfaEnabled) {
        CognitoUser resolvedUser = adminGetUser(userPoolId, username);
        synchronized (userLock(userPoolId, resolvedUser.getUsername())) {
            updateMfaPreferenceUnderUserLock(userPoolId, resolvedUser.getUsername(), sms, email, softwareToken,
                    webAuthnMfaEnabled);
        }
    }

    public void setUserMFAPreference(String accessToken, MfaSettingsUpdate email, MfaSettingsUpdate softwareToken) {
        setUserMFAPreference(accessToken, email, softwareToken, null);
    }

    /** @param webAuthnMfaEnabled {@code WebAuthnMfaSettings.Enabled}, or null to leave passkey MFA as it is */
    public void setUserMFAPreference(String accessToken, MfaSettingsUpdate email, MfaSettingsUpdate softwareToken,
                                     Boolean webAuthnMfaEnabled) {
        setUserMFAPreference(accessToken, MfaSettingsUpdate.NONE, email, softwareToken, webAuthnMfaEnabled);
    }

    /** @param webAuthnMfaEnabled {@code WebAuthnMfaSettings.Enabled}, or null to leave passkey MFA as it is */
    public void setUserMFAPreference(String accessToken, MfaSettingsUpdate sms, MfaSettingsUpdate email,
                                     MfaSettingsUpdate softwareToken, Boolean webAuthnMfaEnabled) {
        VerifiedAccessToken token = verifyAccessToken(accessToken);
        requireScope(accessToken, USER_ADMIN_SCOPE);
        synchronized (userLock(token.poolId(), token.username())) {
            updateMfaPreferenceUnderUserLock(token.poolId(), token.username(), sms, email, softwareToken,
                    webAuthnMfaEnabled);
        }
    }

    private void updateMfaPreferenceUnderUserLock(String poolId, String username, MfaSettingsUpdate sms,
                                                  MfaSettingsUpdate email, MfaSettingsUpdate softwareToken,
                                                  Boolean webAuthnMfaEnabled) {
        CognitoUser user = adminGetUser(poolId, username);
        requirePasskeyMfaAvailable(describeUserPool(poolId), webAuthnMfaEnabled);
        long preferredCount = List.of(sms, email, softwareToken).stream()
                .filter(update -> Boolean.TRUE.equals(update.preferredMfa())).count();
        if (preferredCount > 1) {
            throw CognitoErrors.twoPreferredMfaTypes();
        }
        SmsMfaSettings smsSettings = user.getSmsMfaSettings();
        EmailMfaSettings emailSettings = user.getEmailMfaSettings();
        SoftwareTokenMfaSettings tokenSettings = user.getSoftwareTokenMfaSettings();
        FactorState smsState = resolveMfaSettings(sms, smsSettings == null
                ? FactorState.OFF : new FactorState(smsSettings.isEnabled(), smsSettings.isPreferredMfa()));
        FactorState emailState = resolveMfaSettings(email, emailSettings == null
                ? FactorState.OFF : new FactorState(emailSettings.isEnabled(), emailSettings.isPreferredMfa()));
        FactorState tokenState = resolveMfaSettings(softwareToken, tokenSettings == null
                ? FactorState.OFF : new FactorState(tokenSettings.isEnabled(), tokenSettings.isPreferredMfa()));
        // AWS refuses to turn on a factor it has nowhere to deliver: an SMS code without a phone number,
        // an email code without an email address, TOTP without a verified authenticator.
        if (Boolean.TRUE.equals(sms.enabled()) && user.getAttributes().get("phone_number") == null) {
            throw new AwsException("InvalidParameterException",
                    "User does not have delivery config set to turn on SMS_MFA", 400);
        }
        if (Boolean.TRUE.equals(email.enabled()) && user.getAttributes().get("email") == null) {
            throw new AwsException("InvalidParameterException",
                    "User does not have delivery config set to turn on EMAIL_OTP", 400);
        }
        if (Boolean.TRUE.equals(softwareToken.enabled()) && user.getSoftwareTokenMfaSecret() == null) {
            throw new AwsException("InvalidParameterException",
                    "User does not have delivery config set to turn on SOFTWARE_TOKEN_MFA", 400);
        }
        // Only one factor is preferred, so preferring one drops the preference of the others.
        if (Boolean.TRUE.equals(sms.preferredMfa())) {
            emailState = new FactorState(emailState.enabled(), false);
            tokenState = new FactorState(tokenState.enabled(), false);
        } else if (Boolean.TRUE.equals(email.preferredMfa())) {
            smsState = new FactorState(smsState.enabled(), false);
            tokenState = new FactorState(tokenState.enabled(), false);
        } else if (Boolean.TRUE.equals(softwareToken.preferredMfa())) {
            smsState = new FactorState(smsState.enabled(), false);
            emailState = new FactorState(emailState.enabled(), false);
        }
        if (!sms.isEmpty() || smsSettings != null) {
            SmsMfaSettings settings = smsSettings != null ? smsSettings : new SmsMfaSettings();
            settings.setEnabled(smsState.enabled());
            settings.setPreferredMfa(smsState.preferred());
            user.setSmsMfaSettings(settings);
        }
        if (!email.isEmpty() || emailSettings != null) {
            EmailMfaSettings settings = emailSettings != null ? emailSettings : new EmailMfaSettings();
            settings.setEnabled(emailState.enabled());
            settings.setPreferredMfa(emailState.preferred());
            user.setEmailMfaSettings(settings);
        }
        if (!softwareToken.isEmpty() || tokenSettings != null) {
            SoftwareTokenMfaSettings settings = tokenSettings != null ? tokenSettings : new SoftwareTokenMfaSettings();
            settings.setEnabled(tokenState.enabled());
            settings.setPreferredMfa(tokenState.preferred());
            user.setSoftwareTokenMfaSettings(settings);
        }
        if (webAuthnMfaEnabled != null) {
            user.setWebAuthnMfaEnabled(webAuthnMfaEnabled);
        }
        user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
        userStore.put(userKey(poolId, user.getUsername()), user);
    }

    private record FactorState(boolean enabled, boolean preferred) {
        static final FactorState OFF = new FactorState(false, false);
    }

    /**
     * A user can turn passkey MFA on only where the pool's {@code WebAuthnConfiguration} lets a passkey
     * stand in for MFA ({@code FactorConfiguration} {@code MULTI_FACTOR_WITH_USER_VERIFICATION}) and the
     * pool is in the Essentials tier or higher, as the SetUserMFAPreference reference requires. Turning
     * it off is always accepted.
     */
    private static void requirePasskeyMfaAvailable(UserPool pool, Boolean webAuthnMfaEnabled) {
        if (!Boolean.TRUE.equals(webAuthnMfaEnabled)) {
            return;
        }
        if (!CognitoAuthFlowHandler.passkeyMfaAllowed(pool)) {
            throw new AwsException("InvalidParameterException",
                    "Passkey MFA cannot be enabled because the user pool's WebAuthnConfiguration "
                            + "FactorConfiguration is not MULTI_FACTOR_WITH_USER_VERIFICATION.", 400);
        }
        if (!passkeysInFeaturePlan(pool)) {
            throw new AwsException("InvalidParameterException",
                    "Passkey MFA cannot be enabled because the user pool is not in the Essentials tier or higher.",
                    400);
        }
    }

    /**
     * The state a factor ends up in after {@code update}. Disabling a factor drops its preference,
     * and preferring a disabled one is refused.
     */
    private static FactorState resolveMfaSettings(MfaSettingsUpdate update, FactorState current) {
        boolean enabled = update.enabled() != null ? update.enabled() : current.enabled();
        boolean preferred = update.preferredMfa() != null ? update.preferredMfa() : current.preferred();
        if (!enabled && Boolean.TRUE.equals(update.preferredMfa())) {
            throw CognitoErrors.preferredMfaDisabled();
        }
        return new FactorState(enabled, enabled && preferred);
    }

    /**
     * The message factor's code for a challenge after a password: a new code, or while one sent
     * moments ago is still live, that one, since each sign-in asks for a code and the code store
     * paces new ones. Returns the CODE_DELIVERY challenge parameters.
     */
    Map<String, String> issueMfaCode(UserPool pool, UserPoolClient client, CognitoUser user,
                                     VerificationCode.Purpose purpose, String attributeName, String deliveryMedium,
                                     Map<String, Object> customMessageResponse) {
        try {
            return issueSignInOtp(pool, client, user, purpose, attributeName, deliveryMedium, customMessageResponse);
        } catch (AwsException e) {
            if (!"LimitExceededException".equals(e.getErrorCode())) {
                throw e;
            }
            String destination = user.getAttributes().get(attributeName);
            Map<String, String> details = new LinkedHashMap<>();
            details.put("CODE_DELIVERY_DELIVERY_MEDIUM", deliveryMedium);
            details.put("CODE_DELIVERY_DESTINATION",
                    "email".equals(attributeName) ? maskEmail(destination) : maskPhoneNumber(destination));
            return details;
        }
    }

    /**
     * After an SMS or email code, for MFA or passwordless sign-in, AWS marks its attribute as verified.
     * The flag is set only while the attribute still holds the value the code was sent to, and not when
     * another user already signs in with that value.
     */
    void markAttributeVerified(String poolId, String username, String attributeName, String destination) {
        // Two users who prove the same address at once must not both find it free.
        synchronized (aliasLocks.lockFor(poolId)) {
            synchronized (userLock(poolId, username)) {
                CognitoUser user = adminGetUser(poolId, username);
                if (destination != null && destination.equals(user.getAttributes().get(attributeName))
                        && !"true".equals(user.getAttributes().get(attributeName + "_verified"))
                        && !isAliasTaken(describeUserPool(poolId), user, attributeName, destination)) {
                    user.getAttributes().put(attributeName + "_verified", "true");
                    user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
                    userStore.put(userKey(poolId, user.getUsername()), user);
                }
            }
        }
    }

    /** As on AWS, a correct passwordless one-time password confirms an unconfirmed user. */
    void confirmByOneTimePassword(String poolId, String username) {
        synchronized (userLock(poolId, username)) {
            CognitoUser user = adminGetUser(poolId, username);
            if ("UNCONFIRMED".equals(user.getUserStatus())) {
                user.setUserStatus("CONFIRMED");
                user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
                userStore.put(userKey(poolId, user.getUsername()), user);
            }
        }
    }

    /**
     * Marks the user's newly registered authenticator as their MFA factor, which completing the
     * {@code MFA_SETUP} challenge does on AWS. It becomes the preferred factor when no other is.
     */
    void activateSoftwareTokenMfaAfterSetup(String poolId, String username) {
        synchronized (userLock(poolId, username)) {
            CognitoUser user = adminGetUser(poolId, username);
            SoftwareTokenMfaSettings settings = user.getSoftwareTokenMfaSettings() != null
                    ? user.getSoftwareTokenMfaSettings() : new SoftwareTokenMfaSettings();
            settings.setEnabled(true);
            if (preferredMfaSetting(describeUserPool(poolId), user) == null) {
                settings.setPreferredMfa(true);
            }
            user.setSoftwareTokenMfaSettings(settings);
            user.setLastModifiedDate(System.currentTimeMillis() / 1000L);
            userStore.put(userKey(poolId, user.getUsername()), user);
        }
    }

    /**
     * {@code UserMFASettingList}: the MFA factors activated for the user, in the order the API
     * reference lists them. Software-token MFA counts once the user has a verified authenticator
     * that is turned on, or that a pool requiring software-token MFA asks for at every sign-in.
     */
    static List<String> userMfaSettingList(UserPool pool, CognitoUser user) {
        List<String> factors = new ArrayList<>();
        if (user.getSmsMfaSettings() != null && user.getSmsMfaSettings().isEnabled()) {
            factors.add("SMS_MFA");
        }
        if (user.getEmailMfaSettings() != null && user.getEmailMfaSettings().isEnabled()) {
            factors.add("EMAIL_OTP");
        }
        if (softwareTokenMfaActive(pool, user)) {
            factors.add("SOFTWARE_TOKEN_MFA");
        }
        return factors;
    }

    /** {@code PreferredMfaSetting}: the user's preferred MFA factor, or null when none is. */
    static @Nullable String preferredMfaSetting(UserPool pool, CognitoUser user) {
        SmsMfaSettings sms = user.getSmsMfaSettings();
        if (sms != null && sms.isEnabled() && sms.isPreferredMfa()) {
            return "SMS_MFA";
        }
        EmailMfaSettings email = user.getEmailMfaSettings();
        if (email != null && email.isEnabled() && email.isPreferredMfa()) {
            return "EMAIL_OTP";
        }
        SoftwareTokenMfaSettings token = user.getSoftwareTokenMfaSettings();
        if (token != null && token.isPreferredMfa() && softwareTokenMfaActive(pool, user)) {
            return "SOFTWARE_TOKEN_MFA";
        }
        return null;
    }

    /** Whether the user has turned on software-token MFA for a verified authenticator. */
    static boolean softwareTokenMfaEnabled(CognitoUser user) {
        SoftwareTokenMfaSettings settings = user.getSoftwareTokenMfaSettings();
        return settings != null && settings.isEnabled() && user.getSoftwareTokenMfaSecret() != null;
    }

    /**
     * Whether software-token MFA is active for the user: turned on, or required. A pool that requires
     * software-token MFA asks for a registered authenticator at every sign-in, whether or not it was
     * turned on, and AWS lets users there choose only which factor is preferred.
     */
    static boolean softwareTokenMfaActive(UserPool pool, CognitoUser user) {
        return softwareTokenMfaEnabled(user)
                || (user.getSoftwareTokenMfaSecret() != null && "ON".equals(pool.getMfaConfiguration())
                        && Boolean.TRUE.equals(pool.getSoftwareTokenMfaEnabled()));
    }

    /** Adds {@code UserMFASettingList} and {@code PreferredMfaSetting} to a user response, when set. */
    static void putMfaSettings(Map<String, Object> response, UserPool pool, CognitoUser user) {
        String preferred = preferredMfaSetting(pool, user);
        if (preferred != null) {
            response.put("PreferredMfaSetting", preferred);
        }
        List<String> factors = userMfaSettingList(pool, user);
        if (!factors.isEmpty()) {
            response.put("UserMFASettingList", factors);
        }
    }

    private record DeliveryTarget(String attributeName, String deliveryMedium, String destination) {
        Map<String, String> details() {
            return Map.of("AttributeName", attributeName, "DeliveryMedium", deliveryMedium,
                    "Destination", destination);
        }
    }
}
